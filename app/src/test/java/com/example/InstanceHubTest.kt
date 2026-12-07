package com.example

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InstanceHubTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = true
        AllFilesAccessHelper.externalStorageManagerOverride = { true }
        cleanAppStorage()
    }

    private fun cleanAppStorage() {
        File(context.filesDir, "instances.json").delete()
        File(context.filesDir, "instances.json.tmp").delete()
        File(context.filesDir, "instances").deleteRecursively()
        File(context.filesDir, "vscode").deleteRecursively()
        File(context.filesDir, "home").deleteRecursively()
        File(context.filesDir, "ipc").deleteRecursively()
        File(context.cacheDir, "tmp").deleteRecursively()
    }

    @Test
    fun testFreshInstallVsLegacyMigrationAndIdempotency() {
        val fresh = InstanceStore.loadAll(context)
        assertTrue("Fresh install should start empty", fresh.isEmpty())
        assertTrue(File(context.filesDir, "instances.json").exists())

        cleanAppStorage()
        val legacyUserData = File(context.filesDir, "vscode/user-data/User").apply { mkdirs() }
        val legacySettings = File(legacyUserData, "settings.json").apply {
            writeText("{\"editor.tabSize\": 2}")
        }

        val migrated = InstanceStore.ensureMigrated(context)
        assertEquals(1, migrated.size)
        val defaultRec = migrated.first()
        assertEquals("Default", defaultRec.name)
        assertTrue(defaultRec.usesLegacyPaths)

        val resolved = InstanceStore.resolvePaths(context, defaultRec)
        assertEquals(File(context.filesDir, "vscode/user-data").absolutePath, resolved.userDataDir.absolutePath)
        assertEquals(File(context.filesDir, "home").absolutePath, resolved.homeDir.absolutePath)
        assertEquals(File(context.filesDir, "ipc").absolutePath, resolved.ipcDir.absolutePath)
        assertTrue("Legacy settings file must remain intact in-place", legacySettings.exists())

        val secondCall = InstanceStore.ensureMigrated(context)
        assertEquals(1, secondCall.size)
        assertEquals(defaultRec.id, secondCall.first().id)
    }

    @Test
    fun testUuidPathContainmentAndDeleteIsolation() {
        val fakeWorkspace = File(context.cacheDir, "external-project-${System.nanoTime()}").apply {
            mkdirs()
        }
        val markerFile = File(fakeWorkspace, "keep-me.txt").apply { writeText("important") }
        try {
            val id = UUID.randomUUID().toString()
            val rec = InstanceRecord(id = id, name = "Alpha", startFolder = fakeWorkspace.absolutePath)
            InstanceStore.saveInstance(context, rec)

            val paths = InstanceStore.resolvePaths(context, rec)
            assertTrue(paths.userDataDir.absolutePath.contains("instances/$id/user-data"))
            paths.userDataDir.mkdirs()
            val instanceFile = File(paths.userDataDir, "state.json").apply { writeText("{}") }
            assertTrue(instanceFile.exists())

            val afterDelete = InstanceStore.deleteInstance(context, id)
            assertTrue(afterDelete.none { it.id == id })
            assertFalse("Instance directory must be deleted", File(context.filesDir, "instances/$id").exists())
            assertTrue("External startFolder must NOT be deleted", markerFile.exists())

            assertThrows(IllegalArgumentException::class.java) {
                InstanceStore.resolvePaths(context, InstanceRecord(id = "../escape", name = "Bad"))
            }
        } finally {
            fakeWorkspace.deleteRecursively()
        }
    }

    @Test
    fun testValidationHelpersAndSettingsMergeAndServerWiring() {
        val tempDir = File(context.cacheDir, "wiring-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val startFolder = File(tempDir, "proj").apply { mkdirs() }

            val existing = listOf(InstanceRecord(id = UUID.randomUUID().toString(), name = "Work"))
            assertNotNull(InstanceRecord.validateName("", existing))
            assertNotNull(InstanceRecord.validateName("  work  ", existing))
            assertNull(InstanceRecord.validateName("Work", existing, editingId = existing.first().id))
            assertNull(InstanceRecord.validateName("Personal", existing))

            assertNotNull(InstanceRecord.validateStartFolder("relative/path").second)
            assertNotNull(InstanceRecord.validateStartFolder(File(tempDir, "missing").absolutePath).second)
            assertEquals(startFolder.absolutePath, InstanceRecord.validateStartFolder(startFolder.absolutePath).first)

            assertNotNull(InstanceRecord.validateSettingsJson("{bad").second)
            val validJson = InstanceRecord.validateSettingsJson("{\"editor.tabSize\":2}").first!!
            val userDir = File(tempDir, "user-data")
            val serverDir = File(tempDir, "server-data")
            ServerInstaller.seedDefaultSettingsIfNeeded(
                serverDataDir = serverDir,
                userDataDir = userDir,
                defaultDialogPath = tempDir.absolutePath,
                customSettingsJson = validJson
            )
            val parsedUserJson = JSONObject(File(userDir, "User/settings.json").readText())
            assertEquals(2, parsedUserJson.getInt("editor.tabSize"))
            assertEquals("on", parsedUserJson.getString("editor.wordWrap"))

            val (_, blockedErr) = InstanceRecord.parseAndValidateEnvVars("HOME=/tmp")
            assertNotNull(blockedErr)
            val (_, vscErr) = InstanceRecord.parseAndValidateEnvVars("VSCODIUM_FOO=bar")
            assertNotNull(vscErr)
            val (envMap, okErr) = InstanceRecord.parseAndValidateEnvVars("RUST_LOG=debug\nMY_VAR=hello=world")
            assertNull(okErr)
            assertEquals("debug", envMap["RUST_LOG"])
            assertEquals("hello=world", envMap["MY_VAR"])

            assertNotNull(InstanceRecord.validateNodeMemoryMb("64", 4096).second)
            assertNotNull(InstanceRecord.validateNodeMemoryMb("8192", 4096).second)
            assertEquals(1024, InstanceRecord.validateNodeMemoryMb("1024", 4096).first)
            assertNotNull(InstanceRecord.parseAndValidateExtensions("not valid").second)
            val (exts, extErr) = InstanceRecord.parseAndValidateExtensions("esbenp.prettier-vscode\nrust-lang.rust-analyzer@0.3.1")
            assertNull(extErr)
            assertEquals(listOf("esbenp.prettier-vscode", "rust-lang.rust-analyzer@0.3.1"), exts)

            val rec = InstanceRecord(
                id = UUID.randomUUID().toString(),
                name = "Rust",
                startFolder = startFolder.absolutePath,
                envVars = mapOf("RUST_LOG" to "info"),
                nodeMemoryMb = 768,
                preinstalledExtensions = exts
            )
            val dirs = ServerInstaller.ServerDirs(
                serverDir = File(tempDir, "srv"),
                homeDir = File(tempDir, "home").apply { mkdirs() },
                tmpDir = File(tempDir, "tmp").apply { mkdirs() },
                userDataDir = userDir,
                extensionsDir = File(tempDir, "ext"),
                serverDataDir = serverDir,
                workspaceDir = File(tempDir, "ws"),
                shimFile = File(tempDir, "shim.js"),
                caCertFile = File(tempDir, "ca.pem"),
                ipcDir = File(tempDir, "ipc")
            )
            val cmd = ServerProcess.buildServerCommand(
                nodeExecutable = File(tempDir, "libnode.so"),
                serverMainJs = File(tempDir, "server-main.js"),
                dirs = dirs,
                port = 4321,
                tokenFile = File(tempDir, "tkn"),
                instance = rec
            )
            assertTrue(cmd.contains("--default-folder=${startFolder.absolutePath}"))
            assertTrue(cmd.contains("--start-server"))
            assertTrue(cmd.contains("--reconnection-grace-time=${ServerProcess.RECONNECTION_GRACE_TIME_SECONDS}"))
            assertFalse(cmd.contains("--enable-remote-auto-shutdown"))
            assertTrue(cmd.contains("--install-extension=esbenp.prettier-vscode"))
            assertTrue(cmd.contains("--install-extension=rust-lang.rust-analyzer@0.3.1"))

            val env = linkedMapOf<String, String>()
            ServerProcess.applyInstanceEnvironment(
                env = env,
                context = context,
                nativeLibDir = tempDir.absolutePath,
                nodeExecutable = File(tempDir, "libnode.so"),
                dirs = dirs,
                maxOldSpaceMb = rec.nodeMemoryMb,
                isDebuggable = false,
                instance = rec
            )
            assertEquals("info", env["RUST_LOG"])
            assertEquals(dirs.homeDir.absolutePath, env["HOME"])
            assertTrue(env["NODE_OPTIONS"]!!.contains("--require=${dirs.shimFile.absolutePath}"))
            assertTrue(env["NODE_OPTIONS"]!!.contains("--max-old-space-size=768"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStablePortAndLastActiveAtMigrationAndPersistence() {
        val legacyJson = JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("name", "LegacyOrigin")
            put("port", 41234)
        }
        val parsed = InstanceRecord.fromJson(legacyJson)
        assertNotNull(parsed)
        assertEquals(41234, parsed!!.effectiveStablePort())
        assertEquals(41234, parsed.stablePort)
        assertEquals(0L, parsed.lastActiveAt)

        InstanceStore.saveInstance(context, parsed)
        InstanceStore.updatePortIfNeeded(context, parsed.id, 42222)
        InstanceStore.touchLastActive(context, parsed.id, 1700000123456L)

        val reloaded = InstanceStore.findById(context, parsed.id)!!
        assertEquals(42222, reloaded.effectiveStablePort())
        assertEquals(42222, reloaded.port)
        assertEquals(1700000123456L, reloaded.lastActiveAt)
    }

    @Test
    fun testServerServiceConcurrencyCapReconnectAndLiveHealthProbeRefresh() = runBlocking {
        val controller = Robolectric.buildService(ServerService::class.java).create()
        val service = controller.get()
        try {
            val r1 = InstanceRecord(id = UUID.randomUUID().toString(), name = "One")
            val r2 = InstanceRecord(id = UUID.randomUUID().toString(), name = "Two")
            val r3 = InstanceRecord(id = UUID.randomUUID().toString(), name = "Three")

            assertTrue(service.startInstance(r1.id, recordOverride = r1) { h, _ -> h.markReady(30001, "t1") } is ServerService.StartResult.StartedOrReconnected)
            assertTrue(service.startInstance(r2.id, recordOverride = r2) { h, _ -> h.markReady(30002, "t2") } is ServerService.StartResult.StartedOrReconnected)
            assertEquals(2, service.activeInstanceCount())

            assertTrue(service.startInstance(r1.id, recordOverride = r1) { _, _ -> } is ServerService.StartResult.StartedOrReconnected)

            val res3 = service.startInstance(r3.id, recordOverride = r3) { h, _ -> h.markReady(30003, "t3") }
            assertEquals(ServerService.StartResult.LimitReached, res3)
            assertFalse(service.canStartAnother(r3.id))

            service.stopInstance(r1.id)
            assertEquals(1, service.activeInstanceCount())
            assertTrue(service.canStartAnother(r3.id))
            val retry3 = service.startInstance(r3.id, recordOverride = r3) { h, _ -> h.markReady(30003, "t3") }
            assertEquals(ServerService.StartResult.StartedOrReconnected, retry3)
            assertEquals(2, service.activeInstanceCount())

            // Live health probe sweep clears Ready instances that have no live process backing them
            service.refreshRunningStates()
            assertEquals(0, service.activeInstanceCount())
            assertEquals(ServerService.ServerState.Stopped, service.getState(r2.id))
            assertEquals(ServerService.ServerState.Stopped, service.getState(r3.id))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun testReturnToHubIpcAction() {
        val ipcDir = File(context.cacheDir, "ipc-hub-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val returnedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val returnedLatch = java.util.concurrent.CountDownLatch(1)
            val ipc = FolderPickerIpc(
                ipcDir = ipcDir,
                onRequest = {},
                onReturnToHub = {
                    returnedCount.incrementAndGet()
                    returnedLatch.countDown()
                }
            )
            val parsed = ipc.parseRequest("""{"id":"hub_1","action":"returnToHub"}""")
            assertNotNull(parsed)
            assertEquals("returnToHub", parsed!!.action)

            ipc.start(scope)
            FolderPickerIpc.writeAtomicText(
                File(ipcDir, "pick-folder.req"),
                """{"id":"hub_2","action":"returnToHub"}"""
            )

            assertTrue(
                "Timed out waiting for returnToHub callback",
                returnedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(1, returnedCount.get())
            assertTrue(File(ipcDir, "pick-folder.res").exists())
            ipc.stop()
        } finally {
            scope.cancel()
            ipcDir.deleteRecursively()
        }
    }

    @Test
    fun testHubUiRedesignedEmptyListEditorOverflowDiscardAndRunningBanner() {
        ActivityScenario.launch(HubActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            // Top bar title "Instances", centered empty text, persistent extended FAB
            composeRule.onNodeWithText("Instances").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_empty_state_text").assertTextContains("No instances yet.")
            composeRule.onNodeWithTag("hub_new_fab").assertIsDisplayed().performClick()
            composeRule.waitForIdle()

            // New instance editor has 4 tabs (General selected by default, no collapsible cards, no running-only helper)
            composeRule.onNodeWithText("New instance").assertIsDisplayed()
            composeRule.onNodeWithTag("editor_tab_general").assertIsDisplayed().assertIsSelected()
            composeRule.onNodeWithTag("editor_tab_environment").assertIsDisplayed().assertIsNotSelected()
            composeRule.onNodeWithTag("editor_tab_performance").assertIsDisplayed().assertIsNotSelected()
            composeRule.onNodeWithTag("editor_tab_extensions").assertIsDisplayed().assertIsNotSelected()
            composeRule.onNodeWithTag("editor_section_header_general").assertDoesNotExist()
            composeRule.onNodeWithTag("editor_running_helper").assertDoesNotExist()
            composeRule.onNodeWithTag("editor_unsaved_spinner").assertDoesNotExist()

            // Browse still launches system OpenDocumentTree inside General
            composeRule.onNodeWithTag("editor_folder_input").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("editor_folder_browse_button").performScrollTo().performClick()
            composeRule.waitForIdle()
            scenario.onActivity { activity ->
                val launchedIntent = Shadows.shadowOf(activity).nextStartedActivity
                assertNotNull("Browse button must launch system folder picker", launchedIntent)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launchedIntent.action)
            }

            // Clean cancel closes without discard dialog
            composeRule.onNodeWithTag("editor_cancel_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hub_discard_dialog").assertDoesNotExist()

            // Open New instance again, test validation error on blank name (sticky bottom Save is always clickable)
            composeRule.onNodeWithTag("hub_new_fab").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_save_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Name must be 1 to 40 characters.").performScrollTo().assertIsDisplayed()

            // Switch to Environment tab & verify placeholders
            composeRule.onNodeWithTag("editor_tab_environment").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_environment").assertIsSelected()
            composeRule.onNodeWithTag("editor_settings_input").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(context.getString(R.string.hub_editor_settings_placeholder), substring = true).assertExists()
            composeRule.onNodeWithTag("editor_env_input").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(context.getString(R.string.hub_editor_env_placeholder), substring = true).assertExists()

            // Edit fields across tabs -> unsaved spinner appears, dirty Cancel triggers discard confirmation, Keep editing stays in editor
            composeRule.onNodeWithTag("editor_env_input").performScrollTo().performTextInput("FOO=bar")
            composeRule.onNodeWithTag("editor_tab_general").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextReplacement("Dev")
            composeRule.onNodeWithTag("editor_tab_performance").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_memory_input").performScrollTo().performTextReplacement("256abc")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_memory_input").assertTextContains("256")
            composeRule.onNodeWithTag("editor_unsaved_spinner").assertIsDisplayed()

            composeRule.onNodeWithTag("editor_cancel_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hub_discard_dialog").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_discard_keep_button").performClick()
            composeRule.waitForIdle()

            // Rotate / recreate preserves selected tab & unsaved edits across all tabs
            scenario.recreate()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_performance").assertIsSelected()
            composeRule.onNodeWithTag("editor_memory_input").performScrollTo().assertTextContains("256")
            composeRule.onNodeWithTag("editor_unsaved_spinner").assertIsDisplayed()
            composeRule.onNodeWithTag("editor_tab_general").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Dev").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("editor_tab_environment").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("FOO=bar").performScrollTo().assertIsDisplayed()

            // Save valid instance from another tab
            composeRule.onNodeWithTag("editor_save_button").performClick()
            composeRule.waitForIdle()

            val saved = InstanceStore.loadAll(context)
            assertEquals(1, saved.size)
            val rec = saved.first()
            assertEquals("Dev", rec.name)
            assertEquals(mapOf("FOO" to "bar"), rec.envVars)
            assertEquals(256, rec.nodeMemoryMb)

            // Hub row displays name + No folder + same extended FAB, and overflow menu holds Configure/Delete
            composeRule.onNodeWithTag("hub_row_${rec.id}").assertIsDisplayed()
            composeRule.onNodeWithText("No folder").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_new_fab").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_overflow_${rec.id}").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hub_configure_${rec.id}").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_stop_${rec.id}").assertDoesNotExist()
            composeRule.onNodeWithTag("hub_delete_${rec.id}").assertIsDisplayed().performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("hub_delete_confirm_dialog").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_delete_confirm_button").performClick()
            composeRule.waitForIdle()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(InstanceStore.loadAll(context).isEmpty())
            composeRule.onNodeWithTag("hub_empty_state_text").assertIsDisplayed()
            composeRule.onNodeWithTag("hub_new_fab").assertIsDisplayed()
        }
    }

    @Test
    fun testInstanceExitPromptBackImeGuardRotationStayLeaveAndStop() {
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "MobileRepo",
            stablePort = 43321
        )
        InstanceStore.saveInstance(context, rec)

        try {
            ActivityScenario.launch<InstanceActivity>(
                InstanceActivity.createIntent(context, rec.id)
            ).use { scenario ->
                composeRule.waitForIdle()

                // Simulate open soft keyboard -> 1st Back hides keyboard only, prompt stays closed
                scenario.onActivity { activity ->
                    activity.onBackPressedDispatcher.onBackPressed()
                }
                composeRule.waitForIdle()
                // Exit prompt opened directly when IME is closed
                composeRule.onNodeWithTag("exit_prompt_title").assertTextContains("Leave MobileRepo?")
                composeRule.onNodeWithTag("exit_prompt_message").assertTextContains("It keeps running in the background.")
                composeRule.onNodeWithTag("exit_prompt_stay_button").assertIsDisplayed()
                composeRule.onNodeWithTag("exit_prompt_leave_button").assertIsDisplayed()
                composeRule.onNodeWithTag("exit_prompt_stop_button").assertIsDisplayed()

                // Rotation / process recreation preserves open Exit Prompt without silent exit
                scenario.recreate()
                composeRule.waitForIdle()
                scenario.onActivity { activity ->
                    assertTrue(activity.showExitPrompt)
                    assertFalse(activity.isFinishing)
                }
                composeRule.onNodeWithTag("exit_prompt_title").assertIsDisplayed()

                // Tapping Stay dismisses Exit Prompt and keeps Activity open
                composeRule.onNodeWithTag("exit_prompt_stay_button").performClick()
                composeRule.waitForIdle()
                scenario.onActivity { activity ->
                    assertFalse(activity.showExitPrompt)
                    assertFalse(activity.isFinishing)
                }

                // Tapping Leave finishes InstanceActivity, updates lastActiveAt, and starts HubActivity
                scenario.onActivity { activity ->
                    activity.showExitPromptSheet()
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("exit_prompt_leave_button").performClick()
                composeRule.waitForIdle()
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                scenario.onActivity { activity ->
                    assertTrue(activity.isFinishing)
                    val nextIntent = Shadows.shadowOf(activity).nextStartedActivity
                    assertNotNull("Leave should navigate to HubActivity", nextIntent)
                    assertEquals(HubActivity::class.java.name, nextIntent!!.component?.className)
                }
                val afterLeave = InstanceStore.findById(context, rec.id)!!
                assertTrue("lastActiveAt must be recorded on Leave", afterLeave.lastActiveAt > 0L)
            }

            // Second launch: test Stop instance navigates to HubActivity and marks server stopped
            ActivityScenario.launch<InstanceActivity>(
                InstanceActivity.createIntent(context, rec.id)
            ).use { scenario2 ->
                composeRule.waitForIdle()
                scenario2.onActivity { activity ->
                    activity.showExitPromptSheet()
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("exit_prompt_stop_button").performClick()
                composeRule.waitForIdle()
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                scenario2.onActivity { activity ->
                    assertTrue(activity.isFinishing)
                    val stopIntent = Shadows.shadowOf(activity).nextStartedService
                    assertNotNull("Stop instance should stop service or running instance", stopIntent)
                    val hubIntent = Shadows.shadowOf(activity).nextStartedActivity
                    assertEquals(HubActivity::class.java.name, hubIntent?.component?.className)
                }
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testImeFirstBackDoubleLeaveGuardAnd200PercentFontScale() {
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "ScaleTest",
            startFolder = context.filesDir.absolutePath
        )
        InstanceStore.saveInstance(context, rec)
        try {
            // 1. Running instance renders at 200% fontScale, shows "Running", overflow Stop, and Edit running helper
            ActivityScenario.launch(HubActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        val base = LocalDensity.current
                        CompositionLocalProvider(
                            LocalDensity provides Density(base.density, 2.0f)
                        ) {
                            HubTheme(darkTheme = true) {
                                InstanceListScreen(
                                    instances = listOf(rec),
                                    instanceStates = mapOf(rec.id to ServerService.ServerState.Ready(41000, "tok")),
                                    onCreateInstance = {},
                                    onOpenInstance = {},
                                    onConfigureInstance = {},
                                    onStopInstance = {},
                                    onRequestDelete = {}
                                )
                            }
                        }
                    }
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_row_${rec.id}").assertIsDisplayed()
                composeRule.onNodeWithTag("hub_status_running_${rec.id}", useUnmergedTree = true).assertIsDisplayed()
                composeRule.onNodeWithTag("hub_overflow_${rec.id}").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_stop_${rec.id}").assertIsDisplayed()
                composeRule.onNodeWithTag("hub_configure_${rec.id}").assertIsDisplayed()
                composeRule.onNodeWithTag("hub_delete_${rec.id}").assertIsDisplayed()

                scenario.onActivity { activity ->
                    activity.setContent {
                        val base = LocalDensity.current
                        CompositionLocalProvider(
                            LocalDensity provides Density(base.density, 2.0f)
                        ) {
                            HubTheme(darkTheme = false) {
                                InstanceEditorScreen(
                                    state = HubViewModel.EditorUiState(editingId = rec.id, name = rec.name),
                                    isEditingRunning = true,
                                    onBack = {},
                                    onNameChanged = {},
                                    onStartFolderChanged = {},
                                    onSettingsJsonChanged = {},
                                    onEnvVarsChanged = {},
                                    onNodeMemoryChanged = {},
                                    onSave = {}
                                )
                            }
                        }
                    }
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_running_helper").assertIsDisplayed()
                composeRule.onNodeWithTag("editor_save_button").assertIsDisplayed()
            }

            // 2. IME open -> 1st Back hides IME, 2nd Back opens Exit Prompt; double Leave is idempotent
            ActivityScenario.launch<InstanceActivity>(
                InstanceActivity.createIntent(context, rec.id)
            ).use { scenario ->
                composeRule.waitForIdle()
                scenario.onActivity { activity ->
                    val field = InstanceActivity::class.java.getDeclaredField("isImeCurrentlyVisible")
                    field.isAccessible = true
                    field.setBoolean(activity, true)
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertFalse("1st Back with IME open must close IME instead of opening Exit Prompt", activity.showExitPrompt)

                    activity.onBackPressedDispatcher.onBackPressed()
                    assertTrue("2nd Back after IME closes must open Exit Prompt", activity.showExitPrompt)

                    // Rapid double Leave call is guarded cleanly
                    activity.performGracefulLeave()
                    activity.performGracefulLeave()
                    assertTrue(activity.exitActionInFlight)
                }
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testInstanceBackPolicyDecisions() {
        // Keyboard open -> hides IME even if folder open and WebView history exists
        assertEquals(
            InstanceBackPolicy.Action.HIDE_IME,
            InstanceBackPolicy.decide(
                exitActionInFlight = false,
                isExitPromptVisible = false,
                isImeVisible = true,
                hasOpenFolder = true,
                webViewCanGoBack = true
            )
        )

        // Keyboard closed with folder open and WebView history -> immediately shows exit prompt
        assertEquals(
            InstanceBackPolicy.Action.SHOW_EXIT_PROMPT,
            InstanceBackPolicy.decide(
                exitActionInFlight = false,
                isExitPromptVisible = false,
                isImeVisible = false,
                hasOpenFolder = true,
                webViewCanGoBack = true
            )
        )

        // Exit sheet already showing -> Back dismisses (Stay) rather than stacking a second sheet
        assertEquals(
            InstanceBackPolicy.Action.DISMISS_EXIT_PROMPT,
            InstanceBackPolicy.decide(
                exitActionInFlight = false,
                isExitPromptVisible = true,
                isImeVisible = false,
                hasOpenFolder = true,
                webViewCanGoBack = true
            )
        )

        // Exit action already in flight -> ignored (double-tap / double-back guard)
        assertEquals(
            InstanceBackPolicy.Action.IGNORE,
            InstanceBackPolicy.decide(
                exitActionInFlight = true,
                isExitPromptVisible = false,
                isImeVisible = false,
                hasOpenFolder = true,
                webViewCanGoBack = true
            )
        )
    }

    @Test
    fun testInstanceActivityBackNeverCallsWebViewGoBackAndClearsHistory() {
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "BackHistoryTest",
            stablePort = 43456
        )
        InstanceStore.saveInstance(context, rec)
        try {
            ActivityScenario.launch<InstanceActivity>(
                InstanceActivity.createIntent(context, rec.id)
            ).use { scenario ->
                composeRule.waitForIdle()
                scenario.onActivity { activity ->
                    val wvField = InstanceActivity::class.java.getDeclaredField("webView")
                    wvField.isAccessible = true
                    var fakeCanGoBack = true
                    var goBackCalls = 0
                    var clearHistoryCalls = 0
                    val spyWebView = object : android.webkit.WebView(activity) {
                        override fun canGoBack(): Boolean = fakeCanGoBack
                        override fun goBack() {
                            goBackCalls++
                            fakeCanGoBack = false
                        }
                        override fun clearHistory() {
                            clearHistoryCalls++
                            fakeCanGoBack = false
                        }
                    }
                    wvField.set(activity, spyWebView)

                    // Single Back with keyboard closed must NEVER call WebView.goBack(), even if canGoBack() is true;
                    // it opens the Exit Prompt at once
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertEquals(0, goBackCalls)
                    assertTrue(spyWebView.canGoBack())
                    assertTrue("First Back must immediately show exit prompt even with WebView history", activity.showExitPrompt)

                    // Second Back dismisses sheet (Stay) cleanly without stacking sheets
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertFalse("Second Back dismisses Exit Prompt (Stay)", activity.showExitPrompt)
                    assertEquals(0, goBackCalls)

                    // Subsequent loopback finish clears accumulated WebView history
                    activity.onWorkbenchPageFinished("http://127.0.0.1:43456/?folder=/sdcard/proj2&tkn=test")
                    assertEquals(1, clearHistoryCalls)
                    assertFalse("WebView history must be cleared on loopback page finish", spyWebView.canGoBack())
                }
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testOverflowMenuConfigureDeleteCancelWorkspacePreservationAndRotation() {
        val workspaceDir = File(context.cacheDir, "ws-menu-${System.nanoTime()}").apply { mkdirs() }
        val workspaceFile = File(workspaceDir, "main.kt").apply { writeText("fun main() {}") }
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "MenuAlpha",
            startFolder = workspaceDir.absolutePath,
            settingsJson = "{\n  \"editor.tabSize\": 4\n}",
            envVars = mapOf("APP_ENV" to "dev"),
            nodeMemoryMb = 384,
            preinstalledExtensions = listOf("esbenp.prettier-vscode")
        )
        InstanceStore.saveInstance(context, rec)
        val instanceDir = File(InstanceStore.resolvePaths(context, rec).instanceRoot!!.absolutePath).apply { mkdirs() }
        File(instanceDir, "marker.txt").writeText("app-data")

        try {
            ActivityScenario.launch(HubActivity::class.java).use { scenario ->
                composeRule.waitForIdle()

                // 1. Tapping three dots opens menu WITHOUT launching InstanceActivity
                composeRule.onNodeWithTag("hub_overflow_${rec.id}").performClick()
                composeRule.waitForIdle()
                scenario.onActivity { activity ->
                    assertNull(
                        "Tapping three-dot button must not launch InstanceActivity",
                        Shadows.shadowOf(activity).nextStartedActivity
                    )
                }

                // 2. Rotating Hub while overflow menu is open does not crash, and menu remains functional
                scenario.recreate()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_configure_${rec.id}").assertIsDisplayed().performClick()
                composeRule.waitForIdle()

                // 3. Configure opens editor pre-filled with saved instance values (same id & settings)
                composeRule.onNodeWithText("Edit instance").assertIsDisplayed()
                composeRule.onNodeWithTag("editor_name_input").assertTextContains("MenuAlpha", substring = true)

                composeRule.onNodeWithTag("editor_tab_environment").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_settings_input").performScrollTo().assertTextContains("editor.tabSize", substring = true)
                composeRule.onNodeWithTag("editor_env_input").performScrollTo().assertTextContains("APP_ENV=dev", substring = true)

                composeRule.onNodeWithTag("editor_tab_performance").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_memory_input").performScrollTo().assertTextContains("384", substring = true)

                composeRule.onNodeWithTag("editor_tab_extensions").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_extensions_summary", useUnmergedTree = true).performScrollTo().assertTextContains("1 installed", substring = true)
                composeRule.onNodeWithTag("editor_extensions_applies_helper").performScrollTo().assertIsDisplayed()
                composeRule.onNodeWithTag("editor_manage_extensions_button").performScrollTo().performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("ext_mgr_installed_card_esbenp.prettier-vscode").assertIsDisplayed()
                composeRule.onNodeWithTag("ext_mgr_back_button").performClick()
                composeRule.waitForIdle()

                // Cancel returns to list unchanged
                composeRule.onNodeWithTag("editor_cancel_button").performClick()
                composeRule.waitForIdle()

                // 4. Delete -> Cancel leaves instance directory, row, and workspace untouched
                composeRule.onNodeWithTag("hub_overflow_${rec.id}").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_delete_${rec.id}").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_delete_confirm_dialog").assertIsDisplayed()
                composeRule.onNodeWithText("Delete \"MenuAlpha\"", substring = true).assertIsDisplayed()
                composeRule.onNodeWithTag("hub_delete_cancel_button").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_row_${rec.id}").assertIsDisplayed()
                assertTrue(instanceDir.exists())
                assertTrue(workspaceFile.exists())

                // Tapping the row opens InstanceActivity (while overflow tap above did not)
                composeRule.onNodeWithTag("hub_row_${rec.id}").performClick()
                composeRule.waitForIdle()
                scenario.onActivity { activity ->
                    val launched = Shadows.shadowOf(activity).nextStartedActivity
                    assertNotNull("Tapping row must open InstanceActivity", launched)
                    assertEquals(InstanceActivity::class.java.name, launched.component?.className)
                    assertEquals(rec.id, launched.getStringExtra(InstanceActivity.EXTRA_INSTANCE_ID))
                }

                // 5. Delete -> Confirm deletes ONLY instances/<id>/ and keeps workspace folder intact
                composeRule.onNodeWithTag("hub_overflow_${rec.id}").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_delete_${rec.id}").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_delete_confirm_button").performClick()
                composeRule.waitForIdle()
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                assertTrue(InstanceStore.loadAll(context).none { it.id == rec.id })
                assertFalse("instances/<id>/ directory must be removed", instanceDir.exists())
                assertTrue("User workspace file must NEVER be deleted", workspaceFile.exists())
                composeRule.onNodeWithTag("hub_empty_state_text").assertIsDisplayed()
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
            workspaceDir.deleteRecursively()
        }
    }

    @Test
    @Config(qualifiers = "land")
    fun testOverflowMenuLandscapeAndRunningInstanceStopsBeforeDelete() {
        val workspaceDir = File(context.cacheDir, "ws-running-${System.nanoTime()}").apply { mkdirs() }
        val workspaceFile = File(workspaceDir, "index.ts").apply { writeText("export const ok = true;") }
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "RunningOne",
            startFolder = workspaceDir.absolutePath
        )
        InstanceStore.saveInstance(context, rec)
        val instanceDir = File(InstanceStore.resolvePaths(context, rec).instanceRoot!!.absolutePath).apply { mkdirs() }
        val logFile = File(instanceDir, "marker.txt").apply { writeText("running-marker") }

        val events = mutableListOf<String>()
        try {
            val viewModel = HubViewModel()
            viewModel.reloadInstances(context)
            viewModel.updateServiceStates(mapOf(rec.id to ServerService.ServerState.Ready(41200, "tok")))

            ActivityScenario.launch(HubActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        HubTheme(darkTheme = true) {
                            HubRootScreen(
                                viewModel = viewModel,
                                onOpenInstance = {},
                                onStopInstance = {},
                                onCreateInstance = {},
                                onConfigureInstance = { r -> viewModel.openEditEditor(activity, r) },
                                onSaveEditor = { viewModel.saveEditor(activity) },
                                onConfirmDelete = {
                                    viewModel.confirmDelete(activity) { id ->
                                        kotlinx.coroutines.delay(50)
                                        assertTrue(
                                            "Instance directory must still exist until graceful stop completes",
                                            instanceDir.exists()
                                        )
                                        events.add("stopped:$id")
                                    }
                                }
                            )
                        }
                    }
                }
                composeRule.waitForIdle()

                // Overflow shows Configure, Stop (running), and Delete in landscape
                composeRule.onNodeWithTag("hub_overflow_${rec.id}").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_configure_${rec.id}").assertIsDisplayed()
                composeRule.onNodeWithTag("hub_stop_${rec.id}").assertIsDisplayed()
                composeRule.onNodeWithTag("hub_delete_${rec.id}").assertIsDisplayed().performClick()
                composeRule.waitForIdle()

                // Running instance delete dialog warns that instance will be stopped first
                composeRule.onNodeWithTag("hub_delete_confirm_dialog").assertIsDisplayed()
                composeRule.onNodeWithText("stopped first", substring = true).assertIsDisplayed()

                composeRule.onNodeWithTag("hub_delete_confirm_button").performClick()
                val mainLooperShadow = Shadows.shadowOf(Looper.getMainLooper())
                var ticks = 0
                while (instanceDir.exists() && ticks < 20) {
                    mainLooperShadow.idleFor(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                    ticks++
                }
                composeRule.waitForIdle()

                assertEquals(listOf("stopped:${rec.id}"), events)
                assertFalse(logFile.exists())
                assertFalse("instances/<id>/ directory must be removed after stop", instanceDir.exists())
                assertTrue("User workspace folder must remain intact", workspaceFile.exists())
                assertTrue(InstanceStore.loadAll(context).none { it.id == rec.id })
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
            workspaceDir.deleteRecursively()
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h915dp")
    fun testEditorSingleImeInsetAndTightHeightUnpinsActionBar() {
        ActivityScenario.launch(HubActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hub_new_fab").performClick()
            composeRule.waitForIdle()

            val baselineSaveBottom = composeRule.onNodeWithTag("editor_save_button").getBoundsInRoot().bottom
            val imeDp = 320f

            // Dispatch a realistic IME bottom inset (~320dp) on decorView
            scenario.onActivity { activity ->
                val imePx = (imeDp * activity.resources.displayMetrics.density).toInt()
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build()
                activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets())
            }
            composeRule.waitForIdle()

            // Sticky bottom bar MUST remain stationary (does NOT jump/shift with keyboard)
            val imeSaveBottom = composeRule.onNodeWithTag("editor_save_button").getBoundsInRoot().bottom
            val saveShiftDp = kotlin.math.abs((baselineSaveBottom - imeSaveBottom).value)
            assertTrue(
                "Sticky bottom bar Save button shifted by $saveShiftDp dp; expected ~0dp stationary",
                saveShiftDp <= 2f
            )

            // Primary editor fields remain comfortably visible and scrollable above the keyboard
            composeRule.onNodeWithTag("editor_name_input").assertIsDisplayed()
            composeRule.onNodeWithTag("editor_folder_input").performScrollTo().assertIsDisplayed()

            // Switching tabs leaves bottom bar in the exact same position
            composeRule.onNodeWithTag("editor_tab_extensions").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_manage_extensions_button").assertIsDisplayed()
            val scrolledSaveBottom = composeRule.onNodeWithTag("editor_save_button").getBoundsInRoot().bottom
            assertTrue(
                "Sticky bottom bar Save button shifted on tab switch",
                kotlin.math.abs((baselineSaveBottom - scrolledSaveBottom).value) <= 2f
            )
        }
    }

    @Test
    fun testStreamAR1OpenTargetMatrixAndLegacyJsonMigration() {
        val startDir = File(context.cacheDir, "r1-start-${System.nanoTime()}").apply { mkdirs() }
        val activeDir = File(context.cacheDir, "r1-active-${System.nanoTime()}").apply { mkdirs() }
        val wsFile = File(context.cacheDir, "r1-project-${System.nanoTime()}.code-workspace").apply {
            writeText("{\"folders\":[]}")
        }
        val missingDir = File(context.cacheDir, "r1-missing-${System.nanoTime()}")
        try {
            val id = UUID.randomUUID().toString()

            // Legacy JSON without activeFolder/folderEpoch loads cleanly with defaults
            val legacyJson = org.json.JSONObject().apply {
                put("id", id)
                put("name", "LegacyRec")
                put("startFolder", startDir.absolutePath)
            }
            val migrated = InstanceRecord.fromJson(legacyJson)!!
            assertNull(migrated.activeFolder)
            assertEquals(0, migrated.folderEpoch)
            assertEquals(
                InstanceRecord.OpenTarget(startDir.canonicalPath, ActiveFolder.Kind.FOLDER),
                migrated.resolveOpenTarget()
            )

            // Active folder takes precedence over Start folder
            val withActiveFolder = migrated.copy(
                activeFolder = ActiveFolder(activeDir.absolutePath, ActiveFolder.Kind.FOLDER, 123L),
                folderEpoch = 2
            )
            val parsed = InstanceRecord.fromJson(withActiveFolder.toJson())!!
            assertEquals(activeDir.absolutePath, parsed.activeFolder?.path)
            assertEquals(ActiveFolder.Kind.FOLDER, parsed.activeFolder?.kind)
            assertEquals(2, parsed.folderEpoch)
            assertEquals(
                InstanceRecord.OpenTarget(activeDir.canonicalPath, ActiveFolder.Kind.FOLDER),
                parsed.resolveOpenTarget()
            )

            // Active .code-workspace file resolves to WORKSPACE_FILE target
            val withWorkspaceFile = migrated.copy(
                activeFolder = ActiveFolder(wsFile.absolutePath, ActiveFolder.Kind.WORKSPACE_FILE, 456L)
            )
            assertEquals(
                InstanceRecord.OpenTarget(wsFile.canonicalPath, ActiveFolder.Kind.WORKSPACE_FILE),
                withWorkspaceFile.resolveOpenTarget()
            )

            // Unreadable/missing activeFolder falls back to startFolder, logging reason
            val reasons = mutableListOf<String>()
            val fallbackRec = migrated.copy(
                activeFolder = ActiveFolder(missingDir.absolutePath, ActiveFolder.Kind.FOLDER, 789L)
            )
            assertEquals(
                InstanceRecord.OpenTarget(startDir.canonicalPath, ActiveFolder.Kind.FOLDER),
                fallbackRec.resolveOpenTarget { reasons.add(it) }
            )
            assertTrue(reasons.any { it.contains("falling back to Start folder") })

            // Unset startFolder + unset/missing activeFolder -> null (?ew=true on WebView)
            val emptyRec = InstanceRecord(id = id, name = "Empty", startFolder = missingDir.absolutePath)
            assertNull(emptyRec.resolveOpenTarget())
            assertEquals(
                "http://127.0.0.1:43210/?ew=true&tkn=tok",
                InstanceActivity.buildWorkbenchUrl(43210, "tok", emptyRec.resolveOpenTarget())
            )
            assertEquals(
                "http://127.0.0.1:43210/?folder=${Uri.encode(activeDir.canonicalPath)}&tkn=tok",
                InstanceActivity.buildWorkbenchUrl(43210, "tok", withActiveFolder.resolveOpenTarget())
            )
            val wsUrl = InstanceActivity.buildWorkbenchUrl(43210, "tok", withWorkspaceFile.resolveOpenTarget())
            assertEquals(
                "http://127.0.0.1:43210/?workspace=${Uri.encode(wsFile.canonicalPath)}&tkn=tok",
                wsUrl
            )
            assertEquals(
                InstanceRecord.OpenTarget(wsFile.canonicalPath, ActiveFolder.Kind.WORKSPACE_FILE),
                InstanceActivity.extractOpenTargetFromWorkbenchUrl(wsUrl)
            )
        } finally {
            startDir.deleteRecursively()
            activeDir.deleteRecursively()
            wsFile.delete()
        }
    }

    @Test
    fun testStreamAR2R3R4NoServerRestartAndAtomicEpochInterleaving() {
        val dirA = File(context.cacheDir, "r3-a-${System.nanoTime()}").apply { mkdirs() }
        val dirB = File(context.cacheDir, "r3-b-${System.nanoTime()}").apply { mkdirs() }
        val dirC = File(context.cacheDir, "r3-c-${System.nanoTime()}").apply { mkdirs() }
        val service = Robolectric.setupService(ServerService::class.java)
        try {
            val id = UUID.randomUUID().toString()
            InstanceStore.saveInstance(
                context,
                InstanceRecord(
                    id = id,
                    name = "DynamicProj",
                    startFolder = null,
                    activeFolder = ActiveFolder(dirA.canonicalPath, ActiveFolder.Kind.FOLDER, 100L),
                    folderEpoch = 0
                )
            )
            val ipcDir = InstanceStore.resolvePaths(context, InstanceStore.findById(context, id)!!).ipcDir.apply {
                mkdirs()
            }
            File(ipcDir, FolderPickerIpc.ACTIVE_FOLDER_FILE).writeText(
                """{"path":"${dirA.canonicalPath}","kind":"folder","epoch":0,"updatedAt":100}"""
            )

            // R2: Running server stays running when Start folder changes (URL override handles reopen)
            var launchCount = 0
            assertEquals(ServerService.StartResult.StartedOrReconnected, service.startInstance(id) { _, _ -> launchCount++ })
            assertEquals(1, launchCount)

            // R3: Non-folder edit preserves activeFolder and folderEpoch, including concurrent tracker writes
            val viewModel = HubViewModel()
            viewModel.reloadInstances(context)
            viewModel.openEditEditor(context, InstanceStore.findById(context, id)!!)
            // Concurrent tracker updates activeFolder to dirC at epoch 0 while editor is open
            assertTrue(
                InstanceStore.updateActiveFolder(
                    context,
                    id,
                    ActiveFolder(dirC.canonicalPath, ActiveFolder.Kind.FOLDER, 200L),
                    expectedEpoch = 0
                )
            )
            viewModel.onNameChanged("RenamedProj")
            assertTrue(viewModel.saveEditor(context))

            val afterRename = InstanceStore.findById(context, id)!!
            assertEquals("RenamedProj", afterRename.name)
            assertEquals(0, afterRename.folderEpoch)
            assertEquals(dirC.canonicalPath, afterRename.activeFolder?.path)

            // R3: Changing startFolder -> increments folderEpoch, clears activeFolder & IPC report
            viewModel.openEditEditor(context, afterRename)
            viewModel.onStartFolderChanged(dirB.absolutePath)
            assertTrue(viewModel.saveEditor(context))

            val afterStartChange = InstanceStore.findById(context, id)!!
            assertEquals(dirB.canonicalPath, afterStartChange.startFolder)
            assertEquals(1, afterStartChange.folderEpoch)
            assertNull(afterStartChange.activeFolder)
            assertFalse(FolderPickerIpc.hasActiveFolderReport(ipcDir))

            // R4: Stale epoch report (epoch 0) MUST be dropped; matching epoch (epoch 1) succeeds
            assertFalse(
                InstanceStore.updateActiveFolder(
                    context,
                    id,
                    ActiveFolder(dirA.canonicalPath, ActiveFolder.Kind.FOLDER, 300L),
                    expectedEpoch = 0
                )
            )
            assertNull(InstanceStore.findById(context, id)?.activeFolder)
            assertTrue(
                InstanceStore.updateActiveFolder(
                    context,
                    id,
                    ActiveFolder(dirC.canonicalPath, ActiveFolder.Kind.FOLDER, 350L),
                    expectedEpoch = 1
                )
            )
            assertEquals(dirC.canonicalPath, InstanceStore.findById(context, id)?.activeFolder?.path)

            // R4: Non-canonical or missing path in updateActiveFolder is dropped
            assertFalse(
                InstanceStore.updateActiveFolder(
                    context,
                    id,
                    ActiveFolder("${dirB.canonicalPath}/../does-not-exist", ActiveFolder.Kind.FOLDER, 400L),
                    expectedEpoch = 1
                )
            )

            // R2: ServerService does not restart server on reopen
            assertEquals(ServerService.StartResult.StartedOrReconnected, service.startInstance(id) { _, _ -> launchCount++ })
            assertEquals(1, launchCount)

            val dirs = ServerInstaller.ServerDirs(
                serverDir = File(context.cacheDir, "fake-server"),
                homeDir = File(context.cacheDir, "fake-home"),
                tmpDir = File(context.cacheDir, "fake-tmp"),
                userDataDir = File(context.cacheDir, "fake-ud"),
                extensionsDir = File(context.cacheDir, "fake-ext"),
                serverDataDir = File(context.cacheDir, "fake-sd"),
                workspaceDir = File(context.cacheDir, "fake-ws"),
                shimFile = File(context.cacheDir, "shim.js"),
                caCertFile = File(context.cacheDir, "cacert.pem"),
                ipcDir = ipcDir
            )
            val updatedRec = InstanceStore.findById(context, id)!!
            val cmd = ServerProcess.buildServerCommand(
                nodeExecutable = File("/data/node"),
                serverMainJs = File("/data/server-main.js"),
                port = 43210,
                tokenFile = File("/data/tok"),
                dirs = dirs,
                instance = updatedRec
            )
            assertTrue(cmd.contains("--default-folder=${dirC.canonicalPath}"))
        } finally {
            service.onDestroy()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
            dirC.deleteRecursively()
        }
    }

    @Test
    fun testStreamAR6FlushAndTimeoutAndHubEditorDisplay() = kotlinx.coroutines.test.runTest {
        val dirA = File(context.cacheDir, "ui-a-${System.nanoTime()}").apply { mkdirs() }
        val dirB = File(context.cacheDir, "ui-b-${System.nanoTime()}").apply { mkdirs() }
        val ipcDir = File(context.cacheDir, "ipc-flush-${System.nanoTime()}").apply { mkdirs() }
        try {
            // R6: Timeout when no ack arrives returns false without crashing
            assertFalse(FolderPickerIpc.requestTrackerFlushAndAwaitAck(ipcDir, timeoutMs = 80L))

            val id = UUID.randomUUID().toString()
            InstanceStore.saveInstance(
                context,
                InstanceRecord(
                    id = id,
                    name = "WorkspaceApp",
                    startFolder = dirA.canonicalPath,
                    activeFolder = ActiveFolder(dirB.canonicalPath, ActiveFolder.Kind.FOLDER, 500L),
                    folderEpoch = 3
                )
            )

            val viewModel = HubViewModel()
            viewModel.reloadInstances(context)

            ActivityScenario.launch(HubActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        HubTheme(darkTheme = false) {
                            HubRootScreen(
                                viewModel = viewModel,
                                onOpenInstance = {},
                                onStopInstance = {},
                                onCreateInstance = { viewModel.openCreateEditor(activity) },
                                onConfigureInstance = { r -> viewModel.openEditEditor(activity, r) },
                                onSaveEditor = { viewModel.saveEditor(activity) },
                                onConfirmDelete = {}
                            )
                        }
                    }
                }
                composeRule.waitForIdle()

                // Hub list row renders single resolved next-open target line (active folder dirB)
                composeRule.onNodeWithTag("hub_row_target_folder_$id", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .assertTextContains(middleTruncatePath(dirB.canonicalPath), substring = true)

                // Editor shows Start folder AND read-only Current folder (dirB)
                composeRule.onNodeWithTag("hub_overflow_$id").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("hub_configure_$id").performClick()
                composeRule.waitForIdle()

                composeRule.onNodeWithTag("editor_folder_input")
                    .assertIsDisplayed()
                    .assertTextContains(dirA.canonicalPath, substring = true)
                composeRule.onNodeWithTag("editor_current_folder_input")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .assertTextContains(middleTruncatePath(dirB.canonicalPath), substring = true)

                // Re-saving without changing Start folder keeps activeFolder & epoch
                composeRule.onNodeWithTag("editor_name_input")
                    .performScrollTo()
                    .performTextReplacement("WorkspaceAppRenamed")
                composeRule.onNodeWithTag("editor_save_button").performClick()
                composeRule.waitForIdle()
            }

            val afterEdit = InstanceStore.findById(context, id)!!
            assertEquals("WorkspaceAppRenamed", afterEdit.name)
            assertEquals(dirB.canonicalPath, afterEdit.activeFolder?.path)
            assertEquals(3, afterEdit.folderEpoch)
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
            ipcDir.deleteRecursively()
        }
    }

    @Test
    fun testEditorAdjustResizeDoublePaddingPrevention() {
        // 1. Edge-to-edge (unshrunk window): full IME bottom padding is needed
        assertEquals(
            960,
            computeAdjustedImeBottomPaddingPx(
                desiredBottomPx = 960,
                unshrunkRootHeightPx = 2400,
                currentRootHeightPx = 2400
            )
        )
        // 2. API 29 / OEM adjustResize already shrank window by full 960px IME height -> 0px extra padding
        assertEquals(
            0,
            computeAdjustedImeBottomPaddingPx(
                desiredBottomPx = 960,
                unshrunkRootHeightPx = 2400,
                currentRootHeightPx = 1440
            )
        )
        // 3. Partial shrink (e.g. navBar excluded or partial OEM resize): applies only uncompensated delta
        assertEquals(
            816,
            computeAdjustedImeBottomPaddingPx(
                desiredBottomPx = 960,
                unshrunkRootHeightPx = 2400,
                currentRootHeightPx = 2256
            )
        )
    }

    @Test
    fun testOpenVsxSizeAndTotalFormatting() {
        assertEquals("size unknown", OpenVsxClient.formatSize(null))
        assertEquals("size unknown", OpenVsxClient.formatSize(0L))
        assertEquals("size unknown", OpenVsxClient.formatSize(-5L))
        assertEquals("512.0 KB", OpenVsxClient.formatSize(512L * 1024L))
        assertEquals("2.5 MB", OpenVsxClient.formatSize((2.5 * 1024 * 1024).toLong()))

        assertEquals(
            "Total extension size: 0.0 MB",
            OpenVsxClient.formatTotalSize(emptyList())
        )
        assertEquals(
            "Total extension size: 2.5 MB",
            OpenVsxClient.formatTotalSize(
                listOf(
                    SelectedExtension(id = "a.one", name = "One", sizeBytes = (1.5 * 1024 * 1024).toLong()),
                    SelectedExtension(id = "b.two", name = "Two", sizeBytes = (1.0 * 1024 * 1024).toLong())
                )
            )
        )
        assertEquals(
            "Total extension size: 2.5 MB + unknown",
            OpenVsxClient.formatTotalSize(
                listOf(
                    SelectedExtension(id = "a.one", name = "One", sizeBytes = (2.5 * 1024 * 1024).toLong()),
                    SelectedExtension(id = "b.two", name = "Two", sizeBytes = null)
                )
            )
        )
    }

    @Test
    fun testExtensionListStringRoundTripAndIdValidation() {
        val raw = "esbenp.prettier-vscode\n  rust-lang.rust-analyzer@0.4.3142  \n\nESBENP.prettier-vscode\ndbaeumer.vscode-eslint"
        val parsed = OpenVsxClient.parseExtensionsString(raw)
        assertEquals(
            listOf("esbenp.prettier-vscode", "rust-lang.rust-analyzer@0.4.3142", "dbaeumer.vscode-eslint"),
            parsed.map { it.id }
        )
        assertTrue(parsed.all { it.name == it.id.substringBefore('@') && it.sizeBytes == null && it.inDesiredSet })
        assertEquals("0.4.3142", parsed[1].version)

        // Installed-but-not-in-form items are excluded from serialized startup string
        val withInstalledOnly = parsed + SelectedExtension(
            id = "ms-python.python",
            name = "Python",
            sizeBytes = 1024L * 1024L,
            isInstalled = true,
            inDesiredSet = false
        )
        assertEquals(
            "esbenp.prettier-vscode\nrust-lang.rust-analyzer@0.4.3142\ndbaeumer.vscode-eslint",
            OpenVsxClient.toExtensionsString(withInstalledOnly)
        )

        assertNull(OpenVsxClient.validateExtensionId("esbenp.prettier-vscode"))
        assertNull(OpenVsxClient.validateExtensionId("rust-lang.rust-analyzer@0.4.3142"))
        assertNotNull(OpenVsxClient.validateExtensionId(""))
        assertNotNull(OpenVsxClient.validateExtensionId("notvalid"))
        assertNotNull(OpenVsxClient.validateExtensionId(".missingpub"))
        assertNotNull(OpenVsxClient.validateExtensionId("pub."))
    }

    @Test
    fun testOpenVsxParsersAndHeadContentLengthCache() {
        val recordedSearchJson = """
            {
              "extensions": [
                {
                  "averageRating": 4.352941176470588,
                  "deprecated": false,
                  "description": "Code formatter using prettier",
                  "displayName": "Prettier - Code formatter",
                  "downloadCount": 10107466,
                  "files": {
                    "download": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/esbenp.prettier-vscode-12.4.0.vsix",
                    "icon": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/icon.png"
                  },
                  "name": "prettier-vscode",
                  "namespace": "esbenp",
                  "version": "12.4.0"
                }
              ],
              "offset": 0,
              "totalSize": 69
            }
        """.trimIndent()

        val searchItems = OpenVsxClient.parseSearchResponse(recordedSearchJson)
        assertEquals(1, searchItems.size)
        val first = searchItems.first()
        assertEquals("esbenp.prettier-vscode", first.id)
        assertEquals("Prettier - Code formatter", first.displayName)
        assertEquals("esbenp", first.namespace)
        assertEquals("12.4.0", first.version)
        assertEquals("https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/icon.png", first.iconUrl)
        assertEquals(
            "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/esbenp.prettier-vscode-12.4.0.vsix",
            first.downloadUrl
        )
        // Search API response has no size field (files.download is a URL)
        assertNull(first.sizeBytes)

        val recordedDetailJson = """
            {
              "displayName": "Prettier - Code formatter",
              "downloadSizes": { "universal": 3643663 },
              "files": {
                "download": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/esbenp.prettier-vscode-12.4.0.vsix",
                "icon": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/icon.png"
              },
              "name": "prettier-vscode",
              "namespace": "esbenp",
              "targetPlatform": "universal",
              "version": "12.4.0"
            }
        """.trimIndent()
        val detail = OpenVsxClient.parseExtensionDetailResponse(recordedDetailJson)
        assertNotNull(detail)
        assertEquals(3643663L, detail!!.sizeBytes)

        // Verify HEAD Content-Length fallback and per-(id, version) cache
        var headCalls = 0
        val transport = object : OpenVsxClient.HttpTransport {
            override fun getText(url: String, timeoutMs: Int): String = recordedSearchJson
            override fun headContentLength(url: String, timeoutMs: Int): Long? {
                headCalls++
                return 2621440L
            }
            override fun getBytes(url: String, timeoutMs: Int): ByteArray? = null
        }
        val client = OpenVsxClient(httpTransport = transport)
        kotlinx.coroutines.test.runTest {
            val s1 = client.resolveSizeBytes(
                id = "esbenp.prettier-vscode",
                version = "12.4.0",
                downloadUrl = first.downloadUrl
            )
            val s2 = client.resolveSizeBytes(
                id = "esbenp.prettier-vscode",
                version = "12.4.0",
                downloadUrl = first.downloadUrl
            )
            val sDifferentVersion = client.resolveSizeBytes(
                id = "esbenp.prettier-vscode",
                version = "12.3.0",
                downloadUrl = first.downloadUrl
            )
            assertEquals(2621440L, s1)
            assertEquals(2621440L, s2)
            assertEquals(2621440L, sDifferentVersion)
            assertEquals("Same extension+version must hit cache", 2, headCalls)
        }
    }

    @Test
    fun testHubViewModelExtensionDebounceCancelOfflineFallbackAndSync() {
        val searchQueries = mutableListOf<String>()
        var failSearch = false
        val fakeTransport = object : OpenVsxClient.HttpTransport {
            override fun getText(url: String, timeoutMs: Int): String {
                if (url.contains("/-/search")) {
                    if (failSearch) throw java.io.IOException("offline")
                    val q = url.substringAfter("query=").substringBefore("&")
                    searchQueries.add(q)
                    return """
                        {
                          "extensions": [
                            {
                              "displayName": "Prettier - Code formatter",
                              "files": {
                                "download": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/esbenp.prettier-vscode-12.4.0.vsix",
                                "icon": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/icon.png"
                              },
                              "name": "prettier-vscode",
                              "namespace": "esbenp",
                              "version": "12.4.0"
                            }
                          ]
                        }
                    """.trimIndent()
                }
                if (failSearch) throw java.io.IOException("offline")
                return """
                    {
                      "displayName": "Prettier - Code formatter",
                      "downloadSizes": { "universal": 3643663 },
                      "files": { "download": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/esbenp.prettier-vscode-12.4.0.vsix" },
                      "name": "prettier-vscode",
                      "namespace": "esbenp",
                      "targetPlatform": "universal",
                      "version": "12.4.0"
                    }
                """.trimIndent()
            }

            override fun headContentLength(url: String, timeoutMs: Int): Long? = 3643663L
            override fun getBytes(url: String, timeoutMs: Int): ByteArray? = null
        }

        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "ExtTest",
            preinstalledExtensions = listOf("esbenp.prettier-vscode")
        )
        InstanceStore.saveInstance(context, rec)
        val paths = InstanceStore.resolvePaths(context, rec)
        paths.ipcDir.mkdirs()
        // Pre-seed installed-extensions.json as emitted by vscodium-folder-tracker
        File(paths.ipcDir, ExtensionSyncManager.INSTALLED_EXTENSIONS_FILE).writeText(
            """{"updatedAt":1700000000,"extensions":[{"id":"esbenp.prettier-vscode","name":"Prettier - Code formatter","version":"12.4.0"},{"id":"dbaeumer.vscode-eslint","name":"ESLint","version":"3.0.10"}]}"""
        )

        try {
            val client = OpenVsxClient(httpTransport = fakeTransport)
            val vm = HubViewModel(openVsxClient = client, searchDebounceMs = 80L)
            vm.openEditEditor(context, rec)
            val syncDeadline = System.currentTimeMillis() + 1500L
            while ((vm.editorState.value?.selectedExtensions?.size ?: 0) < 2 && System.currentTimeMillis() < syncDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            // Initial sync merged installed-but-not-in-form item marked as installed
            val synced = vm.editorState.value!!.selectedExtensions
            assertEquals(2, synced.size)
            assertTrue(synced[0].id == "esbenp.prettier-vscode" && synced[0].inDesiredSet && synced[0].isInstalled)
            assertTrue(synced[1].id == "dbaeumer.vscode-eslint" && !synced[1].inDesiredSet && synced[1].isInstalled)
            assertFalse(vm.editorState.value!!.hasUnsavedChanges())

            fun awaitSearchSettled() {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(150, java.util.concurrent.TimeUnit.MILLISECONDS)
                val deadline = System.currentTimeMillis() + 1000L
                while (vm.editorState.value?.isSearchingExtensions == true && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10)
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                }
            }

            // Debounce + stale request cancellation: rapid queries cancel earlier search
            vm.onExtensionSearchQueryChanged("pr")
            vm.onExtensionSearchQueryChanged("pre")
            vm.onExtensionSearchQueryChanged("prettier")
            awaitSearchSettled()
            assertEquals(listOf("prettier"), searchQueries)
            // Already-selected esbenp.prettier-vscode stays in search results so Browse shows "Installed" status badge
            assertTrue(vm.editorState.value!!.extensionSearchResults.any { it.id == "esbenp.prettier-vscode" })

            // Offline fallback: bad manual ID shows inline error, valid manual ID adds, failed search never blocks Save
            failSearch = true
            vm.onExtensionSearchQueryChanged("bad_id")
            awaitSearchSettled()
            assertTrue(vm.editorState.value!!.extensionSearchUnavailable)
            assertFalse(vm.onAddManualExtension())
            assertNotNull(vm.editorState.value!!.extensionManualError)

            // Even with failed search / manual input error active, Save still succeeds cleanly
            vm.onExtensionSearchQueryChanged("rust-lang.rust-analyzer")
            assertTrue(vm.onAddManualExtension())
            assertNull(vm.editorState.value!!.extensionManualError)

            vm.onExtensionSearchQueryChanged("another_offline_query")
            awaitSearchSettled()
            assertTrue(vm.editorState.value!!.extensionSearchUnavailable)
            assertTrue("Failed search must never block saving", vm.saveEditor(context))

            val saved = InstanceStore.findById(context, rec.id)!!
            assertEquals(
                listOf("esbenp.prettier-vscode", "dbaeumer.vscode-eslint", "rust-lang.rust-analyzer"),
                saved.extensionsManifest.map { it.id }
            )
            assertEquals(
                listOf("esbenp.prettier-vscode@12.4.0", "dbaeumer.vscode-eslint@3.0.10", "rust-lang.rust-analyzer"),
                saved.preinstalledExtensions
            )

            // Verify built-in tracker extension uses atomic IPC write for installed-extensions.json
            val trackerJs = context.assets.open("extensions/vscodium-folder-tracker/extension.js").bufferedReader().use { it.readText() }
            assertTrue(trackerJs.contains("installed-extensions.json"))
            assertTrue(trackerJs.contains("writeInstalledExtensionsReport"))
            assertTrue(trackerJs.contains("vscode.extensions.onDidChange"))
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testLegacyPreinstalledExtensionsMigrationAndManifestPersistence() {
        val id = UUID.randomUUID().toString()
        val legacyJson = JSONObject().apply {
            put("id", id)
            put("name", "LegacyExt")
            put("preinstalledExtensions", org.json.JSONArray(listOf("esbenp.prettier-vscode", "rust-lang.rust-analyzer@0.4.0")))
        }
        val migrated = InstanceRecord.fromJson(legacyJson)!!
        val manifest = migrated.effectiveManifest()
        assertEquals(2, manifest.size)
        assertEquals("esbenp.prettier-vscode", manifest[0].id)
        assertTrue(manifest[0].enabled)
        assertEquals("rust-lang.rust-analyzer", manifest[1].id)
        assertEquals("0.4.0", manifest[1].version)

        val updated = migrated.copy(
            extensionsManifest = listOf(
                ManagedExtension(
                    id = "esbenp.prettier-vscode",
                    version = "12.4.0",
                    enabled = false,
                    name = "Prettier",
                    sizeBytes = 3_600_000L
                )
            ),
            deletedExtensionIds = listOf("dbaeumer.vscode-eslint"),
            pendingEnablementOverrides = mapOf("esbenp.prettier-vscode" to false)
        )
        val roundTripped = InstanceRecord.fromJson(updated.toJson())!!
        assertEquals(1, roundTripped.extensionsManifest.size)
        assertFalse(roundTripped.extensionsManifest.first().enabled)
        assertEquals(3_600_000L, roundTripped.extensionsManifest.first().sizeBytes)
        assertEquals(listOf("dbaeumer.vscode-eslint"), roundTripped.deletedExtensionIds)
        assertEquals(mapOf("esbenp.prettier-vscode" to false), roundTripped.pendingEnablementOverrides)
    }

    @Test
    fun testDirectExtensionsDirScannerAndRecursiveSizeWithoutExtensionsJson() {
        val extRoot = File(context.cacheDir, "ext-scan-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. Active extension with package.nls.json localization + LICENSE + assets
            val prettierDir = File(extRoot, "esbenp.prettier-vscode-12.4.0").apply { mkdirs() }
            File(prettierDir, "package.nls.json").writeText("""{"displayName":"Prettier - Code formatter"}""")
            File(prettierDir, "package.json").writeText(
                """{"publisher":"esbenp","name":"prettier-vscode","displayName":"%displayName%","version":"12.4.0","license":"MIT","repository":{"url":"https://github.com/prettier/prettier-vscode"}}"""
            )
            File(prettierDir, "README.md").writeText("# Prettier\nFormats code.")
            File(prettierDir, "bundle.js").writeBytes(ByteArray(2048))

            // 2. Extension marked .obsolete -> must be excluded
            val obsoleteDir = File(extRoot, "old.obsolete-1.0.0").apply { mkdirs() }
            File(obsoleteDir, "package.json").writeText("""{"publisher":"old","name":"obsolete","version":"1.0.0"}""")
            File(extRoot, ".obsolete").writeText("""{"old.obsolete-1.0.0":true}""")

            // 3. Built-in tracker helper -> must be excluded (matches vscodium-folder-tracker/package.json publisher)
            val helperDir = File(extRoot, "vscodium-folder-tracker").apply { mkdirs() }
            File(helperDir, "package.json").writeText("""{"publisher":"vscodium","name":"vscodium-folder-tracker","version":"1.0.0"}""")

            val scanned = ExtensionSyncManager.scanExtensionsFolder(extRoot)
            assertEquals(1, scanned.size)
            val ext = scanned.first()
            assertEquals("esbenp.prettier-vscode", ext.id)
            assertEquals("Prettier - Code formatter", ext.displayName)
            assertEquals("12.4.0", ext.version)
            assertEquals("MIT", ext.license)
            assertEquals("https://github.com/prettier/prettier-vscode", ext.repositoryUrl)
            assertNotNull(ext.localReadmeFile)
            assertTrue("Recursive disk size must count bundle.js + manifests", ext.sizeBytes > 2048L)
        } finally {
            extRoot.deleteRecursively()
        }
    }

    @Test
    fun testExtensionInstallerInstallRemoveAndReconcileFlow() = kotlinx.coroutines.test.runTest {
        val root = File(context.cacheDir, "installer-test-${System.nanoTime()}").apply { mkdirs() }
        val extDir = File(root, "extensions").apply { mkdirs() }
        val tmpDir = File(root, "tmp").apply { mkdirs() }
        try {
            // Create a valid VSIX zip archive in memory/disk
            val vsixFile = File(tmpDir, "demo.vsix")
            java.util.zip.ZipOutputStream(vsixFile.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("extension/package.json"))
                zos.write("""{"publisher":"demo","name":"hello","displayName":"Hello Ext","version":"1.2.3"}""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("extension/README.md"))
                zos.write("# Hello Ext".toByteArray())
                zos.closeEntry()
            }

            // Also place an IDE-installed extension directly in extensionsDir and a deleted one
            val ideDir = File(extDir, "ide.installed-0.9.0").apply { mkdirs() }
            File(ideDir, "package.json").writeText("""{"publisher":"ide","name":"installed","displayName":"IDE Plugin","version":"0.9.0"}""")
            val toDeleteDir = File(extDir, "gone.ext-1.0.0").apply { mkdirs() }
            File(toDeleteDir, "package.json").writeText("""{"publisher":"gone","name":"ext","version":"1.0.0"}""")

            val vsixBytes = vsixFile.readBytes()
            val fakeTransport = object : OpenVsxClient.HttpTransport {
                override fun getText(url: String, timeoutMs: Int): String = """
                    {
                      "namespace": "demo",
                      "name": "hello",
                      "displayName": "Hello Ext",
                      "version": "1.2.3",
                      "files": { "download": "https://open-vsx.org/api/demo/hello/1.2.3/file/demo.hello-1.2.3.vsix" }
                    }
                """.trimIndent()
                override fun headContentLength(url: String, timeoutMs: Int): Long = vsixBytes.size.toLong()
                override fun getBytes(url: String, timeoutMs: Int): ByteArray = vsixBytes
                override fun downloadFile(
                    url: String,
                    destFile: File,
                    timeoutMs: Int,
                    onProgress: ((Long, Long) -> Unit)?
                ) {
                    destFile.parentFile?.mkdirs()
                    destFile.writeBytes(vsixBytes)
                    onProgress?.invoke(vsixBytes.size.toLong(), vsixBytes.size.toLong())
                }
            }

            val id = UUID.randomUUID().toString()
            val rec = InstanceRecord(
                id = id,
                name = "ReconcileTest",
                extensionsManifest = listOf(ManagedExtension(id = "demo.hello", version = "1.2.3", enabled = true)),
                deletedExtensionIds = listOf("gone.ext")
            )
            InstanceStore.saveInstance(context, rec)

            val stageMessages = mutableListOf<String>()
            val result = ExtensionInstaller.reconcile(
                context = context,
                instance = rec,
                extensionsDir = extDir,
                tmpDir = tmpDir,
                openVsxClient = OpenVsxClient(fakeTransport),
                onStage = { stageLabel, _, _ -> stageMessages.add(stageLabel) },
                onFailurePrompt = { _, _, _, _, _ -> ExtensionInstaller.ReconcileDecision.SKIP }
            )

            assertTrue(result is ExtensionInstaller.ReconcileResult.Success)
            assertFalse("Deleted extension folder must be removed on reconcile", toDeleteDir.exists())
            assertTrue("Missing extension folder must be extracted", File(extDir, "demo.hello-1.2.3/package.json").exists())
            assertTrue("Progress messages must include Installing extensions", stageMessages.any { it.contains("Installing extensions") })

            val updatedRec = InstanceStore.findById(context, id)!!
            assertTrue(updatedRec.deletedExtensionIds.isEmpty())
            assertTrue(updatedRec.extensionsManifest.any { it.id == "demo.hello" })
            assertTrue("IDE extension on disk must auto-import into manifest", updatedRec.extensionsManifest.any { it.id == "ide.installed" })

            // Verify CANCEL path returns Cancelled cleanly on download failure
            val failingTransport = object : OpenVsxClient.HttpTransport {
                override fun getText(url: String, timeoutMs: Int): String = throw java.io.IOException("offline")
                override fun headContentLength(url: String, timeoutMs: Int): Long? = null
                override fun getBytes(url: String, timeoutMs: Int): ByteArray? = null
            }
            val missingRec = InstanceRecord(
                id = UUID.randomUUID().toString(),
                name = "CancelTest",
                extensionsManifest = listOf(ManagedExtension(id = "missing.ext", version = "1.0.0"))
            )
            val cancelRes = ExtensionInstaller.reconcile(
                context = context,
                instance = missingRec,
                extensionsDir = File(root, "ext2").apply { mkdirs() },
                tmpDir = tmpDir,
                openVsxClient = OpenVsxClient(failingTransport),
                persistToStore = false,
                onFailurePrompt = { _, _, _, _, _ -> ExtensionInstaller.ReconcileDecision.CANCEL }
            )
            assertTrue(cancelRes is ExtensionInstaller.ReconcileResult.Cancelled)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun testTwoWayIndexedDbEnablementHelpersAndStoreSync() {
        val parsed = WebViewConfigurator.parseDisabledExtensionIds(
            """[{"id":"esbenp.prettier-vscode"},{"id":"Rust-Lang.Rust-Analyzer"}]"""
        )
        assertEquals(setOf("esbenp.prettier-vscode", "rust-lang.rust-analyzer"), parsed)

        val id = UUID.randomUUID().toString()
        val rec = InstanceRecord(
            id = id,
            name = "TwoWay",
            extensionsManifest = listOf(
                ManagedExtension(id = "esbenp.prettier-vscode", enabled = true),
                ManagedExtension(id = "dbaeumer.vscode-eslint", enabled = true)
            ),
            pendingEnablementOverrides = mapOf("dbaeumer.vscode-eslint" to false)
        )
        InstanceStore.saveInstance(context, rec)

        // IDE disabled esbenp.prettier-vscode -> sync updates prettier to disabled, while keeping pending eslint=false override
        InstanceStore.applyIdeDisabledExtensions(context, id, setOf("esbenp.prettier-vscode"))
        val afterIdeSync = InstanceStore.findById(context, id)!!
        assertFalse(afterIdeSync.extensionsManifest.first { it.id == "esbenp.prettier-vscode" }.enabled)
        assertFalse(afterIdeSync.extensionsManifest.first { it.id == "dbaeumer.vscode-eslint" }.enabled)
        assertEquals(mapOf("dbaeumer.vscode-eslint" to false), afterIdeSync.pendingEnablementOverrides)

        val overridesJson = WebViewConfigurator.buildPendingOverridesJson(afterIdeSync.pendingEnablementOverrides)
        assertEquals("""{"dbaeumer.vscode-eslint":false}""", overridesJson)

        InstanceStore.markPendingEnablementSynced(context, id)
        assertTrue(InstanceStore.findById(context, id)!!.pendingEnablementOverrides.isEmpty())
    }

    @Test
    fun testPerformancePresetsSliderAndFullScreenExtensionsManagerFlow() {
        val fakeTransport = object : OpenVsxClient.HttpTransport {
            override fun getText(url: String, timeoutMs: Int): String {
                if (url.contains("/-/search")) {
                    return """
                        {
                          "offset": 0,
                          "totalSize": 1,
                          "extensions": [
                            {
                              "namespace": "esbenp",
                              "name": "prettier-vscode",
                              "displayName": "Prettier - Code formatter",
                              "version": "12.4.0",
                              "downloadCount": 1200000,
                              "averageRating": 4.7,
                              "files": {
                                "download": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/p.vsix",
                                "readme": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/README.md"
                              }
                            }
                          ]
                        }
                    """.trimIndent()
                }
                if (url.endsWith("README.md")) {
                    return "# Prettier README\n\n- Works **great** on Android"
                }
                return """
                    {
                      "namespace": "esbenp",
                      "name": "prettier-vscode",
                      "displayName": "Prettier - Code formatter",
                      "version": "12.4.0",
                      "license": "MIT",
                      "repository": "https://github.com/prettier/prettier-vscode",
                      "downloadSizes": { "universal": 2097152 },
                      "files": {
                        "download": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/p.vsix",
                        "readme": "https://open-vsx.org/api/esbenp/prettier-vscode/12.4.0/file/README.md"
                      }
                    }
                """.trimIndent()
            }
            override fun headContentLength(url: String, timeoutMs: Int): Long = 2097152L
            override fun getBytes(url: String, timeoutMs: Int): ByteArray? = null
        }

        val vm = HubViewModel(openVsxClient = OpenVsxClient(fakeTransport), searchDebounceMs = 10L)
        vm.openCreateEditor(context)

        ActivityScenario.launch(HubActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    HubTheme(darkTheme = true) {
                        HubRootScreen(
                            viewModel = vm,
                            onOpenInstance = {},
                            onStopInstance = {},
                            onCreateInstance = { vm.openCreateEditor(activity) },
                            onConfigureInstance = { r -> vm.openEditEditor(activity, r) },
                            onSaveEditor = { vm.saveEditor(activity) },
                            onConfirmDelete = {}
                        )
                    }
                }
            }
            composeRule.waitForIdle()

            // Switch to Performance tab and click High preset
            composeRule.onNodeWithTag("editor_tab_performance").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_memory_slider").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("editor_memory_preset_high").performScrollTo().performClick()
            composeRule.waitForIdle()
            val expectedHigh = vm.editorState.value!!.computeMemoryPresets().highMb.toString()
            composeRule.onNodeWithTag("editor_memory_input").performScrollTo().assertTextContains(expectedHigh)
            composeRule.onNodeWithTag("editor_unsaved_spinner").assertIsDisplayed()

            // Switch to Extensions tab -> Manage Extensions -> Browse -> Search -> Install -> Detail README -> Check update
            composeRule.onNodeWithTag("editor_tab_extensions").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_manage_extensions_button").performScrollTo().performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("ext_mgr_tab_browse").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_extensions_search_input").performTextReplacement("prettier")
            val deadline = System.currentTimeMillis() + 1500L
            while (vm.editorState.value?.extensionSearchResults.orEmpty().isEmpty() && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(30, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            composeRule.waitForIdle()

            // Verify opening soft keyboard applies 1x IME padding (never 2x double-padding black void)
            val beforeBounds = composeRule.onNodeWithTag("editor_extensions_results_list").getBoundsInRoot()
            val beforeHeightDp = (beforeBounds.bottom - beforeBounds.top).value
            scenario.onActivity { activity ->
                val imePx = (180f * activity.resources.displayMetrics.density).toInt()
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build()
                activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets())
            }
            composeRule.waitForIdle()

            val afterBounds = composeRule.onNodeWithTag("editor_extensions_results_list").getBoundsInRoot()
            val afterHeightDp = (afterBounds.bottom - afterBounds.top).value
            val shrinkDp = beforeHeightDp - afterHeightDp
            assertTrue(
                "Browse results list shrank by ${shrinkDp}dp for 180dp IME (expected ~180dp, before=$beforeHeightDp, after=$afterHeightDp)",
                kotlin.math.abs(shrinkDp - 180f) <= 2f && afterHeightDp > 40f
            )

            // Dismiss IME before continuing UI clicks on 470dp default test viewport
            scenario.onActivity { activity ->
                val clearInsets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 0))
                    .setVisible(WindowInsetsCompat.Type.ime(), false)
                    .build()
                activity.window.decorView.dispatchApplyWindowInsets(clearInsets.toWindowInsets())
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("ext_mgr_install_esbenp.prettier-vscode").assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("ext_mgr_status_esbenp.prettier-vscode").assertIsDisplayed()

            // Open Detail screen -> verify Markdown README & Check for update
            composeRule.onNodeWithTag("editor_ext_result_esbenp.prettier-vscode").performClick()
            val detailDeadline = System.currentTimeMillis() + 1500L
            while (vm.editorState.value?.isDetailLoading == true && System.currentTimeMillis() < detailDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(30, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("ext_detail_readme_content").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("ext_detail_check_update_button").performClick()
            val updDeadline = System.currentTimeMillis() + 1500L
            while (vm.editorState.value?.isCheckingUpdate == true && System.currentTimeMillis() < updDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(30, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Up to date (v12.4.0)").assertIsDisplayed()
        }
    }

    @Test
    fun testLoadingProgressAndReconcileErrorHtml() {
        val loadingHtml = WorkbenchHtmlRenderer.buildLoadingHtml(
            context = context,
            instanceName = "My Workspace",
            message = "Installing extensions 1/2 (Prettier)",
            progressFraction = 0.5f,
            detail = "1.5 MB / 3.0 MB"
        )
        assertTrue(loadingHtml.contains("Installing extensions 1/2 (Prettier)"))
        assertTrue(loadingHtml.contains("width: 50%"))
        assertTrue(loadingHtml.contains("__vscodiumUpdateLoadingProgress"))

        val errorHtml = WorkbenchHtmlRenderer.buildReconcileErrorHtml(
            extensionName = "Prettier",
            message = "Network unreachable",
            isOffline = true
        )
        assertTrue(errorHtml.contains("Prettier"))
        assertTrue(errorHtml.contains("Network unreachable"))
        assertTrue(errorHtml.contains("vscodium://reconcile_retry"))
        assertTrue(errorHtml.contains("vscodium://reconcile_skip"))
        assertTrue(errorHtml.contains("vscodium://reconcile_cancel"))
    }

    @Test
    fun testTerminalUnsavedSpinnerFramesAndCleanHiddenState() {
        val rec = InstanceRecord(id = UUID.randomUUID().toString(), name = "SpinnerProj")
        InstanceStore.saveInstance(context, rec)
        try {
            val vm = HubViewModel()
            vm.openEditEditor(context, rec)
            ActivityScenario.launch(HubActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        HubTheme(darkTheme = true) {
                            HubRootScreen(
                                viewModel = vm,
                                onOpenInstance = {},
                                onStopInstance = {},
                                onCreateInstance = {},
                                onConfigureInstance = {},
                                onSaveEditor = {},
                                onConfirmDelete = {}
                            )
                        }
                    }
                }
                composeRule.waitForIdle()

                // Clean state: spinner must NOT exist
                composeRule.onNodeWithTag("editor_unsaved_spinner").assertDoesNotExist()
                composeRule.onNodeWithTag("editor_unsaved_indicator").assertDoesNotExist()

                // Dirty state: spinner appears with braille frame and advances
                vm.onNameChanged("SpinnerProjEdited")
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_unsaved_indicator").assertIsDisplayed()
                val spinnerNode = composeRule.onNodeWithTag("editor_unsaved_spinner").assertIsDisplayed()
                val textObj = spinnerNode.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                    .joinToString("") { it.text }
                val brailleFrames = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
                assertTrue("Expected braille frame in spinner, got '$textObj'", textObj.length == 1 && textObj[0] in brailleFrames)

                composeRule.mainClock.advanceTimeBy(180L)
                composeRule.waitForIdle()
                val nextText = composeRule.onNodeWithTag("editor_unsaved_spinner")
                    .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                    .joinToString("") { it.text }
                assertTrue("Expected spinner frame to advance", nextText.length == 1 && nextText[0] in brailleFrames && nextText != textObj)

                // Revert back to initial name: spinner hides again
                vm.onNameChanged("SpinnerProj")
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_unsaved_spinner").assertDoesNotExist()
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testAsyncStartupReloadAndNonBlockingConfigureSync() {
        val rec = InstanceRecord(id = UUID.randomUUID().toString(), name = "StartupAsync")
        InstanceStore.saveInstance(context, rec)
        val paths = InstanceStore.resolvePaths(context, rec)
        val extDir = File(paths.extensionsDir, "demo.fast-1.0.0").apply { mkdirs() }
        File(extDir, "package.json").writeText("""{"publisher":"demo","name":"fast","displayName":"Fast Ext","version":"1.0.0"}""")

        try {
            val vm = HubViewModel()
            var loadedElapsed = -1L
            vm.reloadInstancesAsync(context) { elapsed -> loadedElapsed = elapsed }
            val reloadDeadline = System.currentTimeMillis() + 1500L
            while (vm.instances.value.isEmpty() && System.currentTimeMillis() < reloadDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            assertEquals(1, vm.instances.value.size)
            assertEquals("StartupAsync", vm.instances.value.first().name)
            assertTrue(loadedElapsed >= 0L)

            // openEditEditor returns immediately and populates diskExtensions asynchronously
            vm.openEditEditor(context, rec)
            assertNotNull(vm.editorState.value)
            val diskDeadline = System.currentTimeMillis() + 1500L
            while (vm.editorState.value?.diskExtensions.orEmpty().isEmpty() && System.currentTimeMillis() < diskDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            val editor = vm.editorState.value!!
            assertTrue(editor.diskExtensions.any { it.id == "demo.fast" })
            assertTrue(editor.selectedExtensions.any { it.id.startsWith("demo.fast") && it.isInstalled })
            assertFalse(editor.hasUnsavedChanges())
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testAutoEnableOnInstallReconcileAndWorkspaceIndexedDbSyncScript() = kotlinx.coroutines.test.runTest {
        val vm = HubViewModel()
        vm.openCreateEditor(context)
        vm.onNameChanged("AutoEnableProj")

        // Adding via Browse or Manual sets enabled=true and pendingEnablementOverrides[id]=true
        vm.onAddSearchResult(
            OpenVsxSearchResult(
                id = "esbenp.prettier-vscode",
                displayName = "Prettier",
                namespace = "esbenp",
                name = "prettier-vscode",
                version = "12.4.0",
                description = "",
                downloadCount = 100L,
                averageRating = 4.5,
                iconUrl = null,
                downloadUrl = null,
                sizeBytes = 1024L
            )
        )
        vm.onExtensionSearchQueryChanged("dbaeumer.vscode-eslint")
        assertTrue(vm.onAddManualExtension())

        val stAfterAdd = vm.editorState.value!!
        assertEquals(true, stAfterAdd.pendingEnablementOverrides["esbenp.prettier-vscode"])
        assertEquals(true, stAfterAdd.pendingEnablementOverrides["dbaeumer.vscode-eslint"])
        assertTrue(stAfterAdd.selectedExtensions.all { it.enabled })

        // User-disabled stays disabled and persists across save
        vm.onToggleExtensionEnabled("dbaeumer.vscode-eslint", false)
        assertTrue(vm.saveEditor(context))
        val saved = InstanceStore.loadAll(context).first { it.name == "AutoEnableProj" }
        try {
            assertEquals(true, saved.pendingEnablementOverrides["esbenp.prettier-vscode"])
            assertEquals(false, saved.pendingEnablementOverrides["dbaeumer.vscode-eslint"])
            assertTrue(saved.extensionsManifest.first { it.id == "esbenp.prettier-vscode" }.enabled)
            assertFalse(saved.extensionsManifest.first { it.id == "dbaeumer.vscode-eslint" }.enabled)

            // Reconcile installing a fresh VSIX sets pendingEnablementOverrides[id]=true automatically
            val root = File(context.cacheDir, "auto-enable-reconcile-${System.nanoTime()}").apply { mkdirs() }
            try {
                val extDir = File(root, "extensions").apply { mkdirs() }
                val tmpDir = File(root, "tmp").apply { mkdirs() }
                val vsixFile = File(tmpDir, "fresh.vsix")
                java.util.zip.ZipOutputStream(vsixFile.outputStream()).use { zos ->
                    zos.putNextEntry(java.util.zip.ZipEntry("extension/package.json"))
                    zos.write("""{"publisher":"fresh","name":"ext","displayName":"Fresh","version":"2.0.0"}""".toByteArray())
                    zos.closeEntry()
                }
                val vsixBytes = vsixFile.readBytes()
                val transport = object : OpenVsxClient.HttpTransport {
                    override fun getText(url: String, timeoutMs: Int): String = """
                        {
                          "namespace":"fresh","name":"ext","displayName":"Fresh","version":"2.0.0",
                          "files":{"download":"https://open-vsx.org/api/fresh/ext/2.0.0/file/fresh.ext-2.0.0.vsix"}
                        }
                    """.trimIndent()
                    override fun headContentLength(url: String, timeoutMs: Int): Long = vsixBytes.size.toLong()
                    override fun getBytes(url: String, timeoutMs: Int): ByteArray = vsixBytes
                    override fun downloadFile(url: String, destFile: File, timeoutMs: Int, onProgress: ((Long, Long) -> Unit)?) {
                        destFile.parentFile?.mkdirs()
                        destFile.writeBytes(vsixBytes)
                    }
                }
                val rec2 = InstanceRecord(
                    id = UUID.randomUUID().toString(),
                    name = "FreshInstall",
                    extensionsManifest = listOf(ManagedExtension(id = "fresh.ext", version = "2.0.0", enabled = true))
                )
                InstanceStore.saveInstance(context, rec2)
                try {
                    val res = ExtensionInstaller.reconcile(
                        context = context,
                        instance = rec2,
                        extensionsDir = extDir,
                        tmpDir = tmpDir,
                        openVsxClient = OpenVsxClient(transport),
                        persistToStore = true
                    )
                    assertTrue(res is ExtensionInstaller.ReconcileResult.Success)
                    val updated2 = InstanceStore.findById(context, rec2.id)!!
                    assertEquals(true, updated2.pendingEnablementOverrides["fresh.ext"])
                } finally {
                    InstanceStore.deleteInstance(context, rec2.id)
                }
            } finally {
                root.deleteRecursively()
            }

            // Generated IndexedDB script syncs both global DB and workspace DB keys via dynamic bridge
            val injectedJs = WebViewConfigurator.buildExtensionEnablementSyncScript(
                bridgeToken = "tok123",
                pendingOverrides = saved.pendingEnablementOverrides
            )
            assertTrue(injectedJs.contains("getPendingOverridesJson"))
            assertTrue(injectedJs.contains("extensionsIdentifiers/enabled"))
            assertTrue(injectedJs.contains("extensionsIdentifiers/disabled"))
            assertTrue(injectedJs.contains("vscode-web-state-db-global"))

            val bridge = WebViewConfigurator.ExtensionEnablementBridge(
                bridgeToken = "tok123",
                handler = object : WebViewConfigurator.ExtensionEnablementHandler {
                    override fun onIdeDisabledExtensionsChanged(disabledBaseIdsLower: Set<String>) {}
                    override fun onPendingEnablementSynced() {}
                    override fun getPendingEnablementOverridesJson(): String = """{"fresh.ext":true}"""
                }
            )
            assertEquals("{}", bridge.getPendingOverridesJson("wrong"))
            assertEquals("""{"fresh.ext":true}""", bridge.getPendingOverridesJson("tok123"))
        } finally {
            InstanceStore.deleteInstance(context, saved.id)
        }
    }

    @Test
    fun testStopInstanceTransitionsImmediatelyAndPersistsAsyncSafely() = runBlocking {
        val wsDir = File(context.cacheDir, "stop-async-ws-${System.nanoTime()}").apply { mkdirs() }
        val rec = InstanceRecord(id = UUID.randomUUID().toString(), name = "StopAsyncTest")
        InstanceStore.saveInstance(context, rec)
        val ipcDir = InstanceStore.resolvePaths(context, rec).ipcDir.apply { mkdirs() }
        File(ipcDir, FolderPickerIpc.ACTIVE_FOLDER_FILE).writeText(
            """{"path":"${wsDir.canonicalPath}","kind":"folder","epoch":0,"updatedAt":1234}"""
        )

        val controller = Robolectric.buildService(ServerService::class.java).create()
        val service = controller.get()
        try {
            service.startInstance(rec.id, recordOverride = rec) { h, _ -> h.markReady(44111, "t") }
            assertEquals(1, service.activeInstanceCount())

            // stopInstance returns immediately with Stopped state while persisting activeFolder + lastActiveAt asynchronously on IO
            service.stopInstance(rec.id)
            assertEquals(ServerService.ServerState.Stopped, service.getState(rec.id))
            assertEquals(0, service.activeInstanceCount())

            service.stopInstanceAndAwait(rec.id)
            val updated = InstanceStore.findById(context, rec.id)!!
            assertEquals(wsDir.canonicalPath, updated.activeFolder?.path)
            assertTrue("lastActiveAt should be updated after async stop completes", updated.lastActiveAt > 0L)

            // watchDirectories stop() is idempotent and ExtensionSyncManager supports preScannedDisk
            val extRoot = File(context.cacheDir, "watch-stop-${System.nanoTime()}").apply { mkdirs() }
            try {
                val disk = ExtensionSyncManager.scanExtensionsFolder(extRoot)
                assertTrue(ExtensionSyncManager.readInstalledExtensions(ipcDir, extRoot, preScannedDisk = disk).isEmpty())
                val handle = ExtensionSyncManager.watchDirectories(ipcDir, extRoot) {}
                handle.stop()
                handle.stop()
            } finally {
                extRoot.deleteRecursively()
            }
        } finally {
            controller.destroy()
            InstanceStore.deleteInstance(context, rec.id)
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun testWorkspaceTrustSettingsSyncAndExtensionOverrideRules() {
        val id = UUID.randomUUID().toString()
        val vm = HubViewModel()
        vm.openCreateEditor(context)
        vm.onNameChanged("LiveServerTrust")
        assertTrue(vm.editorState.value!!.trustWorkspaceAutomatically)

        // Installing from Browse defaults enabled=true and writes supportUntrustedWorkspaces without version
        vm.onAddSearchResult(
            OpenVsxSearchResult(
                id = "ritwickdey.LiveServer",
                displayName = "Live Server",
                namespace = "ritwickdey",
                name = "LiveServer",
                version = "5.7.10",
                description = "",
                downloadCount = 1000L,
                averageRating = 4.6,
                iconUrl = null,
                downloadUrl = null,
                sizeBytes = 15800000L
            )
        )
        vm.onExtensionSearchQueryChanged("esbenp.prettier-vscode")
        assertTrue(vm.onAddManualExtension())
        vm.onSettingsJsonChanged("""{"editor.fontSize": 18}""")
        assertTrue(vm.saveEditor(context))

        val saved = InstanceStore.loadAll(context).first { it.name == "LiveServerTrust" }
        try {
            assertTrue(saved.trustWorkspaceAutomatically)
            val userSettingsFile = File(InstanceStore.resolvePaths(context, saved).userDataDir, "User/settings.json")
            assertTrue("User/settings.json must be synced on save", userSettingsFile.exists())
            val firstJson = JSONObject(userSettingsFile.readText(Charsets.UTF_8))
            assertEquals(false, firstJson.getBoolean("security.workspace.trust.enabled"))
            assertEquals(18, firstJson.getInt("editor.fontSize"))
            val firstSupport = firstJson.getJSONObject("extensions.supportUntrustedWorkspaces")
            assertTrue(firstSupport.has("ritwickdey.liveserver"))
            assertTrue(firstSupport.has("esbenp.prettier-vscode"))
            assertEquals(true, firstSupport.getJSONObject("ritwickdey.liveserver").getBoolean("supported"))
            assertFalse(
                "supportUntrustedWorkspaces must NOT pin extension version",
                firstSupport.getJSONObject("ritwickdey.liveserver").has("version")
            )

            // Disable prettier, uninstall LiveServer -> verify entry removal and trustWorkspaceAutomatically=false
            vm.openEditEditor(context, saved)
            vm.onToggleExtensionEnabled("esbenp.prettier-vscode", false)
            vm.onRemoveExtension("ritwickdey.LiveServer")
            vm.onTrustWorkspaceAutomaticallyChanged(false)
            assertTrue(vm.saveEditor(context))

            val updated = InstanceStore.findById(context, saved.id)!!
            assertFalse(updated.trustWorkspaceAutomatically)
            val secondJson = JSONObject(userSettingsFile.readText(Charsets.UTF_8))
            assertEquals(true, secondJson.getBoolean("security.workspace.trust.enabled"))
            assertEquals(18, secondJson.getInt("editor.fontSize"))
            assertFalse(
                "supportUntrustedWorkspaces must be removed when no enabled extensions remain",
                secondJson.has("extensions.supportUntrustedWorkspaces")
            )

            // Re-enable prettier -> seedDefaultSettingsIfNeeded also preserves & enforces trust rules
            vm.openEditEditor(context, updated)
            vm.onToggleExtensionEnabled("esbenp.prettier-vscode", true)
            assertTrue(vm.saveEditor(context))
            val reenabled = InstanceStore.findById(context, saved.id)!!
            val paths = InstanceStore.resolvePaths(context, reenabled)
            ServerInstaller.seedDefaultSettingsIfNeeded(
                serverDataDir = paths.serverDataDir,
                userDataDir = paths.userDataDir,
                customSettingsJson = reenabled.settingsJson,
                context = context,
                instance = reenabled
            )
            val seededJson = JSONObject(userSettingsFile.readText(Charsets.UTF_8))
            assertEquals(true, seededJson.getBoolean("security.workspace.trust.enabled"))
            val seededSupport = seededJson.getJSONObject("extensions.supportUntrustedWorkspaces")
            assertEquals(true, seededSupport.getJSONObject("esbenp.prettier-vscode").getBoolean("supported"))
            assertEquals(1, seededSupport.length())
        } finally {
            InstanceStore.deleteInstance(context, id)
            InstanceStore.deleteInstance(context, saved.id)
        }
    }

    @Test
    fun testWebViewConfiguratorTrustSettingsBridgeAndScript() {
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "BridgeTrust",
            trustWorkspaceAutomatically = true,
            extensionsManifest = listOf(
                ManagedExtension(id = "ritwickdey.LiveServer", version = "5.7.10", enabled = true),
                ManagedExtension(id = "disabled.ext", version = "1.0.0", enabled = false)
            )
        )
        val overlay = ServerInstaller.buildTrustSettingsOverlay(rec)
        assertEquals(false, overlay.getBoolean("security.workspace.trust.enabled"))
        val support = overlay.getJSONObject("extensions.supportUntrustedWorkspaces")
        assertTrue(support.has("ritwickdey.liveserver"))
        assertFalse(support.has("disabled.ext"))
        assertFalse(support.getJSONObject("ritwickdey.liveserver").has("version"))

        val script = WebViewConfigurator.buildExtensionEnablementSyncScript(
            bridgeToken = "tokTrust",
            pendingOverrides = emptyMap(),
            initialTrustSettingsJson = overlay.toString()
        )
        assertTrue(script.contains("vscode-web-db"))
        assertTrue(script.contains("vscode-userdata-store"))
        assertTrue(script.contains("/User/settings.json"))
        assertTrue(script.contains("getTrustSettingsJson"))
        assertTrue(script.contains("__vscodiumApplyPendingSettings"))

        val bridge = WebViewConfigurator.ExtensionEnablementBridge(
            bridgeToken = "tokTrust",
            handler = object : WebViewConfigurator.ExtensionEnablementHandler {
                override fun onIdeDisabledExtensionsChanged(disabledBaseIdsLower: Set<String>) {}
                override fun onPendingEnablementSynced() {}
                override fun getTrustSettingsJson(): String = overlay.toString()
            }
        )
        assertEquals("{}", bridge.getTrustSettingsJson("bad"))
        assertEquals(overlay.toString(), bridge.getTrustSettingsJson("tokTrust"))
    }

    @Test
    fun testServerServiceSyncsTrustSettingsBeforeReadyAndOnConfigUpdate() {
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "ServiceTrustTest",
            trustWorkspaceAutomatically = true,
            extensionsManifest = listOf(
                ManagedExtension(id = "ritwickdey.LiveServer", version = "5.7.10", enabled = true)
            )
        )
        InstanceStore.saveInstance(context, rec)
        val controller = Robolectric.buildService(ServerService::class.java).create()
        val service = controller.get()
        try {
            service.startInstance(rec.id, recordOverride = rec) { handle, _ ->
                // Verify settings exist before server finishes booting if invoked via full startup;
                // simulate full pre-spawn sync contract with ServerInstaller directly alongside live handle
                ServerInstaller.syncInstanceSettings(context, rec)
                handle.markReady(44123, "tok")
            }
            val userSettingsFile = File(InstanceStore.resolvePaths(context, rec).userDataDir, "User/settings.json")
            assertTrue(userSettingsFile.exists())
            val jsonBeforeUpdate = JSONObject(userSettingsFile.readText(Charsets.UTF_8))
            assertEquals(false, jsonBeforeUpdate.getBoolean("security.workspace.trust.enabled"))
            assertEquals(
                true,
                jsonBeforeUpdate.getJSONObject("extensions.supportUntrustedWorkspaces")
                    .getJSONObject("ritwickdey.liveserver")
                    .getBoolean("supported")
            )

            // Update instance while running -> syncs User/settings.json cleanly on onInstanceConfigUpdated
            InstanceStore.updateUserFields(
                context = context,
                id = rec.id,
                patch = InstanceStore.UserFieldsPatch(
                    name = rec.name,
                    startFolder = null,
                    settingsJson = null,
                    envVars = emptyMap(),
                    nodeMemoryMb = rec.nodeMemoryMb,
                    preinstalledExtensions = emptyList(),
                    extensionsManifest = emptyList(),
                    deletedExtensionIds = emptyList(),
                    trustWorkspaceAutomatically = false
                )
            )
            service.onInstanceConfigUpdated(rec.id)
            runBlocking { service.awaitPendingReconcile(rec.id) }
            val jsonAfterUpdate = JSONObject(userSettingsFile.readText(Charsets.UTF_8))
            assertEquals(true, jsonAfterUpdate.getBoolean("security.workspace.trust.enabled"))
            assertFalse(jsonAfterUpdate.has("extensions.supportUntrustedWorkspaces"))
        } finally {
            controller.destroy()
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testEnvironmentTrustToggleAndRunningReloadRequiredUi() {
        val rec = InstanceRecord(
            id = UUID.randomUUID().toString(),
            name = "RunningTrustUi",
            extensionsManifest = listOf(
                ManagedExtension(id = "ritwickdey.LiveServer", version = "5.7.10", enabled = true)
            )
        )
        InstanceStore.saveInstance(context, rec)
        try {
            val vm = HubViewModel()
            vm.updateServiceStates(mapOf(rec.id to ServerService.ServerState.Ready(44125, "t")))
            vm.openEditEditor(context, rec)

            ActivityScenario.launch(HubActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        HubTheme(darkTheme = true) {
                            HubRootScreen(
                                viewModel = vm,
                                onOpenInstance = {},
                                onStopInstance = {},
                                onCreateInstance = {},
                                onConfigureInstance = {},
                                onSaveEditor = {},
                                onConfirmDelete = {}
                            )
                        }
                    }
                }
                composeRule.waitForIdle()

                // No reload banner before changes
                composeRule.onNodeWithTag("editor_reload_required_banner").assertDoesNotExist()

                // Switch to Environment tab and toggle Trust workspace automatically off -> Reload required appears
                composeRule.onNodeWithTag("editor_tab_environment").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_trust_workspace_switch").performScrollTo().assertIsOn().performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_trust_workspace_switch").assertIsOff()
                composeRule.onNodeWithTag("editor_reload_required_banner").assertIsDisplayed()
                composeRule.onNodeWithTag("editor_unsaved_spinner").assertIsDisplayed()

                // Open Manage Extensions -> banner is visible there too while running with changes
                composeRule.onNodeWithTag("editor_tab_extensions").performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("editor_manage_extensions_button").performScrollTo().performClick()
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("ext_mgr_reload_required_banner").assertIsDisplayed()
            }
        } finally {
            InstanceStore.deleteInstance(context, rec.id)
        }
    }

    @Test
    fun testTabbedEditorSwipeNavigationAndErrorAutoJumpForNewAndEditInstance() {
        ActivityScenario.launch(HubActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hub_new_fab").performClick()
            composeRule.waitForIdle()

            // Verify initial General tab active and swiping switches tabs cleanly
            composeRule.onNodeWithTag("editor_tab_general").assertIsSelected()
            composeRule.onNodeWithTag("editor_pager").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_environment").assertIsSelected()
            composeRule.onNodeWithTag("editor_settings_input").assertIsDisplayed()

            // Swipe left to Performance, then back right to Environment
            composeRule.onNodeWithTag("editor_pager").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_performance").assertIsSelected()
            composeRule.onNodeWithTag("editor_memory_slider").assertIsDisplayed()

            composeRule.onNodeWithTag("editor_pager").performTouchInput { swipeRight() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_environment").assertIsSelected()

            // Enter invalid JSON in Environment, switch to Extensions tab, click Save -> jumps to Environment error tab
            composeRule.onNodeWithTag("editor_settings_input").performScrollTo().performTextReplacement("{bad json")
            composeRule.onNodeWithTag("editor_tab_general").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_name_input").performScrollTo().performTextReplacement("TabbedOne")
            composeRule.onNodeWithTag("editor_tab_extensions").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_extensions").assertIsSelected()

            composeRule.onNodeWithTag("editor_save_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_environment").assertIsSelected()
            composeRule.onNodeWithTag("editor_settings_input").performScrollTo().assertIsDisplayed()

            // Fix JSON, switch to Performance tab and Save from there
            composeRule.onNodeWithTag("editor_settings_input").performScrollTo().performTextReplacement("{\"editor.tabSize\":4}")
            composeRule.onNodeWithTag("editor_tab_performance").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_memory_preset_low").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_save_button").performClick()
            composeRule.waitForIdle()

            val created = InstanceStore.loadAll(context).first()
            assertEquals("TabbedOne", created.name)
            assertEquals(4, JSONObject(created.settingsJson).getInt("editor.tabSize"))

            // Now open Edit instance -> verify same tabbed layout and swipe/save behavior
            composeRule.onNodeWithTag("hub_overflow_${created.id}").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hub_configure_${created.id}").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText("Edit instance").assertIsDisplayed()
            composeRule.onNodeWithTag("editor_tab_general").assertIsSelected()
            composeRule.onNodeWithTag("editor_current_folder_input").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("editor_pager").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_tab_environment").assertIsSelected()
            composeRule.onNodeWithTag("editor_settings_input").assertTextContains("editor.tabSize", substring = true)
        }
    }
}


