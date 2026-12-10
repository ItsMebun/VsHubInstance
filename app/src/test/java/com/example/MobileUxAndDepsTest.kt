package com.example

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MobileUxAndDepsTest {

    private fun buildSyntheticVsix(
        publisher: String,
        name: String,
        version: String,
        dependencies: List<String> = emptyList(),
        extensionPack: List<String> = emptyList()
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            val pkg = org.json.JSONObject().apply {
                put("name", name)
                put("publisher", publisher)
                put("displayName", "$publisher.$name")
                put("version", version)
                put("main", "./out/extension.js")
                if (dependencies.isNotEmpty()) {
                    put("extensionDependencies", org.json.JSONArray(dependencies))
                }
                if (extensionPack.isNotEmpty()) {
                    put("extensionPack", org.json.JSONArray(extensionPack))
                }
            }
            zos.putNextEntry(ZipEntry("extension/package.json"))
            zos.write(pkg.toString().toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("extension/out/extension.js"))
            zos.write("exports.activate = function() {};\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun buildSyntheticTgz(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        GzipCompressorOutputStream(baos).use { gzos ->
            TarArchiveOutputStream(gzos).use { taos ->
                taos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((path, content) in entries) {
                    val entry = TarArchiveEntry(path)
                    entry.size = content.size.toLong()
                    taos.putArchiveEntry(entry)
                    taos.write(content)
                    taos.closeArchiveEntry()
                }
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun testEditorWebViewFocusTrapDpadArrowsSelectAllAndDeleteHandling() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dispatchedScripts = java.util.Collections.synchronizedList(mutableListOf<String>())
        val wv = object : EditorWebView(context) {
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                assertEquals("evaluateJavascript must run on main thread", android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                dispatchedScripts.add(script)
            }
        }
        val token = "tok-editor-123"
        val injector = WebKeyInjector(token)
        wv.keyInjector = injector

        // When NONE is focused, focusSearch does not lock to WebView
        assertEquals(WebKeyInjector.FocusKind.NONE, injector.focusKind)

        // When MONACO is focused, focusSearch traps all 4 directional directions inside EditorWebView
        injector.onEditableFocusKindChanged(token, "monaco")
        assertTrue(injector.isEditableOrTerminalFocused)
        assertSame(wv, wv.focusSearch(View.FOCUS_LEFT))
        assertSame(wv, wv.focusSearch(View.FOCUS_RIGHT))
        assertSame(wv, wv.focusSearch(View.FOCUS_UP))
        assertSame(wv, wv.focusSearch(View.FOCUS_DOWN))
        assertSame(wv, wv.focusSearch(wv, View.FOCUS_DOWN))

        // Arrow keys dispatch ArrowLeft/Right/Up/Down cleanly
        for (code in listOf(
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN
        )) {
            assertTrue(wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            assertTrue(wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
        }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(dispatchedScripts.any { it.contains("ArrowLeft") })
        assertTrue(dispatchedScripts.any { it.contains("ArrowRight") })
        assertTrue(dispatchedScripts.any { it.contains("ArrowUp") })
        assertTrue(dispatchedScripts.any { it.contains("ArrowDown") })

        // Backspace with active selection triggers deleteSelection instead of leaving text behind
        dispatchedScripts.clear()
        injector.onEditorSelectionChanged(token, true)
        assertTrue(wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(dispatchedScripts.any { it.contains("performEditAction") && it.contains("deleteSelection") })

        // InputConnection context menu SelectAll + deleteSurroundingText
        val outAttrs = EditorInfo()
        val ic = wv.onCreateInputConnection(outAttrs)
        assertNotNull(ic)
        assertTrue((outAttrs.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI) != 0)
        dispatchedScripts.clear()
        assertTrue(ic!!.performContextMenuAction(android.R.id.selectAll))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(dispatchedScripts.any { it.contains("performEditAction") && it.contains("selectAll") })

        dispatchedScripts.clear()
        assertTrue(ic.deleteSurroundingText(1, 0))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(dispatchedScripts.any { it.contains("performEditAction") && it.contains("deleteSelection") })

        // Simulate Chromium ImeThread calling sendKeyEvent & deleteSurroundingText off the main thread
        dispatchedScripts.clear()
        injector.onEditorSelectionChanged(token, false)
        injector.onEditableFocusKindChanged(token, "monaco")
        var bgError: Throwable? = null
        val imeThread = Thread({
            try {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
                injector.onEditableFocusKindChanged(token, "terminal")
                ic.deleteSurroundingText(1, 0)
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                ic.performContextMenuAction(android.R.id.selectAll)
            } catch (t: Throwable) {
                bgError = t
            }
        }, "ImeThread")
        imeThread.start()
        imeThread.join(5000)
        assertNull("ImeThread key dispatch must not throw", bgError)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(dispatchedScripts.any { it.contains("ArrowRight") })
        assertTrue(dispatchedScripts.any { it.contains("ArrowDown") })
        assertTrue(dispatchedScripts.any { it.contains("dispatchKey") && it.contains("Backspace") })
        assertTrue(dispatchedScripts.any { it.contains("performEditAction") && it.contains("selectAll") })

        // Destroyed WebView drops further JS dispatches without throwing
        wv.destroy()
        dispatchedScripts.clear()
        injector.dispatchRawKey(wv, "ArrowUp", "ArrowUp", 38)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Destroyed WebView must not evaluate scripts", dispatchedScripts.isEmpty())
    }

    @Test
    fun testCrashLoggerRenderProcessGoneAndManifestConfigChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = CrashLogger.logFile(context)
        if (file.exists()) file.delete()

        CrashLogger.log(context, "TEST_CRASH", "Simulated bridge error", RuntimeException("boom"))
        val tail = CrashLogger.readTail(context, maxLines = 200)
        assertTrue(tail.contains("[TEST_CRASH]"))
        assertTrue(tail.contains("Simulated bridge error"))

        // Verify InstanceActivity declares required configChanges flags so soft/hardware keyboard toggles don't recreate it
        val actInfo = context.packageManager.getActivityInfo(
            android.content.ComponentName(context, InstanceActivity::class.java),
            0
        )
        val cfg = actInfo.configChanges
        val requiredFlags = android.content.pm.ActivityInfo.CONFIG_KEYBOARD or
            android.content.pm.ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
            android.content.pm.ActivityInfo.CONFIG_ORIENTATION or
            android.content.pm.ActivityInfo.CONFIG_SCREEN_SIZE or
            android.content.pm.ActivityInfo.CONFIG_NAVIGATION
        assertEquals(requiredFlags, cfg and requiredFlags)

        // Verify WebViewConfigurator onRenderProcessGone notifies handler with crash metadata and logs it
        val wv = android.webkit.WebView(context)
        var capturedDidCrash: Boolean? = null
        var capturedPriority: Int? = null
        WebViewConfigurator.configure(
            webView = wv,
            fileChooserHandler = null,
            renderProcessGoneHandler = object : WebViewConfigurator.RenderProcessGoneHandler {
                override fun onRenderProcessGone(didCrash: Boolean, rendererPriorityAtExit: Int?) {
                    capturedDidCrash = didCrash
                    capturedPriority = rendererPriorityAtExit
                }
            }
        )
        val client = wv.webViewClient
        val detail = object : android.webkit.RenderProcessGoneDetail() {
            override fun didCrash(): Boolean = true
            override fun rendererPriorityAtExit(): Int = android.webkit.WebView.RENDERER_PRIORITY_IMPORTANT
        }
        assertTrue(client.onRenderProcessGone(wv, detail))
        assertEquals(true, capturedDidCrash)
        assertEquals(android.webkit.WebView.RENDERER_PRIORITY_IMPORTANT, capturedPriority)
        val logAfter = CrashLogger.readTail(context, maxLines = 200)
        assertTrue(logAfter.contains("[RENDERER_GONE]"))
    }

    @Test
    fun testWorkbenchMobileJsAndCssHaveEditorMenuAndTermuxSelectionWithoutCiViolations() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mobileJs = context.assets.open("shim/workbench-mobile.js").bufferedReader().use { it.readText() }
        val mobileCss = context.assets.open("shim/workbench-mobile.css").bufferedReader().use { it.readText() }
        val defaultsJson = context.assets.open("shim/mobile-defaults.json").bufferedReader().use { it.readText() }
        val defaultsObj = org.json.JSONObject(defaultsJson)

        // Terminal scrollback & smooth scrolling defaults
        assertTrue(defaultsObj.optInt("terminal.integrated.scrollback", 0) >= 5000)
        assertTrue(defaultsObj.optBoolean("terminal.integrated.smoothScrolling", false))

        // Editor floating long-press menu & draggable selection handles
        assertTrue(mobileJs.contains("editor-touch-menu"))
        assertTrue(mobileJs.contains("editor-touch-btn"))
        assertTrue(mobileJs.contains("editor-handle-start"))
        assertTrue(mobileJs.contains("editor-handle-end"))
        assertTrue(mobileJs.contains("id: 'undo'"))
        assertTrue(mobileCss.contains("""[data-vsc-role="editor-touch-menu"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="editor-touch-btn"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="editor-handle-start"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="editor-handle-end"]"""))

        // Termux-style touch selection handles, keyboard selection mode, full-surface scrolling, and jump-to-bottom button
        assertTrue(mobileJs.contains("term-touch-menu"))
        assertTrue(mobileJs.contains("term-handle-start"))
        assertTrue(mobileJs.contains("term-handle-end"))
        assertTrue(mobileJs.contains("term-sel-cursor"))
        assertTrue(mobileJs.contains("term-sel-badge"))
        assertTrue(mobileJs.contains("term-sel-status"))
        assertTrue(mobileJs.contains("term-jump-bottom"))
        assertTrue(mobileJs.contains("startTermMomentum"))
        assertFalse(mobileJs.contains("if (!termTouchSession.isOnScreen)"))
        assertTrue(mobileCss.contains("""[data-vsc-role="term-touch-menu"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="term-handle-start"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="term-handle-end"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="term-sel-cursor"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="term-sel-badge"]"""))
        assertTrue(mobileCss.contains("""[data-vsc-role="term-jump-bottom"]"""))

        // CI guards on mobile assets
        val strippedJs = mobileJs
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("//[^\\n]*"), "")
        assertFalse(strippedJs.contains("MutationObserver"))
        assertFalse(strippedJs.contains("requestAnimationFrame"))
        assertFalse(strippedJs.contains("setInterval"))
        val strippedCss = mobileCss.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        assertFalse(strippedCss.contains("backdrop-filter"))
    }

    @Test
    fun testOpenVsxParsesDependenciesAndInstallerReconcilesRecursiveDepsGracefully() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rootVsix = buildSyntheticVsix(
            publisher = "acme",
            name = "parent",
            version = "1.2.0",
            dependencies = listOf("acme.helper-dep", "vscode.git", "acme.missing-opt"),
            extensionPack = listOf("acme.pack-member")
        )
        val helperVsix = buildSyntheticVsix("acme", "helper-dep", "2.0.0")
        val packVsix = buildSyntheticVsix("acme", "pack-member", "3.1.0")

        val transport = object : OpenVsxClient.HttpTransport {
            override fun getText(url: String, timeoutMs: Int): String = when {
                url.contains("/acme/parent") && !url.contains("/universal/") && !url.contains("/linux-arm64/") ->
                    """{"namespace":"acme","name":"parent","version":"1.2.0","displayName":"Parent Ext","dependencies":[{"namespace":"acme","extension":"helper-dep"}],"bundledExtensions":[],"files":{"download":"https://open-vsx.org/dl/parent.vsix"}}"""
                url.contains("/acme/helper-dep") && !url.contains("/linux-arm64/") ->
                    """{"namespace":"acme","name":"helper-dep","version":"2.0.0","displayName":"Helper Dep","files":{"download":"https://open-vsx.org/dl/helper.vsix"}}"""
                url.contains("/acme/pack-member") && !url.contains("/linux-arm64/") ->
                    """{"namespace":"acme","name":"pack-member","version":"3.1.0","displayName":"Pack Member","files":{"download":"https://open-vsx.org/dl/pack.vsix"}}"""
                else -> throw OpenVsxException("HTTP 404 for $url", httpCode = 404)
            }

            override fun headContentLength(url: String, timeoutMs: Int): Long? = null

            override fun getBytes(url: String, timeoutMs: Int): ByteArray? = when {
                url.endsWith("parent.vsix") -> rootVsix
                url.endsWith("helper.vsix") -> helperVsix
                url.endsWith("pack.vsix") -> packVsix
                else -> null
            }
        }

        val client = OpenVsxClient(httpTransport = transport)
        val tmpRoot = Files.createTempDirectory("ext_rec_test").toFile()
        try {
            val extDir = File(tmpRoot, "extensions").apply { mkdirs() }
            val tmpDir = File(tmpRoot, "tmp").apply { mkdirs() }
            val record = InstanceRecord(
                id = java.util.UUID.randomUUID().toString(),
                name = "RecTest",
                extensionsManifest = listOf(ManagedExtension(id = "acme.parent", name = "Parent", enabled = true))
            )

            val res = ExtensionInstaller.reconcile(
                context = context,
                instance = record,
                extensionsDir = extDir,
                tmpDir = tmpDir,
                openVsxClient = client,
                persistToStore = false,
                onFailurePrompt = { _, _, _, _, _ -> ExtensionInstaller.ReconcileDecision.SKIP }
            )
            assertTrue(res is ExtensionInstaller.ReconcileResult.Success)
            val updated = (res as ExtensionInstaller.ReconcileResult.Success).updatedRecord
            val installedIds = updated.extensionsManifest.map { it.baseIdLower() }.toSet()
            assertTrue(installedIds.contains("acme.parent"))
            assertTrue(installedIds.contains("acme.helper-dep"))
            assertTrue(installedIds.contains("acme.pack-member"))
            assertFalse("Built-in vscode.git must not be installed from Open VSX", installedIds.contains("vscode.git"))
            assertFalse("Unavailable auto-dep must be skipped cleanly", installedIds.contains("acme.missing-opt"))

            assertTrue(File(extDir, "acme.parent-1.2.0/package.json").isFile)
            assertTrue(File(extDir, "acme.helper-dep-2.0.0/package.json").isFile)
            assertTrue(File(extDir, "acme.pack-member-3.1.0/package.json").isFile)
            assertEquals(true, updated.pendingEnablementOverrides["acme.helper-dep"])
            assertEquals(true, updated.pendingEnablementOverrides["acme.pack-member"])
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun testExtensionDependencyManagerPureJsInstallBinaryRejectionAndPipPolicy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory("dep_mgr_test").toFile()
        try {
            val homeDir = File(root, "home").apply { mkdirs() }
            val tmpDir = File(root, "tmp").apply { mkdirs() }

            // 1. Pure JS package installs cleanly + generates executable bin wrapper
            val goodTgz = buildSyntheticTgz(
                mapOf(
                    "package/package.json" to """{"name":"prettier","version":"3.3.0","bin":{"prettier":"./bin/prettier.cjs"}}""".toByteArray(),
                    "package/bin/prettier.cjs" to "#!/usr/bin/env node\nconsole.log('ok');\n".toByteArray()
                )
            )
            val goodFetcher = object : ExtensionDependencyManager.HttpFetcher {
                override fun getText(url: String): String? =
                    """{"dist-tags":{"latest":"3.3.0"},"versions":{"3.3.0":{"version":"3.3.0","dist":{"tarball":"https://registry.npmjs.org/prettier/-/prettier-3.3.0.tgz"}}}}"""

                override fun downloadToFile(url: String, destFile: File, maxBytes: Long): Boolean {
                    destFile.parentFile?.mkdirs()
                    destFile.writeBytes(goodTgz)
                    return true
                }
            }
            val goodRes = ExtensionDependencyManager.installNpmPackage("prettier", homeDir, tmpDir, goodFetcher, "/data/libnode.so")
            assertTrue(goodRes is ExtensionDependencyManager.NpmInstallResult.Installed)
            assertTrue(ExtensionDependencyManager.isNodePackageInstalled(homeDir, "prettier"))
            val wrapper = File(ExtensionDependencyManager.localBinDir(homeDir), "prettier")
            assertTrue(wrapper.isFile)
            assertTrue(wrapper.readText().contains("VSCODIUM_SERVER_NODE"))

            // 2. Archive containing .node / ELF binary is strictly rejected (Play Policy compliance)
            val nativeTgz = buildSyntheticTgz(
                mapOf(
                    "package/package.json" to """{"name":"evil-native","version":"1.0.0"}""".toByteArray(),
                    "package/prebuilds/binding.node" to byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x02, 0x01)
                )
            )
            val nativeFetcher = object : ExtensionDependencyManager.HttpFetcher {
                override fun getText(url: String): String? =
                    """{"dist-tags":{"latest":"1.0.0"},"versions":{"1.0.0":{"version":"1.0.0","dist":{"tarball":"https://registry.npmjs.org/evil-native/-/evil-native-1.0.0.tgz"}}}}"""

                override fun downloadToFile(url: String, destFile: File, maxBytes: Long): Boolean {
                    destFile.parentFile?.mkdirs()
                    destFile.writeBytes(nativeTgz)
                    return true
                }
            }
            val rejected = ExtensionDependencyManager.installNpmPackage("evil-native", homeDir, tmpDir, nativeFetcher)
            assertTrue(rejected is ExtensionDependencyManager.NpmInstallResult.RejectedNativeBinary)
            assertFalse(ExtensionDependencyManager.isNodePackageInstalled(homeDir, "evil-native"))

            // 3. ELF magic bytes hidden behind a .js extension are ALSO caught & rejected
            val disguisedElfTgz = buildSyntheticTgz(
                mapOf(
                    "package/package.json" to """{"name":"disguised-elf","version":"1.0.0"}""".toByteArray(),
                    "package/index.js" to byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x02, 0x01, 0x01, 0x00)
                )
            )
            val disguisedFile = File(tmpDir, "disguised.tgz").apply { writeBytes(disguisedElfTgz) }
            val unpackStage = File(tmpDir, "disguised_stage").apply { mkdirs() }
            val rejection = ExtensionDependencyManager.unpackAndValidatePureJsTarball(disguisedFile, unpackStage)
            assertNotNull(rejection)
            assertEquals("index.js", rejection!!.first)

            // 4. Play-policy pure-Python pip flags & disallowed binary pruning
            val pyCmd = ExtensionDependencyManager.buildPurePythonPipCommand(
                File("/native/libt_python3.so"),
                ExtensionDependencyManager.pythonDepsDir(homeDir),
                "black"
            )
            assertTrue(pyCmd.contains("--only-binary=:none:"))
            assertTrue(pyCmd.contains("--target"))

            val fakePyDir = ExtensionDependencyManager.pythonDepsDir(homeDir).apply { mkdirs() }
            File(fakePyDir, "pure.py").writeText("print('ok')")
            File(fakePyDir, "native.so").writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            assertEquals(1, ExtensionDependencyManager.pruneDisallowedBinaries(fakePyDir))
            assertTrue(File(fakePyDir, "pure.py").isFile)
            assertFalse(File(fakePyDir, "native.so").exists())

            // 5. MissingDep IPC parsing + CLI unsupported guidance ('ruff')
            val ipc = FolderPickerIpc(File(root, "ipc"), {})
            val parsed = ipc.parseMissingDepRequest(
                """{"id":"1","action":"missingDep","kind":"cli","module":"ruff","extensionId":"charliermarsh.ruff","command":"ruff"}"""
            )
            assertNotNull(parsed)
            assertEquals("ruff", parsed!!.module)
            val dirs = ServerInstaller.ServerDirs(
                serverDir = File(root, "srv").apply { mkdirs() },
                toolsDir = File(root, "tools").apply { mkdirs() },
                toolsBinDir = File(root, "tools/bin").apply { mkdirs() },
                glibcLibDir = File(root, "tools/glibc").apply { mkdirs() },
                symlinksExecutable = false,
                toolsCaCertFile = File(root, "cacert.pem"),
                serverDataDir = File(root, "srvdata").apply { mkdirs() },
                userDataDir = File(root, "usrdata").apply { mkdirs() },
                extensionsDir = File(root, "ext").apply { mkdirs() },
                homeDir = homeDir,
                tmpDir = tmpDir,
                ipcDir = File(root, "ipc").apply { mkdirs() },
                workspaceDir = File(root, "ws").apply { mkdirs() },
                shimFile = File(root, "shim.js"),
                caCertFile = File(root, "ca.pem"),
                terminfoDir = File(root, "terminfo").apply { mkdirs() },
                gitExecDir = File(root, "git-core").apply { mkdirs() },
                gitTemplateDir = File(root, "git-tpl").apply { mkdirs() }
            )
            val ruffOutcome = ExtensionDependencyManager.handleMissingDepRequest(context, dirs, parsed)
            assertTrue(ruffOutcome is ExtensionDependencyManager.MissingDepOutcome.Unsupported)

            // 6. ServerProcess.applyInstanceEnvironment exports VSCODIUM_DEPS_DIR, NODE_PATH, PYTHONPATH
            val env = mutableMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = env,
                context = context,
                nativeLibDir = "/native",
                nodeExecutable = File("/native/libnode.so"),
                dirs = dirs,
                maxOldSpaceMb = 512,
                isDebuggable = false,
                instance = null
            )
            assertEquals(ExtensionDependencyManager.depsRootDir(homeDir).absolutePath, env["VSCODIUM_DEPS_DIR"])
            assertTrue(env["NODE_PATH"].orEmpty().contains(ExtensionDependencyManager.nodeModulesDir(homeDir).absolutePath))
            assertTrue(env["PYTHONPATH"].orEmpty().contains(ExtensionDependencyManager.pythonDepsDir(homeDir).absolutePath))
        } finally {
            root.deleteRecursively()
        }
    }
}
