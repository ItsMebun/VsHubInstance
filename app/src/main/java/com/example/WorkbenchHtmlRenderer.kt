package com.example

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.webkit.WebView

import androidx.compose.ui.graphics.toArgb

/**
 * Custom WebView ensuring Android software keyboard doesn't take over full-screen
 * extract UI in landscape orientation, trapping DPAD focus during active editing,
 * and routing IME context actions (Select All, Copy, Cut, Paste, Delete, Arrows) cleanly.
 */
open class EditorWebView(context: Context) : WebView(context) {
    var keyInjector: WebKeyInjector? = null

    @Volatile
    var isWebViewDestroyed: Boolean = false
        private set

    override fun destroy() {
        isWebViewDestroyed = true
        super.destroy()
    }

    override fun focusSearch(direction: Int): View? {
        if (keyInjector?.isEditableOrTerminalFocused == true) {
            return this
        }
        return super.focusSearch(direction)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        if (keyInjector?.isEditableOrTerminalFocused == true) {
            return this
        }
        return super.focusSearch(focused, direction)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleImeKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    internal fun handleImeKeyEvent(event: KeyEvent): Boolean {
        val injector = keyInjector ?: return false
        val kind = injector.focusKind
        if (kind != WebKeyInjector.FocusKind.MONACO && kind != WebKeyInjector.FocusKind.TERMINAL) {
            return false
        }

        return try {
            val latched = injector.modifierState
            val ctrl = event.isCtrlPressed || latched.ctrl
            val alt = event.isAltPressed || latched.alt
            val shift = event.isShiftPressed || latched.shift

            if (ctrl && !alt) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_A -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            injector.dispatchEditAction(this, "selectAll")
                            injector.consumeOneShotAndSync(this)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_C -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            injector.dispatchEditAction(this, "copy")
                            injector.consumeOneShotAndSync(this)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_X -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            injector.dispatchEditAction(this, "cut")
                            injector.consumeOneShotAndSync(this)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_V -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            injector.dispatchEditAction(this, "paste")
                            injector.consumeOneShotAndSync(this)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_Z -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            if (kind == WebKeyInjector.FocusKind.MONACO) {
                                injector.dispatchEditAction(this, if (shift) "redo" else "undo")
                            } else {
                                injector.dispatchRawKey(
                                    webView = this,
                                    key = if (shift) "Z" else "z",
                                    domCode = "KeyZ",
                                    keyCode = 90,
                                    ctrl = true,
                                    alt = false,
                                    shift = shift
                                )
                            }
                            injector.consumeOneShotAndSync(this)
                        }
                        return true
                    }
                }
            }

            val mapped = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> Triple("ArrowLeft", "ArrowLeft", 37)
                KeyEvent.KEYCODE_DPAD_UP -> Triple("ArrowUp", "ArrowUp", 38)
                KeyEvent.KEYCODE_DPAD_RIGHT -> Triple("ArrowRight", "ArrowRight", 39)
                KeyEvent.KEYCODE_DPAD_DOWN -> Triple("ArrowDown", "ArrowDown", 40)
                KeyEvent.KEYCODE_MOVE_HOME -> Triple("Home", "Home", 36)
                KeyEvent.KEYCODE_MOVE_END -> Triple("End", "End", 35)
                KeyEvent.KEYCODE_PAGE_UP -> Triple("PageUp", "PageUp", 33)
                KeyEvent.KEYCODE_PAGE_DOWN -> Triple("PageDown", "PageDown", 34)
                KeyEvent.KEYCODE_DEL -> Triple("Backspace", "Backspace", 8)
                KeyEvent.KEYCODE_FORWARD_DEL -> Triple("Delete", "Delete", 46)
                KeyEvent.KEYCODE_ENTER -> if (ctrl || alt || shift || latched.anyActive) Triple("Enter", "Enter", 13) else null
                KeyEvent.KEYCODE_TAB -> if (ctrl || alt || shift || latched.anyActive) Triple("Tab", "Tab", 9) else null
                else -> null
            } ?: return false

            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.keyCode == KeyEvent.KEYCODE_DEL && injector.hasEditorSelection && !ctrl && !alt && !shift) {
                    injector.dispatchEditAction(this, "deleteSelection")
                } else {
                    injector.dispatchRawKey(
                        webView = this,
                        key = mapped.first,
                        domCode = mapped.second,
                        keyCode = mapped.third,
                        ctrl = ctrl,
                        alt = alt,
                        shift = shift
                    )
                }
                injector.consumeOneShotAndSync(this)
            }
            true
        } catch (t: Throwable) {
            CrashLogger.log(context, "IME_KEY_ERROR", "handleImeKeyEvent failed for keyCode=${event.keyCode}", t)
            false
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs)
        outAttrs.imeOptions = outAttrs.imeOptions or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        if (ic == null) return null

        return object : InputConnectionWrapper(ic, true) {
            override fun performContextMenuAction(id: Int): Boolean {
                return try {
                    val injector = keyInjector
                    if (injector != null) {
                        val action = when (id) {
                            android.R.id.selectAll -> "selectAll"
                            android.R.id.copy -> "copy"
                            android.R.id.cut -> "cut"
                            android.R.id.paste -> "paste"
                            android.R.id.pasteAsPlainText -> "pasteAsPlainText"
                            else -> null
                        }
                        if (action != null) {
                            injector.dispatchEditAction(this@EditorWebView, action)
                            return true
                        }
                    }
                    super.performContextMenuAction(id)
                } catch (t: Throwable) {
                    CrashLogger.log(context, "IME_CONTEXT_ERROR", "performContextMenuAction failed id=$id", t)
                    false
                }
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                return try {
                    if (handleImeKeyEvent(event)) {
                        true
                    } else {
                        super.sendKeyEvent(event)
                    }
                } catch (t: Throwable) {
                    CrashLogger.log(context, "IME_SENDKEY_ERROR", "sendKeyEvent failed keyCode=${event.keyCode}", t)
                    false
                }
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                return try {
                    if (interceptDeleteSurrounding(beforeLength, afterLength)) {
                        true
                    } else {
                        super.deleteSurroundingText(beforeLength, afterLength)
                    }
                } catch (t: Throwable) {
                    CrashLogger.log(context, "IME_DELETE_ERROR", "deleteSurroundingText failed ($beforeLength, $afterLength)", t)
                    false
                }
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                return try {
                    if (interceptDeleteSurrounding(beforeLength, afterLength)) {
                        true
                    } else {
                        super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                    }
                } catch (t: Throwable) {
                    CrashLogger.log(context, "IME_DELETE_ERROR", "deleteSurroundingTextInCodePoints failed ($beforeLength, $afterLength)", t)
                    false
                }
            }

            private fun interceptDeleteSurrounding(beforeLength: Int, afterLength: Int): Boolean {
                val injector = keyInjector ?: return false
                val kind = injector.focusKind
                if (kind != WebKeyInjector.FocusKind.MONACO && kind != WebKeyInjector.FocusKind.TERMINAL) {
                    return false
                }
                if (injector.hasEditorSelection && (beforeLength > 0 || afterLength > 0)) {
                    injector.dispatchEditAction(this@EditorWebView, "deleteSelection")
                    return true
                }
                if (kind == WebKeyInjector.FocusKind.TERMINAL) {
                    if (beforeLength > 0 && afterLength == 0) {
                        injector.dispatchRawKey(this@EditorWebView, "Backspace", "Backspace", 8)
                        return true
                    }
                    if (beforeLength == 0 && afterLength > 0) {
                        injector.dispatchRawKey(this@EditorWebView, "Delete", "Delete", 46)
                        return true
                    }
                    return false
                }
                if (beforeLength > 0 && afterLength == 0) {
                    val textBefore = try { ic.getTextBeforeCursor(1, 0) } catch (_: Throwable) { null }
                    if (textBefore.isNullOrEmpty()) {
                        injector.dispatchRawKey(this@EditorWebView, "Backspace", "Backspace", 8)
                        return true
                    }
                } else if (beforeLength == 0 && afterLength > 0) {
                    val textAfter = try { ic.getTextAfterCursor(1, 0) } catch (_: Throwable) { null }
                    if (textAfter.isNullOrEmpty()) {
                        injector.dispatchRawKey(this@EditorWebView, "Delete", "Delete", 46)
                        return true
                    }
                }
                return false
            }
        }
    }
}

