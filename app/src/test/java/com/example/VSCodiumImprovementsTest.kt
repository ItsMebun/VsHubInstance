package com.example

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VSCodiumImprovementsTest {

    @Test
    fun testRetryPolicyClassificationAndBackoffBounds() {
        assertEquals(
            ServerRetryPolicy.FailureKind.PERMANENT,
            ServerRetryPolicy.classifyFailure(exitCode = 127, stderrTail = "")
        )
        assertEquals(
            ServerRetryPolicy.FailureKind.PERMANENT,
            ServerRetryPolicy.classifyFailure(exitCode = 1, stderrTail = "SyntaxError: unexpected token")
        )
        assertEquals(
            ServerRetryPolicy.FailureKind.PERMANENT,
            ServerRetryPolicy.classifyFailure(exitCode = 0, stderrTail = "", serverMainExists = false)
        )
        assertEquals(
            ServerRetryPolicy.FailureKind.PERMANENT,
            ServerRetryPolicy.classifyFailure(exitCode = 0, stderrTail = "", nodeExecutableValid = false)
        )
        assertEquals(
            ServerRetryPolicy.FailureKind.PERMANENT,
            ServerRetryPolicy.classifyFailure(
                exitCode = 1,
                stderrTail = "CANNOT LINK EXECUTABLE \"libnode.so\": library \"libz.so.1\" not found: needed by main executable"
            )
        )
        assertEquals(
            ServerRetryPolicy.FailureKind.TRANSIENT,
            ServerRetryPolicy.classifyFailure(exitCode = 137, stderrTail = "Killed")
        )

        // Attempt 1 base 800ms with [0.75, 1.25] jitter -> [600, 1000]
        assertEquals(600L, ServerRetryPolicy.computeBackoffMs(1, 0.0))
        assertEquals(1000L, ServerRetryPolicy.computeBackoffMs(1, 1.0))

        // Attempt 6 capped at MAX_BACKOFF_MS (10_000)
        assertTrue(ServerRetryPolicy.computeBackoffMs(6, 1.0) <= ServerRetryPolicy.MAX_BACKOFF_MS)
        assertTrue(ServerRetryPolicy.computeBackoffMs(6, 0.0) >= 250L)

        // Healthy uptime reset threshold (>= 60_000 ms)
        assertFalse(ServerRetryPolicy.shouldResetCrashCounter(10_000L, 69_999L))
        assertTrue(ServerRetryPolicy.shouldResetCrashCounter(10_000L, 70_000L))
        assertFalse(ServerRetryPolicy.shouldResetCrashCounter(0L, 90_000L))
    }

    @Test
    fun testWebViewCrashGuardCircuitBreakerAndResumeActions() {
        val guard = WebViewCrashGuard(maxCrashesInWindow = 3, crashWindowMs = 60_000L)

        // 1st and 2nd crash within window allow auto-reload; 3rd trips circuit breaker
        assertTrue(guard.recordCrashAndShouldAutoReload(1_000L))
        assertTrue(guard.recordCrashAndShouldAutoReload(20_000L))
        assertFalse(guard.recordCrashAndShouldAutoReload(40_000L))

        // Old timestamps expire once past window
        guard.reset()
        assertTrue(guard.recordCrashAndShouldAutoReload(1_000L))
        assertTrue(guard.recordCrashAndShouldAutoReload(2_000L))
        assertTrue(guard.recordCrashAndShouldAutoReload(70_000L)) // old ones expired

        // Resume action decisions
        assertEquals(
            WebViewCrashGuard.ResumeAction.NONE,
            WebViewCrashGuard.decideResumeAction(30_000L, hasLoadedWorkbench = true, hasPendingExternalFlow = false)
        )
        assertEquals(
            WebViewCrashGuard.ResumeAction.NONE,
            WebViewCrashGuard.decideResumeAction(400_000L, hasLoadedWorkbench = true, hasPendingExternalFlow = true)
        )
        assertEquals(
            WebViewCrashGuard.ResumeAction.PROBE_SERVER,
            WebViewCrashGuard.decideResumeAction(120_000L, hasLoadedWorkbench = true, hasPendingExternalFlow = false)
        )
        assertEquals(
            WebViewCrashGuard.ResumeAction.RELOAD_WORKBENCH,
            WebViewCrashGuard.decideResumeAction(350_000L, hasLoadedWorkbench = true, hasPendingExternalFlow = false)
        )

        // Strict loopback URI check rejects query-string spoofing
        assertTrue(WebViewCrashGuard.isLoopbackUriString("http://127.0.0.1:8080/?tkn=abc"))
        assertTrue(WebViewCrashGuard.isLoopbackUriString("http://localhost:3000/"))
        assertFalse(WebViewCrashGuard.isLoopbackUriString("https://evil.example/?host=127.0.0.1"))
    }

    @Test
    fun testWebViewVersionGuardParsing() {
        assertEquals(124, WebViewVersionGuard.parseMajorVersion("124.0.6367.82"))
        assertEquals(131, WebViewVersionGuard.parseMajorVersion("131.0.6778.39"))
        assertNull(WebViewVersionGuard.parseMajorVersion(null))

        assertTrue(WebViewVersionGuard.isOutdated("124.0.6367.82"))
        assertFalse(WebViewVersionGuard.isOutdated("125.0.0.0"))
        assertFalse(WebViewVersionGuard.isOutdated("132.0.1"))

        assertTrue(WebViewVersionGuard.shouldShowWarningOncePerVersion("120.0.1", null))
        assertFalse(WebViewVersionGuard.shouldShowWarningOncePerVersion("120.0.1", "120.0.1"))
        assertTrue(WebViewVersionGuard.shouldShowWarningOncePerVersion("122.0.1", "120.0.1"))
        assertFalse(WebViewVersionGuard.shouldShowWarningOncePerVersion("128.0.0", null))
    }

    @Test
    fun testThemeColorHelperLuminanceParsingAndUpgradeCache() {
        assertEquals(Color.parseColor("#ff181a1f"), ThemeColorHelper.parseCssColor("#181A1F"))
        assertEquals(Color.parseColor("#ffffffff"), ThemeColorHelper.parseCssColor("#fff"))
        assertEquals(Color.rgb(30, 40, 50), ThemeColorHelper.parseCssColor("rgb(30, 40, 50)"))
        assertNull(ThemeColorHelper.parseCssColor("not-a-color"))
        assertNull(ThemeColorHelper.parseCssColor("#GGGGGG"))

        assertFalse(ThemeColorHelper.isLightColor(Color.parseColor("#181A1F")))
        assertTrue(ThemeColorHelper.isLightColor(Color.parseColor("#FFFFFF")))

        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(ThemeColorHelper.saveLastPageColor(context, Color.parseColor("#FFFFFF")))
        assertEquals(Color.parseColor("#FFFFFF"), ThemeColorHelper.getLastPageColor(context))
        assertFalse(ThemeColorHelper.saveLastPageColor(context, Color.parseColor("#FFFFFF")))
        ThemeColorHelper.saveLastPageColor(context, ThemeColorHelper.DEFAULT_DARK_BG)

        val wv = WebView(context)
        assertTrue(ThemeColorHelper.clearCacheIfAppUpgraded(context, wv, "1.0:1"))
        assertFalse(ThemeColorHelper.clearCacheIfAppUpgraded(context, wv, "1.0:1"))
        assertTrue(ThemeColorHelper.clearCacheIfAppUpgraded(context, wv, "1.1:2"))
    }

    @Test
    fun testWebKeyInjectorAuthAndModifierLatch() {
        var clearedCount = 0
        var lastFocused: Boolean? = null
        val injector = WebKeyInjector(
            bridgeToken = "bridge-secret-123",
            onModifiersClearedFromPage = { clearedCount++ },
            onEditableFocusChanged = { lastFocused = it }
        )

        assertFalse(injector.modifierState.anyActive)
        val afterCtrl = injector.toggleModifier("ctrl")
        assertTrue(afterCtrl.ctrl)
        assertFalse(afterCtrl.alt)

        val afterAlt = injector.toggleModifier("alt")
        assertTrue(afterAlt.ctrl && afterAlt.alt)

        // Unauthorized token must not clear modifiers or update focus state
        injector.clearLatchedModifiers("wrong-token")
        assertTrue(injector.modifierState.ctrl)
        assertEquals(0, clearedCount)
        injector.onEditableFocusChanged("wrong-token", true)
        assertFalse(injector.isEditableOrTerminalFocused)
        assertNull(lastFocused)

        // Authorized token clears modifiers and notifies UI
        injector.clearLatchedModifiers("bridge-secret-123")
        assertFalse(injector.modifierState.anyActive)
        assertEquals(1, clearedCount)

        // Authorized focus bridge updates editable focus state
        injector.onEditableFocusChanged("bridge-secret-123", true)
        assertTrue(injector.isEditableOrTerminalFocused)
        assertEquals(true, lastFocused)
        injector.onEditableFocusChanged("bridge-secret-123", false)
        assertFalse(injector.isEditableOrTerminalFocused)
        assertEquals(false, lastFocused)

        assertEquals(27, WebKeyInjector.mapKeyCode("Escape"))
        assertEquals(33, WebKeyInjector.mapKeyCode("PageUp"))
        assertEquals(34, WebKeyInjector.mapKeyCode("PageDown"))
        assertEquals("BracketLeft", WebKeyInjector.mapDomCode("{"))
        assertEquals("Backquote", WebKeyInjector.mapDomCode("`"))
        assertEquals("KeyP", WebKeyInjector.mapDomCode("p"))

        // Fixed chords dispatch their own modifiers without consuming user sticky latches
        injector.toggleModifier("alt")
        val cmdPalette = WebKeyInjector.KeySpec(
            id = "cmd_palette",
            label = "Cmd",
            contentDescription = "Command Palette",
            key = "P",
            fixedCtrl = true,
            fixedShift = true,
            toWorkbench = true
        )
        val resolvedCmd = injector.resolveDispatch(cmdPalette)
        assertTrue(resolvedCmd.ctrl)
        assertFalse(resolvedCmd.alt)
        assertTrue(resolvedCmd.shift)
        assertFalse(resolvedCmd.shouldConsumeLatchedModifiers)
        injector.dispatchKeyToWebView(null, cmdPalette)
        assertTrue("Fixed chord must leave sticky Alt latch untouched", injector.modifierState.alt)
    }

    @Test
    fun testTouchAccessoryBarMinimumTargetsTagsAndGating() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bar = TouchAccessoryBar(
            context = context,
            onKeyClick = {},
            onCollapsedChanged = {}
        )
        assertEquals("touch_accessory_bar", bar.tag)
        assertEquals(View.GONE, bar.visibility)

        val density = context.resources.displayMetrics.density
        val minPx = (48f * density).toInt()

        // Verify all interactive child views across single scrollable strip + collapse/restore meet 48dp touch targets & semantics
        fun collectInteractive(group: ViewGroup, out: MutableList<View>) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child.isClickable) out.add(child)
                if (child is ViewGroup) collectInteractive(child, out)
            }
        }
        val buttons = mutableListOf<View>()
        collectInteractive(bar, buttons)
        val expectedMinCount = TouchAccessoryBar.ALL_KEYS.size + 2 // collapse + restore
        assertEquals(expectedMinCount, buttons.size)
        for (btn in buttons) {
            assertTrue("Button ${btn.tag} minWidth >= 48dp", btn.minimumWidth >= minPx)
            assertTrue("Button ${btn.tag} minHeight >= 48dp", btn.minimumHeight >= minPx)
            assertNotNull("Button ${btn.tag} must have non-null contentDescription", btn.contentDescription)
        }

        val tightPx = (140f * density).toInt()
        val roomyPx = (320f * density).toInt()

        // Height guard suppresses bar on cramped landscape + IME screens (<160dp left)
        bar.updateVisibility(
            imeVisible = true,
            editableFocused = true,
            hardwareKeyboardAttached = false,
            availableContentHeightPx = tightPx
        )
        assertEquals(View.GONE, bar.visibility)

        // Requires editable/terminal focus even when IME is visible
        bar.updateVisibility(
            imeVisible = true,
            editableFocused = false,
            hardwareKeyboardAttached = false,
            availableContentHeightPx = roomyPx
        )
        assertEquals(View.GONE, bar.visibility)

        // Suppressed when hardware keyboard is attached
        bar.updateVisibility(
            imeVisible = true,
            editableFocused = true,
            hardwareKeyboardAttached = true,
            availableContentHeightPx = roomyPx
        )
        assertEquals(View.GONE, bar.visibility)

        // Plenty of room + IME + editable focus + no hardware keyboard shows bar cleanly
        bar.updateVisibility(
            imeVisible = true,
            editableFocused = true,
            hardwareKeyboardAttached = false,
            availableContentHeightPx = roomyPx
        )
        assertEquals(View.VISIBLE, bar.visibility)
        assertEquals(View.VISIBLE, bar.primaryDockRow.visibility)

        // Closing IME hides bar
        bar.updateVisibility(
            imeVisible = false,
            editableFocused = true,
            hardwareKeyboardAttached = false,
            availableContentHeightPx = roomyPx
        )
        assertEquals(View.GONE, bar.visibility)
    }

    @Test
    fun testWebViewConfiguratorDiagnosticSchemeAndStrictLoopbackErrors() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)

        var diagCopied = false
        var errorCalled = false

        WebViewConfigurator.configure(
            webView = webView,
            fileChooserHandler = null,
            renderProcessGoneHandler = null,
            diagnosticCopyHandler = object : WebViewConfigurator.DiagnosticCopyHandler {
                override fun onCopyDiagnostics() {
                    diagCopied = true
                }
            },
            errorHandler = object : WebViewConfigurator.ErrorHandler {
                override fun onMainFrameLoadError(errorCode: Int, description: String, failingUrl: String) {
                    errorCalled = true
                }
            }
        )

        val client = webView.webViewClient
        val diagReq = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse("vscodium://copy_diagnostics")
            override fun isForMainFrame(): Boolean = true
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = false
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): Map<String, String>? = null
        }
        assertTrue(client.shouldOverrideUrlLoading(webView, diagReq))
        assertTrue(diagCopied)

        // Spoofed external URL with 127.0.0.1 in query must not trigger local server error page
        @Suppress("DEPRECATION")
        client.onReceivedError(webView, -2, "ERR_FAILED", "https://external.example/?next=http://127.0.0.1:8080")
        assertFalse(errorCalled)
    }

    @Test
    fun testNetworkDnsPreloadDeployedAndServerServiceStop() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ServerInstaller.ensureInstalled(context)
        val dnsPreloadFile = File(context.filesDir, "preload-network-dns.js")
        assertTrue("preload-network-dns.js must be deployed to filesDir", dnsPreloadFile.exists())
        val dnsJs = dnsPreloadFile.readText()
        assertTrue(dnsJs.contains("ipv4first"))
        assertTrue(dnsJs.contains("setDefaultAutoSelectFamilyAttemptTimeout"))
        assertTrue(dnsJs.contains("keepAlive = true"))

        val controller = Robolectric.buildService(ServerService::class.java).create()
        val service = controller.get()
        service.onStartCommand(ServerService.stopIntent(context), 0, 1)
        assertEquals(ServerService.ServerState.Stopped, service.serverState.value)
        controller.destroy()
    }

    @Test
    fun testTouchAccessoryBarGroupedLayoutArrowRepeatAndAllSymbols() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pressedKeys = mutableListOf<String>()
        var collapsedCallback: Boolean? = null
        val bar = TouchAccessoryBar(
            context = context,
            onKeyClick = { pressedKeys.add(it.id) },
            onCollapsedChanged = { collapsedCallback = it }
        )

        // Verify single grouped horizontal strip has 3 group separators between 4 groups
        var stripSeparators = 0
        for (i in 0 until bar.groupedStripRow.childCount) {
            if (bar.groupedStripRow.getChildAt(i).tag == "key_group_separator") {
                stripSeparators++
            }
        }
        assertEquals(3, stripSeparators)

        // Verify all 23 bash/code symbols are present
        val expectedSymbols = listOf(
            "/", "-", "_", "|", "~", "`", "$", "&", "*", "\"", "'",
            "<", ">", "[", "]", "{", "}", "(", ")", "\\", ";", "=", ":"
        )
        assertEquals(23, TouchAccessoryBar.GROUP_SYMBOLS.size)
        assertEquals(expectedSymbols, TouchAccessoryBar.GROUP_SYMBOLS.map { it.key })

        // Verify navigation and arrow groups
        assertEquals(listOf("esc", "tab", "ctrl", "alt", "shift"), TouchAccessoryBar.GROUP_CONTROL_MODIFIERS.map { it.id })
        assertEquals(listOf("left", "down", "up", "right"), TouchAccessoryBar.GROUP_ARROWS.map { it.id })
        assertEquals(listOf("home", "end", "pgup", "pgdn"), TouchAccessoryBar.GROUP_NAVIGATION.map { it.id })
        assertEquals(setOf("left", "down", "up", "right"), TouchAccessoryBar.REPEATABLE_KEY_IDS)
        assertEquals(400L, TouchAccessoryBar.REPEAT_INITIAL_DELAY_MS)
        assertEquals(60L, TouchAccessoryBar.REPEAT_INTERVAL_MS)

        // Clicking collapse hides dock and reveals restore chip; clicking restore expands back
        bar.collapseButton.performClick()
        assertEquals(true, collapsedCallback)
        assertTrue(bar.isCollapsedByUser)
        assertEquals(View.GONE, bar.primaryDockRow.visibility)
        assertEquals(View.VISIBLE, bar.restoreButton.visibility)

        bar.restoreButton.performClick()
        assertEquals(false, collapsedCallback)
        assertFalse(bar.isCollapsedByUser)
        assertEquals(View.VISIBLE, bar.primaryDockRow.visibility)

        bar.findViewWithTag<android.widget.TextView>("key_asterisk").performClick()
        assertEquals(listOf("asterisk"), pressedKeys)
    }

    @Test
    fun testServerInstallerStorageCheckWordWrapAndEscapeKeyGuard() {
        assertFalse(ServerInstaller.hasEnoughStorageForInstall(ServerInstaller.MIN_INSTALL_FREE_BYTES - 1L))
        assertTrue(ServerInstaller.hasEnoughStorageForInstall(ServerInstaller.MIN_INSTALL_FREE_BYTES))

        val tempRoot = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "wordwrap-test-${System.nanoTime()}").apply {
            mkdirs()
        }
        try {
            val userDataDir = File(tempRoot, "user-data").apply { mkdirs() }
            val serverDataDir = File(tempRoot, "server-data").apply { mkdirs() }
            ServerInstaller.seedDefaultSettingsIfNeeded(serverDataDir, userDataDir)

            val userSettings = File(userDataDir, "User/settings.json")
            assertEquals("on", org.json.JSONObject(userSettings.readText()).optString("editor.wordWrap"))

            // Explicit user override ("off") must not be clobbered on subsequent runs
            val modified = org.json.JSONObject(userSettings.readText()).apply {
                put("editor.wordWrap", "off")
            }
            userSettings.writeText(modified.toString(2))
            ServerInstaller.seedDefaultSettingsIfNeeded(serverDataDir, userDataDir)
            assertEquals("off", org.json.JSONObject(userSettings.readText()).optString("editor.wordWrap"))
        } finally {
            tempRoot.deleteRecursively()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)
        WebViewConfigurator.configure(webView, null, null)
        webView.webViewClient.onUnhandledKeyEvent(
            webView,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ESCAPE)
        )
    }

    @Test
    fun testPlatformShimForkPatchAndPtySymlinkReplacement() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ServerInstaller.ensureInstalled(context)

        val shimFile = File(context.filesDir, "preload-platform-shim.js")
        assertTrue(shimFile.exists())
        val shimJs = shimFile.readText()
        assertTrue("Platform shim must hook child_process.fork", shimJs.contains("patchedFork"))
        assertTrue("Platform shim must inject --require for forked children", shimJs.contains("hasShimRequire"))
        assertTrue("Platform shim must map missing /bin/sh to /system/bin/sh", shimJs.contains("/system/bin/sh"))

        val tempRoot = File(context.cacheDir, "pty-symlink-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val nativeDir = File(tempRoot, "native").apply { mkdirs() }
            val fakeLibPty = File(nativeDir, "libpty.so").apply { writeText("ELF_BIONIC_PTY") }
            val serverDir = File(tempRoot, "server").apply { mkdirs() }
            val oldGlibcPty = File(serverDir, "node_modules/node-pty/build/Release/pty.node").apply {
                parentFile?.mkdirs()
                writeText("OLD_GLIBC_PTY")
            }

            context.applicationInfo.nativeLibraryDir = nativeDir.absolutePath
            ServerInstaller.ensureNativeBinarySymlinks(context, serverDir)

            assertTrue("pty.node must be replaced by symbolic link to libpty.so", java.nio.file.Files.isSymbolicLink(oldGlibcPty.toPath()))
            assertEquals(fakeLibPty.canonicalPath, oldGlibcPty.canonicalPath)

            val prebuildLinux = File(serverDir, "node_modules/node-pty/prebuilds/linux-arm64/pty.node")
            assertTrue("prebuilds/linux-arm64/pty.node must also link to libpty.so", java.nio.file.Files.isSymbolicLink(prebuildLinux.toPath()))
            assertEquals(fakeLibPty.canonicalPath, prebuildLinux.canonicalPath)
        } finally {
            tempRoot.deleteRecursively()
        }

        assertTrue("Platform shim must declare WorkerAsChildProcess for Pty Host", shimJs.contains("WorkerAsChildProcess"))
        assertTrue("Platform shim must route Pty Host to Worker", shimJs.contains("isPtyHostLaunch"))
        assertTrue("Platform shim must support VSCODIUM_PTY_SO direct dlopen", shimJs.contains("VSCODIUM_PTY_SO"))
        assertTrue("Platform shim must isolate Worker env instead of leaking stripped NODE_OPTIONS", shimJs.contains("buildWorkerEnv"))
        assertTrue("Platform shim must sanitize disallowed Worker execArgv flags", shimJs.contains("sanitizeWorkerExecArgv"))
        assertTrue("Platform shim must cache loaded libpty.so exports per Worker isolate", shimJs.contains("cachedPtyExports"))
        assertTrue("Platform shim must probe LD_LIBRARY_PATH for libpty.so", shimJs.contains("findPtySoPath"))
    }

    @Test
    fun testSettingsModalPortraitUpwardFullscreenLandscapeAndWrappingRules() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val script = WebViewConfigurator.buildResponsiveDocumentStartScript(context)

        // Single-source CSS & JS from assets/shim/ must be embedded cleanly
        assertTrue(script.contains("vscodium-mobile-css"))
        assertTrue(script.contains(".part.titlebar"))
        assertTrue(script.contains(".extension-editor"))

        // Fallback modal safety containment when user manually switches useModal back to "some"
        assertTrue(script.contains(".monaco-modal-editor-block .modal-editor-resizable"))
        assertTrue(script.contains("max-width: calc(100vw - 12px)"))
        assertTrue(script.contains("max-height: calc(100vh - 24px)"))

        // Never override Monaco virtualized list row heights with height: auto or use MutationObserver in responsive JS
        assertFalse(
            "Must not force height: auto on virtualized .monaco-list-row elements",
            script.contains("height: auto !important; min-height")
        )
        assertFalse(
            "Responsive mobile helper JS must stay event-driven without MutationObserver",
            script.contains("new MutationObserver")
        )

        // Bool setting description uses actual ancestor class .setting-item-bool & portrait hides ToC cleanly
        assertTrue(script.contains(".settings-editor .setting-item-bool .setting-item-description"))
        assertTrue("Must hide SplitView ToC via .settings-toc-container selector", script.contains(".settings-toc-container"))
    }

    @Test
    fun testTerminalInteractiveProfileAndShellIntegrationDisabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = File(context.cacheDir, "terminal-settings-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val userDataDir = File(tempRoot, "user-data").apply { mkdirs() }
            val serverDataDir = File(tempRoot, "server-data").apply { mkdirs() }
            ServerInstaller.seedDefaultSettingsIfNeeded(serverDataDir, userDataDir)

            val userSettings = File(userDataDir, "User/settings.json")
            assertTrue("User settings.json must exist", userSettings.exists())
            val json = org.json.JSONObject(userSettings.readText())

            assertEquals("sh", json.optString("terminal.integrated.defaultProfile.linux"))
            assertFalse("Shell integration must be disabled for /system/bin/sh compatibility", json.optBoolean("terminal.integrated.shellIntegration.enabled", true))
            assertFalse("Sticky scroll must be disabled in terminal", json.optBoolean("terminal.integrated.stickyScroll.enabled", true))

            val profiles = json.optJSONObject("terminal.integrated.profiles.linux")
            assertNotNull("Terminal profiles must be configured", profiles)
            val shProfile = profiles!!.optJSONObject("sh")
            assertNotNull("sh profile must be configured", shProfile)
            assertEquals("/system/bin/sh", shProfile!!.optString("path"))
            val args = shProfile.optJSONArray("args")
            assertNotNull("sh profile args must not be null", args)
            assertEquals(1, args!!.length())
            assertEquals("-i", args.optString(0))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testFolderPickerIpcDialogModeAndBackwardCompatibility() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempIpcDir = File(context.cacheDir, "ipc-mode-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val ipc = FolderPickerIpc(tempIpcDir) {}

            // Dialog mode response carries mode="dialog", defaultPath, and null path
            ipc.sendResponse(
                requestId = "req_1",
                resolvedPath = null,
                mode = FolderPickerIpc.MODE_DIALOG,
                defaultPath = "/storage/emulated/0"
            )
            val resFile = File(tempIpcDir, "pick-folder.res")
            assertTrue(resFile.exists())
            val dialogJson = org.json.JSONObject(resFile.readText())
            assertEquals("req_1", dialogJson.getString("id"))
            assertTrue(dialogJson.isNull("path"))
            assertEquals("dialog", dialogJson.getString("mode"))
            assertEquals("/storage/emulated/0", dialogJson.getString("defaultPath"))

            // Backward-compatible 2-arg signature still writes { id, path } without mode
            ipc.sendResponse("req_2", "/storage/emulated/0/Documents/proj")
            val safJson = org.json.JSONObject(resFile.readText())
            assertEquals("req_2", safJson.getString("id"))
            assertEquals("/storage/emulated/0/Documents/proj", safJson.getString("path"))
            assertFalse(safJson.has("mode"))
        } finally {
            tempIpcDir.deleteRecursively()
        }
    }

    private fun drainStartedActivities(shadowActivity: org.robolectric.shadows.ShadowActivity): List<Intent> {
        val result = mutableListOf<Intent>()
        while (true) {
            val next = shadowActivity.nextStartedActivity ?: break
            result.add(next)
        }
        return result
    }

    @Test
    fun testColdStartAllFilesAccessAskedOncePerProcessAndFallbacks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = false
        AllFilesAccessHelper.externalStorageManagerOverride = { false }
        val controller = Robolectric.buildActivity(HubActivity::class.java).create()
        val activity = controller.get()

        try {
            // Cold start on HubActivity should mark the process flag and launch per-app All files Settings
            assertTrue(AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess)
            val shadowActivity = Shadows.shadowOf(activity)
            val createIntents = drainStartedActivities(shadowActivity)
            val allFilesIntent = createIntents.firstOrNull {
                it.action == Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
            }
            assertNotNull("Expected cold start to launch All files access Settings", allFilesIntent)
            assertEquals("package:${activity.packageName}", allFilesIntent!!.dataString)

            // Second call in the same process & onResume must NOT re-ask
            assertFalse(AllFilesAccessHelper.requestOnColdStartIfNeeded(activity))
            controller.start().resume()
            assertTrue("Must not re-open All files access settings on resume", drainStartedActivities(shadowActivity).isEmpty())

            // If permission is already granted on a new process, cold start must NOT launch Settings
            AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = false
            AllFilesAccessHelper.externalStorageManagerOverride = { true }
            assertFalse(AllFilesAccessHelper.requestOnColdStartIfNeeded(activity))
            assertFalse(AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess)

            // Fallback handling: primary ActivityNotFoundException falls back to generic action,
            // and catching both returns false without crashing
            val attemptedActions = mutableListOf<String?>()
            val fellBackOk = AllFilesAccessHelper.launchSettings(context) { intent ->
                attemptedActions.add(intent.action)
                if (intent.action == Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) {
                    throw ActivityNotFoundException("No per-app handler")
                }
            }
            assertTrue(fellBackOk)
            assertEquals(
                listOf(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                ),
                attemptedActions
            )

            val allFailed = AllFilesAccessHelper.launchSettings(context) {
                throw ActivityNotFoundException("No handler at all")
            }
            assertFalse(allFailed)
        } finally {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = false
            AllFilesAccessHelper.externalStorageManagerOverride = null
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun testAllFilesAccessSkippedBelowApi30AndOpenFolderRoutesDirectlyToDialog() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rec = InstanceRecord(id = "11111111-1111-4111-8111-111111111111", name = "Work")
        InstanceStore.saveInstance(context, rec)

        AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = false
        AllFilesAccessHelper.externalStorageManagerOverride = null
        val controller = Robolectric.buildActivity(
            InstanceActivity::class.java,
            InstanceActivity.createIntent(context, rec.id)
        ).create().start().resume()
        val activity = controller.get()
        try {
            assertFalse("API 29 must not launch MANAGE_ALL_FILES settings", AllFilesAccessHelper.requestOnColdStartIfNeeded(activity))
            assertTrue("API 29 should treat external storage access as available", AllFilesAccessHelper.hasAllFilesAccess())

            val reqId = "api29_req"
            activity.handleFolderPickerRequest(reqId)
            val ipcDir = InstanceStore.resolvePaths(activity, rec).ipcDir
            val resFile = File(ipcDir, "pick-folder.res")
            assertTrue("Open folder IPC response must be written directly on API 29", resFile.exists())
            val resJson = org.json.JSONObject(resFile.readText())
            assertEquals(reqId, resJson.getString("id"))
            assertEquals(FolderPickerIpc.MODE_DIALOG, resJson.getString("mode"))
            assertEquals(Environment.getExternalStorageDirectory().absolutePath, resJson.getString("defaultPath"))
        } finally {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = false
            AllFilesAccessHelper.externalStorageManagerOverride = null
            controller.destroy()
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testOpenFolderGrantedUsesDialogAndDeniedFallsBackToDocumentsSaf() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rec = InstanceRecord(id = "22222222-2222-4222-8222-222222222222", name = "DeviceTest")
        InstanceStore.saveInstance(context, rec)

        AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = true
        var granted = true
        AllFilesAccessHelper.externalStorageManagerOverride = { granted }
        val controller = Robolectric.buildActivity(
            InstanceActivity::class.java,
            InstanceActivity.createIntent(context, rec.id)
        ).create().start().resume()
        val activity = controller.get()
        val shadowActivity = Shadows.shadowOf(activity)
        try {
            drainStartedActivities(shadowActivity) // Drain startup notification permission intent

            val docsUri = AllFilesAccessHelper.buildInitialDocumentsTreeUri()
            assertEquals(StoragePathResolver.EXTERNAL_STORAGE_AUTHORITY, docsUri.authority)
            assertEquals("primary:Documents", DocumentsContract.getDocumentId(docsUri))

            // 1. Granted -> writes mode="dialog" + runtime external storage root, does NOT launch OpenDocumentTree
            activity.handleFolderPickerRequest("granted_req")
            assertTrue("Granted path must not start SAF picker", drainStartedActivities(shadowActivity).isEmpty())
            val resFile = File(InstanceStore.resolvePaths(activity, rec).ipcDir, "pick-folder.res")
            val grantedJson = org.json.JSONObject(resFile.readText())
            assertEquals("granted_req", grantedJson.getString("id"))
            assertEquals(FolderPickerIpc.MODE_DIALOG, grantedJson.getString("mode"))
            assertEquals(Environment.getExternalStorageDirectory().absolutePath, grantedJson.getString("defaultPath"))

            // 2. Denied -> opens All files Settings, and if STILL denied on onResume, falls back to SAF OpenDocumentTree(Documents)
            granted = false
            val startedSettings = mutableListOf<Intent>()
            activity.handleFolderPickerRequest("denied_req") { intent ->
                startedSettings.add(intent)
            }
            assertEquals(1, startedSettings.size)
            assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, startedSettings[0].action)

            controller.pause().resume()
            val safIntent = shadowActivity.nextStartedActivity
            assertNotNull("Expected SAF OpenDocumentTree fallback when permission stays denied", safIntent)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, safIntent.action)
            @Suppress("DEPRECATION")
            val extraUri = safIntent.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI)
            assertEquals(docsUri, extraUri)

            // 3. Denied -> opens All files Settings, user grants permission in Settings -> onResume routes to mode="dialog"
            activity.handleFolderPickerRequest("granted_on_resume_req") {}
            granted = true
            controller.pause().resume()
            assertTrue("Newly granted path must open VS Code dialog, not SAF", drainStartedActivities(shadowActivity).isEmpty())
            val resumeJson = org.json.JSONObject(resFile.readText())
            assertEquals("granted_on_resume_req", resumeJson.getString("id"))
            assertEquals(FolderPickerIpc.MODE_DIALOG, resumeJson.getString("mode"))
        } finally {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = false
            AllFilesAccessHelper.externalStorageManagerOverride = null
            controller.destroy()
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testStreamBTerminalToolsExtractionSymlinksFallbackAndEnvironment() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = File(context.cacheDir, "stream-b-tools-${System.nanoTime()}").apply { mkdirs() }
        try {
            val nativeDir = File(tempRoot, "native").apply { mkdirs() }
            listOf(
                "libt_bash.so", "libt_busybox.so", "libt_git.so", "libt_githttp.so",
                "libt_curl.so", "libt_less.so", "libt_clear.so", "libt_tset.so",
                "libt_ssh.so", "libt_scp.so", "libt_sftp.so", "libt_sshkeygen.so",
                "libt_sshagent.so", "libt_sshadd.so", "libt_sshkeyscan.so", "librg.so"
            ).forEach { File(nativeDir, it).writeText("ELF") }

            val filesRoot = File(tempRoot, "files").apply { mkdirs() }
            val homeDir = File(filesRoot, "home").apply { mkdirs() }
            val customBashrc = "# user customized prompt\nexport PS1='custom> '\n"
            File(homeDir, ".bashrc").writeText(customBashrc)

            ServerInstaller.toolsExecTestOverride = { _, _ -> true }
            val dirsExecutable = ServerInstaller.ensureToolsInstalled(
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                homeDir = homeDir,
                filesDir = filesRoot
            )

            assertTrue(dirsExecutable.symlinksExecutable)
            assertTrue("tools-support.tar.gz must extract cert.pem", dirsExecutable.toolsCaCertFile.exists())
            assertTrue("tools-support.tar.gz must extract git-core helpers", File(dirsExecutable.gitExecDir, "git-submodule").exists())
            assertTrue(
                "Standalone clear must link to libt_clear.so, not BusyBox",
                File(dirsExecutable.toolsBinDir, "clear").canonicalPath == File(nativeDir, "libt_clear.so").canonicalPath
            )
            assertTrue(
                "BusyBox applet ls must link to libt_busybox.so",
                File(dirsExecutable.toolsBinDir, "ls").canonicalPath == File(nativeDir, "libt_busybox.so").canonicalPath
            )
            assertTrue(
                "git-remote-https must link to libt_githttp.so",
                File(dirsExecutable.gitExecDir, "git-remote-https").canonicalPath == File(nativeDir, "libt_githttp.so").canonicalPath
            )
            assertTrue("Managed .vscodium-env.sh must be seeded", File(homeDir, ".vscodium-env.sh").exists())
            assertTrue("Missing .profile must be seeded", File(homeDir, ".profile").exists())
            assertTrue("Missing .gitconfig must be seeded", File(homeDir, ".gitconfig").exists())
            assertEquals("Existing user .bashrc must never be overwritten", customBashrc, File(homeDir, ".bashrc").readText())

            // Bash becomes default terminal profile when libt_bash.so is staged
            val userDataDir = File(filesRoot, "user-data").apply { mkdirs() }
            val serverDataDir = File(filesRoot, "server-data").apply { mkdirs() }
            ServerInstaller.seedDefaultSettingsIfNeeded(
                serverDataDir = serverDataDir,
                userDataDir = userDataDir,
                nativeLibDir = nativeDir.absolutePath,
                toolsBinDir = dirsExecutable.toolsBinDir,
                symlinksExecutable = true
            )
            val userSettings = org.json.JSONObject(File(userDataDir, "User/settings.json").readText())
            assertEquals("bash", userSettings.optString("terminal.integrated.defaultProfile.linux"))
            val profiles = userSettings.getJSONObject("terminal.integrated.profiles.linux")
            assertEquals(File(dirsExecutable.toolsBinDir, "bash").absolutePath, profiles.getJSONObject("bash").getString("path"))
            assertEquals(File(dirsExecutable.toolsBinDir, "sh").absolutePath, profiles.getJSONObject("sh").getString("path"))

            // Env population in normal executable mode
            val fakeServerDir = File(filesRoot, "server").apply { mkdirs() }
            val fakeNode = File(nativeDir, "libnode.so").apply { writeText("ELF") }
            val serverDirsOk = ServerInstaller.ServerDirs(
                serverDir = fakeServerDir,
                homeDir = homeDir,
                tmpDir = File(filesRoot, "tmp").apply { mkdirs() },
                userDataDir = userDataDir,
                extensionsDir = File(filesRoot, "ext").apply { mkdirs() },
                serverDataDir = serverDataDir,
                workspaceDir = File(filesRoot, "ws").apply { mkdirs() },
                shimFile = File(filesRoot, "shim.js").apply { writeText("") },
                caCertFile = File(filesRoot, "ca.pem").apply { writeText("CA") },
                toolsDir = dirsExecutable.toolsDir,
                toolsBinDir = dirsExecutable.toolsBinDir,
                gitExecDir = dirsExecutable.gitExecDir,
                terminfoDir = dirsExecutable.terminfoDir,
                gitTemplateDir = dirsExecutable.gitTemplateDir,
                toolsCaCertFile = dirsExecutable.toolsCaCertFile,
                symlinksExecutable = true
            )
            val envOk = linkedMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = envOk,
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                nodeExecutable = fakeNode,
                dirs = serverDirsOk,
                maxOldSpaceMb = 512,
                isDebuggable = false,
                instance = null
            )
            val expectedLocalBin = File(homeDir, ".local/bin").absolutePath
            assertTrue(
                envOk["PATH"]!!.startsWith(
                    expectedLocalBin + File.pathSeparator + dirsExecutable.toolsBinDir.absolutePath + File.pathSeparator
                )
            )
            assertEquals(File(nativeDir, "libt_bash.so").absolutePath, envOk["SHELL"])
            assertEquals(dirsExecutable.terminfoDir.absolutePath, envOk["TERMINFO"])
            assertEquals(dirsExecutable.gitExecDir.absolutePath, envOk["GIT_EXEC_PATH"])
            assertEquals(dirsExecutable.gitTemplateDir.absolutePath, envOk["GIT_TEMPLATE_DIR"])
            assertEquals("1", envOk["GIT_CONFIG_NOSYSTEM"])
            assertEquals("/dev/null", envOk["OPENSSL_CONF"])
            assertEquals(dirsExecutable.toolsCaCertFile.absolutePath, envOk["SSL_CERT_FILE"])
            assertEquals(dirsExecutable.toolsCaCertFile.absolutePath, envOk["CURL_CA_BUNDLE"])
            assertEquals(dirsExecutable.toolsCaCertFile.absolutePath, envOk["GIT_SSL_CAINFO"])
            assertNull(envOk["VSCODIUM_FALLBACK_FUNCS"])

            // Symlink self-test failure activates rc-function fallback and omits tools/bin from PATH
            ServerInstaller.toolsExecTestOverride = { _, _ -> false }
            val dirsFallback = ServerInstaller.ensureToolsInstalled(
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                homeDir = homeDir,
                filesDir = filesRoot
            )
            assertFalse(dirsFallback.symlinksExecutable)
            val envFallback = linkedMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = envFallback,
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                nodeExecutable = fakeNode,
                dirs = serverDirsOk.copy(symlinksExecutable = false),
                maxOldSpaceMb = 512,
                isDebuggable = false,
                instance = null
            )
            assertFalse(envFallback["PATH"]!!.contains(dirsExecutable.toolsBinDir.absolutePath))
            assertEquals("1", envFallback["VSCODIUM_FALLBACK_FUNCS"])
            assertEquals(File(homeDir, ".vscodium-env.sh").absolutePath, envFallback["ENV"])

            // Tool env keys are protected in InstanceRecord
            assertTrue(InstanceRecord.isProtectedEnvKey("TERMINFO"))
            assertTrue(InstanceRecord.isProtectedEnvKey("GIT_EXEC_PATH"))
            assertTrue(InstanceRecord.isProtectedEnvKey("SSL_CERT_FILE"))
            assertTrue(InstanceRecord.isProtectedEnvKey("OPENSSL_CONF"))
        } finally {
            ServerInstaller.toolsExecTestOverride = null
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testStreamCPhase3LoopbackWebviewMobileDefaultsAndShimInjection() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // *.localhost loopback origin check for K2 local extension markdown webview iframe
        assertTrue(WebViewCrashGuard.isLoopbackUriString("http://abc123.localhost:8080/static/out/vs/workbench/contrib/webview/browser/pre/index.html"))
        assertTrue(WebViewCrashGuard.isLoopbackUriString("http://127.0.0.1:8080/"))
        assertFalse(WebViewCrashGuard.isLoopbackUriString("https://evil-localhost.com/"))
        assertFalse(WebViewCrashGuard.isLoopbackUriString("https://127.0.0.1.evil.com/"))

        ServerInstaller.ensureInstalled(context)
        val defaultsFile = File(context.filesDir, "mobile-defaults.json")
        assertTrue("mobile-defaults.json must be deployed beside preload-platform-shim.js", defaultsFile.exists())
        val defaultsJson = org.json.JSONObject(defaultsFile.readText())
        assertEquals("off", defaultsJson.optString("workbench.editor.useModal"))
        assertEquals("top", defaultsJson.optString("workbench.activityBar.location"))
        assertEquals("VSCodium Mobile Dark", defaultsJson.optString("workbench.colorTheme"))
        assertEquals("VSCodium Mobile Light", defaultsJson.optString("workbench.preferredLightColorTheme"))
        assertTrue(defaultsJson.optBoolean("window.autoDetectColorScheme"))

        val shimJs = File(context.filesDir, "preload-platform-shim.js").readText()
        assertTrue("Shim must inject local webviewEndpoint for K2 markdown rendering", shimJs.contains("webviewEndpoint"))
        assertTrue("Shim must allow http://*.localhost:* in CSP frame-src", shimJs.contains("http://*.localhost:*"))
        assertTrue("Shim must merge mobile-defaults.json into configurationDefaults", shimJs.contains("configurationDefaults"))
    }

    @Test
    fun testStreamCPhase4K3DoubleTapLockThemeTokensAndHardwareKeyboard() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // ThemeColorHelper & WorkbenchHtmlRenderer aligned with DarkHubColors / LightHubColors
        assertEquals(0xFF0F1115.toInt(), ThemeColorHelper.DEFAULT_DARK_BG)
        val darkErr = WorkbenchHtmlRenderer.buildErrorHtml("Fail", "Reason", "line1", isLightTheme = false)
        assertTrue(darkErr.contains("#0F1115"))
        assertTrue(darkErr.contains("#5B9DFF"))
        assertTrue(darkErr.contains("#F28B82"))
        assertFalse(darkErr.contains("box-shadow"))

        val lightErr = WorkbenchHtmlRenderer.buildErrorHtml("Fail", "Reason", "line1", isLightTheme = true)
        assertTrue(lightErr.contains("#F6F8FB"))
        assertTrue(lightErr.contains("#1E5ECC"))
        assertTrue(lightErr.contains("#C5221F"))

        // Bash symbol strip includes all 23 bash/code symbols including * and :
        assertTrue(TouchAccessoryBar.GROUP_SYMBOLS.any { it.key == "*" })
        assertTrue(TouchAccessoryBar.GROUP_SYMBOLS.any { it.key == ":" })
        assertEquals(56, WebKeyInjector.mapKeyCode("*"))
        assertEquals("Digit8", WebKeyInjector.mapDomCode("*"))

        // Double-tap modifier locks modifier across dispatches until tapped again
        val injector = WebKeyInjector("secret-token")
        val armed = injector.tapModifier("ctrl", nowMs = 1000L)
        assertTrue(armed.ctrl)
        assertEquals(WebKeyInjector.ModifierLatch.ARMED, armed.ctrlLatch)

        val locked = injector.tapModifier("ctrl", nowMs = 1150L)
        assertTrue(locked.ctrl)
        assertEquals(WebKeyInjector.ModifierLatch.LOCKED, locked.ctrlLatch)

        val letterC = WebKeyInjector.KeySpec("c", "C", "C", "c")
        val resolvedFirst = injector.resolveDispatch(letterC)
        assertTrue(resolvedFirst.ctrl)
        assertFalse("Locked modifier must not auto-consume on key dispatch", resolvedFirst.shouldConsumeLatchedModifiers)
        injector.dispatchKeyToWebView(null, letterC)
        assertEquals(WebKeyInjector.ModifierLatch.LOCKED, injector.modifierState.ctrlLatch)

        val cleared = injector.tapModifier("ctrl", nowMs = 2000L)
        assertFalse(cleared.ctrl)
        assertEquals(WebKeyInjector.ModifierLatch.OFF, cleared.ctrlLatch)

        // TouchAccessoryBar displays locked indicator ("Ctrl•") and switches Dark/Light palette
        val bar = TouchAccessoryBar(context, onKeyClick = {}, onCollapsedChanged = {})
        bar.updateModifierHighlight(locked)
        val ctrlView = bar.findViewWithTag<android.widget.TextView>("key_ctrl")
        assertEquals("Ctrl•", ctrlView.text.toString())
        assertTrue(ctrlView.contentDescription.toString().contains("locked"))
        bar.applyTheme(darkTheme = false)
        assertFalse(bar.isDarkTheme)
        bar.applyTheme(darkTheme = true)
        assertTrue(bar.isDarkTheme)

        // Hardware keyboard suppression helper returns true only when QWERTY/visible hardware keyboard is attached
        val rec = InstanceRecord(id = "33333333-3333-4333-8333-333333333333", name = "HwKbdTest")
        InstanceStore.saveInstance(context, rec)
        val controller = Robolectric.buildActivity(
            InstanceActivity::class.java,
            InstanceActivity.createIntent(context, rec.id)
        ).create()
        try {
            val activity = controller.get()
            val hwConfig = android.content.res.Configuration(activity.resources.configuration).apply {
                keyboard = android.content.res.Configuration.KEYBOARD_QWERTY
                hardKeyboardHidden = android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO
            }
            assertTrue(activity.isHardwareKeyboardAttached(hwConfig))
            val softOnlyConfig = android.content.res.Configuration(activity.resources.configuration).apply {
                keyboard = android.content.res.Configuration.KEYBOARD_NOKEYS
                hardKeyboardHidden = android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES
            }
            assertFalse(activity.isHardwareKeyboardAttached(softOnlyConfig))

            val loadingHtml = WorkbenchHtmlRenderer.buildLoadingHtml(activity, "Demo", "Starting...")
            assertTrue(loadingHtml.contains("prefers-reduced-motion: reduce"))

            val builder = ThemeColorHelper.createHubAlertDialogBuilder(activity)
                .setTitle("Test Dialog")
                .setMessage("Body")
                .setPositiveButton("OK", null)
            val dialog = ThemeColorHelper.styleAndShowHubDialog(builder, activity)
            assertTrue(dialog.isShowing)
            assertNotNull(dialog.window?.decorView?.background)
            dialog.dismiss()
        } finally {
            controller.destroy()
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testFollowUpOriginRulesBackPolicyDrawerHashAndBashProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // C1: Never use invalid wildcard-port origin rules (":*") in addDocumentStartJavaScript
        val prePortOrigins = WebViewConfigurator.responsiveAllowedOriginsForPort(0)
        assertTrue(prePortOrigins.none { it.contains(":*") })
        assertTrue(prePortOrigins.contains("*"))

        val portOrigins = WebViewConfigurator.responsiveAllowedOriginsForPort(37907)
        assertTrue(portOrigins.contains("http://127.0.0.1:37907"))
        assertTrue(portOrigins.contains("http://localhost:37907"))
        assertTrue(portOrigins.none { it.contains(":*") })

        // C2: Script includes matching asset hash and hostname check
        val script = WebViewConfigurator.buildResponsiveDocumentStartScript(context, "tok-123")
        assertTrue(script.contains("__vscodiumMobileUiHash"))
        assertTrue(script.contains("__vscodiumDrawerToken"))

        // D1: Android Back closes open sidebar drawer BEFORE showing Exit Prompt
        assertEquals(
            InstanceBackPolicy.Action.CLOSE_SIDEBAR_DRAWER,
            InstanceBackPolicy.decide(
                exitActionInFlight = false,
                isExitPromptVisible = false,
                isImeVisible = false,
                isSidebarDrawerOpen = true
            )
        )
        assertEquals(
            InstanceBackPolicy.Action.SHOW_EXIT_PROMPT,
            InstanceBackPolicy.decide(
                exitActionInFlight = false,
                isExitPromptVisible = false,
                isImeVisible = false,
                isSidebarDrawerOpen = false
            )
        )

        // D3/D4/D5 & Shim asset staging
        ServerInstaller.ensureInstalled(context)
        assertTrue(File(context.filesDir, "workbench-mobile.css").exists())
        assertTrue(File(context.filesDir, "workbench-mobile.js").exists())
        val defaultsJson = org.json.JSONObject(File(context.filesDir, "mobile-defaults.json").readText())
        assertEquals(20, defaultsJson.optInt("workbench.sash.size"))
        assertFalse(defaultsJson.optBoolean("workbench.tips.enabled", true))
        assertEquals("bash", defaultsJson.optString("terminal.integrated.tabs.title"))

        // Verify ServerInstaller bash profile overrideName=true
        val fakeSettingsDir = File(context.cacheDir, "settings_override_test_${System.nanoTime()}").apply { mkdirs() }
        File(fakeSettingsDir, "libt_bash.so").writeText("elf")
        val fakeUserDataDir = File(fakeSettingsDir, "user-data").apply { mkdirs() }
        val fakeServerDataDir = File(fakeSettingsDir, "server-data").apply { mkdirs() }
        try {
            ServerInstaller.seedDefaultSettingsIfNeeded(
                serverDataDir = fakeServerDataDir,
                userDataDir = fakeUserDataDir,
                nativeLibDir = fakeSettingsDir.absolutePath,
                toolsBinDir = null,
                symlinksExecutable = false,
                context = context
            )
            val seeded = org.json.JSONObject(File(fakeUserDataDir, "User/settings.json").readText())
            val bashProfile = seeded.getJSONObject("terminal.integrated.profiles.linux").getJSONObject("bash")
            assertTrue("bash profile must set overrideName=true", bashProfile.optBoolean("overrideName", false))
            assertEquals(File(fakeSettingsDir, "libt_bash.so").absolutePath, bashProfile.optString("path"))
        } finally {
            fakeSettingsDir.deleteRecursively()
        }
    }

    @Test
    fun testTerminalBashSymlinkLocalhostCleartextThemeFallbackAndMobileBundle() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. tools/bin/bash must be a direct symlink to libt_bash.so (never an Android-mksh-incompatible `exec -a` wrapper)
        val tempRoot = File(context.cacheDir, "bash-symlink-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val nativeDir = File(tempRoot, "native").apply { mkdirs() }
            val libBash = File(nativeDir, "libt_bash.so").apply { writeText("ELF_BASH") }
            val libBusybox = File(nativeDir, "libt_busybox.so").apply { writeText("ELF_BB") }
            val filesRoot = File(tempRoot, "files").apply { mkdirs() }
            val homeDir = File(filesRoot, "home").apply { mkdirs() }

            ServerInstaller.toolsExecTestOverride = { _, _ -> true }
            val dirs = ServerInstaller.ensureToolsInstalled(
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                homeDir = homeDir,
                filesDir = filesRoot
            )
            val bashLink = File(dirs.toolsBinDir, "bash")
            assertTrue("tools/bin/bash must exist", bashLink.exists())
            assertTrue("tools/bin/bash must be a symbolic link", java.nio.file.Files.isSymbolicLink(bashLink.toPath()))
            assertEquals(libBash.canonicalPath, bashLink.canonicalPath)
            assertFalse("Must never contain exec -a wrapper", bashLink.readText().contains("exec -a"))

            // When symlinksExecutable = false, even if toolsBinDir/bash exists, bash profile resolves to libt_bash.so directly
            val userDataDir = File(filesRoot, "user-data").apply { mkdirs() }
            val serverDataDir = File(filesRoot, "server-data").apply { mkdirs() }
            ServerInstaller.seedDefaultSettingsIfNeeded(
                serverDataDir = serverDataDir,
                userDataDir = userDataDir,
                nativeLibDir = nativeDir.absolutePath,
                toolsBinDir = dirs.toolsBinDir,
                symlinksExecutable = false,
                context = context
            )
            val seeded = org.json.JSONObject(File(userDataDir, "User/settings.json").readText())
            val bashProfile = seeded.getJSONObject("terminal.integrated.profiles.linux").getJSONObject("bash")
            assertEquals(libBash.absolutePath, bashProfile.optString("path"))
            assertTrue(libBusybox.exists())
        } finally {
            ServerInstaller.toolsExecTestOverride = null
            tempRoot.deleteRecursively()
        }

        // 2. network_security_config allows subdomains on localhost (required by http://<uuid>.localhost:<port> extension webviews)
        val nscId = context.resources.getIdentifier("network_security_config", "xml", context.packageName)
        assertTrue("network_security_config XML resource must exist", nscId != 0)
        val parser = context.resources.getXml(nscId)
        var foundLocalhostWithSubdomains = false
        while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "domain") {
                val includeSub = parser.getAttributeBooleanValue(null, "includeSubdomains", false)
                val host = parser.nextText().trim()
                if (host == "localhost" && includeSub) {
                    foundLocalhostWithSubdomains = true
                }
            }
            parser.next()
        }
        assertTrue("localhost domain-config must enable includeSubdomains=true", foundLocalhostWithSubdomains)

        // 3. Light mode default page color does not flash dark background before first CSS measurement
        context.getSharedPreferences("vscodium_ui_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val lightConfig = android.content.res.Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_NIGHT_NO
        }
        val lightContext = context.createConfigurationContext(lightConfig)
        val expectedLightBg = androidx.compose.ui.graphics.Color(0xFFF6F8FB).hashCode()
        assertEquals(0xFFF6F8FB.toInt(), ThemeColorHelper.getLastPageColor(lightContext))
        assertTrue(expectedLightBg != 0)

        // 4. Mobile CSS/JS bundle contains Profiles scrollable-element fix, touch scrollbars, collapsible banner, and resize layout hook
        val script = WebViewConfigurator.buildResponsiveDocumentStartScript(context)
        assertTrue(script.contains(".profiles-editor"))
        assertTrue(script.contains(".monaco-scrollable-element > .split-view-container"))
        assertTrue(script.contains("touch-scrollbar"))
        assertTrue(script.contains("banner-toggle"))
        assertTrue(script.contains("__vscodiumForceLayout"))

        ServerInstaller.ensureInstalled(context)
        val defaultsJson = org.json.JSONObject(File(context.filesDir, "mobile-defaults.json").readText())
        assertEquals("down", defaultsJson.optString("workbench.editor.openSideBySideDirection"))
    }

    @Test
    fun testPhase1InputHandlingNoScrimPassiveListenersAndMenuBlockDismiss() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val script = WebViewConfigurator.buildResponsiveDocumentStartScript(context, "tok-phase1")

        // E2: No sidebar-scrim overlay and no swipe-close from inside .part.sidebar
        assertFalse("Must completely remove sidebar-scrim overlay", script.contains("sidebar-scrim"))
        assertFalse("Must not track swipe-close inside .part.sidebar", script.contains("swipe-close"))
        assertFalse("Must not call canSwipeCloseFromSidebarTarget", script.contains("canSwipeCloseFromSidebarTarget"))

        // Global touch listeners must be passive + non-capturing at rest
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        assertTrue(mobileJs.contains("wireContextViewBlocks"))
        assertTrue(mobileJs.contains("dismissContextView"))
        assertTrue(mobileJs.contains("__vscodiumInputTrace"))
        assertTrue(mobileJs.contains("}, { capture: false, passive: true });"))

        // Debug flag exposed from FLAG_DEBUGGABLE
        assertTrue(script.contains("__vscodiumDebugInput"))
    }

    @Test
    fun testPhase2SidebarRailWidthsPersistenceAndEdgeTab() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val scriptInstA = WebViewConfigurator.buildResponsiveDocumentStartScript(
            context = context,
            bridgeToken = "tok-a",
            instanceId = "inst-alpha-123"
        )
        assertTrue("Instance ID must be injected for per-instance persistence", scriptInstA.contains("window.__vscodiumInstanceId"))
        assertTrue(scriptInstA.contains("inst-alpha-123"))

        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }

        // E1/E3/E4: Full-height rail, grip, closed edge tab, active/pressed/dragging token states
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-rail"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-grip"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-edge-tab"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-rail-state="pressed"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-rail-state="dragging"]"""))
        assertFalse(mobileCss.contains("height: 72px !important;"))

        // E1: Extension descriptions must wrap cleanly instead of nowrap truncation
        assertFalse(
            "Single-line extension description truncation must be removed",
            mobileCss.contains(".extension-list-item .description {\n  white-space: nowrap !important;")
        )
        assertTrue(mobileCss.contains(".part.sidebar .extension-list-item > .details > .description"))
        assertTrue(mobileCss.contains("-webkit-line-clamp: 2"))

        // JS continuous 51%-85% sizing math, versioned per-instance storage key (no legacy 100% toggle), double-tap close
        assertTrue(mobileJs.contains("vscodium_sidebar_v2_"))
        assertTrue(mobileJs.contains("getInstanceStorageScope"))
        assertTrue(mobileJs.contains("pctToSidebarWidthPx"))
        assertTrue(mobileJs.contains("pxToSidebarPct"))
        assertTrue(mobileJs.contains("getSavedSidebarPct"))
        assertTrue(mobileJs.contains("saveSidebarPct"))
        assertTrue(mobileJs.contains("rail-double-tap"))
        assertTrue(mobileJs.contains("edge-tab-tap"))
        assertFalse("Old 60/100 single-tap fullscreen toggle must be removed", mobileJs.contains("SIDEBAR_PCT_KEY_PREFIX"))
    }

    @Test
    fun testPhase3TerminalHeadersSeparatorMenusAndTouchScroll() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }

        // E6: Duplicate terminal header suppression (.pane-header.hidden must remain hidden)
        assertTrue(mobileCss.contains(".monaco-pane-view .pane > .pane-header:not(.hidden)"))
        assertTrue(mobileCss.contains(".monaco-pane-view .pane > .pane-header.hidden"))

        // E6: Panel separator must not inherit 40x36 touch-target square sizing
        assertTrue(mobileCss.contains(".part.panel > .composite.title .action-label:not(.separator)"))
        assertTrue(mobileCss.contains(".action-label.separator"))
        assertTrue(mobileCss.contains(".part.panel > .composite.title"))
        assertTrue(mobileCss.contains("overflow: visible !important;"))

        // E5: Context views must filter out display:none containers and schedule delayed block wiring
        assertTrue(mobileJs.contains("isElementVisiblyShown"))
        assertTrue(mobileJs.contains("findVisiblePopupInView"))
        assertTrue(mobileJs.contains("scheduleContextViewWire"))

        // E7: xterm touch scrollbar support + pageX/pageY forwarding + tap-to-focus helper textarea
        assertTrue(mobileCss.contains(".terminal-wrapper"))
        assertTrue(mobileCss.contains(".xterm[data-vsc-has-touch-sb=\"true\"]"))
        assertTrue(mobileJs.contains(".terminal-wrapper .xterm-scrollable-element"))
        assertTrue(mobileJs.contains("getScrollbarParts"))
        assertTrue(mobileJs.contains("getTouchScrollbarHost"))
        assertTrue(mobileJs.contains(".xterm-helper-textarea"))
        assertTrue(mobileJs.contains("terminal-focus"))
    }

    @Test
    fun testPhase4MainScreenBannerTitlebarAndEditorContainment() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }

        // E9: Banner support for top-level workbench banner (.part.banner) and expand/collapse styling
        assertTrue(mobileCss.contains(".part.banner"))
        assertTrue(mobileCss.contains(".part.banner[data-vsc-banner-expanded=\"true\"]"))
        assertTrue(mobileCss.contains(".part.banner .message-container"))
        assertTrue(mobileCss.contains(".part.banner .message-actions-container"))
        assertTrue(mobileJs.contains(".part.banner, .editor-banner"))
        assertTrue(mobileJs.contains(".action-container"))

        // E9: Titlebar window title single-line ellipsis & command-center containment
        assertTrue(mobileCss.contains(".monaco-workbench .part.titlebar > .titlebar-container > .titlebar-center > .window-title"))
        assertTrue(mobileCss.contains("text-overflow: ellipsis !important;"))
        assertTrue(mobileCss.contains(".monaco-workbench .part.titlebar .command-center"))
        assertTrue(mobileCss.contains(".monaco-workbench .part.titlebar .command-center .action-item.command-center-center"))

        // E9: Editor part and watermark containment
        assertTrue(mobileCss.contains(".monaco-workbench .part.editor,"))
        assertTrue(mobileCss.contains(".monaco-workbench .part.editor > .content,"))
        assertTrue(mobileCss.contains(".editor-group-watermark > .watermark-container"))
        assertTrue(mobileCss.contains("padding: 16px 12px 28px 12px !important;"))
    }

    @Test
    fun testIssuesABExtensionExecCurlDnsAndMobileUiFixes() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // A: ensureExtensionsExecutable sets +x on non-executable files under extension bin dirs without creating 0777
        val tmpRoot = File(context.cacheDir, "ext-exec-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val ext1Bin = File(tmpRoot, "kilocode.kilo-code-7.8.32-linux-arm64/bin").apply { mkdirs() }
            val ext2Bin = File(tmpRoot, "ms-python.vscode-python-envs-1.44.0-linux-arm64/python-env-tools/bin").apply { mkdirs() }
            val ext3Bin = File(tmpRoot, "sample.ext/node_modules/.bin").apply { mkdirs() }
            val f1 = File(ext1Bin, "kilo").apply { writeText("stub"); setExecutable(false, false) }
            val f2 = File(ext2Bin, "pet").apply { writeText("stub"); setExecutable(false, false) }
            val f3 = File(ext3Bin, "cli").apply { writeText("#!/usr/bin/env node\n"); setExecutable(false, false) }
            val updated = ServerInstaller.ensureExtensionsExecutable(tmpRoot)
            assertEquals(3, updated)
            assertTrue(f1.canExecute())
            assertTrue(f2.canExecute())
            assertTrue(f3.canExecute())

            // C1: Managed .curlrc sets cacert, dns-servers, connect-timeout and respects custom user .curlrc
            val homeDir = File(tmpRoot, "home").apply { mkdirs() }
            val caFile = File(tmpRoot, "cert.pem").apply { writeText("-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----\n") }
            ServerProcess.writeManagedCurlConfig(homeDir, caFile, "8.8.8.8,1.1.1.1")
            val curlrc = File(homeDir, ".curlrc")
            assertTrue(curlrc.exists())
            val curlText = curlrc.readText()
            assertTrue(curlText.contains("# Managed by VSCodium runtime"))
            assertTrue(curlText.contains("cacert = "))
            assertTrue(curlText.contains("dns-servers = \"8.8.8.8,1.1.1.1\""))
            assertTrue(curlText.contains("connect-timeout = 15"))

            curlrc.writeText("# User custom config\nconnect-timeout = 5\n")
            ServerProcess.writeManagedCurlConfig(homeDir, caFile, "9.9.9.9")
            assertTrue(curlrc.readText().startsWith("# User custom config"))

            // C1 & C2: ServerProcess environment sets CURL_HOME and BASH_ENV; seedInstanceHomeFiles writes curl wrapper
            val toolsDir = File(tmpRoot, "tools").apply { mkdirs() }
            val etcDir = File(toolsDir, "etc").apply { mkdirs() }
            File(etcDir, "vscodium-env.sh").writeText("export LANG=en_US.UTF-8\n")
            ServerInstaller.seedInstanceHomeFiles(toolsDir, homeDir)
            val vscEnvFile = File(homeDir, ".vscodium-env.sh")
            assertTrue(vscEnvFile.exists())
            assertTrue(vscEnvFile.readText().contains("--dns-servers"))

            val serverDir = File(tmpRoot, "server").apply { mkdirs() }
            val dirs = ServerInstaller.ServerDirs(
                serverDir = serverDir,
                homeDir = homeDir,
                tmpDir = File(tmpRoot, "tmp").apply { mkdirs() },
                userDataDir = File(tmpRoot, "user-data").apply { mkdirs() },
                extensionsDir = File(tmpRoot, "extensions").apply { mkdirs() },
                serverDataDir = File(tmpRoot, "server-data").apply { mkdirs() },
                workspaceDir = File(tmpRoot, "workspace").apply { mkdirs() },
                shimFile = File(tmpRoot, "preload-platform-shim.js"),
                caCertFile = caFile,
                toolsDir = toolsDir,
                symlinksExecutable = false
            )
            val env = mutableMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = env,
                context = context,
                nativeLibDir = context.applicationInfo.nativeLibraryDir ?: "",
                nodeExecutable = File("/system/bin/true"),
                dirs = dirs,
                maxOldSpaceMb = 256,
                isDebuggable = true,
                instance = null
            )
            assertEquals(homeDir.absolutePath, env["CURL_HOME"])
            assertEquals(vscEnvFile.absolutePath, env["BASH_ENV"])
            assertEquals("1", env["VSCODIUM_FALLBACK_FUNCS"])
        } finally {
            tmpRoot.deleteRecursively()
        }

        val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
        assertTrue(shimJs.contains("resolveSpawnInvocation"))
        assertTrue(shimJs.contains("injectShellEnvForDashC"))
        assertTrue(shimJs.contains("patchWebviewPreIndexHtml"))
        assertTrue(shimJs.contains("__vscodiumAdaptMobileWebview"))
        assertTrue(shimJs.contains("SELinux app_data_file"))
        assertTrue(shimJs.contains("PT_INTERP") || shimJs.contains("elf.interp"))

        // D9: Editor wordWrap indent and top/bottom padding defaults
        val defaultsJson = org.json.JSONObject(
            context.assets.open("shim/mobile-defaults.json").bufferedReader().use { it.readText() }
        )
        assertEquals("indent", defaultsJson.optString("editor.wrappingIndent"))
        assertTrue(defaultsJson.optInt("editor.padding.top", 0) >= 8)
        assertTrue(defaultsJson.optInt("editor.padding.bottom", 0) >= 16)

        // C3, D1, D4, D5, D6, D7, D8, F in CSS/JS
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        assertTrue(mobileCss.contains("height: 44px !important;"))
        assertTrue(mobileCss.contains(".notification-list-item-message"))
        assertTrue(mobileCss.contains("overflow-wrap: anywhere !important;"))
        assertTrue(mobileCss.contains(".tab > .tab-actions"))
        assertTrue(mobileCss.contains("top: 50% !important;"))
        assertTrue(mobileCss.contains("max-width: 50vw !important;"))
        assertTrue(mobileCss.contains("""[data-vsc-webview-host="sidebar"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-webview-host="editor"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-wv-bounds="true"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-wv-hidden="true"]"""))
        assertFalse(mobileCss.contains(".monaco-workbench > div:has(> .webview-overlay-content[style*=\"z-index\"])"))
        assertTrue(mobileCss.contains("padding-right: 34px !important;"))
        assertTrue(mobileCss.contains("[id=\"status.editor.encoding\"]"))
        assertTrue(mobileJs.contains("targetRight - 16"))
        assertTrue(mobileJs.contains("window.visualViewport"))

        val preloadShim = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
        assertTrue(preloadShim.contains("Server connection failed: Unable to connect to background CLI service."))
        assertTrue(preloadShim.contains("data-vsc-webview-split"))
    }

    @Test
    fun testPhase2GlibcSymlinkFarmEnvAndTrampolineHooks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = File(context.cacheDir, "phase2-glibc-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val farmManifest = ServerInstaller.loadGlibcFarmManifest(context)
            assertEquals(10, farmManifest.size)
            val realJniLibs = File("src/main/jniLibs/arm64-v8a")
            if (realJniLibs.exists()) {
                for ((soname, soName) in farmManifest) {
                    val packaged = File(realJniLibs, soName)
                    assertTrue("Packaged glibc lib $soName for $soname must exist", packaged.exists() && packaged.length() > 0)
                }
            }

            val nativeDir = File(tempRoot, "native").apply { mkdirs() }
            farmManifest.values.distinct().forEach { soName ->
                File(nativeDir, soName).writeText("ELF_GLIBC_$soName")
            }
            val fakeNode = File(nativeDir, "libnode.so").apply { writeText("ELF_NODE") }

            val filesRoot = File(tempRoot, "files").apply { mkdirs() }
            val homeDir = File(filesRoot, "home").apply { mkdirs() }

            ServerInstaller.toolsExecTestOverride = { _, _ -> true }
            val toolsDirs = ServerInstaller.ensureToolsInstalled(
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                homeDir = homeDir,
                filesDir = filesRoot
            )

            assertTrue("tools/glibc-lib directory must be created", toolsDirs.glibcLibDir.exists())
            for ((soname, soName) in farmManifest) {
                val linkFile = File(toolsDirs.glibcLibDir, soname)
                assertTrue("Expected glibc symlink $soname", java.nio.file.Files.isSymbolicLink(linkFile.toPath()))
                assertEquals(File(nativeDir, soName).canonicalPath, linkFile.canonicalPath)
                assertTrue("Expected $soName to be marked executable", File(nativeDir, soName).canExecute())
            }

            val serverDirs = ServerInstaller.ServerDirs(
                serverDir = File(filesRoot, "server").apply { mkdirs() },
                homeDir = homeDir,
                tmpDir = File(filesRoot, "tmp").apply { mkdirs() },
                userDataDir = File(filesRoot, "user-data").apply { mkdirs() },
                extensionsDir = File(filesRoot, "extensions").apply { mkdirs() },
                serverDataDir = File(filesRoot, "server-data").apply { mkdirs() },
                workspaceDir = File(filesRoot, "workspace").apply { mkdirs() },
                shimFile = File(filesRoot, "preload-platform-shim.js").apply { writeText("") },
                caCertFile = File(filesRoot, "ca.pem").apply { writeText("CA") },
                toolsDir = toolsDirs.toolsDir,
                toolsBinDir = toolsDirs.toolsBinDir,
                gitExecDir = toolsDirs.gitExecDir,
                terminfoDir = toolsDirs.terminfoDir,
                gitTemplateDir = toolsDirs.gitTemplateDir,
                toolsCaCertFile = toolsDirs.toolsCaCertFile,
                glibcLibDir = toolsDirs.glibcLibDir,
                symlinksExecutable = true
            )

            val env = linkedMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = env,
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                nodeExecutable = fakeNode,
                dirs = serverDirs,
                maxOldSpaceMb = 256,
                isDebuggable = false,
                instance = null
            )

            assertEquals(toolsDirs.glibcLibDir.absolutePath, env["VSCODIUM_GLIBC_LIB_DIR"])
            assertEquals(File(nativeDir, "libg_ld.so").absolutePath, env["VSCODIUM_GLIBC_LD"])

            val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
            assertTrue(shimJs.contains("VSCODIUM_GLIBC_LIB_DIR"))
            assertTrue(shimJs.contains("VSCODIUM_GLIBC_LD"))
            assertTrue(shimJs.contains("resolveGlibcTrampolinePaths"))
            assertTrue(shimJs.contains("resolveLinker64Path"))
            assertTrue(shimJs.contains("--inhibit-cache"))
            assertTrue(shimJs.contains("--library-path"))
            assertTrue(shimJs.contains("--argv0"))
            assertTrue(shimJs.contains("glibc-ld"))
        } finally {
            ServerInstaller.toolsExecTestOverride = null
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testKiloWebviewHostCustomHalfSidebarPythonToolchainAndDnsConfig() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = File(context.cacheDir, "kilo-py-dns-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. Runtime DNS config files & etc -> e symlink
            val filesRoot = File(tempRoot, "files").apply { mkdirs() }
            val eDir = ServerProcess.writeRuntimeDnsConfig(filesRoot, "10.0.2.3,2001:4860:4860::8888")
            assertTrue(File(eDir, "resolv.conf").readText().contains("nameserver 10.0.2.3"))
            assertTrue(File(eDir, "resolv.conf").readText().contains("nameserver 2001:4860:4860::8888"))
            assertTrue(File(eDir, "nsswitch.conf").exists())
            assertTrue(File(eDir, "host.conf").exists())
            assertTrue(File(eDir, "gai.conf").exists())
            assertTrue(File(eDir, "hosts").readText().contains("127.0.0.1 localhost"))
            assertTrue(File(eDir, "protocols").exists())
            assertTrue(File(eDir, "services").exists())
            val etcLink = File(filesRoot, "etc")
            assertTrue(java.nio.file.Files.isSymbolicLink(etcLink.toPath()))
            assertEquals(eDir.canonicalPath, etcLink.canonicalPath)

            // 2. Python / uv / pip / lib-dynload staging & settings seeding
            val dynloadManifest = ServerInstaller.loadPythonDynloadManifest(context)
            assertTrue("python-dynload-manifest.json must contain C extension entries", dynloadManifest.isNotEmpty())

            val nativeDir = File(tempRoot, "native").apply { mkdirs() }
            listOf(
                "libt_bash.so", "libt_busybox.so", "libt_python3.so", "libt_uv.so", "libt_uvx.so"
            ).forEach { File(nativeDir, it).writeText("ELF") }
            dynloadManifest.values.distinct().forEach { stagedSo ->
                File(nativeDir, stagedSo).writeText("ELF_PY_MOD")
            }

            val homeDir = File(filesRoot, "home").apply { mkdirs() }
            ServerInstaller.toolsExecTestOverride = { _, _ -> true }
            val toolsDirs = ServerInstaller.ensureToolsInstalled(
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                homeDir = homeDir,
                filesDir = filesRoot
            )

            assertTrue(File(toolsDirs.toolsBinDir, "python3").exists())
            assertTrue(File(toolsDirs.toolsBinDir, "python").exists())
            assertTrue(File(toolsDirs.toolsBinDir, "python3.14").exists())
            assertTrue(File(toolsDirs.toolsBinDir, "uv").exists())
            assertTrue(File(toolsDirs.toolsBinDir, "uvx").exists())

            val pipWrapper = File(toolsDirs.toolsBinDir, "pip")
            val pip3Wrapper = File(toolsDirs.toolsBinDir, "pip3")
            assertTrue(pipWrapper.exists() && pipWrapper.canExecute())
            assertTrue(pip3Wrapper.exists() && pip3Wrapper.canExecute())
            assertTrue(pipWrapper.readText().contains("libt_python3.so"))
            assertTrue(pipWrapper.readText().contains("-m pip"))

            assertTrue(File(homeDir, ".local/bin/uv").exists())
            assertTrue(File(homeDir, ".local/bin/uvx").exists())

            val dynloadDir = File(toolsDirs.toolsDir, "lib/python3.14/lib-dynload")
            assertTrue(dynloadDir.exists())
            val firstDynload = dynloadManifest.keys.first()
            assertTrue(java.nio.file.Files.isSymbolicLink(File(dynloadDir, firstDynload).toPath()))

            val userDataDir = File(filesRoot, "user-data").apply { mkdirs() }
            val serverDataDir = File(filesRoot, "server-data").apply { mkdirs() }
            ServerInstaller.seedDefaultSettingsIfNeeded(
                serverDataDir = serverDataDir,
                userDataDir = userDataDir,
                nativeLibDir = nativeDir.absolutePath,
                toolsBinDir = toolsDirs.toolsBinDir,
                symlinksExecutable = true,
                context = context
            )
            val userSettings = org.json.JSONObject(File(userDataDir, "User/settings.json").readText())
            assertEquals(File(toolsDirs.toolsBinDir, "python3").absolutePath, userSettings.optString("python.defaultInterpreterPath"))
            assertEquals("ms-python.python:venv", userSettings.optString("python-envs.defaultEnvManager"))

            val serverDirs = ServerInstaller.ServerDirs(
                serverDir = File(filesRoot, "server").apply { mkdirs() },
                homeDir = homeDir,
                tmpDir = File(filesRoot, "tmp").apply { mkdirs() },
                userDataDir = userDataDir,
                extensionsDir = File(filesRoot, "extensions").apply { mkdirs() },
                serverDataDir = serverDataDir,
                workspaceDir = File(filesRoot, "workspace").apply { mkdirs() },
                shimFile = File(filesRoot, "preload-platform-shim.js").apply { writeText("") },
                caCertFile = File(filesRoot, "ca.pem").apply { writeText("CA") },
                toolsDir = toolsDirs.toolsDir,
                toolsBinDir = toolsDirs.toolsBinDir,
                gitExecDir = toolsDirs.gitExecDir,
                terminfoDir = toolsDirs.terminfoDir,
                gitTemplateDir = toolsDirs.gitTemplateDir,
                toolsCaCertFile = toolsDirs.toolsCaCertFile,
                glibcLibDir = toolsDirs.glibcLibDir,
                symlinksExecutable = true
            )
            val env = linkedMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = env,
                context = context,
                nativeLibDir = nativeDir.absolutePath,
                nodeExecutable = File(nativeDir, "libt_bash.so"),
                dirs = serverDirs,
                maxOldSpaceMb = 256,
                isDebuggable = false,
                instance = null
            )
            assertEquals(toolsDirs.toolsDir.absolutePath, env["PYTHONHOME"])
            assertEquals(File(toolsDirs.toolsBinDir, "python3").absolutePath, env["UV_PYTHON"])
            assertEquals("true", env["UV_NATIVE_TLS"])
            assertEquals("timeout:2 attempts:2 single-request-reopen", env["RES_OPTIONS"])
            assertEquals(File(homeDir, ".vscodium-env.sh").absolutePath, env["BASH_ENV"])
            assertEquals(File(homeDir, ".vscodium-env.sh").absolutePath, env["ENV"])
            assertTrue(env["PATH"]!!.startsWith(File(homeDir, ".local/bin").absolutePath + File.pathSeparator))

            // 3. Network DNS preload keeps system resolvers with zero hardcoded public DNS IPs
            val dnsJs = context.assets.open("shim/preload-network-dns.js").bufferedReader().use { it.readText() }
            assertTrue(dnsJs.contains("dns.setServers"))
            assertTrue(dnsJs.contains("dns.promises.lookup"))
            assertTrue(dnsJs.contains("resolv.conf"))
            assertFalse(dnsJs.contains("8.8.8.8"))
            assertFalse(dnsJs.contains("1.1.1.1"))

            // 4. Platform shim shell translation & Python/uv/venv helpers
            val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
            assertTrue(shimJs.contains("enrichChildEnv"))
            assertTrue(shimJs.contains("translateShellCommandString"))
            assertTrue(shimJs.contains("/usr/bin/env"))
            assertTrue(shimJs.contains("libt_python3.so"))
            assertTrue(shimJs.contains("libt_uv.so"))
            assertTrue(shimJs.contains("detectVenvRootFromExecutable"))

            // 5. Continuous percentage-width sidebar (51%-85%), synced webview host bounds, and rail wiring
            val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
            val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
            assertTrue(mobileJs.contains("syncOverlayWebviews"))
            assertTrue(mobileJs.contains("ensureCustomSidebarChrome"))
            assertTrue(mobileJs.contains("pctToSidebarWidthPx"))
            assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-custom-bar"]"""))
            assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-views"]"""))
            assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-width-toggle"]"""))
            assertFalse(
                "Must not put .monaco-workbench:not(.nosidebar) .part.sidebar inside 100% width block",
                mobileCss.contains(".monaco-workbench:not(.nosidebar) .part.sidebar,\n  .monaco-workbench:not(.nosidebar) .part.sidebar > .composite.title")
            )
        } finally {
            ServerInstaller.toolsExecTestOverride = null
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testLiveServerIpcPetShimDnsResyncFileWatcherAndUiPolish() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = File(context.cacheDir, "polish-fixes-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. ServerProcess command includes --file-watcher-polling=1000 & faster resolv.conf options
            val fakeDirs = ServerInstaller.ServerDirs(
                serverDir = File(tempRoot, "server").apply { mkdirs() },
                homeDir = File(tempRoot, "home").apply { mkdirs() },
                tmpDir = File(tempRoot, "tmp").apply { mkdirs() },
                userDataDir = File(tempRoot, "user").apply { mkdirs() },
                extensionsDir = File(tempRoot, "ext").apply { mkdirs() },
                serverDataDir = File(tempRoot, "data").apply { mkdirs() },
                workspaceDir = File(tempRoot, "ws").apply { mkdirs() },
                shimFile = File(tempRoot, "shim.js").apply { writeText("") },
                caCertFile = File(tempRoot, "ca.pem").apply { writeText("") },
                toolsDir = File(tempRoot, "tools").apply { mkdirs() },
                toolsBinDir = File(tempRoot, "tools/bin").apply { mkdirs() },
                gitExecDir = File(tempRoot, "git-core").apply { mkdirs() },
                terminfoDir = File(tempRoot, "terminfo").apply { mkdirs() },
                gitTemplateDir = File(tempRoot, "git-tpl").apply { mkdirs() },
                toolsCaCertFile = File(tempRoot, "tools/cert.pem").apply { writeText("") },
                glibcLibDir = File(tempRoot, "tools/glibc-lib").apply { mkdirs() },
                symlinksExecutable = true
            )
            val cmd = ServerProcess.buildServerCommand(
                nodeExecutable = File(tempRoot, "libnode.so"),
                serverMainJs = File(tempRoot, "server-main.js"),
                dirs = fakeDirs,
                port = 42123,
                tokenFile = File(tempRoot, "token.txt"),
                instance = null
            )
            assertTrue(cmd.contains("--file-watcher-polling=1000"))

            val eDir = ServerProcess.writeRuntimeDnsConfig(tempRoot, "1.1.1.1")
            assertTrue(File(eDir, "resolv.conf").readText().contains("options timeout:2 attempts:2 single-request-reopen ndots:0"))

            // 2. FolderPickerIpc validates open-url.req and blocks non-http(s) schemes
            val ipc = FolderPickerIpc(File(tempRoot, "ipc").apply { mkdirs() }, {})
            assertEquals(
                "http://127.0.0.1:5500/CarRent.html",
                ipc.parseOpenUrlRequest("""{"id":"1","action":"openUrl","url":"http://127.0.0.1:5500/CarRent.html"}""")
            )
            assertNull(ipc.parseOpenUrlRequest("""{"id":"2","action":"openUrl","url":"file:///etc/passwd"}"""))
            assertNull(ipc.parseOpenUrlRequest("""{"id":"3","action":"openUrl","url":"javascript:alert(1)"}"""))

            // 3. WebViewConfigurator routes non-workbench loopback ports externally while keeping workbench/webview internal
            assertFalse(WebViewConfigurator.shouldOpenUrlExternally(android.net.Uri.parse("http://127.0.0.1:42123/?tkn=abc"), 42123))
            assertFalse(WebViewConfigurator.shouldOpenUrlExternally(android.net.Uri.parse("http://uuid123.localhost:42123/pre/index.html"), 42123))
            assertTrue(WebViewConfigurator.shouldOpenUrlExternally(android.net.Uri.parse("http://127.0.0.1:5500/CarRent.html"), 42123))
            assertTrue(WebViewConfigurator.shouldOpenUrlExternally(android.net.Uri.parse("https://open-vsx.org/"), 42123))

            // 4. Assets checks for PET shim, networkInterfaces guard, xdg-open IPC, DNS resync, file sync, and UI fixes
            val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
            assertTrue(shimJs.contains("patchedNetworkInterfaces"))
            assertTrue(shimJs.contains("buildPetShimInvocation"))
            assertTrue(shimJs.contains("resolveXdgOpenUrl"))
            assertTrue(shimJs.contains("emitOpenUrlIpc"))
            assertTrue(shimJs.contains("vscodium-resize-sync"))

            val dnsJs = context.assets.open("shim/preload-network-dns.js").bufferedReader().use { it.readText() }
            assertTrue(dnsJs.contains("syncResolvConfIfChanged"))
            assertTrue(dnsJs.contains("STALE_FALLBACK_MAX_MS"))

            val trackerJs = context.assets.open("extensions/vscodium-folder-tracker/extension.js").bufferedReader().use { it.readText() }
            assertTrue(trackerJs.contains("syncWorkspaceFilesFromDisk"))
            assertFalse("Must never call refreshFilesExplorer because it forces Explorer view open", trackerJs.contains("workbench.files.action.refreshFilesExplorer"))
            assertFalse("Must never steal focus from active webview via showTextDocument", trackerJs.contains("showTextDocument"))

            val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
            val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
            assertTrue(mobileCss.contains(".restart-required"))
            assertTrue(mobileCss.contains(".extension-restart-required-label"))
            assertTrue(mobileCss.contains("""data-vsc-hide-title="true""""))
            assertTrue(mobileCss.contains(".monaco-workbench .monaco-grid-view"))
            assertTrue(mobileJs.contains("vscodium-resize-sync"))
            assertTrue(mobileJs.contains("syncActiveInputCaret"))
            assertTrue(mobileJs.contains("dismissStaleHoverTooltips"))

            val defaultsJson = org.json.JSONObject(
                context.assets.open("shim/mobile-defaults.json").bufferedReader().use { it.readText() }
            )
            assertEquals(1800, defaultsJson.optInt("workbench.hover.delay", 0))
            assertEquals(14, defaultsJson.optInt("workbench.tabs.experimental.fontSize", 0))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testEditorTabsTopBarWrappingCursorOverlaySyncAndNoForcedSwitch() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Unlimited non-shrinking horizontally scrollable editor tabs (disable preview reuse & tab limits)
        val defaultsJson = org.json.JSONObject(
            context.assets.open("shim/mobile-defaults.json").bufferedReader().use { it.readText() }
        )
        assertEquals("multiple", defaultsJson.optString("workbench.editor.showTabs"))
        assertFalse(defaultsJson.optBoolean("workbench.editor.wrapTabs", true))
        assertEquals("fit", defaultsJson.optString("workbench.editor.tabSizing"))
        assertFalse(defaultsJson.optBoolean("workbench.editor.enablePreview", true))
        assertFalse(defaultsJson.optBoolean("workbench.editor.enablePreviewFromQuickOpen", true))
        assertFalse(defaultsJson.optBoolean("workbench.editor.enablePreviewFromCodeNavigation", true))
        assertFalse(defaultsJson.optBoolean("workbench.editor.limit.enabled", true))

        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        assertTrue(mobileCss.contains(".tabs-and-actions-container > .monaco-scrollable-element"))
        assertTrue(mobileCss.contains(".tabs-container > .tab:not(.sticky-compact)"))
        assertTrue(mobileCss.contains(".modern-ui-tabs"))
        assertTrue(mobileCss.contains("min-width: 120px !important;"))
        assertTrue(mobileCss.contains("overflow-x: auto !important;"))
        assertTrue(mobileCss.contains(".editor-toolbars"))

        // 2. Top bar icon wrapping across sidebar views strip, composite title, and extension webview toolbars
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-views"]"""))
        assertTrue(mobileCss.contains("flex-wrap: wrap !important;"))
        assertTrue(mobileCss.contains(""".part.sidebar[data-vsc-custom-sidebar="true"]:not([data-vsc-hide-title="true"]) > .composite.title"""))

        val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
        assertTrue(shimJs.contains("data-vsc-webview-wrap-bar"))
        assertTrue(shimJs.contains("-webkit-text-size-adjust: 100% !important"))

        // 3. Transparent textarea cursor-to-backdrop synchronization in agent webviews
        assertTrue(shimJs.contains("syncTransparentTextareaOverlays"))
        assertTrue(shimJs.contains("syncOneTextareaOverlay"))

        // 4. Never force-switch sidebar back to Explorer or yank focus from active webview on disk sync
        val trackerJs = context.assets.open("extensions/vscodium-folder-tracker/extension.js").bufferedReader().use { it.readText() }
        assertFalse(trackerJs.contains("workbench.files.action.refreshFilesExplorer"))
        assertFalse(trackerJs.contains("showTextDocument"))
    }

    @Test
    fun testFloatingUiLayeringDiffHunksLiveServerTouchAndSidebarOverflow() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Floating UI Layering: modals, overlays, quick input, context view, dialogs must sit at z-index 2530–2595 (above drawer 60, webview 61, edge tab 65, rail 70)
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        assertTrue(mobileCss.contains("z-index: 2540 !important;"))
        assertTrue(mobileCss.contains("z-index: 2570 !important;"))
        assertTrue(mobileCss.contains("z-index: 2580 !important;"))
        assertTrue(mobileCss.contains("z-index: 2590 !important;"))
        assertTrue(mobileCss.contains("z-index: 2595 !important;"))
        assertTrue(mobileCss.contains(".quick-input-widget"))
        assertTrue(mobileCss.contains(".monaco-dialog-modal-block"))
        assertTrue(mobileCss.contains(".monaco-hover"))

        // 2. Editor actions bar in vertical view: row 1 next to tabs with horizontal scrolling
        assertTrue(mobileCss.contains(".tabs-and-actions-container > .editor-toolbars"))
        assertTrue(mobileCss.contains("overflow-x: auto !important;"))
        assertTrue(mobileCss.contains("-webkit-overflow-scrolling: touch !important;"))
        assertTrue(mobileCss.contains("max-width: min(50vw, 320px) !important;"))

        // 3. Activity Bar and Pane Header overflow collapse/expand styling
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-views-overflow"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-views-overflow-menu"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="pane-header-overflow"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="pane-header-overflow-menu"]"""))

        // 4. Mobile JS: Import File button injection, touch-to-mouseup direct dispatch for Live Server context menu, and pane header overflow layout
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        assertTrue(mobileJs.contains("ensureImportFileAction"))
        assertTrue(mobileJs.contains("import-action-item"))
        assertTrue(mobileJs.contains("togglePaneHeaderImportMenu"))
        assertTrue(mobileJs.contains("layoutPaneHeaderActionsOverflow"))
        assertTrue(mobileJs.contains("layoutAllPaneHeaderActionsOverflow"))
        assertTrue(mobileJs.contains("layoutCustomSidebarViewsOverflow"))
        assertTrue(mobileJs.contains("__vscTouchDispatchWired"))
        assertTrue(mobileJs.contains("new MouseEvent('mouseup'"))

        // 5. Preload Platform Shim: diff code pre exemption, diff container fluidity, isDiffOrCollapsibleEl guard, gio open support, and streaming workbench.js patch
        val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
        assertTrue(shimJs.contains("details pre, [class*=\"diff\" i] pre, [data-diff] pre, [data-diffs] pre"))
        assertTrue(shimJs.contains("max-height: none !important; overflow-y: visible !important;"))
        assertTrue(shimJs.contains("diffs-container, [data-diff], [data-diffs], [class*=\"diff\" i]"))
        assertTrue(shimJs.contains("isDiffOrCollapsibleEl"))
        assertTrue(shimJs.contains("'gio'"))
        assertTrue(shimJs.contains("patchWorkbenchJsStreamResponse"))
        assertTrue(shimJs.contains("4096"))
    }

    @Test
    fun testPolishImportBridgeLayeringResizeHysteresisAndCompressionGuard() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Native ImportActionBridge authorization & workspace containment helpers
        assertEquals("VSCodiumImportBridge", WebViewConfigurator.IMPORT_JS_INTERFACE_NAME)
        var requestedFiles = 0
        var requestedFolders = 0
        val bridge = WebViewConfigurator.ImportActionBridge(
            bridgeToken = "secret-import-token-1234",
            handler = object : WebViewConfigurator.ImportActionHandler {
                override fun onRequestImportFiles() { requestedFiles++ }
                override fun onRequestImportFolder() { requestedFolders++ }
            }
        )
        assertFalse(bridge.isAuthorized(null))
        assertFalse(bridge.isAuthorized(""))
        assertFalse(bridge.isAuthorized("secret-import-token-123"))
        assertFalse(bridge.isAuthorized("wrong-import-token-12345"))
        assertTrue(bridge.isAuthorized("secret-import-token-1234"))

        bridge.requestImportFiles("wrong-token")
        bridge.requestImportFolder("wrong-token")
        assertEquals(0, requestedFiles)
        assertEquals(0, requestedFolders)

        bridge.requestImportFiles("secret-import-token-1234")
        bridge.requestImportFolder("secret-import-token-1234")
        assertEquals(1, requestedFiles)
        assertEquals(1, requestedFolders)

        assertEquals("imported_item", InstanceActivity.sanitizeImportSegment("../.."))
        assertEquals("imported_item", InstanceActivity.sanitizeImportSegment(".."))
        assertEquals("imported_item", InstanceActivity.sanitizeImportSegment("."))
        assertEquals(".gitignore", InstanceActivity.sanitizeImportSegment(".gitignore"))
        assertEquals("__init__.py", InstanceActivity.sanitizeImportSegment("__init__.py"))
        assertEquals("a_b.txt", InstanceActivity.sanitizeImportSegment("a/b.txt"))
        val tempWorkspace = java.nio.file.Files.createTempDirectory("vsc_import_test").toFile()
        try {
            val dest = InstanceActivity.resolveContainedImportDestination(
                tempWorkspace,
                listOf("sub/dir", "../escape", "hello.py")
            )
            assertTrue(dest.canonicalPath.startsWith(tempWorkspace.canonicalPath + java.io.File.separator))
            assertEquals("hello.py", dest.name)
        } finally {
            tempWorkspace.deleteRecursively()
        }

        // 2. CSS: Floating UI top-layer widgets, portrait Editor Actions Bar non-clipping, expanded pane-header actions
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        assertTrue(mobileCss.contains(".overflowingContentWidgets > div"))
        assertTrue(mobileCss.contains(".context-view.fixed"))
        assertTrue(mobileCss.contains(".action-widget"))
        assertTrue(mobileCss.contains(".action-list-submenu-panel"))
        assertTrue(mobileCss.contains(".monaco-select-box-dropdown-container"))
        assertTrue(mobileCss.contains("overflow-x: clip !important;"))
        assertTrue(mobileCss.contains(".tabs-and-actions-container.wrapping .editor-toolbars"))
        assertTrue(mobileCss.contains("position: static !important;"))
        assertTrue(mobileCss.contains("max-width: min(46vw, 240px) !important;"))
        assertTrue(mobileCss.contains(".monaco-pane-view .pane.expanded > .pane-header > .actions"))

        // 3. JS: Native/browser import bridge, resize hysteresis intrinsic title fix, 110ms ActionMenuItem guard, rail clearance
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        assertTrue(mobileJs.contains("VSCodiumImportBridge"))
        assertTrue(mobileJs.contains("uploadImportedFileList"))
        assertTrue(mobileJs.contains("/__vscodium_import"))
        assertTrue(mobileJs.contains("titleEl.style.flex = '0 0 auto'"))
        assertTrue(mobileJs.contains("view.__vscOpenedAt"))
        assertTrue(mobileJs.contains("110 - elapsedSinceOpen"))
        assertTrue(mobileJs.contains("Math.round(overrideWidth) - 28"))

        // 4. Shim: Radix/accordion diff exemption, uncompressed stream/HTML patching, authenticated import endpoint
        val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
        assertTrue(shimJs.contains("[data-radix-collapsible-content]"))
        assertTrue(shimJs.contains("[data-state=\"open\"]"))
        assertTrue(shimJs.contains("cur.nodeType === 3"))
        assertTrue(shimJs.contains("delete req.headers['accept-encoding']"))
        assertTrue(shimJs.contains("handleWorkspaceImportRequest"))
        assertTrue(shimJs.contains("writeImportedFilesToWorkspace"))
        assertTrue(shimJs.contains("sanitizeImportRelativePath"))
    }

    @Test
    fun testEllipsisCleanupChunkedExtensionDownloadsKiloDiffAndPortraitToolbarScroll() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        val dnsJs = context.assets.open("shim/preload-network-dns.js").bufferedReader().use { it.readText() }
        val shimJs = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }

        // 1. UI overflow / ellipsis cleanup: no double "... ...", no phantom menubar ellipsis, no broken composite-title ellipsis proxy, working Application Menu & intrinsic title measurement
        assertFalse(mobileJs.contains("moreBtn.textContent = '...'"))
        assertTrue(mobileJs.contains("isMenuButtonHidden"))
        assertTrue(mobileJs.contains("codicon-menubar-more"))
        assertTrue(mobileJs.contains("views\\s+and\\s+more"))
        assertTrue(mobileJs.contains("triggerNativeControl"))
        assertTrue(mobileJs.contains("data-vsc-measuring"))
        assertTrue(mobileCss.contains("menubar-menu-items-holder"))
        assertTrue(mobileCss.contains("""pane-header[data-vsc-measuring="true"]"""))

        // 2. Smart routing & parallel 206 Range chunked downloads (zero hardcoded DNS or disabled TLS)
        assertTrue(dnsJs.contains("selectOptimalRecords"))
        assertTrue(dnsJs.contains("probeCandidateIps"))
        assertTrue(dnsJs.contains("executeChunkedDownloadFacade"))
        assertTrue(dnsJs.contains("parseContentRangeHeader"))
        assertTrue(dnsJs.contains("syncBuiltinESMExports"))
        assertTrue(dnsJs.contains("sc === 416"))
        assertTrue(dnsJs.contains("delete nextOpts.servername"))
        assertFalse(dnsJs.contains("8.8.8.8"))
        assertFalse(dnsJs.contains("1.1.1.1"))
        assertFalse(dnsJs.contains("rejectUnauthorized: false"))

        // 3. Kilo Code diff preview unblocking (service-worker worker requests + Pierre diff Shadow DOM + touch diff viewer action)
        assertTrue(shimJs.contains("patchWebviewServiceWorkerJs"))
        assertTrue(shimJs.contains("getAnyOuterIframeClient"))
        assertTrue(shimJs.contains("includeUncontrolled:!0,type:\"worker\""))
        assertTrue(shimJs.contains("adaptPierreDiffShadows"))
        assertTrue(shimJs.contains("content-visibility: visible !important"))
        assertTrue(shimJs.contains("""[data-slot="tool-trigger-actions"]"""))

        // 4. Editor Actions Bar horizontal touch scrolling in portrait view
        assertTrue(mobileCss.contains("width: max-content !important;"))
        assertTrue(mobileJs.contains(".title .editor-toolbars"))
        assertTrue(mobileJs.contains("Math.max(0, Math.min(overflow, stripStartLeft - stripDeltaX))"))

        // 5. No duplicate native activity bar icons leaking onto titlebar or extra toolbar-more ellipsis next to sidebar title
        assertTrue(mobileCss.contains(""".part.sidebar[data-vsc-custom-sidebar="true"] > .header-or-footer .composite-bar"""))
        assertTrue(mobileCss.contains(""".part.sidebar[data-vsc-custom-sidebar="true"] > .composite.title > .composite-bar-container"""))
        assertTrue(mobileCss.contains("top: -9999px !important;"))
        assertTrue(mobileCss.contains("min-width: 480px !important;"))
        assertFalse(mobileCss.contains(""".part.sidebar[data-vsc-custom-sidebar="true"] > .header-or-footer {
    position: fixed !important;
    top: 0 !important;"""))
        assertTrue(mobileJs.contains("codicon-toolbar-more"))
        assertTrue(mobileJs.contains("getSidebarSourceSignature"))
        assertFalse(mobileJs.contains("importBtn.innerHTML"))
    }

    @Test
    fun testHamburgerMenuExtensionIconsImportPersistenceAndFloatingTouchDismissal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }

        // 1. Hamburger Application Menu toggle, viewport clamping, and non-overflowing holder
        assertTrue(mobileJs.contains("isNativeMenubarOpen"))
        assertTrue(mobileJs.contains("dismissAllMenubarPopups"))
        assertTrue(mobileJs.contains("clampFloatingElementToViewport"))
        assertTrue(mobileJs.contains("clampAndWireMenubarHolders"))
        assertTrue(mobileJs.contains("__vscMenuWasOpenOnPress"))
        assertTrue(mobileCss.contains(".menubar-menu-items-holder .monaco-submenu"))
        assertTrue(mobileCss.contains("overflow: visible !important;\n    box-shadow: none !important;"))

        // 2. Skip ancestor-hidden activity bar duplicates & preserve extension icon CSS mask / background / SVG
        assertTrue(mobileJs.contains("isElementHiddenByAncestorDisplayNone"))
        assertTrue(mobileJs.contains("extractIconVisualMeta"))
        assertTrue(mobileJs.contains("webkitMaskImage"))
        assertTrue(mobileJs.contains("cloneNode(true)"))
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-view-btn"] > span"""))

        // 3. Persistent Explorer Import Files/Folders action & CSS centering
        assertTrue(mobileJs.contains(".explorer-folders-view"))
        assertTrue(mobileJs.contains("ensureAllExplorerImportActionsIfNeeded"))
        assertTrue(mobileCss.contains("""[data-vsc-role="import-action-item"] > .action-label"""))

        // 4. Comprehensive floating UI touch compatibility, action-widget/list dispatch, and outside-tap dismissal
        assertTrue(mobileJs.contains("action-list-submenu-panel"))
        assertTrue(mobileJs.contains(".monaco-list-row, .action-list-item"))
        assertTrue(mobileJs.contains("dismissQuickInputWidget"))
        assertTrue(mobileJs.contains("dismissDialogModal"))
        assertTrue(mobileJs.contains("clampAllFloatingWidgets"))
        assertTrue(mobileJs.contains("getVisualViewportHeight"))
        assertTrue(mobileJs.contains("customMenuDismissSuppressUntil"))
        assertTrue(mobileJs.contains("__vscBannerTapWired"))
        assertTrue(mobileCss.contains("--vsc-vv-h"))
        assertTrue(mobileCss.contains(".monaco-dialog-box .dialog-toolbar-row .action-label"))
        assertTrue(mobileCss.contains(".find-widget .codicon-widget-close"))
        assertTrue(mobileCss.contains(".notifications-center-header .action-label"))
    }

    @Test
    fun testSidebarStackingFloatingBackdropsAndTouchStability() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }

        // 1. Menubar popup stacking above Kilo Code webview & resize handle
        assertTrue(mobileJs.contains("syncMenubarOpenAttr"))
        assertTrue(mobileJs.contains("data-vsc-menubar-open"))
        assertTrue(mobileJs.contains("data-vsc-has-sidebar-wv"))
        assertTrue(mobileCss.contains("""html[data-vsc-menubar-open="true"]"""))
        assertTrue(mobileCss.contains("""data-vsc-has-sidebar-wv="true""""))
        assertTrue(mobileCss.contains("""html[data-vsc-menubar-open="true"][data-vsc-drawer-mode="true"][data-vsc-drawer-open="true"] [data-vsc-role="sidebar-handle"]"""))

        // 2. Non-leaky floating backdrops & overlay edge-swipe suppression
        assertTrue(mobileJs.contains("syncFloatingBackdrops"))
        assertTrue(mobileJs.contains("vsc-floating-backdrop"))
        assertTrue(mobileJs.contains("quick-input-backdrop"))
        assertTrue(mobileJs.contains("anyOverlayOpen"))
        assertTrue(mobileCss.contains("""[data-vsc-role="quick-input-backdrop"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="vsc-floating-backdrop"]"""))
        assertTrue(mobileCss.contains("touch-action: pan-y !important;"))

        // 3. Extension icon CSS stylesheet lookup + clean SVG fallback (no "FI" letters) + tap-stable DOM reuse
        assertTrue(mobileJs.contains("extractCssMaskFromStyleSheets"))
        assertTrue(mobileJs.contains("createGenericExtensionSvg"))
        assertTrue(mobileJs.contains("__vscProxiedSig"))
        assertTrue(mobileJs.contains("__vscSourceSig"))

        // 4. Hitbox clearance, touch feedback, and hover containment
        assertTrue(mobileCss.contains("@media (hover: hover)"))
        assertTrue(mobileCss.contains("""[data-vsc-role="sidebar-view-btn"]:active"""))
        assertTrue(mobileCss.contains("right: 18px !important;"))
        assertTrue(mobileCss.contains("width: 32px !important;"))
    }

    @Test
    fun testWrappedContextViewsSubmenusTitlePopupStackingAndDropdownHostGrace() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }

        // 1. Wrapped .context-view-block / submenu touch dispatch & mousedown bubble isolation
        assertTrue(mobileJs.contains("stopBubbleToMenubarButton"))
        assertTrue(mobileJs.contains("isInsideMenuPopupInBlock"))
        assertTrue(mobileJs.contains("ownerView.__vscTouchDispatchWired"))
        assertTrue(mobileJs.contains("isPopupViewStillOpen"))
        assertTrue(mobileJs.contains("clampPopupOrSubmenuToViewport"))
        assertTrue(mobileJs.contains(".monaco-submenu, .action-list-submenu-panel"))

        // 2. Sidebar composite title popup visibility, inner dropdown click targeting & temp host grace
        assertTrue(mobileJs.contains("data-vsc-title-menu-open"))
        assertTrue(mobileJs.contains("innerDropdownTarget"))
        assertTrue(mobileJs.contains("dropdownOpenedNow"))
        assertTrue(mobileJs.contains("menuOpenedNow"))
        assertTrue(mobileJs.contains("__vscTempHostUntil"))

        // 3. Coordinate-scoped backdrop ghost-click suppression & pane-header action guards
        assertTrue(mobileJs.contains("armCustomMenuDismissSuppress"))
        assertTrue(mobileJs.contains("customMenuDismissPos"))
        assertTrue(mobileJs.contains("wireActionButtonDirectTap(overflowLi"))
        assertTrue(mobileJs.contains("wireActionButtonDirectTap(importLi"))
        assertTrue(mobileJs.contains("e.target === paneHeader"))

        // 4. CSS stacking and visibility rules for pane menus, composite-title popups, and submenus
        assertTrue(mobileCss.contains(""".split-view-view:has(> .pane[data-vsc-pane-menu-open="true"])"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="pane-header-overflow"] > .action-label"""))
        assertTrue(mobileCss.contains("""data-vsc-title-menu-open="true""""))
        assertTrue(mobileCss.contains("z-index: 2591 !important;"))
        assertTrue(mobileCss.contains(".menubar-menu-items-holder .monaco-submenu"))
        assertTrue(mobileCss.contains("visibility: visible !important;"))
    }

    @Test
    fun testContinuousSidebarResizePersistenceMigrationAndBadge() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }

        // 1. Continuous 51%-85% constants and shared viewport-width percentage math
        assertTrue(mobileJs.contains("SIDEBAR_MIN_PCT = 51"))
        assertTrue(mobileJs.contains("SIDEBAR_MAX_PCT = 85"))
        assertTrue(mobileJs.contains("SIDEBAR_MID_PCT = 68"))
        assertTrue(mobileJs.contains("getViewportWidthPx"))
        assertTrue(mobileJs.contains("clampSidebarPct"))
        assertTrue(mobileJs.contains("pctToSidebarWidthPx"))
        assertTrue(mobileJs.contains("pxToSidebarPct"))
        assertTrue(mobileJs.contains("computeSidebarPctFromWidthPx"))

        // 2. Legacy preset migration ('half' -> 51, 'wide' -> 85) and removal of preset snapping
        assertTrue(mobileJs.contains("if (raw === 'wide')"))
        assertTrue(mobileJs.contains("return saveSidebarPct(orient, SIDEBAR_MAX_PCT);"))
        assertTrue(mobileJs.contains("if (raw === 'half')"))
        assertTrue(mobileJs.contains("return saveSidebarPct(orient, SIDEBAR_MIN_PCT);"))
        assertFalse("Preset snapping helpers must be removed", mobileJs.contains("getSavedSidebarPreset"))
        assertFalse("Preset snapping helpers must be removed", mobileJs.contains("saveSidebarPreset"))
        assertFalse("Snap threshold logic must be removed", mobileJs.contains("wideThreshold"))
        assertFalse("Snap trace events must be removed", mobileJs.contains("sidebar-snap"))

        // 3. Frame-paced (~16ms) throttled live badge update during drag (without rAF per CI guards), midpoint (<68%) toggle shortcut, and non-resetting edge reopen
        assertTrue(mobileJs.contains("scheduleBadgeUpdate"))
        assertTrue(mobileJs.contains("BADGE_FRAME_INTERVAL_MS"))
        assertTrue(mobileJs.contains("badgeThrottleTimer"))
        assertTrue(mobileJs.contains("cancelScheduledBadgeUpdate"))
        assertFalse("workbench-mobile.js must stay free of requestAnimationFrame per verify-ci-guards", mobileJs.contains("requestAnimationFrame"))
        assertTrue(mobileJs.contains("currentPct < SIDEBAR_MID_PCT ? SIDEBAR_MAX_PCT : SIDEBAR_MIN_PCT"))
        assertTrue(mobileJs.contains("if (finalW < closeThreshold || (finalW < minW && vx < -0.45 && dx < -32))"))
        assertTrue(mobileJs.contains("traceInput('sidebar-resize', 'rail-drag'"))

        // 4. CSS does not clip or fight --vsc-sidebar-w across 51%-85%
        assertTrue(mobileCss.contains("width: var(--vsc-sidebar-w, 51vw) !important;"))
        assertTrue(mobileCss.contains("max-width: 100vw !important;"))
        assertFalse("Fixed 176px min-width must not override 51% width", mobileCss.contains("min(176px, calc(100vw - 48px))"))
    }

    @Test
    fun testPatchWorkbenchHtmlEscapesDollarReplacementPatterns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preloadShim = context.assets.open("shim/preload-platform-shim.js").bufferedReader().use { it.readText() }
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }

        // workbench-mobile.js contains e.key === '$', forming "$'" which String.prototype.replace
        // expands to post-match HTML if passed as a string replacement instead of a function.
        assertTrue(mobileJs.contains("e.key === '\$'"))
        assertTrue(
            "patchWorkbenchHtml must use a replacer function for </head> injection",
            preloadShim.contains("patched.replace(/<\\/head>/i, function()")
        )
        assertFalse(
            "String replacement for </head> must not be used directly",
            preloadShim.contains("patched.replace('</head>', injection")
        )
    }
}

