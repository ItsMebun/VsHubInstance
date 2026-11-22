package com.example

import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * Coordinates sticky touch modifier latches (Ctrl, Alt, Shift) and dispatches synthetic
 * DOM/Monaco/xterm KeyboardEvents from [TouchAccessoryBar] and soft keyboards (IME).
 *
 * Soft-keyboard `beforeinput`/composition chord interception concept adapted cleanly
 * from VSCodroid (MIT License, https://github.com/rmyndharis/VSCodroid).
 */
class WebKeyInjector(
    private val bridgeToken: String,
    private val onModifiersClearedFromPage: () -> Unit = {},
    private val onEditableFocusChanged: (Boolean) -> Unit = {}
) {
    companion object {
        private const val TAG = "WebKeyInjector"
        const val JS_INTERFACE_NAME = "VSCodiumKeyBridge"

        internal fun mapKeyCode(key: String): Int = when (key) {
            "Escape" -> 27
            "Tab" -> 9
            "Enter" -> 13
            "Backspace" -> 8
            "Delete" -> 46
            "PageUp" -> 33
            "PageDown" -> 34
            "Home" -> 36
            "End" -> 35
            "ArrowLeft" -> 37
            "ArrowUp" -> 38
            "ArrowRight" -> 39
            "ArrowDown" -> 40
            "(" -> 57
            ")" -> 48
            "{" -> 219
            "}" -> 221
            "[" -> 219
            "]" -> 221
            "/" -> 191
            "-" -> 189
            "_" -> 189
            "=" -> 187
            ";" -> 186
            ":" -> 186
            "\"" -> 222
            "'" -> 222
            "`" -> 192
            "~" -> 192
            "|" -> 220
            "\\" -> 220
            "&" -> 55
            "$" -> 52
            "<" -> 188
            ">" -> 190
            "*" -> 56
            else -> if (key.length == 1) key[0].uppercaseChar().code else 0
        }

        internal fun mapDomCode(key: String): String = when (key) {
            "Escape" -> "Escape"
            "Tab" -> "Tab"
            "Enter" -> "Enter"
            "Backspace" -> "Backspace"
            "Delete" -> "Delete"
            "PageUp" -> "PageUp"
            "PageDown" -> "PageDown"
            "Home" -> "Home"
            "End" -> "End"
            "ArrowLeft" -> "ArrowLeft"
            "ArrowUp" -> "ArrowUp"
            "ArrowRight" -> "ArrowRight"
            "ArrowDown" -> "ArrowDown"
            "(" -> "Digit9"
            ")" -> "Digit0"
            "{" -> "BracketLeft"
            "}" -> "BracketRight"
            "[" -> "BracketLeft"
            "]" -> "BracketRight"
            "/" -> "Slash"
            "-" -> "Minus"
            "_" -> "Minus"
            "=" -> "Equal"
            ";" -> "Semicolon"
            ":" -> "Semicolon"
            "\"" -> "Quote"
            "'" -> "Quote"
            "`" -> "Backquote"
            "~" -> "Backquote"
            "|" -> "Backslash"
            "\\" -> "Backslash"
            "&" -> "Digit7"
            "$" -> "Digit4"
            "<" -> "Comma"
            ">" -> "Period"
            "*" -> "Digit8"
            else -> {
                val ch = key.firstOrNull()?.uppercaseChar()
                if (ch != null && ch in 'A'..'Z') "Key$ch"
                else if (ch != null && ch in '0'..'9') "Digit$ch"
                else ""
            }
        }

        internal fun isNaturallyShiftedSymbol(key: String): Boolean =
            key in setOf("(", ")", "{", "}", "_", ":", "\"", "~", "|", "&", "$", "<", ">", "*")

        const val DOUBLE_TAP_LOCK_WINDOW_MS = 350L
    }

    data class KeySpec(
        val id: String,
        val label: String,
        val contentDescription: String,
        val key: String,
        val isModifier: Boolean = false,
        val fixedCtrl: Boolean = false,
        val fixedAlt: Boolean = false,
        val fixedShift: Boolean = false,
        val toWorkbench: Boolean = false
    )

    enum class ModifierLatch {
        OFF,
        ARMED,
        LOCKED
    }

    data class ModifierState(
        val ctrl: Boolean = false,
        val alt: Boolean = false,
        val shift: Boolean = false,
        val ctrlLatch: ModifierLatch = if (ctrl) ModifierLatch.ARMED else ModifierLatch.OFF,
        val altLatch: ModifierLatch = if (alt) ModifierLatch.ARMED else ModifierLatch.OFF,
        val shiftLatch: ModifierLatch = if (shift) ModifierLatch.ARMED else ModifierLatch.OFF
    ) {
        val anyActive: Boolean get() = ctrl || alt || shift
        val anyArmed: Boolean
            get() = ctrlLatch == ModifierLatch.ARMED ||
                altLatch == ModifierLatch.ARMED ||
                shiftLatch == ModifierLatch.ARMED

        fun latchOf(keyId: String): ModifierLatch = when (keyId) {
            "ctrl" -> ctrlLatch
            "alt" -> altLatch
            "shift" -> shiftLatch
            else -> ModifierLatch.OFF
        }
    }

    internal data class ResolvedDispatch(
        val key: String,
        val domCode: String,
        val keyCode: Int,
        val ctrl: Boolean,
        val alt: Boolean,
        val shift: Boolean,
        val shouldConsumeLatchedModifiers: Boolean
    )

    var modifierState: ModifierState = ModifierState()
        private set

    @Volatile
    var isEditableOrTerminalFocused: Boolean = false
        private set

    private val lastTapTimesMs = mutableMapOf<String, Long>()

    fun toggleModifier(keyId: String): ModifierState {
        val nextLatch = when (modifierState.latchOf(keyId)) {
            ModifierLatch.OFF -> ModifierLatch.ARMED
            ModifierLatch.ARMED, ModifierLatch.LOCKED -> ModifierLatch.OFF
        }
        return setModifierLatch(keyId, nextLatch)
    }

    /**
     * Handles touch taps with double-tap modifier locking:
     *  - OFF -> ARMED
     *  - ARMED within [DOUBLE_TAP_LOCK_WINDOW_MS] -> LOCKED (stays active across key dispatches)
     *  - ARMED after window or LOCKED -> OFF
     */
    fun tapModifier(
        keyId: String,
        nowMs: Long = android.os.SystemClock.uptimeMillis()
    ): ModifierState {
        val prevTap = lastTapTimesMs[keyId] ?: -1L
        val currentLatch = modifierState.latchOf(keyId)
        val nextLatch = when (currentLatch) {
            ModifierLatch.OFF -> {
                lastTapTimesMs[keyId] = nowMs
                ModifierLatch.ARMED
            }
            ModifierLatch.ARMED -> {
                if (prevTap >= 0L && (nowMs - prevTap) in 0L..DOUBLE_TAP_LOCK_WINDOW_MS) {
                    lastTapTimesMs.remove(keyId)
                    ModifierLatch.LOCKED
                } else {
                    lastTapTimesMs.remove(keyId)
                    ModifierLatch.OFF
                }
            }
            ModifierLatch.LOCKED -> {
                lastTapTimesMs.remove(keyId)
                ModifierLatch.OFF
            }
        }
        return setModifierLatch(keyId, nextLatch)
    }

    private fun setModifierLatch(keyId: String, latch: ModifierLatch): ModifierState {
        val active = latch != ModifierLatch.OFF
        modifierState = when (keyId) {
            "ctrl" -> modifierState.copy(ctrl = active, ctrlLatch = latch)
            "alt" -> modifierState.copy(alt = active, altLatch = latch)
            "shift" -> modifierState.copy(shift = active, shiftLatch = latch)
            else -> modifierState
        }
        return modifierState
    }

    fun consumeOneShotModifiers(): ModifierState {
        val nextCtrlLatch = if (modifierState.ctrlLatch == ModifierLatch.LOCKED) ModifierLatch.LOCKED else ModifierLatch.OFF
        val nextAltLatch = if (modifierState.altLatch == ModifierLatch.LOCKED) ModifierLatch.LOCKED else ModifierLatch.OFF
        val nextShiftLatch = if (modifierState.shiftLatch == ModifierLatch.LOCKED) ModifierLatch.LOCKED else ModifierLatch.OFF
        modifierState = ModifierState(
            ctrl = nextCtrlLatch != ModifierLatch.OFF,
            alt = nextAltLatch != ModifierLatch.OFF,
            shift = nextShiftLatch != ModifierLatch.OFF,
            ctrlLatch = nextCtrlLatch,
            altLatch = nextAltLatch,
            shiftLatch = nextShiftLatch
        )
        return modifierState
    }

    fun clearModifiers(): ModifierState {
        lastTapTimesMs.clear()
        modifierState = ModifierState()
        return modifierState
    }

    @JavascriptInterface
    fun clearLatchedModifiers(authToken: String?) {
        if (!isAuthorized(authToken)) return
        consumeOneShotModifiers()
        onModifiersClearedFromPage()
    }

    @JavascriptInterface
    fun onEditableFocusChanged(authToken: String?, focused: Boolean) {
        if (!isAuthorized(authToken)) return
        isEditableOrTerminalFocused = focused
        onEditableFocusChanged.invoke(focused)
    }

    fun syncModifiersToWebView(webView: WebView?) {
        webView ?: return
        val m = modifierState
        val ctrlLocked = m.ctrlLatch == ModifierLatch.LOCKED
        val altLocked = m.altLatch == ModifierLatch.LOCKED
        val shiftLocked = m.shiftLatch == ModifierLatch.LOCKED
        val js = "window.__vscodiumKeys && window.__vscodiumKeys.setModifiers(${m.ctrl}, ${m.alt}, ${m.shift}, $ctrlLocked, $altLocked, $shiftLocked);"
        webView.evaluateJavascript(js, null)
    }

    internal fun resolveDispatch(spec: KeySpec): ResolvedDispatch {
        val m = modifierState
        val hasFixed = spec.fixedCtrl || spec.fixedAlt || spec.fixedShift
        val ctrl = if (hasFixed) spec.fixedCtrl else m.ctrl
        val alt = if (hasFixed) spec.fixedAlt else m.alt
        val shift = if (hasFixed) spec.fixedShift else (m.shift || isNaturallyShiftedSymbol(spec.key))
        return ResolvedDispatch(
            key = spec.key,
            domCode = mapDomCode(spec.key),
            keyCode = mapKeyCode(spec.key),
            ctrl = ctrl,
            alt = alt,
            shift = shift,
            shouldConsumeLatchedModifiers = !hasFixed && m.anyArmed
        )
    }

    fun dispatchKeyToWebView(webView: WebView?, spec: KeySpec) {
        val resolved = resolveDispatch(spec)
        if (webView != null) {
            val keyJson = JSONObject.quote(resolved.key)
            val codeJson = JSONObject.quote(resolved.domCode)
            val js = "window.__vscodiumKeys && window.__vscodiumKeys.dispatchKey($keyJson, $codeJson, ${resolved.keyCode}, ${resolved.ctrl}, ${resolved.alt}, ${resolved.shift}, ${spec.toWorkbench});"
            webView.evaluateJavascript(js, null)
        }

        if (resolved.shouldConsumeLatchedModifiers) {
            consumeOneShotModifiers()
            if (webView != null) {
                syncModifiersToWebView(webView)
            }
        }
    }

    fun installDocumentStartScript(webView: WebView, port: Int) {
        if (port <= 0 || bridgeToken.isBlank()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        val quotedToken = JSONObject.quote(bridgeToken)
        val script = """
            (function() {
                if (window.top !== window) return;
                if (window.__vscodiumKeysInstalled) return;
                window.__vscodiumKeysInstalled = true;

                var bridgeToken = $quotedToken;
                var mods = { ctrl: false, alt: false, shift: false, ctrlLocked: false, altLocked: false, shiftLocked: false };
                var nonEditableInputTypes = {
                    button: true, checkbox: true, color: true, file: true,
                    hidden: true, image: true, radio: true, range: true,
                    reset: true, submit: true
                };
                var editableFocused = null;
                var blurCheckTimer = 0;

                function isEditableOrTerminalElement(el) {
                    if (!el || el.nodeType !== 1) return false;
                    if (el.disabled) return false;
                    var cls = (el.className && typeof el.className === 'string') ? el.className : '';
                    if (cls.indexOf('xterm-helper-textarea') !== -1 ||
                        cls.indexOf('inputarea') !== -1 ||
                        cls.indexOf('native-edit-context') !== -1 ||
                        el.editContext) {
                        return true;
                    }
                    if (el.readOnly) return false;
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA') return true;
                    if (tag === 'INPUT') {
                        var t = (el.type || 'text').toLowerCase();
                        return !nonEditableInputTypes[t];
                    }
                    return !!el.isContentEditable;
                }

                function syncEditableFocus(nextFocused) {
                    var normalized = !!nextFocused;
                    if (editableFocused === normalized) return;
                    editableFocused = normalized;
                    var b = window.$JS_INTERFACE_NAME;
                    if (b && typeof b.onEditableFocusChanged === 'function') {
                        try { b.onEditableFocusChanged(bridgeToken, normalized); } catch (_) {}
                    }
                }

                window.addEventListener('focusin', function(ev) {
                    if (blurCheckTimer) {
                        clearTimeout(blurCheckTimer);
                        blurCheckTimer = 0;
                    }
                    syncEditableFocus(isEditableOrTerminalElement(ev.target || document.activeElement));
                }, true);

                window.addEventListener('focusout', function() {
                    if (blurCheckTimer) clearTimeout(blurCheckTimer);
                    blurCheckTimer = setTimeout(function() {
                        blurCheckTimer = 0;
                        syncEditableFocus(isEditableOrTerminalElement(document.activeElement));
                    }, 0);
                }, true);

                function fireKey(key, code, keyCode, ctrlKey, altKey, shiftKey, toWorkbench) {
                    var target = document.activeElement;
                    if (!target || target === document.documentElement) {
                        target = document.body || document.documentElement;
                    }
                    if (!target) return;

                    var init = {
                        key: key,
                        code: code || '',
                        keyCode: keyCode || 0,
                        which: keyCode || 0,
                        ctrlKey: !!ctrlKey,
                        altKey: !!altKey,
                        shiftKey: !!shiftKey,
                        metaKey: false,
                        bubbles: true,
                        cancelable: true
                    };
                    var isPrintableDirect = key && key.length === 1 && !ctrlKey && !altKey && !toWorkbench;
                    var tCls = (target.className && typeof target.className === 'string') ? target.className : '';
                    if (isPrintableDirect && target.editContext) {
                        try {
                            var ec = target.editContext;
                            var curText = ec.text || '';
                            var rawS = ec.selectionStart || 0;
                            var rawE = ec.selectionEnd || rawS;
                            var track = ec.__vscTrack;
                            var s = rawS;
                            var e = rawE;
                            if (track && track.baseText === curText && track.baseSel === rawS && rawS === rawE) {
                                s = track.nextPos;
                                e = track.nextPos;
                            }
                            ec.__vscTrack = { baseText: curText, baseSel: rawS, nextPos: s + key.length };
                            var tue = (typeof TextUpdateEvent === 'function')
                                ? new TextUpdateEvent('textupdate', {
                                    text: key,
                                    updateRangeStart: s,
                                    updateRangeEnd: e,
                                    selectionStart: s + key.length,
                                    selectionEnd: s + key.length
                                })
                                : Object.assign(new Event('textupdate'), {
                                    text: key,
                                    updateRangeStart: s,
                                    updateRangeEnd: e,
                                    selectionStart: s + key.length,
                                    selectionEnd: s + key.length
                                });
                            ec.dispatchEvent(tue);
                        } catch (_) {}
                        return;
                    }
                    if (isPrintableDirect && tCls.indexOf('xterm-helper-textarea') !== -1) {
                        try {
                            target.value = key;
                            target.dispatchEvent(new InputEvent('input', {
                                data: key,
                                inputType: 'insertText',
                                bubbles: true
                            }));
                        } catch (_) {}
                        return;
                    }
                    target.dispatchEvent(new KeyboardEvent('keydown', init));
                    if (isPrintableDirect && typeof document.execCommand === 'function') {
                        try { document.execCommand('insertText', false, key); } catch (_) {}
                    }
                    target.dispatchEvent(new KeyboardEvent('keyup', init));
                }

                function clearModsFromPage() {
                    var hadOneShot = (mods.ctrl && !mods.ctrlLocked) ||
                        (mods.alt && !mods.altLocked) ||
                        (mods.shift && !mods.shiftLocked);
                    if (!hadOneShot) return;
                    if (!mods.ctrlLocked) mods.ctrl = false;
                    if (!mods.altLocked) mods.alt = false;
                    if (!mods.shiftLocked) mods.shift = false;
                    var b = window.$JS_INTERFACE_NAME;
                    if (b && typeof b.clearLatchedModifiers === 'function') {
                        try { b.clearLatchedModifiers(bridgeToken); } catch (_) {}
                    }
                }

                var chordPunctuationMap = {
                    '/': { code: 'Slash', keyCode: 191 },
                    '?': { code: 'Slash', keyCode: 191 },
                    '`': { code: 'Backquote', keyCode: 192 },
                    '~': { code: 'Backquote', keyCode: 192 },
                    '-': { code: 'Minus', keyCode: 189 },
                    '_': { code: 'Minus', keyCode: 189 },
                    '=': { code: 'Equal', keyCode: 187 },
                    '+': { code: 'Equal', keyCode: 187 },
                    '[': { code: 'BracketLeft', keyCode: 219 },
                    '{': { code: 'BracketLeft', keyCode: 219 },
                    ']': { code: 'BracketRight', keyCode: 221 },
                    '}': { code: 'BracketRight', keyCode: 221 },
                    '\\\\': { code: 'Backslash', keyCode: 220 },
                    '|': { code: 'Backslash', keyCode: 220 },
                    ';': { code: 'Semicolon', keyCode: 186 },
                    ':': { code: 'Semicolon', keyCode: 186 },
                    '\'': { code: 'Quote', keyCode: 222 },
                    '"': { code: 'Quote', keyCode: 222 },
                    ',': { code: 'Comma', keyCode: 188 },
                    '<': { code: 'Comma', keyCode: 188 },
                    '.': { code: 'Period', keyCode: 190 },
                    '>': { code: 'Period', keyCode: 190 }
                };

                // Intercept IME beforeinput when Ctrl or Alt is latched so mobile soft keyboards
                // can invoke workbench/terminal chords like Ctrl+P, Ctrl+S, Ctrl+C seamlessly.
                window.addEventListener('beforeinput', function(ev) {
                    if (!mods.ctrl && !mods.alt) return;
                    var data = ev.data;
                    if (!data || typeof data !== 'string' || data.length === 0) return;

                    ev.preventDefault();
                    ev.stopPropagation();
                    var ch = data.charAt(data.length - 1);
                    var upper = ch.toUpperCase();
                    var punct = chordPunctuationMap[ch];
                    var domCode = punct
                        ? punct.code
                        : (/^[A-Z]$/.test(upper) ? ('Key' + upper) : (/^[0-9]$/.test(ch) ? ('Digit' + ch) : ''));
                    var codeNum = punct ? punct.keyCode : upper.charCodeAt(0);
                    var useCtrl = mods.ctrl;
                    var useAlt = mods.alt;
                    var useShift = mods.shift;
                    clearModsFromPage();
                    var keyOut = punct ? ch : (useShift ? upper : ch.toLowerCase());
                    fireKey(keyOut, domCode, codeNum, useCtrl, useAlt, useShift, false);
                }, true);

                window.__vscodiumKeys = {
                    setModifiers: function(c, a, s, cl, al, sl) {
                        mods.ctrl = !!c;
                        mods.alt = !!a;
                        mods.shift = !!s;
                        mods.ctrlLocked = !!cl;
                        mods.altLocked = !!al;
                        mods.shiftLocked = !!sl;
                    },
                    getModifiers: function() { return Object.assign({}, mods); },
                    isEditableFocused: function() { return isEditableOrTerminalElement(document.activeElement); },
                    dispatchKey: fireKey
                };
            })();
        """.trimIndent()

        val allowedOrigins = setOf("http://127.0.0.1:$port", "http://localhost:$port")
        try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOrigins)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install key injector document-start script", e)
        }
    }

    private fun isAuthorized(authToken: String?): Boolean {
        if (authToken.isNullOrEmpty() || authToken.length != bridgeToken.length) return false
        var diff = 0
        for (i in bridgeToken.indices) {
            diff = diff or (authToken[i].code xor bridgeToken[i].code)
        }
        return diff == 0
    }
}
