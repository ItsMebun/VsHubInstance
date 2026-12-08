package com.example

import android.os.Build
import android.os.FileObserver
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates file-based extension state sync between an isolated VSCodium instance and the Hub editor.
 *
 * The instance's `--extensions-dir` folder is treated as the single source of truth:
 * every non-hidden subfolder (not marked obsolete in `.obsolete`) with a valid `package.json`
 * is scanned directly for metadata, local icon, local README, and recursive disk usage.
 */
object ExtensionSyncManager {
    private const val TAG = "ExtensionSyncManager"
    const val INSTALLED_EXTENSIONS_FILE = "installed-extensions.json"
    private const val VSCODE_EXTENSIONS_REGISTRY_FILE = "extensions.json"
    private const val VSCODE_OBSOLETE_FILE = ".obsolete"

    val BUNDLED_HELPER_IDS = setOf(
        "vscodium.vscodium-open-folder",
        "vscodium.vscodium-folder-tracker",
        "vscodium-mobile.vscodium-mobile-themes"
    )

    data class InstalledExtensionInfo(
        val id: String,
        val name: String = id,
        val version: String = ""
    )

    data class DiskInstalledExtension(
        val id: String,
        val publisher: String,
        val name: String,
        val displayName: String,
        val version: String,
        val description: String,
        val license: String?,
        val repositoryUrl: String?,
        val sizeBytes: Long,
        val folder: File,
        val localIconFile: File?,
        val localReadmeFile: File?,
        val enabled: Boolean = true,
        val targetPlatform: String? = null,
        val compatibility: ExtensionBinaryCompatibility.ExtensionCompatibilityReport? = null
    )

    fun interface SyncHandle {
        fun stop()
    }

    /**
     * Scans `--extensions-dir` directly by inspecting every extension subfolder's `package.json`,
     * honoring `.obsolete` markers and excluding bundled mobile helper extensions.
     */
    fun scanExtensionsFolder(extensionsDir: File): List<DiskInstalledExtension> {
        if (!extensionsDir.exists() || !extensionsDir.isDirectory) return emptyList()
        val obsoleteFolders = readObsoleteSet(File(extensionsDir, VSCODE_OBSOLETE_FILE))
        val registryPlatforms = readRegistryTargetPlatforms(File(extensionsDir, VSCODE_EXTENSIONS_REGISTRY_FILE))
        val children = extensionsDir.listFiles() ?: return emptyList()

        val bestByIdLower = linkedMapOf<String, DiskInstalledExtension>()
        for (child in children) {
            if (!child.isDirectory) continue
            val folderName = child.name
            if (folderName.startsWith(".")) continue
            if (folderName in obsoleteFolders) continue

            val pkgFile = File(child, "package.json")
            if (!pkgFile.exists() || !pkgFile.isFile) continue

            val scanned = parseExtensionDirectory(child, pkgFile, registryPlatforms) ?: continue
            val key = baseIdLower(scanned.id)
            if (key in BUNDLED_HELPER_IDS) continue

            val existing = bestByIdLower[key]
            if (existing == null || OpenVsxClient.compareVersions(scanned.version, existing.version) > 0) {
                bestByIdLower[key] = scanned
            }
        }
        return bestByIdLower.values.sortedBy { it.displayName.lowercase() }
    }

