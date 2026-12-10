package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom

/**
 * Full-screen WebView Activity hosting a single isolated VSCodium [InstanceRecord].
 * Applies per-instance Android WebView Multi-Profile isolation when available, supervises
 * instance IPC/folder picking, and presents an Exit Prompt on Back or "Return to Hub"
 * allowing users to Stay, Leave (keeping server running in background), or Stop instance.
 */
class InstanceActivity : ComponentActivity(),
    WebViewConfigurator.FileChooserHandler,
    WebViewConfigurator.RenderProcessGoneHandler,
    WebViewConfigurator.RetryHandler,
    WebViewConfigurator.ErrorHandler,
    WebViewConfigurator.DiagnosticCopyHandler,
    WebViewConfigurator.ThemeColorHandler,
    WebViewConfigurator.DrawerStateHandler,
    WebViewConfigurator.ImportActionHandler,
    WebViewConfigurator.ExtensionEnablementHandler,
    WebViewConfigurator.ReconcileActionHandler,
    WebViewConfigurator.PageFinishedHandler {

    companion object {
        private const val TAG = "InstanceActivity"
        private const val KEY_EXIT_PROMPT_VISIBLE = "state_exit_prompt_visible"
        private const val LEAVE_FLUSH_TIMEOUT_MS = 200L
        const val EXTRA_INSTANCE_ID = "extra_instance_id"

        private const val TRACKER_FLUSH_TIMEOUT_MS = 1000L

        fun createIntent(context: Context, instanceId: String): Intent =
            Intent(context, InstanceActivity::class.java).apply {
                putExtra(EXTRA_INSTANCE_ID, instanceId)
            }

        internal fun extractOpenTargetFromWorkbenchUrl(url: String?): InstanceRecord.OpenTarget? {
            if (url.isNullOrBlank()) return null
            return try {
                val uri = Uri.parse(url)
                val workspace = uri.getQueryParameter("workspace")?.trim()
                    ?.takeIf { it.isNotEmpty() && it.startsWith("/") }
                if (workspace != null) {
                    return InstanceRecord.OpenTarget(workspace, ActiveFolder.Kind.WORKSPACE_FILE)
                }
                val folder = uri.getQueryParameter("folder")?.trim()
                    ?.takeIf { it.isNotEmpty() && it.startsWith("/") }
                if (folder != null) {
                    return InstanceRecord.OpenTarget(folder, ActiveFolder.Kind.FOLDER)
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        internal fun buildWorkbenchUrl(
            port: Int,
            token: String,
            openTarget: InstanceRecord.OpenTarget?
        ): String {
            val base = "http://127.0.0.1:$port/"
            val validPath = openTarget?.path?.trim()?.takeIf { it.isNotEmpty() && it.startsWith("/") }
            if (validPath == null) {
                return "$base?ew=true&tkn=$token"
            }
            return when (openTarget.kind) {
                ActiveFolder.Kind.FOLDER -> "$base?folder=${Uri.encode(validPath)}&tkn=$token"
                ActiveFolder.Kind.WORKSPACE_FILE -> "$base?workspace=${Uri.encode(validPath)}&tkn=$token"
            }
        }

        internal fun sanitizeImportSegment(raw: String?, fallback: String = "imported_item"): String {
            val cleaned = (raw ?: "")
                .replace('\u0000', '_')
                .replace('/', '_')
                .replace('\\', '_')
                .trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." ||
                (cleaned.contains("..") && cleaned.all { it == '.' || it == '_' })
            ) {
                return fallback
            }
            return cleaned
        }

        internal fun resolveContainedImportDestination(workspaceCanonicalDir: File, relativeSegments: List<String>): File {
            val cleanSegments = relativeSegments.map { sanitizeImportSegment(it) }
            var current = workspaceCanonicalDir
            for (seg in cleanSegments) {
                current = File(current, seg)
            }
            val canonicalDest = current.canonicalFile
            val rootPath = workspaceCanonicalDir.canonicalPath
            val expectedPrefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
            if (!canonicalDest.path.startsWith(expectedPrefix)) {
                throw SecurityException("Illegal import path traversal outside workspace: ${canonicalDest.path}")
            }
            return canonicalDest
        }
    }

    private lateinit var instanceRecord: InstanceRecord
    private var webView: WebView? = null
    private var container: FrameLayout? = null
    private var contentStack: LinearLayout? = null
    private var touchAccessoryBar: TouchAccessoryBar? = null
    private var exitPromptView: ComposeView? = null

    private var serverService: ServerService? = null
    private var isBound = false
    private var currentLoadedUrl: String? = null
    private var activePort: Int = 0
    private var activeToken: String = ""
    private var bridgesInstalledForPort: Int = 0
    private val sessionBridgeToken: String = generateBridgeToken()
    private var visualStateRequestId: Long = 0L
    private var workbenchLoadStartedAtMs: Long = 0L
    private var stoppedAtMs: Long = 0L
    private var appInitiatedNavigation: Boolean = false
    private var cacheCheckedThisProcess: Boolean = false
    private var isImeCurrentlyVisible: Boolean = false
    private var lastRemainingContentHeightPx: Int = 0
    @Volatile
    private var isSidebarDrawerOpen: Boolean = false
    private var isShowingLoadingHtml: Boolean = false
    @Volatile
    private var cachedPendingOverridesJson: String = "{}"
    @Volatile
    private var cachedTrustSettingsJson: String = "{}"
    private var lastAppliedExtensionsSignature: List<Triple<String, String, Boolean>> = emptyList()
    private var lastAppliedTrustSignature: Pair<Boolean, String?> =
        InstanceRecord.DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY to null

    internal var showExitPrompt by mutableStateOf(false)
    internal var exitActionInFlight by mutableStateOf(false)

    private val crashGuard = WebViewCrashGuard()
    private lateinit var keyInjector: WebKeyInjector

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var folderPickerIpc: FolderPickerIpc? = null
    private var pendingFolderRequestId: String? = null
    private var awaitingPermissionForFolderRequest: Boolean = false
    private var lastNativeExecAlertKey: String? = null
    private var lastNativeExecAlertAtMs: Long = 0L

    private var awaitingImportPicker: Boolean = false

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri>? ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        if (uris.isNullOrEmpty()) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        try {
            callback.onReceiveValue(uris.map { copyUriToCache(it) }.toTypedArray())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy picked files to cache", e)
            callback.onReceiveValue(uris.toTypedArray())
        }
    }

    private val importFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri>? ->
        awaitingImportPicker = false
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        importFileUrisToWorkspace(uris)
    }

    private val importFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        awaitingImportPicker = false
        if (treeUri == null) return@registerForActivityResult
        importFolderTreeToWorkspace(treeUri)
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        val reqId = pendingFolderRequestId
        pendingFolderRequestId = null
        if (reqId != null) {
            val resolvedPath = uri?.let { StoragePathResolver.resolveTreeUriToPath(it) }
            folderPickerIpc?.sendResponse(reqId, resolvedPath)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        Log.i(TAG, "POST_NOTIFICATIONS permission granted: $isGranted")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? ServerService.LocalBinder
            val boundService = binder?.getService() ?: return
            serverService = boundService
            isBound = true

            when (boundService.startInstance(instanceRecord.id, recordOverride = instanceRecord)) {
                is ServerService.StartResult.LimitReached -> {
                    val builder = ThemeColorHelper.createHubAlertDialogBuilder(this@InstanceActivity)
                        .setTitle(R.string.hub_limit_title)
                        .setMessage(R.string.hub_limit_message)
                        .setPositiveButton(R.string.hub_action_ok) { _, _ -> returnToHub() }
                        .setOnCancelListener { returnToHub() }
                    ThemeColorHelper.styleAndShowHubDialog(builder, this@InstanceActivity)
                    return
                }
                is ServerService.StartResult.NotFound -> {
                    returnToHub()
                    return
                }
                is ServerService.StartResult.StartedOrReconnected -> Unit
            }

            lifecycleScope.launch {
                boundService.instanceStates.collectLatest { states ->
                    val state = states[instanceRecord.id] ?: ServerService.ServerState.Idle
                    handleServerState(state)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serverService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogger.installDefaultHandler(applicationContext)

        val requestedId = intent.getStringExtra(EXTRA_INSTANCE_ID)
        val loaded = requestedId?.let { InstanceStore.findById(this, it) }
        if (loaded == null) {
            returnToHub()
            return
        }
        instanceRecord = loaded
        cachedPendingOverridesJson = WebViewConfigurator.buildPendingOverridesJson(loaded.pendingEnablementOverrides)
        cachedTrustSettingsJson = ServerInstaller.buildTrustSettingsOverlay(loaded).toString()
        lastAppliedExtensionsSignature = loaded.effectiveManifest().map {
            Triple(ExtensionSyncManager.baseIdLower(it.id), it.version.trim(), it.enabled)
        }
        lastAppliedTrustSignature = loaded.trustWorkspaceAutomatically to loaded.settingsJson
        showExitPrompt = savedInstanceState?.getBoolean(KEY_EXIT_PROMPT_VISIBLE, false) == true

        keyInjector = WebKeyInjector(
            bridgeToken = sessionBridgeToken,
            onModifiersClearedFromPage = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        touchAccessoryBar?.updateModifierHighlight(keyInjector.modifierState)
                    }
                }
            },
            onEditableFocusChanged = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        updateTouchAccessoryBarVisibility()
                    }
                }
            }
        )

        val initialBgColor = ThemeColorHelper.getLastPageColor(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.decorView.setBackgroundColor(initialBgColor)
        ThemeColorHelper.applyEdgeToEdgeBarContrast(this, initialBgColor)

        container = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(initialBgColor)
        }
        contentStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        touchAccessoryBar = TouchAccessoryBar(
            context = this,
            onKeyClick = { handleAccessoryKeyClick(it) },
            onCollapsedChanged = { ThemeColorHelper.setAccessoryBarCollapsed(this, it) }
        ).apply {
            setInitialCollapsed(ThemeColorHelper.isAccessoryBarCollapsed(this@InstanceActivity))
        }
        container?.addView(contentStack)

        val promptOverlay = ComposeView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = if (showExitPrompt) View.VISIBLE else View.GONE
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                HubTheme {
                    if (showExitPrompt) {
                        ExitPromptModalSheet(
                            instanceName = instanceRecord.name,
                            actionInFlight = exitActionInFlight,
                            onStay = { dismissExitPrompt() },
                            onLeave = { performGracefulLeave() },
                            onStopInstance = { performStopAndReturnToHub() }
                        )
                    }
                }
            }
        }
        exitPromptView = promptOverlay
        container?.addView(promptOverlay)
        setContentView(container)

        val rootContainer = container ?: return
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val barsAndCutout = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val imeChanged = isImeCurrentlyVisible != imeVisible
            isImeCurrentlyVisible = imeVisible
            val bottomPadding = maxOf(barsAndCutout.bottom, imeInsets.bottom)
            val paddingChanged = view.paddingLeft != barsAndCutout.left ||
                view.paddingTop != barsAndCutout.top ||
                view.paddingRight != barsAndCutout.right ||
                view.paddingBottom != bottomPadding
            view.setPadding(barsAndCutout.left, barsAndCutout.top, barsAndCutout.right, bottomPadding)
            val rootHeight = if (view.height > 0) view.height else resources.displayMetrics.heightPixels
            lastRemainingContentHeightPx = (rootHeight - barsAndCutout.top - bottomPadding).coerceAtLeast(0)
            updateTouchAccessoryBarVisibility()
            if (paddingChanged || imeChanged) {
                webView?.post {
                    webView?.evaluateJavascript(
                        "window.__vscodiumForceLayout && window.__vscodiumForceLayout();",
                        null
                    )
                }
            }
            WindowInsetsCompat.CONSUMED
        }

        checkWebViewVersionAndWarnOnce()
        setupWebView()
        requestNotificationPermissionIfNeeded()

        val ipcDir = InstanceStore.resolvePaths(this, instanceRecord).ipcDir
        FolderPickerIpc.writeSessionEpoch(ipcDir, instanceRecord.folderEpoch)
        folderPickerIpc = FolderPickerIpc(
            ipcDir = ipcDir,
            onRequest = { reqId -> runOnUiThread { handleFolderPickerRequest(reqId) } },
            onReturnToHub = { runOnUiThread { showExitPromptSheet() } },
            onActiveFolderReport = { report -> handleActiveFolderReport(report) },
            onOpenExternalUrl = { url -> runOnUiThread { openExternalBrowserUrl(url) } },
            onNativeExecError = { report -> runOnUiThread { showNativeExecErrorDialog(report) } },
            onMissingDep = { report -> handleMissingDepRequest(report) }
        ).also { it.start(lifecycleScope) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (
                    InstanceBackPolicy.decide(
                        exitActionInFlight = exitActionInFlight,
                        isExitPromptVisible = showExitPrompt,
                        isImeVisible = isImeOpen(),
                        isSidebarDrawerOpen = isSidebarDrawerOpen
                    )
                ) {
                    InstanceBackPolicy.Action.IGNORE -> Unit
                    InstanceBackPolicy.Action.DISMISS_EXIT_PROMPT -> dismissExitPrompt()
                    InstanceBackPolicy.Action.HIDE_IME -> {
                        container?.let { root ->
                            WindowInsetsControllerCompat(window, root).hide(WindowInsetsCompat.Type.ime())
                        }
                        isImeCurrentlyVisible = false
                    }
                    InstanceBackPolicy.Action.CLOSE_SIDEBAR_DRAWER -> {
                        isSidebarDrawerOpen = false
                        webView?.evaluateJavascript(
                            "window.__vscodiumCloseSidebarDrawer && window.__vscodiumCloseSidebarDrawer('android-back');",
                            null
                        )
                    }
                    InstanceBackPolicy.Action.SHOW_EXIT_PROMPT -> showExitPromptSheet()
                }
            }
        })

        bindAndStartServerService()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_EXIT_PROMPT_VISIBLE, showExitPrompt)
    }

    internal fun isImeOpen(): Boolean {
        val root = container ?: return isImeCurrentlyVisible
        val rootInsetsVisible = ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        return rootInsetsVisible || isImeCurrentlyVisible
    }

    internal fun showExitPromptSheet() {
        if (exitActionInFlight || isFinishing || isDestroyed) return
        showExitPrompt = true
        exitPromptView?.visibility = View.VISIBLE
    }

    internal fun dismissExitPrompt() {
        if (exitActionInFlight) return
        showExitPrompt = false
        exitPromptView?.visibility = View.GONE
    }

    private fun handleActiveFolderReport(report: FolderPickerIpc.ActiveFolderReport) {
        if (!::instanceRecord.isInitialized) return
        val updated = InstanceStore.updateActiveFolder(
            context = this,
            id = instanceRecord.id,
            value = report.folder,
            expectedEpoch = report.epoch
        )
        if (updated) {
            InstanceStore.findById(this, instanceRecord.id)?.let { instanceRecord = it }
        }
    }

    private suspend fun flushActiveFolderWithTimeout() {
        if (!::instanceRecord.isInitialized) return
        val hasActiveSession =
            serverService?.getState(instanceRecord.id)?.isActive() == true ||
                currentLoadedUrl != null ||
                activePort > 0
        if (!hasActiveSession) return
        val ipcDir = InstanceStore.resolvePaths(this, instanceRecord).ipcDir
        val acked = FolderPickerIpc.requestTrackerFlushAndAwaitAck(ipcDir, TRACKER_FLUSH_TIMEOUT_MS)
        if (acked) {
            FolderPickerIpc.readActiveFolderReport(ipcDir)?.let { report ->
                handleActiveFolderReport(report)
            }
        } else {
            Log.d(TAG, "Folder tracker flush timed out after ${TRACKER_FLUSH_TIMEOUT_MS}ms; keeping stored activeFolder.")
        }
    }

    private fun readActiveFolderReportNonBlocking() {
        if (!::instanceRecord.isInitialized) return
        val ipcDir = InstanceStore.resolvePaths(this, instanceRecord).ipcDir
        FolderPickerIpc.readActiveFolderReport(ipcDir)?.let { report ->
            handleActiveFolderReport(report)
        }
    }

    internal fun performGracefulLeave() {
        if (exitActionInFlight) return
        exitActionInFlight = true
        showExitPrompt = false
        exitPromptView?.visibility = View.GONE

        val wv = webView
        val hasLoadedPage = currentLoadedUrl != null && wv != null
        lifecycleScope.launch {
            flushActiveFolderWithTimeout()
            if (hasLoadedPage) {
                flushWorkbenchAndWebViewStorage(wv)
            }
            InstanceStore.touchLastActive(this@InstanceActivity, instanceRecord.id)
            teardownWebViewSafely()
            returnToHub()
        }
    }

    internal fun performStopAndReturnToHub() {
        if (exitActionInFlight) return
        exitActionInFlight = true
        showExitPrompt = false
        exitPromptView?.visibility = View.GONE

        lifecycleScope.launch {
            flushActiveFolderWithTimeout()
            teardownWebViewSafely()
            val svc = serverService
            if (svc != null) {
                svc.stopInstance(instanceRecord.id)
            } else {
                InstanceStore.touchLastActive(this@InstanceActivity, instanceRecord.id)
                try {
                    startService(ServerService.stopIntent(this@InstanceActivity, instanceRecord.id))
                } catch (_: Exception) {}
            }
            returnToHub()
        }
    }

    private suspend fun flushWorkbenchAndWebViewStorage(wv: WebView?) {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {}

        if (wv == null) return
        val ack = CompletableDeferred<Unit>()
        try {
            wv.evaluateJavascript(
                "(function(){try{window.dispatchEvent(new Event('blur'));window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:false}));document.dispatchEvent(new Event('visibilitychange'));}catch(e){}return 'ok';})();"
            ) {
                ack.complete(Unit)
            }
            withTimeoutOrNull(LEAVE_FLUSH_TIMEOUT_MS) { ack.await() }
        } catch (_: Throwable) {}

        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {}
    }

    private fun teardownWebViewSafely() {
        val wv = webView ?: return
        webView = null
        try {
            wv.stopLoading()
            wv.onPause()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "WebView teardown warning", e)
        }
    }

    internal fun returnToHub() {
        val hubIntent = Intent(this, HubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(hubIntent)
        finish()
    }

    private fun checkWebViewVersionAndWarnOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val pkg = WebView.getCurrentWebViewPackage() ?: return
        val versionName = pkg.versionName?.takeIf { it.isNotBlank() } ?: return
        val major = WebViewVersionGuard.parseMajorVersion(versionName) ?: return
        val lastWarned = ThemeColorHelper.getLastWarnedWebViewVersion(this)
        if (WebViewVersionGuard.shouldShowWarningOncePerVersion(versionName, lastWarned)) {
            ThemeColorHelper.setLastWarnedWebViewVersion(this, versionName)
            val builder = ThemeColorHelper.createHubAlertDialogBuilder(this)
                .setTitle(R.string.webview_outdated_title)
                .setMessage(
                    getString(
                        R.string.webview_outdated_message,
                        versionName,
                        major,
                        WebViewVersionGuard.MINIMUM_CHROME_MAJOR
                    )
                )
                .setPositiveButton(R.string.action_continue, null)
            ThemeColorHelper.styleAndShowHubDialog(builder, this)
        }
    }

    private fun handleAccessoryKeyClick(spec: WebKeyInjector.KeySpec) {
        val wv = webView ?: return
        if (spec.isModifier) {
            val updated = keyInjector.tapModifier(spec.id)
            touchAccessoryBar?.updateModifierHighlight(updated)
            keyInjector.syncModifiersToWebView(wv)
        } else {
            keyInjector.dispatchKeyToWebView(wv, spec)
            touchAccessoryBar?.updateModifierHighlight(keyInjector.modifierState)
        }
    }

    private fun updateTouchAccessoryBarVisibility() {
        val bar = touchAccessoryBar ?: return
        val hardwareKeyboard = isHardwareKeyboardAttached(resources.configuration)
        val remainingPx = if (lastRemainingContentHeightPx > 0) {
            lastRemainingContentHeightPx
        } else {
            resources.displayMetrics.heightPixels
        }
        val editableFocused = if (::keyInjector.isInitialized) {
            keyInjector.isEditableOrTerminalFocused
        } else {
            false
        }
        bar.updateVisibility(
            imeVisible = isImeCurrentlyVisible,
            editableFocused = editableFocused,
            hardwareKeyboardAttached = hardwareKeyboard,
            availableContentHeightPx = remainingPx
        )
    }

    internal fun isHardwareKeyboardAttached(config: Configuration): Boolean =
        config.keyboard != Configuration.KEYBOARD_NOKEYS &&
            config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO

    override fun onStart() {
        super.onStart()
        val prevStopped = stoppedAtMs
        stoppedAtMs = 0L
        if (prevStopped > 0L) {
            val bgDuration = System.currentTimeMillis() - prevStopped
            val action = WebViewCrashGuard.decideResumeAction(
                backgroundDurationMs = bgDuration,
                hasLoadedWorkbench = currentLoadedUrl != null,
                hasPendingExternalFlow = pendingFolderRequestId != null || filePathCallback != null || awaitingImportPicker
            )
            if (action != WebViewCrashGuard.ResumeAction.NONE) {
                verifyHealthAfterResume(action)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        readActiveFolderReportNonBlocking()
        stoppedAtMs = System.currentTimeMillis()
    }

    private fun verifyHealthAfterResume(action: WebViewCrashGuard.ResumeAction) {
        lifecycleScope.launch {
            val healthy = serverService?.probeServerHealth(instanceRecord.id) == true
            if (!healthy) {
                onRetryServer()
                return@launch
            }
            if (action == WebViewCrashGuard.ResumeAction.RELOAD_WORKBENCH) {
                webView?.evaluateJavascript("1+1") { result ->
                    if (result.isNullOrBlank() || result == "null") {
                        loadWorkbenchIntoWebView(currentLoadedUrl)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) {
            ServerProcess.refreshRuntimeDnsConfig(applicationContext)
            if (::instanceRecord.isInitialized && activePort > 0 && currentLoadedUrl != null) {
                serverService?.awaitPendingReconcile(instanceRecord.id)
                val latest = InstanceStore.findById(applicationContext, instanceRecord.id)
                if (latest != null) {
                    instanceRecord = latest
                    cachedPendingOverridesJson = WebViewConfigurator.buildPendingOverridesJson(
                        latest.pendingEnablementOverrides
                    )
                    cachedTrustSettingsJson = ServerInstaller.buildTrustSettingsOverlay(latest).toString()
                    val latestSig = latest.effectiveManifest().map {
                        Triple(ExtensionSyncManager.baseIdLower(it.id), it.version.trim(), it.enabled)
                    }
                    val latestTrustSig = latest.trustWorkspaceAutomatically to latest.settingsJson
                    val needsWorkbenchRefresh = latest.pendingEnablementOverrides.isNotEmpty() ||
                        latestSig != lastAppliedExtensionsSignature ||
                        latestTrustSig != lastAppliedTrustSignature
                    if (needsWorkbenchRefresh) {
                        lastAppliedExtensionsSignature = latestSig
                        lastAppliedTrustSignature = latestTrustSig
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed && webView != null) {
                                webView?.evaluateJavascript(
                                    "window.__vscodiumApplyPendingEnablement && window.__vscodiumApplyPendingEnablement();" +
                                        "window.__vscodiumApplyPendingSettings && window.__vscodiumApplyPendingSettings();",
                                    null
                                )
                                webView?.reload()
                            }
                        }
                    }
                }
            }
        }
        val reqId = pendingFolderRequestId
        if (reqId != null && awaitingPermissionForFolderRequest) {
            awaitingPermissionForFolderRequest = false
            if (AllFilesAccessHelper.hasAllFilesAccess()) {
                pendingFolderRequestId = null
                folderPickerIpc?.sendResponse(
                    requestId = reqId,
                    resolvedPath = null,
                    mode = FolderPickerIpc.MODE_DIALOG,
                    defaultPath = AllFilesAccessHelper.resolveExternalStorageRootPath()
                )
            } else {
                launchSafFolderPickerFallback(reqId)
            }
        }
    }

    private fun launchSafFolderPickerFallback(requestId: String) {
        try {
            folderPickerLauncher.launch(AllFilesAccessHelper.buildInitialDocumentsTreeUri())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch SAF OpenDocumentTree fallback", e)
            pendingFolderRequestId = null
            folderPickerIpc?.sendResponse(requestId, null)
        }
    }

    internal fun handleFolderPickerRequest(
        requestId: String,
        settingsStarter: (Intent) -> Unit = { startActivity(it) }
    ) {
        if (AllFilesAccessHelper.hasAllFilesAccess()) {
            pendingFolderRequestId = null
            awaitingPermissionForFolderRequest = false
            folderPickerIpc?.sendResponse(
                requestId = requestId,
                resolvedPath = null,
                mode = FolderPickerIpc.MODE_DIALOG,
                defaultPath = AllFilesAccessHelper.resolveExternalStorageRootPath()
            )
            return
        }

        pendingFolderRequestId = requestId
        awaitingPermissionForFolderRequest = true
        val opened = AllFilesAccessHelper.launchSettings(this, settingsStarter)
        if (!opened) {
            awaitingPermissionForFolderRequest = false
            launchSafFolderPickerFallback(requestId)
        }
    }

    internal fun openExternalBrowserUrl(url: String) {
        try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
                return
            }
            val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(viewIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open external browser URL: $url", e)
        }
    }

    internal fun showNativeExecErrorDialog(report: FolderPickerIpc.NativeExecErrorReport) {
        if (isFinishing || isDestroyed) return
        val key = "${report.file}|${report.reason}"
        val now = System.currentTimeMillis()
        if (key == lastNativeExecAlertKey && (now - lastNativeExecAlertAtMs) < 10_000L) {
            return
        }
        lastNativeExecAlertKey = key
        lastNativeExecAlertAtMs = now

        val detailText = buildString {
            if (report.extensionId.isNotBlank()) {
                appendLine("Extension: ${report.extensionId}")
            }
            appendLine("File: ${report.file}")
            appendLine("Detected: arch=${report.arch}, format=${report.osFormat}, libc=${report.libc}")
            if (report.interp.isNotBlank()) {
                appendLine("Loader: ${report.interp}")
            }
            if (report.reason.isNotBlank()) {
                appendLine("Reason: ${report.reason}")
            }
            append("Supported: ${report.supported}")
        }
        val builder = ThemeColorHelper.createHubAlertDialogBuilder(this)
            .setTitle(R.string.native_exec_error_title)
            .setMessage(detailText)
            .setNeutralButton(R.string.native_exec_error_copy) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Native Binary Error", detailText))
                Toast.makeText(this, R.string.diagnostics_copied_toast, Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton(R.string.hub_action_ok, null)
        ThemeColorHelper.styleAndShowHubDialog(builder, this)
    }

    internal fun handleMissingDepRequest(report: FolderPickerIpc.MissingDepReport) {
        if (!::instanceRecord.isInitialized) return
        val paths = InstanceStore.resolvePaths(this, instanceRecord)
        lifecycleScope.launch(Dispatchers.IO) {
            val outcome = try {
                ExtensionDependencyManager.handleMissingDepRequest(
                    context = applicationContext,
                    paths = paths,
                    report = report
                )
            } catch (e: Exception) {
                ExtensionDependencyManager.MissingDepOutcome.Failed(
                    report.module,
                    e.message ?: "Dependency installation failed"
                )
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                when (outcome) {
                    is ExtensionDependencyManager.MissingDepOutcome.Installed -> {
                        Toast.makeText(
                            this@InstanceActivity,
                            getString(R.string.ext_dep_installed_toast, outcome.packageName),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is ExtensionDependencyManager.MissingDepOutcome.AlreadyPresent -> Unit
                    is ExtensionDependencyManager.MissingDepOutcome.Unsupported -> {
                        val builder = ThemeColorHelper.createHubAlertDialogBuilder(this@InstanceActivity)
                            .setTitle(R.string.ext_dep_unsupported_title)
                            .setMessage(outcome.message)
                            .setPositiveButton(R.string.hub_action_ok, null)
                        ThemeColorHelper.styleAndShowHubDialog(builder, this@InstanceActivity)
                    }
                    is ExtensionDependencyManager.MissingDepOutcome.Failed -> {
                        Log.w(TAG, "Failed auto-installing ${outcome.packageName}: ${outcome.message}")
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        touchAccessoryBar?.applyTheme(ThemeColorHelper.isNightMode(this))
        updateTouchAccessoryBarVisibility()
        container?.let { ViewCompat.requestApplyInsets(it) }
        webView?.let { wv ->
            ViewCompat.requestApplyInsets(wv)
            wv.post {
                wv.evaluateJavascript("window.__vscodiumForceLayout && window.__vscodiumForceLayout();", null)
            }
            wv.postDelayed({
                wv.evaluateJavascript("window.__vscodiumForceLayout && window.__vscodiumForceLayout();", null)
            }, 220L)
            if (wv.hasFocus()) {
                wv.clearFocus()
                wv.requestFocus()
            }
        }
    }

    private fun scheduleVisualStateSync() {
        val wv = webView ?: return
        val reqId = ++visualStateRequestId
        if (WebViewFeature.isFeatureSupported(WebViewFeature.VISUAL_STATE_CALLBACK)) {
            try {
                WebViewCompat.postVisualStateCallback(wv, reqId) { completedId ->
                    if (completedId == visualStateRequestId && webView === wv) {
                        wv.postInvalidateOnAnimation()
                    }
                }
                return
            } catch (e: Exception) {
                Log.w(TAG, "postVisualStateCallback failed, falling back to invalidate", e)
            }
        }
        wv.postInvalidateOnAnimation()
    }

    private fun applyInstanceWebViewProfile(wv: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        try {
            val profileName = InstanceStore.profileNameFor(instanceRecord.id)
            ProfileStore.getInstance().getOrCreateProfile(profileName)
            WebViewCompat.setProfile(wv, profileName)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to attach isolated WebView profile for ${instanceRecord.id}", t)
        }
    }

    private fun setupWebView() {
        contentStack?.removeAllViews()
        bridgesInstalledForPort = 0

        val wv = EditorWebView(this).apply {
            keyInjector = this@InstanceActivity.keyInjector
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(ThemeColorHelper.getLastPageColor(this@InstanceActivity))
        }
        applyInstanceWebViewProfile(wv)
        this.webView = wv
        contentStack?.addView(wv)
        touchAccessoryBar?.let { bar ->
            (bar.parent as? ViewGroup)?.removeView(bar)
            contentStack?.addView(
                bar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        container?.let { ViewCompat.requestApplyInsets(it) }

        if (!cacheCheckedThisProcess) {
            cacheCheckedThisProcess = true
            val versionStamp = "${BuildConfig.VERSION_NAME}:${BuildConfig.VERSION_CODE}"
            ThemeColorHelper.clearCacheIfAppUpgraded(this, wv, versionStamp)
        }

        val clipboardBridge = ClipboardBridge(this, sessionBridgeToken)
        val themeBridge = WebViewConfigurator.ThemeColorBridge(sessionBridgeToken, this)
        val drawerBridge = WebViewConfigurator.DrawerStateBridge(sessionBridgeToken, this)
        val importBridge = WebViewConfigurator.ImportActionBridge(sessionBridgeToken, this)
        val extensionBridge = WebViewConfigurator.ExtensionEnablementBridge(sessionBridgeToken, this)
        WebViewConfigurator.configure(
            webView = wv,
            fileChooserHandler = this,
            renderProcessGoneHandler = this,
            clipboardBridge = clipboardBridge,
            retryHandler = this,
            errorHandler = this,
            diagnosticCopyHandler = this,
            themeColorBridge = themeBridge,
            drawerStateBridge = drawerBridge,
            keyInjector = keyInjector,
            pageFinishedHandler = this,
            isAppInitiatedNavigation = { appInitiatedNavigation },
            workbenchPortProvider = { activePort },
            importActionBridge = importBridge,
            extensionEnablementBridge = extensionBridge,
            reconcileActionHandler = this
        )

        if (activePort > 0) {
            installPortDocumentScripts(wv, activePort)
        }
        if (currentLoadedUrl == null) {
            showLoadingPlaceholder("Starting workbench server...")
        }
    }

    private fun installPortDocumentScripts(wv: WebView, port: Int) {
        if (bridgesInstalledForPort == port || port <= 0) return
        val id = if (::instanceRecord.isInitialized) instanceRecord.id else ""
        val pendingOverrides = if (::instanceRecord.isInitialized) {
            instanceRecord.pendingEnablementOverrides
        } else {
            emptyMap()
        }
        WebViewConfigurator.installResponsiveDocumentStartScript(wv, port, sessionBridgeToken, id)
        WebViewConfigurator.installClipboardPolyfill(wv, port, sessionBridgeToken)
        WebViewConfigurator.installThemeAndPreconnectScript(wv, port, sessionBridgeToken)
        WebViewConfigurator.installExtensionEnablementSyncScript(
            webView = wv,
            port = port,
            bridgeToken = sessionBridgeToken,
            pendingOverrides = pendingOverrides,
            initialTrustSettingsJson = cachedTrustSettingsJson
        )
        keyInjector.installDocumentStartScript(wv, port)
        bridgesInstalledForPort = port
    }

    private fun loadWorkbenchIntoWebView(url: String?) {
        val target = url ?: return
        val wv = webView ?: return
        isShowingLoadingHtml = false
        workbenchLoadStartedAtMs = System.currentTimeMillis()
        appInitiatedNavigation = true
        wv.loadUrl(target)
        scheduleVisualStateSync()
        wv.post { appInitiatedNavigation = false }
    }

    fun showLoadingPlaceholder(
        message: String,
        progressFraction: Float? = null,
        detail: String = ""
    ) {
        val wv = webView ?: return
        if (isShowingLoadingHtml && currentLoadedUrl == null) {
            val pctArg = progressFraction?.let { (it * 100f).toInt().coerceIn(0, 100).toString() } ?: "null"
            val stageJson = org.json.JSONObject.quote(message)
            val detailJson = org.json.JSONObject.quote(detail)
            wv.evaluateJavascript(
                "window.__vscodiumUpdateLoadingProgress && window.__vscodiumUpdateLoadingProgress($stageJson, $pctArg, $detailJson);",
                null
            )
            return
        }
        val name = if (::instanceRecord.isInitialized) instanceRecord.name else getString(R.string.app_name)
        val html = WorkbenchHtmlRenderer.buildLoadingHtml(this, name, message, progressFraction, detail)
        isShowingLoadingHtml = true
        appInitiatedNavigation = true
        wv.loadDataWithBaseURL("http://127.0.0.1/", html, "text/html", "UTF-8", null)
        wv.post { appInitiatedNavigation = false }
    }

    fun showErrorPage(title: String, message: String, logTail: String = "") {
        isShowingLoadingHtml = false
        val html = WorkbenchHtmlRenderer.buildErrorHtml(
            title = title,
            message = message,
            logTail = logTail,
            isLightTheme = !ThemeColorHelper.isNightMode(this)
        )
        appInitiatedNavigation = true
        webView?.loadDataWithBaseURL("http://127.0.0.1/", html, "text/html", "UTF-8", null)
        webView?.post { appInitiatedNavigation = false }
    }

    fun showReconcileErrorPage(state: ServerService.ServerState.ReconcileError) {
        isShowingLoadingHtml = false
        val html = WorkbenchHtmlRenderer.buildReconcileErrorHtml(
            extensionName = state.extensionName,
            message = state.message,
            isOffline = state.isOffline,
            isRateLimited = state.isRateLimited,
            isLightTheme = !ThemeColorHelper.isNightMode(this)
        )
        appInitiatedNavigation = true
        webView?.loadDataWithBaseURL("http://127.0.0.1/", html, "text/html", "UTF-8", null)
        webView?.post { appInitiatedNavigation = false }
    }

    override fun onReconcileRetry() {
        runOnUiThread {
            isShowingLoadingHtml = false
            serverService?.respondToReconcileFailure(
                instanceRecord.id,
                ExtensionInstaller.ReconcileDecision.RETRY
            )
        }
    }

    override fun onReconcileSkip() {
        runOnUiThread {
            isShowingLoadingHtml = false
            serverService?.respondToReconcileFailure(
                instanceRecord.id,
                ExtensionInstaller.ReconcileDecision.SKIP
            )
        }
    }

    override fun onReconcileCancel() {
        runOnUiThread {
            isShowingLoadingHtml = false
            serverService?.respondToReconcileFailure(
                instanceRecord.id,
                ExtensionInstaller.ReconcileDecision.CANCEL
            )
            returnToHub()
        }
    }

    override fun onRetryServer() {
        crashGuard.reset()
        isShowingLoadingHtml = false
        showLoadingPlaceholder("Restarting workbench server...")
        currentLoadedUrl = null
        serverService?.restartInstance(instanceRecord.id)
    }

    override fun onCopyDiagnostics() {
        val webViewVer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } ?: "unknown"
        } else "pre-O"
        val serverTail = serverService?.getLogTail(instanceRecord.id, 40) ?: ""
        val crashTail = CrashLogger.readTail(this, 40)
        val diagnostics = buildString {
            appendLine("App: ${BuildConfig.APPLICATION_ID} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Instance: ${instanceRecord.name} (${instanceRecord.id})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android SDK ${Build.VERSION.SDK_INT}")
            appendLine("WebView: $webViewVer")
            appendLine("ActivePort: $activePort")
            if (crashTail.isNotBlank()) {
                appendLine("--- Crash / WebView Log Tail ---")
                appendLine(crashTail)
            }
            appendLine("--- Server Log Tail ---")
            append(serverTail)
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("VSCodium Diagnostics", diagnostics))
        Toast.makeText(this, R.string.diagnostics_copied_toast, Toast.LENGTH_SHORT).show()
    }

    override fun onThemeColorChanged(cssColor: String) {
        val parsedColor = ThemeColorHelper.parseCssColor(cssColor) ?: return
        val isDark = !ThemeColorHelper.isLightColor(parsedColor)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            ThemeColorHelper.saveLastPageColor(this, parsedColor)
            window.decorView.setBackgroundColor(parsedColor)
            container?.setBackgroundColor(parsedColor)
            webView?.setBackgroundColor(parsedColor)
            touchAccessoryBar?.applyTheme(isDark)
            ThemeColorHelper.applyEdgeToEdgeBarContrast(this, parsedColor)
        }
    }

    override fun onSidebarDrawerStateChanged(isOpen: Boolean) {
        isSidebarDrawerOpen = isOpen
    }

    override fun onIdeDisabledExtensionsChanged(disabledBaseIdsLower: Set<String>) {
        if (!::instanceRecord.isInitialized) return
        val updated = InstanceStore.applyIdeDisabledExtensions(applicationContext, instanceRecord.id, disabledBaseIdsLower) ?: return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            instanceRecord = updated
            cachedPendingOverridesJson = WebViewConfigurator.buildPendingOverridesJson(updated.pendingEnablementOverrides)
            cachedTrustSettingsJson = ServerInstaller.buildTrustSettingsOverlay(updated).toString()
            lastAppliedExtensionsSignature = updated.effectiveManifest().map {
                Triple(ExtensionSyncManager.baseIdLower(it.id), it.version.trim(), it.enabled)
            }
            lastAppliedTrustSignature = updated.trustWorkspaceAutomatically to updated.settingsJson
            lifecycleScope.launch(Dispatchers.IO) {
                ServerInstaller.syncInstanceSettings(applicationContext, updated)
            }
        }
    }

    override fun onPendingEnablementSynced() {
        if (!::instanceRecord.isInitialized) return
        InstanceStore.markPendingEnablementSynced(applicationContext, instanceRecord.id)
        val updated = InstanceStore.findById(applicationContext, instanceRecord.id) ?: return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            instanceRecord = updated
            cachedPendingOverridesJson = WebViewConfigurator.buildPendingOverridesJson(updated.pendingEnablementOverrides)
        }
    }

    override fun getPendingEnablementOverridesJson(): String = cachedPendingOverridesJson

    override fun getTrustSettingsJson(): String = cachedTrustSettingsJson

    override fun onWorkbenchPageFinished(url: String) {
        crashGuard.reset()
        if (WebViewCrashGuard.isLoopbackUriString(url)) {
            webView?.let { wv ->
                wv.clearHistory()
                val id = if (::instanceRecord.isInitialized) instanceRecord.id else ""
                WebViewConfigurator.ensureMobileAssetsInjected(wv, sessionBridgeToken, id)
                wv.postDelayed({ WebViewConfigurator.logMobileUiProbe(wv) }, 750L)
            }
        }
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable && workbenchLoadStartedAtMs > 0L) {
            val elapsed = System.currentTimeMillis() - workbenchLoadStartedAtMs
            Log.i(TAG, "[Timing] workbench_page_finished_ms=$elapsed")
            workbenchLoadStartedAtMs = 0L
        }
    }

    override fun onMainFrameLoadError(errorCode: Int, description: String, failingUrl: String) {
        val logTail = serverService?.getLogTail(instanceRecord.id) ?: ""
        val portInfo = if (activePort > 0) " (port $activePort)" else ""
        showErrorPage(
            title = "Connection Error",
            message = "Could not connect to the VSCodium server$portInfo. Error: $description (Code $errorCode).",
            logTail = logTail
        )
    }

    private suspend fun handleServerState(state: ServerService.ServerState) {
        when (state) {
            is ServerService.ServerState.Ready -> {
                activePort = state.port
                activeToken = state.token
                withContext(Dispatchers.IO) {
                    serverService?.awaitPendingReconcile(instanceRecord.id)
                }
                val latestRecord = InstanceStore.findById(this, instanceRecord.id)
                    ?.also {
                        instanceRecord = it
                        cachedPendingOverridesJson = WebViewConfigurator.buildPendingOverridesJson(it.pendingEnablementOverrides)
                        cachedTrustSettingsJson = ServerInstaller.buildTrustSettingsOverlay(it).toString()
                        lastAppliedExtensionsSignature = it.effectiveManifest().map { ext ->
                            Triple(ExtensionSyncManager.baseIdLower(ext.id), ext.version.trim(), ext.enabled)
                        }
                        lastAppliedTrustSignature = it.trustWorkspaceAutomatically to it.settingsJson
                    }
                    ?: instanceRecord
                val ipcDir = InstanceStore.resolvePaths(this, latestRecord).ipcDir
                FolderPickerIpc.writeSessionEpoch(ipcDir, latestRecord.folderEpoch)
                val openTarget = latestRecord.resolveOpenTarget { reason -> Log.i(TAG, "[R1] $reason") }
                val targetUrl = buildWorkbenchUrl(
                    port = state.port,
                    token = state.token,
                    openTarget = openTarget
                )
                if (currentLoadedUrl != targetUrl) {
                    currentLoadedUrl = targetUrl
                    webView?.let { wv ->
                        installPortDocumentScripts(wv, state.port)
                        loadWorkbenchIntoWebView(targetUrl)
                    }
                }
            }
            is ServerService.ServerState.Error -> {
                currentLoadedUrl = null
                val logTail = serverService?.getLogTail(instanceRecord.id) ?: ""
                showErrorPage("Server Error", state.message, logTail)
            }
            is ServerService.ServerState.Starting -> {
                if (currentLoadedUrl == null) showLoadingPlaceholder(state.message)
            }
            is ServerService.ServerState.Installing -> {
                if (currentLoadedUrl == null) {
                    showLoadingPlaceholder(state.message, state.progressFraction, state.detail)
                }
            }
            is ServerService.ServerState.ReconcileError -> {
                if (currentLoadedUrl == null) {
                    showReconcileErrorPage(state)
                }
            }
            is ServerService.ServerState.Idle -> Unit
            ServerService.ServerState.Stopped -> {
                if (!exitActionInFlight && currentLoadedUrl != null) {
                    currentLoadedUrl = null
                    CrashLogger.log(
                        this,
                        "SERVER_STOPPED",
                        "Server unexpectedly entered Stopped state while workbench was open (instance=${instanceRecord.id})"
                    )
                    val combinedTail = buildCombinedDiagnosticTail()
                    showErrorPage(
                        title = "Server Stopped",
                        message = "The VSCodium backend server exited unexpectedly. Tap Retry Server to restart without losing your session.",
                        logTail = combinedTail
                    )
                }
            }
        }
    }

    private fun buildCombinedDiagnosticTail(): String {
        val serverTail = serverService?.getLogTail(instanceRecord.id, 25).orEmpty()
        val crashTail = CrashLogger.readTail(this, 25)
        return listOfNotNull(
            crashTail.takeIf { it.isNotBlank() }?.let { "--- App / WebView Log ---\n$it" },
            serverTail.takeIf { it.isNotBlank() }?.let { "--- Server Log ---\n$it" }
        ).joinToString("\n\n")
    }

    private fun bindAndStartServerService() {
        val startIntent = ServerService.startIntent(this, instanceRecord.id)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(startIntent)
            } else {
                startService(startIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service", e)
        }
        bindService(startIntent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams
    ): Boolean {
        this.filePathCallback?.onReceiveValue(null)
        this.filePathCallback = filePathCallback
        return try {
            val mimeTypes = fileChooserParams.acceptTypes
                ?.filter { it.isNotBlank() }
                ?.toTypedArray()
                ?: arrayOf("*/*")
            filePickerLauncher.launch(mimeTypes)
            true
        } catch (e: Exception) {
            this.filePathCallback?.onReceiveValue(null)
            this.filePathCallback = null
            false
        }
    }

    override fun onRequestImportFiles() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            try {
                awaitingImportPicker = true
                importFilesLauncher.launch(arrayOf("*/*"))
            } catch (e: Exception) {
                awaitingImportPicker = false
                Log.e(TAG, "Failed to launch file import picker", e)
                Toast.makeText(this, "Unable to open file picker", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onRequestImportFolder() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            try {
                awaitingImportPicker = true
                importFolderLauncher.launch(AllFilesAccessHelper.buildInitialDocumentsTreeUri())
            } catch (e: Exception) {
                awaitingImportPicker = false
                Log.e(TAG, "Failed to launch folder import picker", e)
                Toast.makeText(this, "Unable to open folder picker", Toast.LENGTH_SHORT).show()
            }
        }
    }

    internal fun resolveActiveImportTargetDir(): File {
        val ipcDir = InstanceStore.resolvePaths(this, instanceRecord).ipcDir
        val report = FolderPickerIpc.readActiveFolderReport(ipcDir)
        val active = report?.folder
        val candidatePath: String? = when (active?.kind) {
            ActiveFolder.Kind.FOLDER -> active.path
            ActiveFolder.Kind.WORKSPACE_FILE -> File(active.path).parent
            null -> {
                val target = instanceRecord.resolveOpenTarget()
                when (target?.kind) {
                    ActiveFolder.Kind.FOLDER -> target.path
                    ActiveFolder.Kind.WORKSPACE_FILE -> File(target.path).parent
                    null -> null
                }
            }
        }
        if (!candidatePath.isNullOrBlank()) {
            val dir = File(candidatePath)
            if (dir.exists() && dir.isDirectory && dir.canWrite()) {
                return dir.canonicalFile
            }
        }
        return File(filesDir, "workspace").apply { mkdirs() }.canonicalFile
    }

    private fun queryDisplayName(uri: Uri, fallbackPrefix: String = "imported"): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return sanitizeImportSegment(name, fallbackPrefix)
                    }
                }
            }
        } catch (_: Exception) {}
        val tail = uri.lastPathSegment?.substringAfterLast('/')
        return sanitizeImportSegment(tail, "${fallbackPrefix}_${System.currentTimeMillis()}")
    }

    private fun importFileUrisToWorkspace(uris: List<Uri>) {
        lifecycleScope.launch(Dispatchers.IO) {
            var importedCount = 0
            val targetRoot = resolveActiveImportTargetDir()
            for (uri in uris) {
                try {
                    val cleanName = queryDisplayName(uri, "imported_file")
                    val destFile = resolveContainedImportDestination(targetRoot, listOf(cleanName))
                    destFile.parentFile?.mkdirs()
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(destFile).use { output ->
                            input.copyTo(output)
                        }
                    } ?: continue
                    importedCount++
                } catch (e: Exception) {
                    Log.w(TAG, "Failed importing URI $uri: ${e.message}")
                }
            }
            withContext(Dispatchers.Main) {
                val msg = if (importedCount > 0) {
                    "Imported $importedCount file(s) to ${targetRoot.name}"
                } else {
                    "No files were imported"
                }
                Toast.makeText(this@InstanceActivity, msg, Toast.LENGTH_SHORT).show()
                webView?.evaluateJavascript(
                    "window.__vscodiumSyncMobileUi && window.__vscodiumSyncMobileUi();",
                    null
                )
            }
        }
    }

    private fun importFolderTreeToWorkspace(treeUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            var importedCount = 0
            val targetRoot = resolveActiveImportTargetDir()
            try {
                val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
                var rootFolderName = "imported_folder"
                contentResolver.query(
                    rootDocUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val raw = cursor.getString(0)
                        if (!raw.isNullOrBlank()) {
                            rootFolderName = sanitizeImportSegment(raw, rootFolderName)
                        }
                    }
                }
                val folderDest = resolveContainedImportDestination(targetRoot, listOf(rootFolderName))
                folderDest.mkdirs()

                val queue = ArrayDeque<Pair<String, List<String>>>()
                queue.addLast(treeDocId to listOf(rootFolderName))
                val maxFiles = 2000
                val maxDepth = 16

                while (queue.isNotEmpty() && importedCount < maxFiles) {
                    val (docId, relSegments) = queue.removeFirst()
                    if (relSegments.size > maxDepth) continue
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                    contentResolver.query(
                        childrenUri,
                        arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE
                        ),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        while (cursor.moveToNext() && importedCount < maxFiles) {
                            if (idIdx < 0 || nameIdx < 0) continue
                            val childDocId = cursor.getString(idIdx) ?: continue
                            val childName = sanitizeImportSegment(cursor.getString(nameIdx))
                            val childMime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                            val nextSegments = relSegments + childName
                            val dest = resolveContainedImportDestination(targetRoot, nextSegments)
                            if (childMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                dest.mkdirs()
                                queue.addLast(childDocId to nextSegments)
                            } else {
                                dest.parentFile?.mkdirs()
                                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                                contentResolver.openInputStream(docUri)?.use { input ->
                                    FileOutputStream(dest).use { output ->
                                        input.copyTo(output)
                                    }
                                } ?: continue
                                importedCount++
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed importing folder tree $treeUri: ${e.message}")
            }
            withContext(Dispatchers.Main) {
                val msg = if (importedCount > 0) {
                    "Imported $importedCount file(s) to ${targetRoot.name}"
                } else {
                    "No files were imported from folder"
                }
                Toast.makeText(this@InstanceActivity, msg, Toast.LENGTH_SHORT).show()
                webView?.evaluateJavascript(
                    "window.__vscodiumSyncMobileUi && window.__vscodiumSyncMobileUi();",
                    null
                )
            }
        }
    }

    private fun copyUriToCache(uri: Uri): Uri {
        val inputStream = contentResolver.openInputStream(uri) ?: return uri
        val cleanName = queryDisplayName(uri, "upload")
        val batchDir = File(cacheDir, "uploads/${System.currentTimeMillis()}").apply { mkdirs() }
        val cacheFile = File(batchDir, cleanName)
        inputStream.use { input -> FileOutputStream(cacheFile).use { output -> input.copyTo(output) } }
        return Uri.fromFile(cacheFile)
    }

    override fun onRenderProcessGone(didCrash: Boolean, rendererPriorityAtExit: Int?) {
        if (isFinishing || isDestroyed) return
        CrashLogger.log(
            this,
            "RENDERER_GONE",
            "Recovering WebView in InstanceActivity didCrash=$didCrash priority=$rendererPriorityAtExit instance=${instanceRecord.id}"
        )
        val shouldReload = crashGuard.recordCrashAndShouldAutoReload(System.currentTimeMillis())
        val reloadUrl = currentLoadedUrl
        currentLoadedUrl = null
        bridgesInstalledForPort = 0
        isShowingLoadingHtml = false
        keyInjector.resetFocusState()
        teardownWebViewSafely()
        setupWebView()

        if (!shouldReload) {
            showErrorPage(
                title = "Editor Renderer Crashed",
                message = "The Android WebView renderer stopped multiple times in a row (often due to low memory). Close heavy tabs or tap Retry Server to recover.",
                logTail = buildCombinedDiagnosticTail()
            )
            return
        }
        if (!reloadUrl.isNullOrBlank()) {
            currentLoadedUrl = reloadUrl
            loadWorkbenchIntoWebView(reloadUrl)
        } else {
            val state = serverService?.getState(instanceRecord.id)
            if (state is ServerService.ServerState.Ready) {
                val targetUrl = buildWorkbenchUrl(
                    port = state.port,
                    token = state.token,
                    openTarget = instanceRecord.resolveOpenTarget()
                )
                currentLoadedUrl = targetUrl
                webView?.let { wv ->
                    installPortDocumentScripts(wv, state.port)
                    loadWorkbenchIntoWebView(targetUrl)
                }
            } else {
                onRetryServer()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        folderPickerIpc?.stop()
        folderPickerIpc = null
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        webView?.destroy()
        webView = null
        exitPromptView = null
    }

    private fun generateBridgeToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ExitPromptModalSheet(
    instanceName: String,
    actionInFlight: Boolean,
    onStay: () -> Unit,
    onLeave: () -> Unit,
    onStopInstance: () -> Unit
) {
    val colors = HubTokens.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val stayFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        try {
            stayFocusRequester.requestFocus()
        } catch (_: Exception) {}
    }

    ModalBottomSheet(
        onDismissRequest = { if (!actionInFlight) onStay() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        containerColor = colors.surface,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        scrimColor = Color.Black.copy(alpha = 0.5f),
        dragHandle = null
    ) {
        Surface(
            color = colors.surface,
            contentColor = colors.text,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("exit_prompt_sheet")
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(thickness = 1.dp, color = colors.outline)
                Column(
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .align(Alignment.CenterHorizontally)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.exit_prompt_title, instanceName),
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.text,
                        modifier = Modifier.testTag("exit_prompt_title")
                    )
                    Text(
                        text = stringResource(R.string.exit_prompt_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.secondaryText,
                        modifier = Modifier.testTag("exit_prompt_message")
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics(mergeDescendants = false) {},
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            onClick = onStopInstance,
                            enabled = !actionInFlight,
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("exit_prompt_stop_button")
                        ) {
                            Text(
                                text = stringResource(R.string.exit_prompt_stop),
                                color = colors.danger
                            )
                        }
                        FilledTonalButton(
                            onClick = onStay,
                            enabled = !actionInFlight,
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.tonalContainer,
                                contentColor = colors.text
                            ),
                            modifier = Modifier
                                .focusRequester(stayFocusRequester)
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("exit_prompt_stay_button")
                        ) {
                            Text(stringResource(R.string.exit_prompt_stay))
                        }
                        Button(
                            onClick = onLeave,
                            enabled = !actionInFlight,
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent
                            ),
                            elevation = ButtonDefaults.buttonElevation(
                                defaultElevation = 0.dp,
                                pressedElevation = 0.dp,
                                focusedElevation = 0.dp,
                                hoveredElevation = 0.dp
                            ),
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("exit_prompt_leave_button")
                        ) {
                            Text(stringResource(R.string.exit_prompt_leave))
                        }
                    }
                }
            }
        }
    }
}
