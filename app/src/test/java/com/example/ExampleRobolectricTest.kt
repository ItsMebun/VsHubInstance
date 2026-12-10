package com.example

import android.content.Context
import android.net.Uri
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @Test
    fun testAppName() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("VSCodium Android", appName)
    }

    @Test
    fun testCutoutModeIntegerResourceOnApi34() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // values-v30/themes.xml overrides window_cutout_mode to 3 (LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS)
        assertEquals(3, context.resources.getInteger(R.integer.window_cutout_mode))
    }

    @Test
    fun testWebViewConfiguratorUsesHardwareLayerAndMobileViewport() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)
        val bridge = ClipboardBridge(context, "test-token")

        WebViewConfigurator.configure(
            webView = webView,
            fileChooserHandler = null,
            renderProcessGoneHandler = null,
            clipboardBridge = bridge
        )

        assertNotEquals(View.LAYER_TYPE_SOFTWARE, webView.layerType)
        assertFalse(webView.settings.useWideViewPort)
        assertFalse(webView.settings.loadWithOverviewMode)
        assertEquals(100, webView.settings.textZoom)
        assertTrue(webView.settings.mediaPlaybackRequiresUserGesture)
        assertTrue(webView.isFocusable)
        assertTrue(webView.isFocusableInTouchMode)
    }

    @Test
    fun testClipboardBridgeTokenAndRoundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bridge = ClipboardBridge(context, "secret123")

        assertFalse(bridge.copyToClipboard("wrong", "hello"))
        assertFalse(bridge.copyToClipboard(null, "hello"))
        assertNull(bridge.readFromClipboard("wrong"))

        assertTrue(bridge.copyToClipboard("secret123", "copied text"))
        assertTrue(bridge.hasClipboardText("secret123"))
        assertEquals("copied text", bridge.readFromClipboard("secret123"))
    }

    @Test
    fun testServerInstallerSeedsShProfileWithoutClobberingCustomSettings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testUserData = File(context.cacheDir, "test_userdata_${System.nanoTime()}").apply { mkdirs() }
        val userDir = File(testUserData, "User").apply { mkdirs() }
        val existingSettings = JSONObject().apply {
            put("editor.fontSize", 15)
        }
        File(userDir, "settings.json").writeText(existingSettings.toString())

        ServerInstaller.seedDefaultSettingsIfNeeded(testUserData)

        val userJson = JSONObject(File(userDir, "settings.json").readText())
        assertEquals(15, userJson.getInt("editor.fontSize"))
        assertTrue(userJson.has("files.dialog.defaultPath"))
        assertEquals("sh", userJson.getString("terminal.integrated.defaultProfile.linux"))
        assertEquals(
            "/system/bin/sh",
            userJson.getJSONObject("terminal.integrated.profiles.linux")
                .getJSONObject("sh")
                .getString("path")
        )

        val machineJson = JSONObject(File(File(testUserData, "Machine"), "settings.json").readText())
        assertEquals("sh", machineJson.getString("terminal.integrated.defaultProfile.linux"))
        assertEquals(
            "/system/bin/sh",
            machineJson.getJSONObject("terminal.integrated.profiles.linux")
                .getJSONObject("sh")
                .getString("path")
        )
        testUserData.deleteRecursively()
    }

    @Test
    fun testServerInstallerSeedsBothUserDataAndServerDataMachineSettings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testBase = File(context.cacheDir, "test_dual_seed_${System.nanoTime()}").apply { mkdirs() }
        val testServerData = File(testBase, "server-data").apply { mkdirs() }
        val testUserData = File(testBase, "user-data").apply { mkdirs() }

        ServerInstaller.seedDefaultSettingsIfNeeded(testServerData, testUserData)

        // 1. Check userDataDir/User/settings.json
        val userFile = File(testUserData, "User/settings.json")
        assertTrue("User settings should exist", userFile.exists())
        val userJson = JSONObject(userFile.readText())
        assertEquals("sh", userJson.getString("terminal.integrated.defaultProfile.linux"))

        // 2. Check userDataDir/Machine/settings.json
        val userMachineFile = File(testUserData, "Machine/settings.json")
        assertTrue("User Machine settings should exist", userMachineFile.exists())
        val userMachineJson = JSONObject(userMachineFile.readText())
        assertEquals("sh", userMachineJson.getString("terminal.integrated.defaultProfile.linux"))

        // 3. Check serverDataDir/data/Machine/settings.json (where REH server.main.ts looks)
        val serverMachineFile = File(testServerData, "data/Machine/settings.json")
        assertTrue("Server Machine settings should exist at data/Machine/settings.json", serverMachineFile.exists())
        val serverMachineJson = JSONObject(serverMachineFile.readText())
        assertEquals("sh", serverMachineJson.getString("terminal.integrated.defaultProfile.linux"))
        assertEquals(
            "/system/bin/sh",
            serverMachineJson.getJSONObject("terminal.integrated.profiles.linux")
                .getJSONObject("sh")
                .getString("path")
        )

        testBase.deleteRecursively()
    }

    @Test
    fun testServerInstallerDirectoriesAndAppPrivateWorkspace() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = ServerInstaller.ensureInstalled(context)

        when (result) {
            is ServerInstaller.InstallResult.Success -> {
                assertTrue(result.dirs.homeDir.exists())
                assertTrue(result.dirs.tmpDir.exists())
                assertTrue(result.dirs.userDataDir.exists())
                assertTrue(result.dirs.extensionsDir.exists())
                assertTrue(result.dirs.serverDataDir.exists())
                assertTrue(result.dirs.workspaceDir.exists())
                // Ensure default workspace is strictly in app-private storage, preventing FUSE symlink EPERM
                assertTrue(
                    "Workspace should be inside context.filesDir",
                    result.dirs.workspaceDir.absolutePath.startsWith(context.filesDir.absolutePath)
                )
                assertTrue(result.dirs.shimFile.exists())
                assertTrue(result.dirs.caCertFile.exists())
            }
            is ServerInstaller.InstallResult.Error -> {
                assertTrue(
                    result.message.contains("VSCodium server archive") ||
                        result.message.contains("not found")
                )
            }
        }
    }

    @Test
    fun testPlatformShimContent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shimFile = File(context.filesDir, "preload-platform-shim.js")
        ServerInstaller.ensureInstalled(context)

        assertTrue(shimFile.exists())
        val content = shimFile.readText()
        assertTrue(content.contains("linux"))
        assertTrue(content.contains("process.platform"))
    }

    @Test
    fun testWebViewConfiguratorRetryHandlerAndErrorHandlerCallbacks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)

        var retryCalled = false
        var errorCalledWithUrl = ""
        var errorCalledWithCode = 0

        val retryHandler = object : WebViewConfigurator.RetryHandler {
            override fun onRetryServer() {
                retryCalled = true
            }
        }

        val errorHandler = object : WebViewConfigurator.ErrorHandler {
            override fun onMainFrameLoadError(errorCode: Int, description: String, failingUrl: String) {
                errorCalledWithCode = errorCode
                errorCalledWithUrl = failingUrl
            }
        }

        WebViewConfigurator.configure(
            webView = webView,
            fileChooserHandler = null,
            renderProcessGoneHandler = null,
            clipboardBridge = null,
            retryHandler = retryHandler,
            errorHandler = errorHandler
        )

        val client = webView.webViewClient
        assertNotNull(client)

        // Test custom scheme vscodium://retry triggers onRetryServer()
        val retryRequest = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse("vscodium://retry")
            override fun isForMainFrame(): Boolean = true
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = false
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): Map<String, String>? = null
        }
        val consumed = client.shouldOverrideUrlLoading(webView, retryRequest)
        assertTrue("vscodium://retry should be handled and consumed", consumed)
        assertTrue("RetryHandler.onRetryServer should have been invoked", retryCalled)

        // Test main-frame localhost load error triggers onMainFrameLoadError via onReceivedError overload
        @Suppress("DEPRECATION")
        client.onReceivedError(webView, -2, "net::ERR_CONNECTION_REFUSED", "http://127.0.0.1:8080/?tkn=test")
        assertEquals(-2, errorCalledWithCode)
        assertTrue(errorCalledWithUrl.contains("127.0.0.1:8080"))
    }

    @Test
    fun testServerProcessLogTailAndBuffer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testDirs = ServerInstaller.ServerDirs(
            serverDir = File(context.cacheDir, "test_server"),
            homeDir = File(context.cacheDir, "home"),
            tmpDir = File(context.cacheDir, "tmp"),
            userDataDir = File(context.cacheDir, "user_data"),
            extensionsDir = File(context.cacheDir, "ext"),
            serverDataDir = File(context.cacheDir, "server_data"),
            workspaceDir = File(context.cacheDir, "workspace"),
            shimFile = File(context.cacheDir, "shim.js"),
            caCertFile = File(context.cacheDir, "cacert.pem")
        )
        testDirs.serverDataDir.mkdirs()

        val serverProcess = ServerProcess(
            context = context,
            dirs = testDirs,
            onReady = { _, _ -> },
            onError = { _ -> }
        )

        // Test initial log tail is empty
        val initialTail = serverProcess.getLogTail(10)
        assertEquals("", initialTail)

        // Write directly to server.log and verify getLogTail reads from it
        val logFile = File(testDirs.serverDataDir, "server.log")
        logFile.writeText("Line 1\nLine 2\nLine 3\nLine 4\nLine 5\n")
        val fileTail = serverProcess.getLogTail(3)
        assertTrue(fileTail.contains("Line 3"))
        assertTrue(fileTail.contains("Line 4"))
        assertTrue(fileTail.contains("Line 5"))
        assertFalse(fileTail.contains("Line 1"))

        // Test in-memory logging
        serverProcess.appendLogForTesting("Memory Line 6")
        val memTail = serverProcess.getLogTail(2)
        assertTrue(memTail.contains("Memory Line 6"))

        testDirs.serverDataDir.deleteRecursively()
    }

    @Test
    fun testStoragePathResolverPrimaryAndSdCard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val primaryRoot = File(context.cacheDir, "test_primary").apply { mkdirs() }
        val myCodeDir = File(primaryRoot, "Documents/MyCode").apply { mkdirs() }

        val storageRoot = File(context.cacheDir, "test_storage").apply { mkdirs() }
        val sdCardDir = File(storageRoot, "1234-ABCD/Projects").apply { mkdirs() }

        val resolvedPrimary = StoragePathResolver.resolveDocumentIdToPath(
            docId = "primary:Documents/MyCode",
            primaryRootOverride = primaryRoot
        )
        assertEquals(myCodeDir.canonicalPath, resolvedPrimary)

        val resolvedSd = StoragePathResolver.resolveDocumentIdToPath(
            docId = "1234-ABCD:Projects",
            storageRootOverride = storageRoot
        )
        assertEquals(sdCardDir.canonicalPath, resolvedSd)

        primaryRoot.deleteRecursively()
        storageRoot.deleteRecursively()
    }

    @Test
    fun testStoragePathResolverForeignAuthorityAndTraversal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val primaryRoot = File(context.cacheDir, "test_primary_traversal").apply { mkdirs() }

        // Foreign authority rejected
        val foreignUri = Uri.parse("content://com.android.providers.downloads.documents/tree/download%3A123")
        assertNull(StoragePathResolver.resolveTreeUriToPath(foreignUri))

        // Path traversal outside volume root rejected
        val traversalResult = StoragePathResolver.resolveDocumentIdToPath(
            docId = "primary:Documents/../../etc/passwd",
            primaryRootOverride = primaryRoot
        )
        assertNull(traversalResult)

        // Invalid document ID format rejected
        assertNull(StoragePathResolver.resolveDocumentIdToPath("invalid_no_colon", primaryRootOverride = primaryRoot))
        assertNull(StoragePathResolver.resolveDocumentIdToPath("unknown_volume:path", primaryRootOverride = primaryRoot))

        primaryRoot.deleteRecursively()
    }

    @Test
    fun testFolderPickerIpcRequestIdParsingAndResponse() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testIpcDir = File(context.cacheDir, "test_ipc_${System.nanoTime()}").apply { mkdirs() }

        val ipc = FolderPickerIpc(testIpcDir) {}

        assertEquals("req_123", ipc.parseRequestId("""{"id":"req_123"}"""))
        assertEquals("req_abc_456", ipc.parseRequestId("""{"id":"req_abc_456","other":123}"""))
        assertNull(ipc.parseRequestId("{}"))
        assertNull(ipc.parseRequestId("""{"id":""}"""))
        assertNull(ipc.parseRequestId("not a json string"))

        // Test sending response writes atomic JSON file
        ipc.sendResponse("req_789", "/storage/emulated/0/Documents/Test")
        val resFile = File(testIpcDir, "pick-folder.res")
        assertTrue("pick-folder.res should exist", resFile.exists())

        val resJson = JSONObject(resFile.readText())
        assertEquals("req_789", resJson.getString("id"))
        assertEquals("/storage/emulated/0/Documents/Test", resJson.getString("path"))

        // Test null path response
        ipc.sendResponse("req_null", null)
        val nullResJson = JSONObject(resFile.readText())
        assertEquals("req_null", nullResJson.getString("id"))
        assertTrue(nullResJson.isNull("path"))

        testIpcDir.deleteRecursively()
    }

    @Test
    fun testInstallBuiltinExtensionsFromAssets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testServerDir = File(context.cacheDir, "test_server_ext_${System.nanoTime()}").apply { mkdirs() }

        ServerInstaller.installBuiltinExtensionsFromAssets(context, testServerDir)

        val extPkg = File(testServerDir, "extensions/vscodium-open-folder/package.json")
        val extJs = File(testServerDir, "extensions/vscodium-open-folder/extension.js")

        assertTrue("package.json should be installed", extPkg.exists())
        assertTrue("extension.js should be installed", extJs.exists())

        val pkgJson = JSONObject(extPkg.readText())
        assertEquals("vscodium-open-folder", pkgJson.getString("name"))

        testServerDir.deleteRecursively()
    }
}
