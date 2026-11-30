package com.example

import android.app.Activity
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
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

    interface FileChooserHandler {
        fun onShowFileChooser(
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ): Boolean
    }

    interface RenderProcessGoneHandler {
        fun onRenderProcessGone()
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
        importActionBridge: ImportActionBridge? = null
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

            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                Log.e(TAG, "WebView error [$errorCode]: $description. URL: $failingUrl")
                if (WebViewCrashGuard.isLoopbackUriString(failingUrl)) {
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
                    errorHandler?.onMainFrameLoadError(error?.errorCode ?: -1, error?.description?.toString() ?: "Error loading page", failingUrl)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Log.e(TAG, "WebView render process crashed! didCrash=${detail?.didCrash()}")
                renderProcessGoneHandler?.onRenderProcessGone()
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
                if (isDebuggable && consoleMessage != null) {
                    Log.d(TAG, "[WebView Console] ${consoleMessage.message()} -- line ${consoleMessage.lineNumber()}")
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