/**
 * Builds local loading, extension-reconcile prompt, and diagnostic error HTML pages
 * rendered inside the workbench WebView.
 */
internal object WorkbenchHtmlRenderer {

    fun buildLoadingHtml(
        context: Context,
        instanceName: String,
        message: String,
        progressFraction: Float? = null,
        detail: String = ""
    ): String {
        val bgColor = ThemeColorHelper.getLastPageColor(context)
        val isLight = ThemeColorHelper.isLightColor(bgColor)
        val palette = if (isLight) LightHubColors else DarkHubColors
        val bgHex = ThemeColorHelper.toCssHex(bgColor)
        val titleColor = ThemeColorHelper.toCssHex(palette.text.toArgb())
        val bodyColor = ThemeColorHelper.toCssHex(palette.secondaryText.toArgb())
        val ringTrack = ThemeColorHelper.toCssHex(palette.outline.toArgb())
        val accentHex = ThemeColorHelper.toCssHex(palette.accent.toArgb())

        val initialPct = progressFraction?.let { (it * 100f).toInt().coerceIn(0, 100) }
        val barClass = if (initialPct != null) "bar-fill" else "bar-fill indeterminate"
        val barWidthStyle = if (initialPct != null) "width: ${initialPct}%;" else ""
        val pctLabel = if (initialPct != null) "${initialPct}%" else ""

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                <style>
                    * { box-sizing: border-box; margin: 0; padding: 0; }
                    body {
                        background-color: $bgHex;
                        color: $bodyColor;
                        font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        height: 100vh;
                        width: 100vw;
                        overflow: hidden;
                        user-select: none;
                        padding: 0 24px;
                    }
                    .spinner {
                        width: 40px;
                        height: 40px;
                        border: 3px solid $ringTrack;
                        border-radius: 50%;
                        border-top-color: $accentHex;
                        animation: spin 0.9s cubic-bezier(0.6, 0.2, 0.4, 0.8) infinite;
                        margin-bottom: 20px;
                    }
                    @keyframes spin {
                        to { transform: rotate(360deg); }
                    }
                    @keyframes indeterminate {
                        0% { transform: translateX(-100%); }
                        100% { transform: translateX(350%); }
                    }
                    @media (prefers-reduced-motion: reduce) {
                        .spinner {
                            animation: none;
                            border-color: $accentHex;
                        }
                        .bar-fill.indeterminate {
                            animation: none;
                            width: 100%;
                            transform: none;
                        }
                    }
                    .title {
                        font-size: 18px;
                        font-weight: 600;
                        color: $titleColor;
                        margin-bottom: 8px;
                        letter-spacing: -0.2px;
                        text-align: center;
                    }
                    .status {
                        font-size: 14px;
                        color: $titleColor;
                        text-align: center;
                        line-height: 1.4;
                        margin-bottom: 14px;
                        max-width: 340px;
                    }
                    .bar-track {
                        width: 100%;
                        max-width: 300px;
                        height: 6px;
                        background-color: $ringTrack;
                        border-radius: 999px;
                        overflow: hidden;
                        margin-bottom: 10px;
                    }
                    .bar-fill {
                        height: 100%;
                        background-color: $accentHex;
                        border-radius: 999px;
                        transition: width 120ms ease-out;
                    }
                    .bar-fill.indeterminate {
                        width: 35%;
                        animation: indeterminate 1.3s ease-in-out infinite;
                    }
                    .meta-row {
                        display: flex;
                        justify-content: space-between;
                        align-items: center;
                        width: 100%;
                        max-width: 300px;
                        font-size: 12px;
                        color: $bodyColor;
                        min-height: 16px;
                    }
                    .pct {
                        font-variant-numeric: tabular-nums;
                        font-weight: 600;
                        color: $accentHex;
                    }
                </style>
            </head>
            <body>
                <div class="spinner" aria-hidden="true"></div>
                <div class="title">${escapeHtml(instanceName)}</div>
                <div id="stage-status" class="status">${escapeHtml(message)}</div>
                <div class="bar-track" role="progressbar" aria-valuemin="0" aria-valuemax="100">
                    <div id="stage-fill" class="$barClass" style="$barWidthStyle"></div>
                </div>
                <div class="meta-row">
                    <span id="stage-detail">${escapeHtml(detail)}</span>
                    <span id="stage-pct" class="pct">${escapeHtml(pctLabel)}</span>
                </div>
                <script>
                    window.__vscodiumUpdateLoadingProgress = function(stage, pct, detail) {
                        var statusEl = document.getElementById('stage-status');
                        var fillEl = document.getElementById('stage-fill');
                        var detailEl = document.getElementById('stage-detail');
                        var pctEl = document.getElementById('stage-pct');
                        if (statusEl && typeof stage === 'string') statusEl.textContent = stage;
                        if (detailEl) detailEl.textContent = detail || '';
                        if (fillEl) {
                            if (typeof pct === 'number' && !isNaN(pct) && pct >= 0) {
                                var clamped = Math.max(0, Math.min(100, Math.round(pct)));
                                fillEl.className = 'bar-fill';
                                fillEl.style.width = clamped + '%';
                                if (pctEl) pctEl.textContent = clamped + '%';
                            } else {
                                fillEl.className = 'bar-fill indeterminate';
                                fillEl.style.width = '';
                                if (pctEl) pctEl.textContent = '';
                            }
                        }
                    };
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    fun buildReconcileErrorHtml(
        extensionName: String,
        message: String,
        isOffline: Boolean = false,
        isRateLimited: Boolean = false,
        isLightTheme: Boolean = false
    ): String {
        val palette = if (isLightTheme) LightHubColors else DarkHubColors
        val bgHex = ThemeColorHelper.toCssHex(palette.background.toArgb())
        val surfaceHex = ThemeColorHelper.toCssHex(palette.surface.toArgb())
        val fieldHex = ThemeColorHelper.toCssHex(palette.field.toArgb())
        val outlineHex = ThemeColorHelper.toCssHex(palette.outline.toArgb())
        val textHex = ThemeColorHelper.toCssHex(palette.text.toArgb())
        val secondaryHex = ThemeColorHelper.toCssHex(palette.secondaryText.toArgb())
        val accentHex = ThemeColorHelper.toCssHex(palette.accent.toArgb())
        val onAccentHex = ThemeColorHelper.toCssHex(palette.onAccent.toArgb())
        val dangerHex = ThemeColorHelper.toCssHex(palette.danger.toArgb())

        val hint = when {
            isOffline -> "No internet connection detected. Check connectivity to install or skip this extension."
            isRateLimited -> "Open VSX rate limit reached (HTTP 429). Wait briefly before retrying, or skip for now."
            else -> "Unable to install this extension before launch."
        }

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                <style>
                    * { box-sizing: border-box; margin: 0; padding: 0; }
                    body {
                        background-color: $bgHex;
                        color: $textHex;
                        font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        min-height: 100vh;
                        padding: 24px 16px;
                    }
                    .card {
                        background: $surfaceHex;
                        border: 1px solid $outlineHex;
                        border-radius: 12px;
                        padding: 20px;
                        max-width: 520px;
                        width: 100%;
                    }
                    .title {
                        color: $dangerHex;
                        font-size: 18px;
                        font-weight: 600;
                        margin-bottom: 8px;
                    }
                    .hint {
                        font-size: 13px;
                        color: $textHex;
                        margin-bottom: 10px;
                        line-height: 1.4;
                    }
                    .message {
                        font-size: 13px;
                        color: $secondaryHex;
                        margin-bottom: 20px;
                        line-height: 1.4;
                        word-break: break-word;
                    }
                    .actions {
                        display: flex;
                        flex-wrap: wrap;
                        gap: 10px;
                    }
                    .btn {
                        display: inline-flex;
                        align-items: center;
                        justify-content: center;
                        min-height: 48px;
                        background-color: $accentHex;
                        color: $onAccentHex;
                        text-decoration: none;
                        padding: 10px 18px;
                        border-radius: 20px;
                        font-size: 14px;
                        font-weight: 600;
                    }
                    .btn-secondary {
                        background-color: $fieldHex;
                        border: 1px solid $outlineHex;
                        color: $textHex;
                    }
                    .btn-danger {
                        background-color: transparent;
                        border: 1px solid $outlineHex;
                        color: $dangerHex;
                    }
                    .btn:active { opacity: 0.85; }
                </style>
            </head>
            <body>
                <div class="card">
                    <div class="title">Extension install failed: ${escapeHtml(extensionName)}</div>
                    <div class="hint">${escapeHtml(hint)}</div>
                    <div class="message">${escapeHtml(message)}</div>
                    <div class="actions">
                        <a href="vscodium://reconcile_retry" class="btn" role="button">Retry</a>
                        <a href="vscodium://reconcile_skip" class="btn btn-secondary" role="button">Skip</a>
                        <a href="vscodium://reconcile_cancel" class="btn btn-danger" role="button">Cancel</a>
                    </div>
                </div>
            </body>
            </html>
        """.trimIndent()
    }

    fun buildErrorHtml(
        title: String,
        message: String,
        logTail: String = "",
        isLightTheme: Boolean = false
    ): String {
        val palette = if (isLightTheme) LightHubColors else DarkHubColors
        val bgHex = ThemeColorHelper.toCssHex(palette.background.toArgb())
        val surfaceHex = ThemeColorHelper.toCssHex(palette.surface.toArgb())
        val fieldHex = ThemeColorHelper.toCssHex(palette.field.toArgb())
        val outlineHex = ThemeColorHelper.toCssHex(palette.outline.toArgb())
        val textHex = ThemeColorHelper.toCssHex(palette.text.toArgb())
        val secondaryHex = ThemeColorHelper.toCssHex(palette.secondaryText.toArgb())
        val accentHex = ThemeColorHelper.toCssHex(palette.accent.toArgb())
        val onAccentHex = ThemeColorHelper.toCssHex(palette.onAccent.toArgb())
        val dangerHex = ThemeColorHelper.toCssHex(palette.danger.toArgb())

        val formattedLog = if (logTail.isNotBlank()) {
            """
            <div class="log-container">
                <div class="log-header">Server Log Tail</div>
                <pre class="log-body">${escapeHtml(logTail)}</pre>
            </div>
            """.trimIndent()
        } else ""

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                <style>
                    * { box-sizing: border-box; margin: 0; padding: 0; }
                    body {
                        background-color: $bgHex;
                        color: $textHex;
                        font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        min-height: 100vh;
                        padding: 24px 16px;
                    }
                    .card {
                        background: $surfaceHex;
                        border: 1px solid $outlineHex;
                        border-radius: 12px;
                        padding: 20px;
                        max-width: 560px;
                        width: 100%;
                    }
                    .title {
                        color: $dangerHex;
                        font-size: 18px;
                        font-weight: 600;
                        margin-bottom: 12px;
                    }
                    .message {
                        font-size: 14px;
                        color: $secondaryHex;
                        margin-bottom: 20px;
                        line-height: 1.5;
                        word-break: break-word;
                    }
                    .log-container {
                        margin-bottom: 20px;
                        background: $bgHex;
                        border: 1px solid $outlineHex;
                        border-radius: 12px;
                        overflow: hidden;
                    }
                    .log-header {
                        font-size: 11px;
                        font-weight: 600;
                        text-transform: uppercase;
                        letter-spacing: 0.5px;
                        color: $secondaryHex;
                        background: $fieldHex;
                        padding: 8px 12px;
                        border-bottom: 1px solid $outlineHex;
                    }
                    .log-body {
                        padding: 10px 12px;
                        font-family: monospace;
                        font-size: 12px;
                        color: $textHex;
                        white-space: pre-wrap;
                        word-break: break-all;
                        max-height: 180px;
                        overflow-y: auto;
                    }
                    .actions {
                        display: flex;
                        flex-wrap: wrap;
                        gap: 12px;
                    }
                    .btn {
                        display: inline-flex;
                        align-items: center;
                        justify-content: center;
                        min-height: 48px;
                        background-color: $accentHex;
                        color: $onAccentHex;
                        text-decoration: none;
                        padding: 12px 20px;
                        border-radius: 20px;
                        font-size: 14px;
                        font-weight: 600;
                    }
                    .btn-secondary {
                        background-color: $fieldHex;
                        border: 1px solid $outlineHex;
                        color: $textHex;
                    }
                    .btn:active {
                        opacity: 0.85;
                    }
                </style>
            </head>
            <body>
                <div class="card">
                    <div class="title">${escapeHtml(title)}</div>
                    <div class="message">${escapeHtml(message)}</div>
                    $formattedLog
                    <div class="actions">
                        <a href="vscodium://retry" class="btn" role="button">Retry Server</a>
                        <a href="vscodium://copy_diagnostics" class="btn btn-secondary" role="button">Copy Diagnostics</a>
                    </div>
                </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun escapeHtml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
    }
}
