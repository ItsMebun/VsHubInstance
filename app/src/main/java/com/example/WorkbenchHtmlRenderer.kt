package com.example

import android.content.Context
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView

import androidx.compose.ui.graphics.toArgb

/**
 * Custom WebView ensuring Android software keyboard doesn't take over full-screen
 * extract UI in landscape orientation, maintaining smooth code editing flow.
 */
class EditorWebView(context: Context) : WebView(context) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs)
        outAttrs.imeOptions = outAttrs.imeOptions or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        return ic
    }
}

/**
 * Builds local loading and diagnostic error HTML pages rendered inside the workbench WebView.
 */
internal object WorkbenchHtmlRenderer {

    fun buildLoadingHtml(context: Context, instanceName: String, message: String): String {
        val bgColor = ThemeColorHelper.getLastPageColor(context)
        val isLight = ThemeColorHelper.isLightColor(bgColor)
        val palette = if (isLight) LightHubColors else DarkHubColors
        val bgHex = ThemeColorHelper.toCssHex(bgColor)
        val titleColor = ThemeColorHelper.toCssHex(palette.text.toArgb())
        val bodyColor = ThemeColorHelper.toCssHex(palette.secondaryText.toArgb())
        val ringTrack = ThemeColorHelper.toCssHex(palette.outline.toArgb())
        val accentHex = ThemeColorHelper.toCssHex(palette.accent.toArgb())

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
                    }
                    .spinner {
                        width: 44px;
                        height: 44px;
                        border: 3px solid $ringTrack;
                        border-radius: 50%;
                        border-top-color: $accentHex;
                        animation: spin 0.9s cubic-bezier(0.6, 0.2, 0.4, 0.8) infinite;
                        margin-bottom: 24px;
                    }
                    @keyframes spin {
                        to { transform: rotate(360deg); }
                    }
                    @media (prefers-reduced-motion: reduce) {
                        .spinner {
                            animation: none;
                            border-color: $accentHex;
                        }
                    }
                    .title {
                        font-size: 18px;
                        font-weight: 600;
                        color: $titleColor;
                        margin-bottom: 8px;
                        letter-spacing: -0.2px;
                    }
                    .status {
                        font-size: 14px;
                        color: $bodyColor;
                        text-align: center;
                        padding: 0 24px;
                        line-height: 1.4;
                    }
                </style>
            </head>
            <body>
                <div class="spinner" aria-hidden="true"></div>
                <div class="title">${escapeHtml(instanceName)}</div>
                <div class="status">${escapeHtml(message)}</div>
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
