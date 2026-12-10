package com.example

import android.os.Handler
import android.os.Looper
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

    enum class FocusKind {
        NONE,
        MONACO,
        TERMINAL,
        PLAIN_INPUT;

        companion object {
            fun fromWire(raw: String?): FocusKind = when (raw?.trim()?.lowercase()) {
                "monaco" -> MONACO
                "terminal" -> TERMINAL
                "plain" -> PLAIN_INPUT
                else -> NONE
            }
        }
    }

    @Volatile
    var modifierState: ModifierState = ModifierState()
        private set

    @Volatile
    var isEditableOrTerminalFocused: Boolean = false
        private set

    @Volatile
    var focusKind: FocusKind = FocusKind.NONE
        private set

    @Volatile
    var hasEditorSelection: Boolean = false
        private set

    private val modifierLock = Any()
    private val lastTapTimesMs = mutableMapOf<String, Long>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun resetFocusState() {
        isEditableOrTerminalFocused = false
        focusKind = FocusKind.NONE
        hasEditorSelection = false
    }

    internal fun evaluateJsSafely(webView: WebView?, js: String) {
        if (webView == null) return
        if ((webView as? EditorWebView)?.isWebViewDestroyed == true) return
        val runner = Runnable {
            try {
                if ((webView as? EditorWebView)?.isWebViewDestroyed == true) return@Runnable
                webView.evaluateJavascript(js, null)
            } catch (t: Throwable) {
                Log.w(TAG, "Ignored WebView JS dispatch error: ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runner.run()
        } else {
            mainHandler.post(runner)
        }
    }

    fun toggleModifier(keyId: String): ModifierState = synchronized(modifierLock) {
        val nextLatch = when (modifierState.latchOf(keyId)) {
            ModifierLatch.OFF -> ModifierLatch.ARMED
            ModifierLatch.ARMED, ModifierLatch.LOCKED -> ModifierLatch.OFF
        }
        setModifierLatchLocked(keyId, nextLatch)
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
    ): ModifierState = synchronized(modifierLock) {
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
        setModifierLatchLocked(keyId, nextLatch)
    }

    private fun setModifierLatchLocked(keyId: String, latch: ModifierLatch): ModifierState {
        val active = latch != ModifierLatch.OFF
        modifierState = when (keyId) {
            "ctrl" -> modifierState.copy(ctrl = active, ctrlLatch = latch)
            "alt" -> modifierState.copy(alt = active, altLatch = latch)
            "shift" -> modifierState.copy(shift = active, shiftLatch = latch)
            else -> modifierState
        }
        return modifierState
    }

    fun consumeOneShotModifiers(): ModifierState = synchronized(modifierLock) {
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
        modifierState
    }

    fun consumeOneShotAndSync(webView: WebView?) {
        val hadArmed = modifierState.anyArmed
        if (!hadArmed) return
        consumeOneShotModifiers()
        if (webView != null) {
            syncModifiersToWebView(webView)
        }
        onModifiersClearedFromPage()
    }

    fun clearModifiers(): ModifierState = synchronized(modifierLock) {
        lastTapTimesMs.clear()
        modifierState = ModifierState()
        modifierState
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
        if (!focused) {
            focusKind = FocusKind.NONE
            hasEditorSelection = false
        }
        onEditableFocusChanged.invoke(focused)
    }

    @JavascriptInterface
    fun onEditableFocusKindChanged(authToken: String?, kind: String?) {
        if (!isAuthorized(authToken)) return
        val parsed = FocusKind.fromWire(kind)
        focusKind = parsed
        val focused = parsed != FocusKind.NONE
        isEditableOrTerminalFocused = focused
        if (!focused) {
            hasEditorSelection = false
        }
        onEditableFocusChanged.invoke(focused)
    }

    @JavascriptInterface
    fun onEditorSelectionChanged(authToken: String?, hasSelection: Boolean) {
        if (!isAuthorized(authToken)) return
        hasEditorSelection = hasSelection
    }

    fun dispatchEditAction(webView: WebView?, action: String) {
        webView ?: return
        val actionJson = JSONObject.quote(action)
        val js = "window.__vscodiumKeys && window.__vscodiumKeys.performEditAction && window.__vscodiumKeys.performEditAction($actionJson);"
        evaluateJsSafely(webView, js)
    }

    fun dispatchRawKey(
        webView: WebView?,
        key: String,
        domCode: String,
        keyCode: Int,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        toWorkbench: Boolean = false
    ) {
        webView ?: return
        val keyJson = JSONObject.quote(key)
        val codeJson = JSONObject.quote(domCode)
        val js = "window.__vscodiumKeys && window.__vscodiumKeys.dispatchKey($keyJson, $codeJson, $keyCode, $ctrl, $alt, $shift, $toWorkbench);"
        evaluateJsSafely(webView, js)
    }

    fun syncModifiersToWebView(webView: WebView?) {
        webView ?: return
        val m = modifierState
        val ctrlLocked = m.ctrlLatch == ModifierLatch.LOCKED
        val altLocked = m.altLatch == ModifierLatch.LOCKED
        val shiftLocked = m.shiftLatch == ModifierLatch.LOCKED
        val js = "window.__vscodiumKeys && window.__vscodiumKeys.setModifiers(${m.ctrl}, ${m.alt}, ${m.shift}, $ctrlLocked, $altLocked, $shiftLocked);"
        evaluateJsSafely(webView, js)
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
            evaluateJsSafely(webView, js)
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
                var editableKind = null;
                var reportedSelection = null;
                var blurCheckTimer = 0;
                var lastEditableEl = null;

                function getElementFocusKind(el) {
                    if (!el || el.nodeType !== 1) return 'none';
                    if (el.disabled) return 'none';
                    var cls = (el.className && typeof el.className === 'string') ? el.className : '';
                    if (cls.indexOf('xterm-helper-textarea') !== -1 || (el.closest && el.closest('.terminal-wrapper'))) {
                        return 'terminal';
                    }
                    if (cls.indexOf('inputarea') !== -1 ||
                        cls.indexOf('native-edit-context') !== -1 ||
                        el.editContext ||
                        (el.closest && el.closest('.monaco-editor'))) {
                        return 'monaco';
                    }
                    if (el.readOnly) return 'none';
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA') return 'plain';
                    if (tag === 'INPUT') {
                        var t = (el.type || 'text').toLowerCase();
                        return nonEditableInputTypes[t] ? 'none' : 'plain';
                    }
                    return el.isContentEditable ? 'plain' : 'none';
                }

                function isEditableOrTerminalElement(el) {
                    return getElementFocusKind(el) !== 'none';
                }

                function computeSelectionActive() {
                    if (window.__vscAllSelected) return true;
                    var el = document.activeElement;
                    if (el && el.editContext) {
                        var ec = el.editContext;
                        if (typeof ec.selectionStart === 'number' && typeof ec.selectionEnd === 'number' && ec.selectionStart !== ec.selectionEnd) {
                            return true;
                        }
                    }
                    if (el && (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT')) {
                        if (typeof el.selectionStart === 'number' && typeof el.selectionEnd === 'number' && el.selectionStart !== el.selectionEnd) {
                            return true;
                        }
                    }
                    try {
                        if (el && el.closest) {
                            var ed = el.closest('.monaco-editor');
                            if (ed) {
                                var selBox = ed.querySelector('.selected-text');
                                if (selBox && selBox.style && selBox.style.width && selBox.style.width !== '0px') {
                                    return true;
                                }
                            }
                        }
                    } catch (_) {}
                    try {
                        var domSel = window.getSelection ? window.getSelection() : null;
                        if (domSel && !domSel.isCollapsed && String(domSel.toString() || '').length > 0) {
                            return true;
                        }
                    } catch (_) {}
                    if (window.__vscodiumTerminalActions &&
                        typeof window.__vscodiumTerminalActions.hasSelection === 'function' &&
                        window.__vscodiumTerminalActions.hasSelection()) {
                        return true;
                    }
                    return false;
                }

                function syncSelectionState(forceValue) {
                    var nextSel = typeof forceValue === 'boolean' ? forceValue : computeSelectionActive();
                    if (reportedSelection === nextSel) return;
                    reportedSelection = nextSel;
                    var b = window.$JS_INTERFACE_NAME;
                    if (b && typeof b.onEditorSelectionChanged === 'function') {
                        try { b.onEditorSelectionChanged(bridgeToken, nextSel); } catch (_) {}
                    }
                }

                function syncEditableFocusKind(nextKind, el) {
                    if (nextKind && nextKind !== 'none' && el) {
                        lastEditableEl = el;
                    }
                    var normalized = nextKind !== 'none';
                    var b = window.$JS_INTERFACE_NAME;
                    if (editableKind !== nextKind) {
                        editableKind = nextKind;
                        editableFocused = normalized;
                        if (b && typeof b.onEditableFocusKindChanged === 'function') {
                            try { b.onEditableFocusKindChanged(bridgeToken, nextKind); } catch (_) {}
                        } else if (b && typeof b.onEditableFocusChanged === 'function') {
                            try { b.onEditableFocusChanged(bridgeToken, normalized); } catch (_) {}
                        }
                    } else if (editableFocused !== normalized) {
                        editableFocused = normalized;
                        if (b && typeof b.onEditableFocusChanged === 'function') {
                            try { b.onEditableFocusChanged(bridgeToken, normalized); } catch (_) {}
                        }
                    }
                    syncSelectionState();
                }

                window.addEventListener('focusin', function(ev) {
                    if (blurCheckTimer) {
                        clearTimeout(blurCheckTimer);
                        blurCheckTimer = 0;
                    }
                    var targetEl = ev.target || document.activeElement;
                    syncEditableFocusKind(getElementFocusKind(targetEl), targetEl);
                }, true);

                window.addEventListener('focusout', function() {
                    if (blurCheckTimer) clearTimeout(blurCheckTimer);
                    blurCheckTimer = setTimeout(function() {
                        blurCheckTimer = 0;
                        var active = document.activeElement;
                        syncEditableFocusKind(getElementFocusKind(active), active);
                    }, 0);
                }, true);

                document.addEventListener('selectionchange', function() {
                    syncSelectionState();
                }, true);
                window.addEventListener('keyup', function() {
                    syncSelectionState();
                }, true);
                window.addEventListener('mouseup', function() {
                    syncSelectionState();
                }, true);
                window.addEventListener('touchend', function() {
                    setTimeout(syncSelectionState, 20);
                }, true);

                function fireKey(key, code, keyCode, ctrlKey, altKey, shiftKey, toWorkbench) {
                    var target = document.activeElement;
                    if (!toWorkbench && (!target || target === document.body || target === document.documentElement) && editableKind && editableKind !== 'none') {
                        target = resolveEditableTarget();
                    }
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

                // Intercept IME beforeinput when Ctrl or Alt is latched OR when deleting with active selection / EditContext
                window.addEventListener('beforeinput', function(ev) {
                    var target = ev.target || document.activeElement;
                    if (target && target.editContext && ev.inputType === 'deleteContentBackward') {
                        var ec = target.editContext;
                        var atLineStart = (ec.selectionStart || 0) === 0 && (ec.selectionEnd || 0) === 0;
                        if (window.__vscAllSelected || atLineStart || computeSelectionActive()) {
                            ev.preventDefault();
                            ev.stopPropagation();
                            window.__vscAllSelected = false;
                            fireKey('Backspace', 'Backspace', 8, false, false, false, false);
                            setTimeout(syncSelectionState, 10);
                            return;
                        }
                    }
                    if (window.__vscAllSelected && target && target.editContext && ev.inputType === 'insertText' && ev.data) {
                        window.__vscAllSelected = false;
                        fireKey('Backspace', 'Backspace', 8, false, false, false, false);
                    }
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

                function resolveEditableTarget() {
                    var active = document.activeElement;
                    if (active && isEditableOrTerminalElement(active)) return active;
                    if (lastEditableEl && lastEditableEl.isConnected && isEditableOrTerminalElement(lastEditableEl)) {
                        try { lastEditableEl.focus({ preventScroll: true }); } catch (_) { try { lastEditableEl.focus(); } catch (_) {} }
                        return lastEditableEl;
                    }
                    return document.querySelector('.monaco-editor .native-edit-context, .monaco-editor .inputarea, .xterm-helper-textarea');
                }

                function getPlainInputSelectionText(el) {
                    if (!el || typeof el.selectionStart !== 'number' || typeof el.selectionEnd !== 'number') return '';
                    return String(el.value || '').slice(el.selectionStart, el.selectionEnd);
                }

                function replacePlainInputSelection(el, text) {
                    if (!el) return;
                    var start = typeof el.selectionStart === 'number' ? el.selectionStart : (el.value || '').length;
                    var end = typeof el.selectionEnd === 'number' ? el.selectionEnd : start;
                    var val = String(el.value || '');
                    el.value = val.slice(0, start) + text + val.slice(end);
                    var nextPos = start + text.length;
                    try { el.setSelectionRange(nextPos, nextPos); } catch (_) {}
                    try {
                        el.dispatchEvent(new InputEvent('input', { data: text, inputType: 'insertText', bubbles: true }));
                    } catch (_) {
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                    }
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                }

                function getMonacoEditorSelectionText(target) {
                    try {
                        if (target && target.editContext) {
                            var ec = target.editContext;
                            var s = ec.selectionStart || 0;
                            var e = ec.selectionEnd || s;
                            if (e > s && ec.text) {
                                return ec.text.slice(Math.min(s, e), Math.max(s, e));
                            }
                        }
                    } catch (_) {}
                    try {
                        var domSel = window.getSelection ? window.getSelection().toString() : '';
                        if (domSel) return domSel;
                    } catch (_) {}
                    return '';
                }

                function performEditAction(action) {
                    var target = resolveEditableTarget();
                    if (!target) return false;
                    var kind = getElementFocusKind(target);

                    if (action === 'selectAll') {
                        window.__vscAllSelected = true;
                        if (kind === 'terminal') {
                            if (window.__vscodiumTerminalActions && window.__vscodiumTerminalActions.selectAll) {
                                window.__vscodiumTerminalActions.selectAll();
                            }
                            syncSelectionState(true);
                            return true;
                        }
                        if (kind === 'monaco') {
                            fireKey('a', 'KeyA', 65, true, false, false, false);
                            syncSelectionState(true);
                            return true;
                        }
                        if (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA') {
                            try { target.select(); } catch (_) {}
                            try { target.setSelectionRange(0, String(target.value || '').length); } catch (_) {}
                            syncSelectionState(String(target.value || '').length > 0);
                            return true;
                        }
                        try { document.execCommand('selectAll'); } catch (_) {}
                        syncSelectionState(true);
                        return true;
                    }

                    if (action === 'copy' || action === 'cut') {
                        if (action === 'cut') window.__vscAllSelected = false;
                        if (kind === 'terminal') {
                            if (window.__vscodiumTerminalActions && window.__vscodiumTerminalActions.copy) {
                                window.__vscodiumTerminalActions.copy();
                            }
                            syncSelectionState(false);
                            return true;
                        }
                        if (kind === 'monaco') {
                            var copyText = '';
                            try {
                                var dt = new DataTransfer();
                                var ce = new ClipboardEvent(action, { bubbles: true, cancelable: true, clipboardData: dt });
                                target.dispatchEvent(ce);
                                copyText = dt.getData('text/plain') || '';
                            } catch (_) {}
                            if (!copyText) {
                                copyText = getMonacoEditorSelectionText(target);
                            }
                            if (copyText && navigator.clipboard && navigator.clipboard.writeText) {
                                try { navigator.clipboard.writeText(copyText); } catch (_) {}
                            }
                            if (action === 'copy' && !copyText) {
                                fireKey('c', 'KeyC', 67, true, false, false, false);
                            } else if (action === 'cut' && !copyText) {
                                fireKey('x', 'KeyX', 88, true, false, false, false);
                            }
                            if (action === 'cut') syncSelectionState(false);
                            return true;
                        }
                        if (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA') {
                            var plainText = getPlainInputSelectionText(target);
                            if (plainText && navigator.clipboard && navigator.clipboard.writeText) {
                                try { navigator.clipboard.writeText(plainText); } catch (_) {}
                            }
                            if (action === 'cut' && plainText) {
                                replacePlainInputSelection(target, '');
                            }
                            syncSelectionState(false);
                            return true;
                        }
                        try { document.execCommand(action); } catch (_) {}
                        syncSelectionState(false);
                        return true;
                    }

                    if (action === 'paste' || action === 'pasteAsPlainText') {
                        window.__vscAllSelected = false;
                        if (!navigator.clipboard || typeof navigator.clipboard.readText !== 'function') {
                            return false;
                        }
                        navigator.clipboard.readText().then(function(text) {
                            if (typeof text !== 'string' || text.length === 0) return;
                            var pasteTarget = resolveEditableTarget() || target;
                            var pasteKind = getElementFocusKind(pasteTarget);
                            if (pasteKind === 'terminal') {
                                if (window.__vscodiumTerminalActions && window.__vscodiumTerminalActions.paste) {
                                    window.__vscodiumTerminalActions.paste(text);
                                }
                                return;
                            }
                            if (pasteKind === 'monaco') {
                                var handled = false;
                                try {
                                    var dt = new DataTransfer();
                                    dt.setData('text/plain', text);
                                    var pe = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
                                    pasteTarget.dispatchEvent(pe);
                                    handled = true;
                                } catch (_) {}
                                if (!handled && pasteTarget.editContext) {
                                    try {
                                        var ec = pasteTarget.editContext;
                                        var s = ec.selectionStart || 0;
                                        var e = ec.selectionEnd || s;
                                        var tue = new TextUpdateEvent('textupdate', {
                                            text: text,
                                            updateRangeStart: s,
                                            updateRangeEnd: e,
                                            selectionStart: s + text.length,
                                            selectionEnd: s + text.length
                                        });
                                        ec.dispatchEvent(tue);
                                    } catch (_) {}
                                }
                                syncSelectionState(false);
                                return;
                            }
                            if (pasteTarget.tagName === 'INPUT' || pasteTarget.tagName === 'TEXTAREA') {
                                replacePlainInputSelection(pasteTarget, text);
                                syncSelectionState(false);
                                return;
                            }
                            try { document.execCommand('insertText', false, text); } catch (_) {}
                            syncSelectionState(false);
                        }).catch(function() {});
                        return true;
                    }

                    if (action === 'undo' || action === 'redo') {
                        window.__vscAllSelected = false;
                        var isRedo = action === 'redo';
                        if (kind === 'monaco') {
                            fireKey(isRedo ? 'Z' : 'z', 'KeyZ', 90, true, false, isRedo, false);
                            setTimeout(syncSelectionState, 20);
                            return true;
                        }
                        try { document.execCommand(action); } catch (_) {}
                        syncSelectionState();
                        return true;
                    }

                    if (action === 'deleteSelection') {
                        window.__vscAllSelected = false;
                        if (kind === 'monaco' || kind === 'terminal') {
                            fireKey('Backspace', 'Backspace', 8, false, false, false, false);
                            setTimeout(syncSelectionState, 10);
                            return true;
                        }
                        if (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA') {
                            var s = typeof target.selectionStart === 'number' ? target.selectionStart : 0;
                            var e = typeof target.selectionEnd === 'number' ? target.selectionEnd : s;
                            if (e > s) {
                                replacePlainInputSelection(target, '');
                            } else if (s > 0) {
                                var val = String(target.value || '');
                                target.value = val.slice(0, s - 1) + val.slice(s);
                                try { target.setSelectionRange(s - 1, s - 1); } catch (_) {}
                                target.dispatchEvent(new Event('input', { bubbles: true }));
                            }
                            syncSelectionState(false);
                            return true;
                        }
                    }

                    return false;
                }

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
                    getFocusKind: function() { return getElementFocusKind(document.activeElement); },
                    dispatchKey: fireKey,
                    performEditAction: performEditAction,
                    syncSelectionState: syncSelectionState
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
