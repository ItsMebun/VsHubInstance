package com.example

import android.app.Activity
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * WebViewConfigurator configures the single full-screen hardware-accelerated WebView.
 *
 * Includes responsive layout rules, status-bar touch scrolling, focus handling,
 * theme color observation, preconnect hints, and Async Clipboard fallback adapted
 * from VSCodroid (MIT License, https://github.com/rmyndharis/VSCodroid).
 */
object WebViewConfigurator {
    private const val TAG = "WebViewConfigurator"
    const val THEME_JS_INTERFACE_NAME = "VSCodiumThemeBridge"
    const val DRAWER_JS_INTERFACE_NAME = "VSCodiumDrawerBridge"
    const val IMPORT_JS_INTERFACE_NAME = "VSCodiumImportBridge"
    const val EXTENSION_JS_INTERFACE_NAME = "VSCodiumExtensionBridge"

    interface FileChooserHandler {
        fun onShowFileChooser(
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ): Boolean
    }

    interface RenderProcessGoneHandler {
        fun onRenderProcessGone(didCrash: Boolean = true, rendererPriorityAtExit: Int? = null)
    }

    interface RetryHandler {
        fun onRetryServer()
    }

    interface ErrorHandler {
        fun onMainFrameLoadError(errorCode: Int, description: String, failingUrl: String)
    }

    interface DiagnosticCopyHandler {
        fun onCopyDiagnostics()
    }

    interface ThemeColorHandler {
        fun onThemeColorChanged(cssColor: String)
    }

    interface PageFinishedHandler {
        fun onWorkbenchPageFinished(url: String)
    }

    interface DrawerStateHandler {
        fun onSidebarDrawerStateChanged(isOpen: Boolean)
    }

    interface ImportActionHandler {
        fun onRequestImportFiles()
        fun onRequestImportFolder()
    }

    interface ExtensionEnablementHandler {
        fun onIdeDisabledExtensionsChanged(disabledBaseIdsLower: Set<String>)
        fun onPendingEnablementSynced()
        fun getPendingEnablementOverridesJson(): String = "{}"
        fun getTrustSettingsJson(): String = "{}"
    }

    interface ReconcileActionHandler {
        fun onReconcileRetry()
        fun onReconcileSkip()
        fun onReconcileCancel()
    }

    class ThemeColorBridge(
        private val bridgeToken: String,
        private val handler: ThemeColorHandler
    ) {
        @JavascriptInterface
        fun notifyThemeColor(authToken: String?, cssColor: String?) {
            if (!isAuthorized(authToken) || cssColor.isNullOrBlank()) return
            handler.onThemeColorChanged(cssColor)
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

    class DrawerStateBridge(
        private val bridgeToken: String,
        private val handler: DrawerStateHandler
    ) {
        @JavascriptInterface
        fun notifySidebarOpen(authToken: String?, isOpen: Boolean) {
            if (!isAuthorized(authToken)) return
            handler.onSidebarDrawerStateChanged(isOpen)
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

    class ImportActionBridge(
        private val bridgeToken: String,
        private val handler: ImportActionHandler
    ) {
        @JavascriptInterface
        fun requestImportFiles(authToken: String?) {
            if (!isAuthorized(authToken)) return
            handler.onRequestImportFiles()
        }

        @JavascriptInterface
        fun requestImportFolder(authToken: String?) {
            if (!isAuthorized(authToken)) return
            handler.onRequestImportFolder()
        }

        internal fun isAuthorized(authToken: String?): Boolean {
            if (authToken.isNullOrEmpty() || authToken.length != bridgeToken.length) return false
            var diff = 0
            for (i in bridgeToken.indices) {
                diff = diff or (authToken[i].code xor bridgeToken[i].code)
            }
            return diff == 0
        }
    }

    class ExtensionEnablementBridge(
        private val bridgeToken: String,
        private val handler: ExtensionEnablementHandler
    ) {
        @JavascriptInterface
        fun notifyDisabledExtensions(authToken: String?, disabledJson: String?) {
            if (!isAuthorized(authToken)) return
            handler.onIdeDisabledExtensionsChanged(parseDisabledExtensionIds(disabledJson))
        }

        @JavascriptInterface
        fun notifyPendingSynced(authToken: String?) {
            if (!isAuthorized(authToken)) return
            handler.onPendingEnablementSynced()
        }

        @JavascriptInterface
        fun getPendingOverridesJson(authToken: String?): String {
            if (!isAuthorized(authToken)) return "{}"
            return handler.getPendingEnablementOverridesJson()
        }

        @JavascriptInterface
        fun getTrustSettingsJson(authToken: String?): String {
            if (!isAuthorized(authToken)) return "{}"
            return handler.getTrustSettingsJson()
        }

        internal fun isAuthorized(authToken: String?): Boolean {
            if (authToken.isNullOrEmpty() || authToken.length != bridgeToken.length) return false
            var diff = 0
            for (i in bridgeToken.indices) {
                diff = diff or (authToken[i].code xor bridgeToken[i].code)
            }
            return diff == 0
        }
    }

    internal fun parseDisabledExtensionIds(rawJson: String?): Set<String> {
        val raw = rawJson?.trim().orEmpty()
        if (raw.isEmpty() || raw == "null" || raw == "undefined") return emptySet()
        return try {
            val arr = org.json.JSONArray(raw)
            val out = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                when (val item = arr.opt(i)) {
                    is JSONObject -> {
                        val id = item.optString("id", "").trim().substringBefore('@').lowercase()
                        if (id.isNotEmpty()) out.add(id)
                    }
                    is String -> {
                        val id = item.trim().substringBefore('@').lowercase()
                        if (id.isNotEmpty()) out.add(id)
                    }
                }
            }
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    internal fun buildPendingOverridesJson(overrides: Map<String, Boolean>): String {
        if (overrides.isEmpty()) return "{}"
        val obj = JSONObject()
        for ((k, v) in overrides) {
            val baseLower = k.trim().substringBefore('@').lowercase()
            if (baseLower.isNotEmpty()) obj.put(baseLower, v)
        }
        return obj.toString()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun configure(
        webView: WebView,
        fileChooserHandler: FileChooserHandler?,
        renderProcessGoneHandler: RenderProcessGoneHandler?,
        clipboardBridge: ClipboardBridge? = null,
        retryHandler: RetryHandler? = null,
        errorHandler: ErrorHandler? = null,
        diagnosticCopyHandler: DiagnosticCopyHandler? = null,
        themeColorBridge: ThemeColorBridge? = null,
        drawerStateBridge: DrawerStateBridge? = null,
        keyInjector: WebKeyInjector? = null,
        pageFinishedHandler: PageFinishedHandler? = null,
        isAppInitiatedNavigation: (() -> Boolean)? = null,
        workbenchPortProvider: (() -> Int)? = null,
        importActionBridge: ImportActionBridge? = null,
        extensionEnablementBridge: ExtensionEnablementBridge? = null,
        reconcileActionHandler: ReconcileActionHandler? = null
    ) {
        val context = webView.context

        // Ensure hardware acceleration is active (never force LAYER_TYPE_SOFTWARE on WebView).
        if (webView.layerType == View.LAYER_TYPE_SOFTWARE) {
            webView.setLayerType(View.LAYER_TYPE_NONE, null)
        }

        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        // Must stay false so Chromium uses CSS viewport width instead of 980px desktop layout.
        settings.useWideViewPort = false
        settings.loadWithOverviewMode = false
        settings.textZoom = 100
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mediaPlaybackRequiresUserGesture = true

        // Keep Android View focus in sync with Blink focus so IME typing works reliably.
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.requestFocus()
        webView.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !v.isFocused) {
                v.requestFocus()
            }
            false
        }

        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isScrollbarFadingEnabled = true
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.setBackgroundColor(ThemeColorHelper.getLastPageColor(context))

        // Clipboard handled via WebViewCompat.addWebMessageListener in installClipboardPolyfill
        if (themeColorBridge != null) {
            webView.addJavascriptInterface(themeColorBridge, THEME_JS_INTERFACE_NAME)
        }
        if (drawerStateBridge != null) {
            webView.addJavascriptInterface(drawerStateBridge, DRAWER_JS_INTERFACE_NAME)
        }
        if (keyInjector != null) {
            webView.addJavascriptInterface(keyInjector, WebKeyInjector.JS_INTERFACE_NAME)
        }
        if (importActionBridge != null) {
            webView.addJavascriptInterface(importActionBridge, IMPORT_JS_INTERFACE_NAME)
        }
        if (extensionEnablementBridge != null) {
            webView.addJavascriptInterface(extensionEnablementBridge, EXTENSION_JS_INTERFACE_NAME)
        }

        installResponsiveDocumentStartScript(webView)
        installPlainTextThemeScript(webView)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false

                if (url.scheme == "vscodium") {
                    when {
                        url.host == "retry" || url.path?.contains("retry") == true -> {
                            retryHandler?.onRetryServer()
                            return true
                        }
                        url.host == "copy_diagnostics" || url.path?.contains("copy_diagnostics") == true -> {
                            diagnosticCopyHandler?.onCopyDiagnostics()
                            return true
                        }
                        url.host == "reconcile_retry" || url.path?.contains("reconcile_retry") == true -> {
                            reconcileActionHandler?.onReconcileRetry()
                            return true
                        }
                        url.host == "reconcile_skip" || url.path?.contains("reconcile_skip") == true -> {
                            reconcileActionHandler?.onReconcileSkip()
                            return true
                        }
                        url.host == "reconcile_cancel" || url.path?.contains("reconcile_cancel") == true -> {
                            reconcileActionHandler?.onReconcileCancel()
                            return true
                        }
                    }
                }

                val workbenchPort = workbenchPortProvider?.invoke() ?: 0
                if (!shouldOpenUrlExternally(url, workbenchPort)) {
                    return false
                }

                try {
                    val intent = Intent(Intent.ACTION_VIEW, url).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch external browser for URL: $url", e)
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && WebViewCrashGuard.isLoopbackUriString(url)) {
                    pageFinishedHandler?.onWorkbenchPageFinished(url)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                Log.e(TAG, "WebView error [$errorCode]: $description. URL: $failingUrl")
                if (WebViewCrashGuard.isLoopbackUriString(failingUrl)) {
                    CrashLogger.log(
                        context,
                        "WEBVIEW_ERROR",
                        "Main frame error code=$errorCode desc=${description.orEmpty()} url=${failingUrl.orEmpty()}"
                    )
                    errorHandler?.onMainFrameLoadError(errorCode, description ?: "Error loading page", failingUrl ?: "")
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                val isMainFrame = request?.isForMainFrame == true
                val failingUri = request?.url
                val failingUrl = failingUri?.toString() ?: ""
                Log.e(TAG, "WebView error [${error?.errorCode}]: ${error?.description}. URL: $failingUrl, isMainFrame=$isMainFrame")
                if (isMainFrame && WebViewCrashGuard.isLoopbackUri(failingUri)) {
                    CrashLogger.log(
                        context,
                        "WEBVIEW_ERROR",
                        "Main frame error code=${error?.errorCode ?: -1} desc=${error?.description} url=$failingUrl"
                    )
                    errorHandler?.onMainFrameLoadError(error?.errorCode ?: -1, error?.description?.toString() ?: "Error loading page", failingUrl)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val didCrash = detail?.didCrash() ?: true
                val priority = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    detail?.rendererPriorityAtExit()
                } else {
                    null
                }
                CrashLogger.log(
                    context,
                    "RENDERER_GONE",
                    "WebView render process gone didCrash=$didCrash priorityAtExit=$priority url=${view?.url ?: ""}"
                )
                renderProcessGoneHandler?.onRenderProcessGone(didCrash, priority)
                return true
            }

            override fun onUnhandledKeyEvent(view: WebView?, event: KeyEvent?) {
                if (event?.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                    return
                }
                super.onUnhandledKeyEvent(view, event)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                wv: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null || fileChooserParams == null || fileChooserHandler == null) {
                    return false
                }
                return fileChooserHandler.onShowFileChooser(filePathCallback, fileChooserParams)
            }

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isAppInitiatedNavigation?.invoke() == true) {
                    result?.confirm()
                    return true
                }
                val activity = context as? Activity
                if (activity != null && !activity.isFinishing && !activity.isDestroyed && result != null) {
                    val builder = ThemeColorHelper.createHubAlertDialogBuilder(activity)
                        .setTitle(R.string.before_unload_title)
                        .setMessage(message?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.before_unload_message))
                        .setPositiveButton(R.string.action_leave) { _, _ -> result.confirm() }
                        .setNegativeButton(R.string.action_stay) { _, _ -> result.cancel() }
                        .setOnCancelListener { result.cancel() }
                    ThemeColorHelper.styleAndShowHubDialog(builder, activity)
                    return true
                }
                return super.onJsBeforeUnload(view, url, message, result)
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    val level = consoleMessage.messageLevel()
                    val msg = "${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                    when (level) {
                        ConsoleMessage.MessageLevel.ERROR -> {
                            Log.e(TAG, "[WebView Console ERROR] $msg")
                            CrashLogger.log(context, "WEBVIEW_CONSOLE_ERROR", msg)
                        }
                        ConsoleMessage.MessageLevel.WARNING -> {
                            Log.w(TAG, "[WebView Console WARN] $msg")
                        }
                        else -> if (isDebuggable) {
                            Log.d(TAG, "[WebView Console] $msg")
                        }
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }

    internal fun shouldOpenUrlExternally(url: Uri?, workbenchPort: Int): Boolean {
        if (url == null) return false
        val host = url.host?.lowercase()?.trimEnd('.')
        if (host != null && host.endsWith(".localhost")) {
            return false
        }
        if (WebViewCrashGuard.isLoopbackHost(host)) {
            val targetPort = url.port
            if (workbenchPort <= 0 || targetPort == -1 || targetPort == workbenchPort) {
                return false
            }
            return true
        }
        return true
    }

    /**
     * Installs an origin-pinned document-start clipboard polyfill for the local workbench window
     * so `navigator.clipboard.readText()` / `writeText()` fall back to [ClipboardBridge] when
     * Android WebView denies Async Clipboard permission.
     */
    fun installClipboardPolyfill(webView: WebView, port: Int, bridgeToken: String) {
        if (port <= 0 || bridgeToken.isBlank()) return
        val context = webView.context
        val allowedOrigins = setOf(
            "http://127.0.0.1:$port",
            "http://localhost:$port"
        )

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            try {
                WebViewCompat.addWebMessageListener(
                    webView,
                    "VSCodiumClipboardBridge",
                    allowedOrigins,
                    object : WebViewCompat.WebMessageListener {
                        override fun onPostMessage(
                            view: WebView,
                            message: androidx.webkit.WebMessageCompat,
                            sourceOrigin: Uri,
                            isMainFrame: Boolean,
                            replyProxy: androidx.webkit.JavaScriptReplyProxy
                        ) {
                            val data = message.data ?: return
                            try {
                                val json = org.json.JSONObject(data)
                                val type = json.optString("type")
                                val requestId = json.optString("requestId")
                                val text = json.optString("text")
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

                                when (type) {
                                    "read" -> {
                                        val clipText = try {
                                            val clip = cm?.primaryClip
                                            if (clip != null && clip.itemCount > 0) {
                                                clip.getItemAt(0).text?.toString() ?: clip.getItemAt(0).coerceToText(context).toString()
                                            } else ""
                                        } catch (_: Exception) { "" }
                                        val replyJson = org.json.JSONObject().apply {
                                            put("requestId", requestId)
                                            put("text", clipText ?: "")
                                        }
                                        replyProxy.postMessage(replyJson.toString())
                                    }
                                    "write" -> {
                                        if (!text.isNullOrEmpty()) {
                                            try {
                                                val clip = ClipData.newPlainText("VSCodium", text)
                                                cm?.setPrimaryClip(clip)
                                            } catch (_: Exception) {}
                                        }
                                        val replyJson = org.json.JSONObject().apply {
                                            put("requestId", requestId)
                                            put("success", true)
                                        }
                                        replyProxy.postMessage(replyJson.toString())
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add WebMessageListener for clipboard", e)
            }
        }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        val script = """
            (function() {
                if (window.top !== window) return;
                if (window.__vscodiumClipboardPatched) return;
                var bridge = window.VSCodiumClipboardBridge;
                if (!bridge || typeof bridge.postMessage !== 'function') return;

                var reqIdCounter = 0;
                function callBridge(type, text) {
                    return new Promise(function(resolve, reject) {
                        var reqId = 'req_' + (++reqIdCounter) + '_' + Date.now();
                        var listener = function(event) {
                            try {
                                var data = JSON.parse(event.data);
                                if (data && data.requestId === reqId) {
                                    bridge.onmessage = null;
                                    resolve(data);
                                }
                            } catch (_) {}
                        };
                        bridge.onmessage = listener;
                        bridge.postMessage(JSON.stringify({ type: type, requestId: reqId, text: text }));
                    });
                }

                function wrapRead(orig) {
                    return function() {
                        return callBridge('read').then(function(res) {
                            return res.text || '';
                        }).catch(function() {
                            return orig ? orig.apply(this, arguments) : '';
                        });
                    };
                }

                function wrapWrite(orig) {
                    return function(text) {
                        if (typeof text !== 'string') text = String(text || '');
                        return callBridge('write', text).then(function(res) {
                            return res.success ? undefined : (orig ? orig.apply(this, arguments) : undefined);
                        }).catch(function() {
                            return orig ? orig.apply(this, arguments) : undefined;
                        });
                    };
                }

                if (navigator.clipboard) {
                    if (typeof navigator.clipboard.readText === 'function') {
                        navigator.clipboard.readText = wrapRead(navigator.clipboard.readText.bind(navigator.clipboard));
                    }
                    if (typeof navigator.clipboard.writeText === 'function') {
                        navigator.clipboard.writeText = wrapWrite(navigator.clipboard.writeText.bind(navigator.clipboard));
                    }
                    window.__vscodiumClipboardPatched = true;
                }
            })();
        """.trimIndent()

        try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOrigins)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register clipboard document-start script", e)
        }
    }

    /**
     * Installs a document-start theme observer and `<link rel="preconnect">` hint for Open VSX
     * on the local workbench origin so status/nav bar contrast and splash backgrounds match the active theme.
     */
    fun installThemeAndPreconnectScript(webView: WebView, port: Int, bridgeToken: String) {
        if (port <= 0 || bridgeToken.isBlank()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        val quotedToken = JSONObject.quote(bridgeToken)
        val script = """
            (function() {
                if (window.top !== window) return;
                if (window.__vscodiumThemeWatcherInstalled) return;
                window.__vscodiumThemeWatcherInstalled = true;

                var bridgeToken = $quotedToken;
                var lastSent = '';

                function addPreconnect() {
                    var head = document.head || document.documentElement;
                    if (!head || document.getElementById('vscodium-openvsx-preconnect')) return;
                    var link = document.createElement('link');
                    link.id = 'vscodium-openvsx-preconnect';
                    link.rel = 'preconnect';
                    link.href = 'https://open-vsx.org';
                    link.crossOrigin = 'anonymous';
                    head.appendChild(link);
                }

                function reportThemeColor() {
                    var bridge = window.$THEME_JS_INTERFACE_NAME;
                    if (!bridge || typeof bridge.notifyThemeColor !== 'function') return;
                    var workbench = document.querySelector('.monaco-workbench');
                    var target = workbench || document.body || document.documentElement;
                    if (!target) return;
                    var style = getComputedStyle(target);
                    var color = (style.getPropertyValue('--vscode-editor-background') || '').trim();
                    if (!color || color === 'transparent' || color === 'rgba(0, 0, 0, 0)') {
                        color = (style.getPropertyValue('--vscode-sideBar-background') || '').trim();
                    }
                    if (!color || color === 'transparent' || color === 'rgba(0, 0, 0, 0)') {
                        color = (style.backgroundColor || '').trim();
                    }
                    if (color && color !== 'transparent' && color !== 'rgba(0, 0, 0, 0)' && color !== lastSent) {
                        lastSent = color;
                        try { bridge.notifyThemeColor(bridgeToken, color); } catch (_) {}
                    }
                }
                window.__vscodiumReportThemeColor = reportThemeColor;

                function initObserver() {
                    addPreconnect();
                    reportThemeColor();
                    setTimeout(reportThemeColor, 400);
                    setTimeout(reportThemeColor, 1200);
                    var obs = new MutationObserver(function() {
                        reportThemeColor();
                    });
                    var target = document.querySelector('.monaco-workbench') || document.body || document.documentElement;
                    if (target) {
                        obs.observe(target, {
                            attributes: true,
                            attributeFilter: ['class', 'style']
                        });
                    }
                }

                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', initObserver, { once: true });
                } else {
                    initObserver();
                }
                window.addEventListener('load', reportThemeColor, { once: true });
            })();
        """.trimIndent()

        val allowedOrigins = setOf(
            "http://127.0.0.1:$port",
            "http://localhost:$port"
        )
        try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOrigins)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install theme & preconnect document-start script", e)
        }
    }

    /**
     * Installs a document-start IndexedDB bridge on the workbench origin that synchronizes
     * VSCodium's `vscode-web-state-db-global*` and workspace `vscode-web-state-db-*`
     * `ItemTable["extensionsIdentifiers/disabled"]` & `extensionsIdentifiers/enabled`
     * two-way with [InstanceRecord.extensionsManifest] and [InstanceRecord.pendingEnablementOverrides].
     */
    fun installExtensionEnablementSyncScript(
        webView: WebView,
        port: Int,
        bridgeToken: String,
        pendingOverrides: Map<String, Boolean>,
        initialTrustSettingsJson: String = "{}"
    ) {
        if (port <= 0 || bridgeToken.isBlank()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        val script = buildExtensionEnablementSyncScript(
            bridgeToken = bridgeToken,
            pendingOverrides = pendingOverrides,
            initialTrustSettingsJson = initialTrustSettingsJson
        )
        val allowedOrigins = setOf(
            "http://127.0.0.1:$port",
            "http://localhost:$port"
        )
        try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOrigins)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install extension enablement sync document-start script", e)
        }
    }

    internal fun buildExtensionEnablementSyncScript(
        bridgeToken: String,
        pendingOverrides: Map<String, Boolean>,
        initialTrustSettingsJson: String = "{}"
    ): String {
        val quotedToken = JSONObject.quote(bridgeToken)
        val pendingJson = buildPendingOverridesJson(pendingOverrides)
        val quotedPending = JSONObject.quote(pendingJson)
        val quotedTrust = JSONObject.quote(initialTrustSettingsJson.ifBlank { "{}" })
        return """
            (function() {
                if (window.top !== window) return;
                if (window.__vscodiumExtSyncInstalled) return;
                window.__vscodiumExtSyncInstalled = true;

                var bridgeToken = $quotedToken;
                var KEY = 'extensionsIdentifiers/disabled';
                var ENABLED_KEY = 'extensionsIdentifiers/enabled';
                var GLOBAL_DB = 'vscode-web-state-db-global';
                var DB_PREFIX = 'vscode-web-state-db-';
                var STORE = 'ItemTable';
                var USERDATA_DB = 'vscode-web-db';
                var USERDATA_STORE = 'vscode-userdata-store';
                var USER_SETTINGS_KEY = '/User/settings.json';
                var fallbackPendingJson = $quotedPending || '{}';
                var fallbackTrustJson = $quotedTrust || '{}';

                function getBridge() {
                    return window.$EXTENSION_JS_INTERFACE_NAME;
                }

                function readLivePendingOverrides() {
                    var raw = fallbackPendingJson;
                    try {
                        var b = getBridge();
                        if (b && typeof b.getPendingOverridesJson === 'function') {
                            var live = b.getPendingOverridesJson(bridgeToken);
                            if (live && typeof live === 'string') {
                                raw = live;
                            }
                        }
                    } catch (_) {}
                    try {
                        var parsed = JSON.parse(raw || '{}');
                        return (parsed && typeof parsed === 'object') ? parsed : {};
                    } catch (_) {
                        return {};
                    }
                }

                function readLiveTrustSettings() {
                    var raw = fallbackTrustJson;
                    try {
                        var b = getBridge();
                        if (b && typeof b.getTrustSettingsJson === 'function') {
                            var live = b.getTrustSettingsJson(bridgeToken);
                            if (live && typeof live === 'string') {
                                raw = live;
                            }
                        }
                    } catch (_) {}
                    try {
                        var parsed = JSON.parse(raw || '{}');
                        return (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) ? parsed : {};
                    } catch (_) {
                        return {};
                    }
                }

                var sessionPending = readLivePendingOverrides();
                var sessionTrustSettings = readLiveTrustSettings();
                var appliedDbNames = Object.create(null);
                var appliedUserDataDb = false;
                var globalCommitNotified = false;
                var suppressPutNotify = false;

                function isGlobalDbName(name) {
                    return typeof name === 'string' &&
                        (name === GLOBAL_DB || name.indexOf(GLOBAL_DB + '-') === 0);
                }

                function isWorkspaceStateDbName(name) {
                    return typeof name === 'string' &&
                        name.indexOf(DB_PREFIX) === 0 &&
                        !isGlobalDbName(name);
                }

                function parseIdArray(raw) {
                    if (!raw) return [];
                    try {
                        var arr = (typeof raw === 'string') ? JSON.parse(raw) : raw;
                        return Array.isArray(arr) ? arr : [];
                    } catch (_) {
                        return [];
                    }
                }

                function extractBaseLower(item) {
                    var rawId = (item && typeof item === 'object') ? item.id : (typeof item === 'string' ? item : '');
                    return rawId ? String(rawId).split('@')[0].toLowerCase() : '';
                }

                function applyGlobalPendingOverrides(currentArr, overrides) {
                    var byLower = Object.create(null);
                    for (var i = 0; i < currentArr.length; i++) {
                        var item = currentArr[i];
                        var key = extractBaseLower(item);
                        if (!key) continue;
                        byLower[key] = (item && typeof item === 'object') ? item : { id: String(item) };
                    }
                    var overrideKeys = Object.keys(overrides);
                    for (var j = 0; j < overrideKeys.length; j++) {
                        var extKey = overrideKeys[j];
                        var enabled = !!overrides[extKey];
                        if (enabled) {
                            delete byLower[extKey];
                        } else if (!byLower[extKey]) {
                            byLower[extKey] = { id: extKey };
                        }
                    }
                    var result = [];
                    var keys = Object.keys(byLower);
                    for (var k = 0; k < keys.length; k++) {
                        result.push(byLower[keys[k]]);
                    }
                    return result;
                }

                function filterArrayRemovingKeys(currentArr, predicateFn) {
                    var out = [];
                    var changed = false;
                    for (var i = 0; i < currentArr.length; i++) {
                        var item = currentArr[i];
                        var key = extractBaseLower(item);
                        if (key && predicateFn(key)) {
                            changed = true;
                        } else {
                            out.push(item);
                        }
                    }
                    return { list: out, changed: changed };
                }

                function notifyDisabled(rawOrArray) {
                    var b = getBridge();
                    if (!b || typeof b.notifyDisabledExtensions !== 'function') return;
                    try {
                        var json = (typeof rawOrArray === 'string') ? rawOrArray : JSON.stringify(rawOrArray || []);
                        b.notifyDisabledExtensions(bridgeToken, json);
                    } catch (_) {}
                }

                function notifySynced() {
                    if (globalCommitNotified) return;
                    globalCommitNotified = true;
                    var b = getBridge();
                    if (!b || typeof b.notifyPendingSynced !== 'function') return;
                    try {
                        b.notifyPendingSynced(bridgeToken);
                    } catch (_) {}
                }

                function syncGlobalDb(db, overrides) {
                    var hasOverrides = Object.keys(overrides).length > 0;
                    if (hasOverrides) {
                        var tx = db.transaction(STORE, 'readwrite');
                        var store = tx.objectStore(STORE);
                        var getReq = store.get(KEY);
                        var finalSerialized = '[]';
                        getReq.onsuccess = function() {
                            try {
                                var merged = applyGlobalPendingOverrides(parseIdArray(getReq.result), overrides);
                                finalSerialized = JSON.stringify(merged);
                                suppressPutNotify = true;
                                try {
                                    store.put(finalSerialized, KEY);
                                } finally {
                                    suppressPutNotify = false;
                                }
                            } catch (_) {}
                        };
                        tx.oncomplete = function() {
                            notifyDisabled(finalSerialized);
                            notifySynced();
                        };
                    } else {
                        var rtx = db.transaction(STORE, 'readonly');
                        var rstore = rtx.objectStore(STORE);
                        var rget = rstore.get(KEY);
                        rget.onsuccess = function() {
                            notifyDisabled(parseIdArray(rget.result));
                        };
                    }
                }

                function syncWorkspaceDb(db, overrides) {
                    if (Object.keys(overrides).length === 0) return;
                    var tx = db.transaction(STORE, 'readwrite');
                    var store = tx.objectStore(STORE);
                    var disReq = store.get(KEY);
                    disReq.onsuccess = function() {
                        try {
                            var res = filterArrayRemovingKeys(parseIdArray(disReq.result), function(k) {
                                return overrides[k] === true;
                            });
                            if (res.changed) {
                                suppressPutNotify = true;
                                try {
                                    store.put(JSON.stringify(res.list), KEY);
                                } finally {
                                    suppressPutNotify = false;
                                }
                            }
                        } catch (_) {}
                    };
                    var enReq = store.get(ENABLED_KEY);
                    enReq.onsuccess = function() {
                        try {
                            var res = filterArrayRemovingKeys(parseIdArray(enReq.result), function(k) {
                                return overrides[k] === false;
                            });
                            if (res.changed) {
                                suppressPutNotify = true;
                                try {
                                    store.put(JSON.stringify(res.list), ENABLED_KEY);
                                } finally {
                                    suppressPutNotify = false;
                                }
                            }
                        } catch (_) {}
                    };
                }

                function decodeUserdataValue(raw) {
                    if (!raw) return '';
                    if (typeof raw === 'string') return raw;
                    try {
                        if (raw instanceof ArrayBuffer) {
                            raw = new Uint8Array(raw);
                        } else if (ArrayBuffer.isView(raw) && !(raw instanceof Uint8Array)) {
                            raw = new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength);
                        }
                        if (raw && typeof raw.length === 'number') {
                            if (typeof TextDecoder === 'function') {
                                return new TextDecoder('utf-8').decode(raw);
                            }
                            var str = '';
                            for (var i = 0; i < raw.length; i++) {
                                str += String.fromCharCode(raw[i]);
                            }
                            return str;
                        }
                    } catch (_) {}
                    return '';
                }

                function encodeUserdataText(text) {
                    if (typeof TextEncoder === 'function') {
                        return new TextEncoder().encode(text);
                    }
                    var arr = new Uint8Array(text.length);
                    for (var i = 0; i < text.length; i++) {
                        arr[i] = text.charCodeAt(i) & 0xff;
                    }
                    return arr;
                }

                function stripJsonc(text) {
                    if (!text || typeof text !== 'string') return '{}';
                    var out = '';
                    var inStr = false;
                    var esc = false;
                    var i = 0;
                    var n = text.length;
                    while (i < n) {
                        var ch = text[i];
                        if (inStr) {
                            out += ch;
                            if (esc) {
                                esc = false;
                            } else if (ch === '\\') {
                                esc = true;
                            } else if (ch === '"') {
                                inStr = false;
                            }
                            i++;
                            continue;
                        }
                        if (ch === '"') {
                            inStr = true;
                            out += ch;
                            i++;
                        } else if (ch === '/' && i + 1 < n && text[i + 1] === '/') {
                            i += 2;
                            while (i < n && text[i] !== '\n' && text[i] !== '\r') i++;
                        } else if (ch === '/' && i + 1 < n && text[i + 1] === '*') {
                            i += 2;
                            while (i + 1 < n && !(text[i] === '*' && text[i + 1] === '/')) i++;
                            i += 2;
                        } else {
                            out += ch;
                            i++;
                        }
                    }
                    var cleaned = '';
                    inStr = false;
                    esc = false;
                    for (var j = 0; j < out.length; j++) {
                        var c = out[j];
                        if (inStr) {
                            cleaned += c;
                            if (esc) { esc = false; }
                            else if (c === '\\') { esc = true; }
                            else if (c === '"') { inStr = false; }
                            continue;
                        }
                        if (c === '"') {
                            inStr = true;
                            cleaned += c;
                        } else if (c === ',') {
                            var k = j + 1;
                            while (k < out.length && /\s/.test(out[k])) k++;
                            if (k < out.length && (out[k] === '}' || out[k] === ']')) {
                                continue;
                            }
                            cleaned += c;
                        } else {
                            cleaned += c;
                        }
                    }
                    var trimmed = cleaned.trim();
                    return trimmed || '{}';
                }

                function mergeTrustOverlayIntoSettingsText(rawText, overlay) {
                    var obj = {};
                    if (rawText && rawText.trim()) {
                        try {
                            var parsed = JSON.parse(stripJsonc(rawText));
                            if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                                obj = parsed;
                            }
                        } catch (_) {
                            obj = {};
                        }
                    }
                    if (typeof overlay['security.workspace.trust.enabled'] === 'boolean') {
                        obj['security.workspace.trust.enabled'] = overlay['security.workspace.trust.enabled'];
                    }
                    var support = overlay['extensions.supportUntrustedWorkspaces'];
                    if (support && typeof support === 'object' && !Array.isArray(support) && Object.keys(support).length > 0) {
                        obj['extensions.supportUntrustedWorkspaces'] = support;
                    } else {
                        delete obj['extensions.supportUntrustedWorkspaces'];
                    }
                    return JSON.stringify(obj, null, 2);
                }

                function syncUserDataDb(db, overlay) {
                    if (!overlay || typeof overlay !== 'object' || Object.keys(overlay).length === 0) return;
                    var tx = db.transaction(USERDATA_STORE, 'readwrite');
                    var store = tx.objectStore(USERDATA_STORE);
                    var targetKeys = {};
                    targetKeys[USER_SETTINGS_KEY] = true;

                    function updateSettingsKey(keyPath) {
                        var getReq = store.get(keyPath);
                        getReq.onsuccess = function() {
                            try {
                                var rawText = decodeUserdataValue(getReq.result);
                                var updatedText = mergeTrustOverlayIntoSettingsText(rawText, overlay);
                                store.put(encodeUserdataText(updatedText), keyPath);
                            } catch (_) {}
                        };
                    }

                    if (typeof store.getAllKeys === 'function') {
                        var keysReq = store.getAllKeys();
                        keysReq.onsuccess = function() {
                            try {
                                var keys = keysReq.result || [];
                                for (var i = 0; i < keys.length; i++) {
                                    var k = keys[i];
                                    if (typeof k === 'string' &&
                                        (k === USER_SETTINGS_KEY ||
                                         (k.indexOf('/User/profiles/') === 0 && k.slice(-14) === '/settings.json'))) {
                                        targetKeys[k] = true;
                                    }
                                }
                            } catch (_) {}
                            var allTargets = Object.keys(targetKeys);
                            for (var j = 0; j < allTargets.length; j++) {
                                updateSettingsKey(allTargets[j]);
                            }
                        };
                        keysReq.onerror = function() {
                            updateSettingsKey(USER_SETTINGS_KEY);
                        };
                    } else {
                        updateSettingsKey(USER_SETTINGS_KEY);
                    }
                }

                window.__vscodiumApplyPendingEnablement = function() {
                    var fresh = readLivePendingOverrides();
                    if (Object.keys(fresh).length === 0) return;
                    sessionPending = fresh;
                    appliedDbNames = Object.create(null);
                    globalCommitNotified = false;
                };

                window.__vscodiumApplyPendingSettings = function() {
                    var fresh = readLiveTrustSettings();
                    if (!fresh || typeof fresh !== 'object') return;
                    sessionTrustSettings = fresh;
                    appliedUserDataDb = false;
                };

                // Patch IDBObjectStore.prototype.put and .delete for live UI toggle writes
                if (typeof IDBObjectStore !== 'undefined' && !IDBObjectStore.prototype.__vscExtPatched) {
                    IDBObjectStore.prototype.__vscExtPatched = true;
                    var origPut = IDBObjectStore.prototype.put;
                    IDBObjectStore.prototype.put = function(value, key) {
                        try {
                            if (!suppressPutNotify && this && this.name === STORE && key === KEY &&
                                this.transaction && this.transaction.db && isGlobalDbName(this.transaction.db.name)) {
                                notifyDisabled(value);
                            }
                        } catch (_) {}
                        return origPut.apply(this, arguments);
                    };
                    var origDelete = IDBObjectStore.prototype.delete;
                    IDBObjectStore.prototype.delete = function(key) {
                        try {
                            if (!suppressPutNotify && this && this.name === STORE && key === KEY &&
                                this.transaction && this.transaction.db && isGlobalDbName(this.transaction.db.name)) {
                                notifyDisabled('[]');
                            }
                        } catch (_) {}
                        return origDelete.apply(this, arguments);
                    };
                }

                // Patch indexedDB.open so capture-phase success listener queues our readwrite patch
                // BEFORE VSCodium's BrowserStorageService readonly transaction runs (IndexedDB FIFO).
                if (window.indexedDB && typeof window.indexedDB.open === 'function' && !window.indexedDB.__vscExtOpenPatched) {
                    window.indexedDB.__vscExtOpenPatched = true;
                    var origOpen = window.indexedDB.open.bind(window.indexedDB);
                    window.indexedDB.open = function(name, version) {
                        var req = (arguments.length > 1) ? origOpen(name, version) : origOpen(name);
                        var isUserData = (name === USERDATA_DB);
                        if ((isGlobalDbName(name) || isWorkspaceStateDbName(name) || isUserData) &&
                            req && typeof req.addEventListener === 'function') {
                            req.addEventListener('success', function() {
                                try {
                                    var db = req.result;
                                    if (!db || !db.objectStoreNames) return;
                                    if (isUserData) {
                                        if (!db.objectStoreNames.contains(USERDATA_STORE)) return;
                                        if (!sessionTrustSettings || Object.keys(sessionTrustSettings).length === 0) {
                                            var latestTrust = readLiveTrustSettings();
                                            if (latestTrust && Object.keys(latestTrust).length > 0) {
                                                sessionTrustSettings = latestTrust;
                                            }
                                        }
                                        if (!appliedUserDataDb) {
                                            appliedUserDataDb = true;
                                            syncUserDataDb(db, sessionTrustSettings);
                                        }
                                        return;
                                    }
                                    if (!db.objectStoreNames.contains(STORE)) return;
                                    if (Object.keys(sessionPending).length === 0) {
                                        var latest = readLivePendingOverrides();
                                        if (Object.keys(latest).length > 0) {
                                            sessionPending = latest;
                                        }
                                    }
                                    if (isGlobalDbName(name)) {
                                        if (!appliedDbNames[name]) {
                                            appliedDbNames[name] = true;
                                            syncGlobalDb(db, sessionPending);
                                        }
                                    } else if (isWorkspaceStateDbName(name)) {
                                        if (!appliedDbNames[name]) {
                                            appliedDbNames[name] = true;
                                            syncWorkspaceDb(db, sessionPending);
                                        }
                                    }
                                } catch (_) {}
                            }, true);
                        }
                        return req;
                    };
                }
            })();
        """.trimIndent()
    }

    private fun installPlainTextThemeScript(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val script = """
            (function() {
                if (window.top !== window) return;
                if (document.contentType !== 'text/plain' && location.protocol !== 'chrome-error:') return;
                var style = document.createElement('style');
                style.textContent = ':root { background: Canvas; color-scheme: light dark; overflow-wrap: anywhere; }';
                (document.head || document.documentElement).appendChild(style);
            })();
        """.trimIndent()
        try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to install plain-text theme script", e)
        }
    }

    internal fun responsiveAllowedOriginsForPort(port: Int): Set<String> {
        return if (port > 0) {
            setOf("http://127.0.0.1:$port", "http://localhost:$port")
        } else {
            // Wildcard-port origin rules like "http://127.0.0.1:*" are invalid in WebViewCompat OriginMatcher.
            // Use "*" pre-port (script itself restricts execution to 127.0.0.1 / localhost) and exact-port once assigned.
            setOf("*")
        }
    }

    fun installResponsiveDocumentStartScript(
        webView: WebView,
        port: Int = 0,
        bridgeToken: String = "",
        instanceId: String = ""
    ) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        val script = buildResponsiveDocumentStartScript(webView.context, bridgeToken, instanceId)
        val allowedOrigins = responsiveAllowedOriginsForPort(port)
        try {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOrigins)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add responsive document-start script for origins=$allowedOrigins", e)
        }
    }

    /**
     * Fallback injection on page finish if neither server-side HTML injection nor
     * document-start script ran (for example older WebView versions).
     */
    fun ensureMobileAssetsInjected(
        webView: WebView,
        bridgeToken: String = "",
        instanceId: String = ""
    ) {
        val script = buildResponsiveDocumentStartScript(webView.context, bridgeToken, instanceId)
        webView.evaluateJavascript(script, null)
    }

    /**
     * Debug-only C2 probe reading `document.documentElement.dataset.mobileUi`, viewport CSS size,
     * devicePixelRatio, and current WebView package/version.
     */
    fun logMobileUiProbe(webView: WebView) {
        val context = webView.context
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable) return

        val mobileCss = loadShimAsset(context, "shim/workbench-mobile.css")
        val mobileJs = loadShimAsset(context, "shim/workbench-mobile.js")
        val expectedHash = computeMobileUiHash(mobileCss, mobileJs)
        val webViewVersion = try {
            WebViewCompat.getCurrentWebViewPackage(context)?.let { "${it.packageName}:${it.versionName}" } ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        val probeJs = """
            (function() {
                var root = document.documentElement;
                var hash = root ? (root.dataset ? (root.dataset.mobileUi || '') : '') : '';
                var hasCss = !!document.getElementById('vscodium-mobile-css');
                return JSON.stringify({
                    applied: hasCss && !!hash,
                    hash: hash,
                    hasCss: hasCss,
                    vw: window.innerWidth || 0,
                    vh: window.innerHeight || 0,
                    dpr: window.devicePixelRatio || 1
                });
            })();
        """.trimIndent()
        webView.evaluateJavascript(probeJs) { raw ->
            try {
                val unwrapped = if (raw != null && raw.startsWith("\"") && raw.endsWith("\"")) {
                    JSONObject("{\"v\":$raw}").optString("v", "")
                } else {
                    raw ?: ""
                }
                val json = if (unwrapped.startsWith("{")) JSONObject(unwrapped) else JSONObject()
                val applied = json.optBoolean("applied", false)
                val hash = json.optString("hash", "none").ifEmpty { "none" }
                val vw = json.optInt("vw", 0)
                val vh = json.optInt("vh", 0)
                val dpr = json.optDouble("dpr", 1.0)
                Log.i(
                    TAG,
                    "[MobileUiProbe] applied=$applied hash=$hash expected=$expectedHash viewport=${vw}x${vh} dpr=$dpr webview=$webViewVersion"
                )
            } catch (e: Exception) {
                Log.w(TAG, "[MobileUiProbe] applied=false parse_error=${e.message} expected=$expectedHash webview=$webViewVersion")
            }
        }
    }

    internal fun computeMobileUiHash(mobileCss: String, mobileJs: String): String {
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(mobileCss.toByteArray(Charsets.UTF_8))
            update('\n'.code.toByte())
            update(mobileJs.toByteArray(Charsets.UTF_8))
        }.digest()
        return digest.joinToString("") { "%02x".format(it) }.take(12)
    }

    private fun loadShimAsset(context: android.content.Context?, assetPath: String): String {
        if (context != null) {
            try {
                return context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read asset $assetPath", e)
            }
        }
        val candidates = listOf(
            File("src/main/assets/$assetPath"),
            File("app/src/main/assets/$assetPath")
        )
        val fallback = candidates.firstOrNull { it.exists() && it.isFile }
        if (fallback != null) {
            return fallback.readText(Charsets.UTF_8)
        }
        return ""
    }

    internal fun buildResponsiveDocumentStartScript(
        context: android.content.Context? = null,
        bridgeToken: String = "",
        instanceId: String = ""
    ): String {
        // Single-source assets shared with scripts/playwright-harness
        val mobileCss = loadShimAsset(context, "shim/workbench-mobile.css")
        val mobileJs = loadShimAsset(context, "shim/workbench-mobile.js")
        val assetHash = computeMobileUiHash(mobileCss, mobileJs)
        val quotedCss = JSONObject.quote(mobileCss)
        val quotedHash = JSONObject.quote(assetHash)
        val quotedToken = JSONObject.quote(bridgeToken)
        val quotedInstanceId = JSONObject.quote(instanceId)
        val isDebuggable = context != null && (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return """
            (function() {
                if (window.top !== window) return;
                if (location.hostname && location.hostname !== '127.0.0.1' && location.hostname !== 'localhost' && location.hostname !== '0.0.0.0') return;
                window.__vscodiumDebugInput = $isDebuggable;
                window.__vscodiumMobileUiHash = $quotedHash;
                if ($quotedToken) { window.__vscodiumDrawerToken = $quotedToken; }
                if ($quotedInstanceId) { window.__vscodiumInstanceId = $quotedInstanceId; }
                if (window.__vscodiumLayoutCssInstalled && document.getElementById('vscodium-mobile-css')) return;
                window.__vscodiumLayoutCssInstalled = true;

                var cssText = $quotedCss;
                function injectCss() {
                    if (!cssText || document.getElementById('vscodium-mobile-css')) return;
                    var parent = document.head || document.documentElement;
                    if (!parent) return;
                    var style = document.createElement('style');
                    style.id = 'vscodium-mobile-css';
                    style.textContent = cssText;
                    parent.appendChild(style);
                }

                injectCss();
                if (!document.getElementById('vscodium-mobile-css')) {
                    document.addEventListener('DOMContentLoaded', injectCss, { once: true });
                }

                $mobileJs
            })();
        """.trimIndent()
    }
}
