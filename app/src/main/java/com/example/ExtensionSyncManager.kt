package com.example

import android.os.Build
import android.os.FileObserver
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Coordinates file-based extension state sync between an isolated VSCodium instance and the Hub editor.
 *
 * Sync Rules (explicit specification):
 * 1. The editor form's desired list (`preinstalledExtensions`, `inDesiredSet = true`) is the target set
 *    passed to `--install-extension` on the instance's next start.
 * 2. Installed extensions actually present in the instance are discovered from:
 *    a) `<ipcDir>/installed-extensions.json` written atomically by the built-in `vscodium-folder-tracker`
 *       extension whenever VS Code starts or `vscode.extensions.onDidChange` fires; or
 *    b) `<extensionsDir>/extensions.json` (VS Code's extension registry) if the IPC file has not yet
 *       been written.
 * 3. Merging desired + installed preserves desired items in their existing order (marking `isInstalled = true`
 *    when also present in the installed set), and appends any installed-but-not-in-form items with
 *    `isInstalled = true, inDesiredSet = false` so they appear marked as installed without altering
 *    `preinstalledExtensions` on Save.
 * 4. [handleSync] watches `<ipcDir>` via Android [FileObserver] (no polling loop, no WebSocket server) so
 *    install/uninstall changes inside a running VS Code instance update the open editor live as soon as
 *    `installed-extensions.json` is written. Removal from a running instance applies on next start.
 */
object ExtensionSyncManager {
    private const val TAG = "ExtensionSyncManager"
    const val INSTALLED_EXTENSIONS_FILE = "installed-extensions.json"
    private const val VSCODE_EXTENSIONS_REGISTRY_FILE = "extensions.json"

    private val BUNDLED_HELPER_IDS = setOf(
        "vscodium.vscodium-open-folder",
        "vscodium.vscodium-folder-tracker",
        "vscodium-mobile.vscodium-mobile-themes"
    )

    data class InstalledExtensionInfo(
        val id: String,
        val name: String = id,
        val version: String = ""
    )

    fun interface SyncHandle {
        fun stop()
    }

    fun readInstalledExtensions(ipcDir: File, extensionsDir: File): List<InstalledExtensionInfo> {
        val ipcFile = File(ipcDir, INSTALLED_EXTENSIONS_FILE)
        readInstalledFromIpcFile(ipcFile)?.let { return it }

        val registryFile = File(extensionsDir, VSCODE_EXTENSIONS_REGISTRY_FILE)
        return readInstalledFromRegistryFile(registryFile)
    }

    internal fun readInstalledFromIpcFile(file: File): List<InstalledExtensionInfo>? {
        if (!file.exists() || !file.isFile) return null
        return try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            val root = JSONObject(raw)
            val arr = root.optJSONArray("extensions") ?: return null
            parseInstalledArray(arr)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read ${file.name}: ${e.message}")
            null
        }
    }

    internal fun readInstalledFromRegistryFile(file: File): List<InstalledExtensionInfo> {
        if (!file.exists() || !file.isFile) return emptyList()
        return try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return emptyList()
            val arr = JSONArray(raw)
            val out = mutableListOf<InstalledExtensionInfo>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val idObj = entry.optJSONObject("identifier")
                val id = idObj?.optString("id", "")?.trim().orEmpty()
                if (id.isEmpty()) continue
                val lower = id.lowercase()
                if (lower in BUNDLED_HELPER_IDS) continue
                if (!seen.add(lower)) continue
                val version = entry.optString("version", "").trim()
                out.add(InstalledExtensionInfo(id = id, name = id, version = version))
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse ${file.name}: ${e.message}")
            emptyList()
        }
    }

    private fun parseInstalledArray(arr: JSONArray): List<InstalledExtensionInfo> {
        val out = mutableListOf<InstalledExtensionInfo>()
        val seen = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) continue
            val lower = id.lowercase()
            if (lower in BUNDLED_HELPER_IDS) continue
            if (!seen.add(lower)) continue
            val name = obj.optString("name", "").trim().ifEmpty { id }
            val version = obj.optString("version", "").trim()
            out.add(InstalledExtensionInfo(id = id, name = name, version = version))
        }
        return out
    }

    /**
     * Merges the form's current extensions with [installed] extensions according to the sync rules:
     * - Existing desired items (`inDesiredSet = true`) stay in their current order, with `isInstalled`
     *   updated and any missing display name filled from [installed].
     * - Extensions present in [installed] but not in the desired list (and not explicitly dismissed by
     *   the user in the current session via [dismissedInstalledLowerIds]) are appended with
     *   `isInstalled = true, inDesiredSet = false`.
     * - Previously synced installed-only items (`inDesiredSet = false`) that are no longer in [installed]
     *   (uninstalled inside VS Code) are removed.
     */
    fun mergeExtensions(
        current: List<SelectedExtension>,
        installed: List<InstalledExtensionInfo>,
        dismissedInstalledLowerIds: Set<String> = emptySet()
    ): List<SelectedExtension> {
        val installedByBaseLower = linkedMapOf<String, InstalledExtensionInfo>()
        for (item in installed) {
            installedByBaseLower[baseIdLower(item.id)] = item
        }

        val merged = mutableListOf<SelectedExtension>()
        val seenBaseLower = mutableSetOf<String>()

        for (item in current) {
            val key = baseIdLower(item.id)
            val instMatch = installedByBaseLower[key]
            if (!item.inDesiredSet && instMatch == null) {
                // Uninstalled inside VS Code while not part of desired startup list: remove cleanly.
                continue
            }
            if (!seenBaseLower.add(key)) continue
            val updatedName = if (item.name == item.id && instMatch != null && instMatch.name != instMatch.id) {
                instMatch.name
            } else {
                item.name
            }
            merged.add(
                item.copy(
                    name = updatedName,
                    isInstalled = instMatch != null
                )
            )
        }

        for (inst in installed) {
            val key = baseIdLower(inst.id)
            if (key in dismissedInstalledLowerIds) continue
            if (seenBaseLower.add(key)) {
                merged.add(
                    SelectedExtension(
                        id = inst.id,
                        name = inst.name,
                        sizeBytes = null,
                        isInstalled = true,
                        inDesiredSet = false
                    )
                )
            }
        }
        return merged
    }

    internal fun baseIdLower(id: String): String =
        id.trim().substringBefore('@').lowercase()

    /**
     * Event-driven file sync using Android [FileObserver] on [ipcDir] (no polling loop, no WebSocket).
     * Performs an immediate initial read of installed extensions and invokes [onInstalledChanged]
     * whenever `installed-extensions.json` is written or updated by the running VS Code extension host.
     */
    fun handleSync(
        ipcDir: File,
        extensionsDir: File,
        onInstalledChanged: (List<InstalledExtensionInfo>) -> Unit
    ): SyncHandle {
        if (!ipcDir.exists()) {
            try {
                ipcDir.mkdirs()
            } catch (_: Exception) {}
        }

        // Immediate initial read for existing instances when editor opens.
        onInstalledChanged(readInstalledExtensions(ipcDir, extensionsDir))

        val eventMask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        val observer = createObserver(ipcDir, eventMask) { path ->
            if (path == null || path == INSTALLED_EXTENSIONS_FILE) {
                onInstalledChanged(readInstalledExtensions(ipcDir, extensionsDir))
            }
        }
        try {
            observer.startWatching()
        } catch (e: Exception) {
            Log.w(TAG, "FileObserver start failed for ${ipcDir.absolutePath}: ${e.message}")
        }

        return SyncHandle {
            try {
                observer.stopWatching()
            } catch (_: Exception) {}
        }
    }

    private fun createObserver(
        ipcDir: File,
        eventMask: Int,
        onPathEvent: (String?) -> Unit
    ): FileObserver {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(ipcDir, eventMask) {
                override fun onEvent(event: Int, path: String?) {
                    onPathEvent(path)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(ipcDir.absolutePath, eventMask) {
                override fun onEvent(event: Int, path: String?) {
                    onPathEvent(path)
                }
            }
        }
    }
}