    internal fun readRegistryTargetPlatforms(registryFile: File): Map<String, String> {
        if (!registryFile.exists() || !registryFile.isFile) return emptyMap()
        return try {
            val raw = registryFile.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return emptyMap()
            val arr = JSONArray(raw)
            val out = mutableMapOf<String, String>()
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val id = entry.optJSONObject("identifier")?.optString("id", "")?.trim().orEmpty()
                if (id.isEmpty()) continue
                val meta = entry.optJSONObject("metadata")
                val tp = OpenVsxClient.normalizeTargetPlatform(meta?.optString("targetPlatform", ""))
                if (tp != null) {
                    out[baseIdLower(id)] = tp
                }
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun parseExtensionDirectory(
        dir: File,
        pkgFile: File,
        registryPlatforms: Map<String, String>
    ): DiskInstalledExtension? {
        return try {
            val raw = pkgFile.readText(Charsets.UTF_8)
            val pkg = JSONObject(raw)
            if (pkg.optBoolean("isBuiltin", false)) return null
            val publisher = pkg.optString("publisher", "").trim()
            val name = pkg.optString("name", "").trim()
            if (publisher.isEmpty() || name.isEmpty()) return null
            val id = "$publisher.$name"

            val nlsMap = readPackageNls(dir)
            val rawDisplayName = pkg.optString("displayName", "").trim()
            val resolvedDisplayName = resolveNlsValue(rawDisplayName, nlsMap)
                .ifBlank { name }
            val version = pkg.optString("version", "").trim()
            val rawDescription = pkg.optString("description", "").trim()
            val description = resolveNlsValue(rawDescription, nlsMap)

            val license = when (val rawLicense = pkg.opt("license")) {
                is String -> rawLicense.trim().takeIf { it.isNotEmpty() }
                is JSONObject -> rawLicense.optString("type", "").trim().takeIf { it.isNotEmpty() }
                else -> null
            }
            val repositoryUrl = OpenVsxClient.extractRepositoryUrl(pkg.opt("repository"))
                ?: pkg.optString("homepage", "").trim()
                    .takeIf { it.startsWith("http://") || it.startsWith("https://") }

            val iconRelPath = pkg.optString("icon", "").trim().takeIf { it.isNotEmpty() }
            val localIconFile = iconRelPath?.let { rel ->
                resolveSafeChildFile(dir, rel)
            }
            val localReadmeFile = findLocalReadmeFile(dir)
            val sizeBytes = calculateDirectorySizeBytes(dir)
            val recordedTargetPlatform = registryPlatforms[baseIdLower(id)]
            val compatReport = ExtensionBinaryCompatibility.scanExtensionDirectory(
                extensionDir = dir,
                extensionId = id,
                version = version,
                recordedTargetPlatform = recordedTargetPlatform
            )

            DiskInstalledExtension(
                id = id,
                publisher = publisher,
                name = name,
                displayName = resolvedDisplayName,
                version = version,
                description = description,
                license = license,
                repositoryUrl = repositoryUrl,
                sizeBytes = sizeBytes,
                folder = dir,
                localIconFile = localIconFile,
                localReadmeFile = localReadmeFile,
                enabled = true,
                targetPlatform = recordedTargetPlatform,
                compatibility = compatReport
            )
        } catch (e: Exception) {
            Log.w(TAG, "Skipping unreadable extension dir ${dir.name}: ${e.message}")
            null
        }
    }

    private fun readPackageNls(dir: File): JSONObject? {
        val nlsFile = File(dir, "package.nls.json")
        if (!nlsFile.exists() || !nlsFile.isFile) return null
        return try {
            JSONObject(nlsFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveNlsValue(raw: String, nls: JSONObject?): String {
        if (raw.length >= 3 && raw.startsWith("%") && raw.endsWith("%") && nls != null) {
            val key = raw.substring(1, raw.length - 1)
            val resolved = nls.optString(key, "").trim()
            if (resolved.isNotEmpty()) return resolved
        }
        return raw
    }

    private fun resolveSafeChildFile(rootDir: File, relativePath: String): File? {
        return try {
            val clean = relativePath.trimStart('/', '\\')
            val rootCanonical = rootDir.canonicalPath
            val candidate = File(rootDir, clean).canonicalFile
            val prefix = if (rootCanonical.endsWith(File.separator)) rootCanonical else rootCanonical + File.separator
            if (candidate.path.startsWith(prefix) && candidate.exists() && candidate.isFile) {
                candidate
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findLocalReadmeFile(dir: File): File? {
        val candidates = listOf("README.md", "readme.md", "Readme.md", "README.MD", "README.txt", "readme.txt")
        for (name in candidates) {
            val f = File(dir, name)
            if (f.exists() && f.isFile) return f
        }
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals("README.md", ignoreCase = true)
        }
    }

    fun calculateDirectorySizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val files = current.listFiles() ?: continue
            for (child in files) {
                try {
                    if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                    if (child.isDirectory) {
                        stack.addLast(child)
                    } else if (child.isFile) {
                        total += child.length()
                    }
                } catch (_: Exception) {
                    if (child.isFile) total += child.length()
                }
            }
        }
        return total
    }

    internal fun readObsoleteSet(obsoleteFile: File): Set<String> {
        if (!obsoleteFile.exists() || !obsoleteFile.isFile) return emptySet()
        return try {
            val obj = JSONObject(obsoleteFile.readText(Charsets.UTF_8))
            val out = mutableSetOf<String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (obj.optBoolean(key, false)) {
                    out.add(key)
                }
            }
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    @JvmOverloads
    fun readInstalledExtensions(
        ipcDir: File,
        extensionsDir: File,
        preScannedDisk: List<DiskInstalledExtension>? = null
    ): List<InstalledExtensionInfo> {
        val fromDisk = (preScannedDisk ?: scanExtensionsFolder(extensionsDir)).map {
            InstalledExtensionInfo(id = it.id, name = it.displayName, version = it.version)
        }
        val ipcList = readInstalledFromIpcFile(File(ipcDir, INSTALLED_EXTENSIONS_FILE)).orEmpty()
        val registryList = readInstalledFromRegistryFile(File(extensionsDir, VSCODE_EXTENSIONS_REGISTRY_FILE))

        // Prefer real disk scan first, enriched with IPC display names if disk had plain ID.
        if (fromDisk.isNotEmpty()) {
            val ipcByLower = ipcList.associateBy { baseIdLower(it.id) }
            return fromDisk.map { disk ->
                val ipc = ipcByLower[baseIdLower(disk.id)]
                if (ipc != null && disk.name == disk.id && ipc.name != ipc.id) {
                    disk.copy(name = ipc.name)
                } else {
                    disk
                }
            }
        }
        if (ipcList.isNotEmpty()) return ipcList
        return registryList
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
                continue
            }
            if (!seenBaseLower.add(key)) continue
            val updatedName = if (item.name == item.id && instMatch != null && instMatch.name != instMatch.id) {
                instMatch.name
            } else {
                item.name
            }
            val updatedVersion = if (item.version.isBlank() && instMatch != null && instMatch.version.isNotBlank()) {
                instMatch.version
            } else {
                item.version
            }
            merged.add(
                item.copy(
                    name = updatedName,
                    version = updatedVersion,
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
                        inDesiredSet = false,
                        version = inst.version,
                        enabled = true
                    )
                )
            }
        }
        return merged
    }

    internal fun baseIdLower(id: String): String =
        id.trim().substringBefore('@').lowercase()

    fun handleSync(
        ipcDir: File,
        extensionsDir: File,
        onInstalledChanged: (List<InstalledExtensionInfo>) -> Unit
    ): SyncHandle {
        val observerHandle = watchDirectories(
            ipcDir = ipcDir,
            extensionsDir = extensionsDir
        ) {
            onInstalledChanged(readInstalledExtensions(ipcDir, extensionsDir))
        }
        onInstalledChanged(readInstalledExtensions(ipcDir, extensionsDir))
        return observerHandle
    }

    /**
     * Watches both `--extensions-dir` (disk truth) and `ipcDir` (live VS Code host reports)
     * so changes inside VSCodium or directly in the extensions directory trigger [onChanged].
     */
    fun watchDirectories(
        ipcDir: File,
        extensionsDir: File,
        onChanged: () -> Unit
    ): SyncHandle {
        if (!ipcDir.exists()) {
            try { ipcDir.mkdirs() } catch (_: Exception) {}
        }
        if (!extensionsDir.exists()) {
            try { extensionsDir.mkdirs() } catch (_: Exception) {}
        }

        val stopped = AtomicBoolean(false)
        val ipcMask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        val extMask = FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.CLOSE_WRITE

        val ipcObserver = createObserver(ipcDir, ipcMask) { path ->
            if (!stopped.get() && (path == null || path == INSTALLED_EXTENSIONS_FILE)) {
                onChanged()
            }
        }
        val extObserver = createObserver(extensionsDir, extMask) { path ->
            if (!stopped.get() && (path == null || !path.startsWith(".") || path == VSCODE_OBSOLETE_FILE)) {
                onChanged()
            }
        }

        try {
            ipcObserver.startWatching()
        } catch (e: Exception) {
            Log.w(TAG, "FileObserver start failed for ${ipcDir.absolutePath}: ${e.message}")
        }
        try {
            extObserver.startWatching()
        } catch (e: Exception) {
            Log.w(TAG, "FileObserver start failed for ${extensionsDir.absolutePath}: ${e.message}")
        }

        return SyncHandle {
            if (stopped.compareAndSet(false, true)) {
                try { ipcObserver.stopWatching() } catch (_: Exception) {}
                try { extObserver.stopWatching() } catch (_: Exception) {}
            }
        }
    }

    private fun createObserver(
        dir: File,
        eventMask: Int,
        onPathEvent: (String?) -> Unit
    ): FileObserver {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, eventMask) {
                override fun onEvent(event: Int, path: String?) {
                    onPathEvent(path)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, eventMask) {
                override fun onEvent(event: Int, path: String?) {
                    onPathEvent(path)
                }
            }
        }
    }
}
