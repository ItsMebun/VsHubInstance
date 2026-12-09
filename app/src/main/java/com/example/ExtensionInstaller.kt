package com.example

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Installs, removes, and reconciles `.vsix` extensions directly into an instance's `--extensions-dir`
 * BEFORE the VSCodium server spawns, updating both the folder tree and `extensions.json`.
 */
object ExtensionInstaller {
    private const val TAG = "ExtensionInstaller"
    private const val BUFFER_SIZE = 32 * 1024
    private const val REGISTRY_FILE = "extensions.json"
    private const val OBSOLETE_FILE = ".obsolete"
    private const val MAX_RECURSIVE_DEPENDENCIES = 32

    enum class ReconcileDecision {
        RETRY,
        SKIP,
        CANCEL
    }

    sealed class ReconcileResult {
        data class Success(val updatedRecord: InstanceRecord) : ReconcileResult()
        data object Cancelled : ReconcileResult()
    }

    data class InstalledVsixResult(
        val id: String,
        val version: String,
        val folder: File,
        val sizeBytes: Long,
        val targetPlatform: String,
        val compatibility: ExtensionBinaryCompatibility.ExtensionCompatibilityReport
    )

    /**
     * Reconciles [instance]'s desired [ManagedExtension] manifest against [extensionsDir]:
     * 1. Removes explicitly deleted extensions (`deletedExtensionIds`) from disk.
     * 2. Imports extensions installed inside the IDE directly on disk into the manifest.
     * 3. Downloads and installs any missing or updated extensions with byte-level progress.
     * 4. Persists the synchronized manifest back to [InstanceStore] (if [persistToStore] is true).
     */
    suspend fun reconcile(
        context: Context,
        instance: InstanceRecord,
        extensionsDir: File,
        tmpDir: File,
        openVsxClient: OpenVsxClient = OpenVsxClient(),
        persistToStore: Boolean = true,
        onStage: (stageLabel: String, progressFraction: Float?, detail: String) -> Unit = { _, _, _ -> },
        onFailurePrompt: suspend (
            extensionId: String,
            extensionName: String,
            message: String,
            isOffline: Boolean,
            isRateLimited: Boolean
        ) -> ReconcileDecision = { _, _, _, _, _ -> ReconcileDecision.SKIP }
    ): ReconcileResult {
        extensionsDir.mkdirs()
        tmpDir.mkdirs()
        onStage("Preparing instance", null, "")

        // Step 1: Delete explicitly removed extensions & clean obsolete dirs
        for (delId in instance.deletedExtensionIds) {
            removeExtensionFromDisk(extensionsDir, delId)
        }
        cleanupObsoleteFolders(extensionsDir)

        val deletedLowerSet = instance.deletedExtensionIds
            .map { ExtensionSyncManager.baseIdLower(it) }
            .toSet()

        // Step 2: Scan disk as source of truth
        var onDisk = ExtensionSyncManager.scanExtensionsFolder(extensionsDir)
        val diskByLower = onDisk.associateBy { ExtensionSyncManager.baseIdLower(it.id) }.toMutableMap()

        // Step 3: Build working manifest, preserving existing entries and auto-importing IDE-installed ones
        val workingManifest = mutableListOf<ManagedExtension>()
        val seenLower = mutableSetOf<String>()
        for (entry in instance.effectiveManifest()) {
            val key = entry.baseIdLower()
            if (key in deletedLowerSet) continue
            if (!seenLower.add(key)) continue
            val diskMatch = diskByLower[key]
            if (diskMatch != null) {
                workingManifest.add(
                    entry.copy(
                        name = if (entry.name == entry.id && diskMatch.displayName.isNotBlank()) diskMatch.displayName else entry.name,
                        version = entry.version.ifBlank { diskMatch.version },
                        sizeBytes = diskMatch.sizeBytes,
                        targetPlatform = entry.targetPlatform ?: diskMatch.targetPlatform
                    )
                )
            } else {
                workingManifest.add(entry)
            }
        }
        for (diskExt in onDisk) {
            val key = ExtensionSyncManager.baseIdLower(diskExt.id)
            if (key in deletedLowerSet) continue
            if (seenLower.add(key)) {
                workingManifest.add(
                    ManagedExtension(
                        id = diskExt.id,
                        version = diskExt.version,
                        enabled = true,
                        name = diskExt.displayName,
                        sizeBytes = diskExt.sizeBytes,
                        targetPlatform = diskExt.targetPlatform
                    )
                )
            }
        }

        // Step 4: Determine missing, version-mismatched, explicitly forced, or auto-migrating extensions
        val workingPending = instance.pendingEnablementOverrides
            .mapKeys { it.key.trim().substringBefore('@').lowercase() }
            .filterKeys { it.isNotEmpty() }
            .toMutableMap()

        data class InstallTask(
            val manifestIndex: Int,
            val isAutoMigration: Boolean,
            val preResolvedMeta: OpenVsxSearchResult? = null,
            val isAutoDependency: Boolean = false
        )

        val installTasks = mutableListOf<InstallTask>()
        var autoDepAddedCount = 0

        fun enqueueDeclaredDependencies(rawDepIds: Iterable<String>) {
            for (rawDep in rawDepIds) {
                if (autoDepAddedCount >= MAX_RECURSIVE_DEPENDENCIES) return
                val baseDep = rawDep.trim().substringBefore('@').trim()
                if (!OpenVsxClient.isValidExtensionId(baseDep)) continue
                val depLower = baseDep.lowercase()
                if (depLower.startsWith("vscode.")) continue
                if (depLower in deletedLowerSet) continue
                if (depLower in ExtensionSyncManager.BUNDLED_HELPER_IDS) continue
                if (!seenLower.add(depLower)) continue
                val newIdx = workingManifest.size
                workingManifest.add(
                    ManagedExtension(
                        id = baseDep,
                        name = baseDep,
                        enabled = true
                    )
                )
                workingPending[depLower] = true
                autoDepAddedCount++
                if (diskByLower[depLower] == null) {
                    installTasks.add(InstallTask(newIdx, isAutoMigration = false, isAutoDependency = true))
                }
            }
        }

        for (idx in workingManifest.indices) {
            val item = workingManifest[idx]
            val key = item.baseIdLower()
            val diskMatch = diskByLower[key]
            when {
                diskMatch == null -> installTasks.add(InstallTask(idx, isAutoMigration = false))
                item.forceReinstall -> installTasks.add(InstallTask(idx, isAutoMigration = false))
                item.version.isNotBlank() &&
                    !diskMatch.version.equals(item.version, ignoreCase = true) ->
                    installTasks.add(InstallTask(idx, isAutoMigration = false))
                shouldProbeCompatibleMigration(diskMatch) -> {
                    val baseId = item.id.trim().substringBefore('@')
                    val ns = baseId.substringBefore('.')
                    val extName = baseId.substringAfter('.', "")
                    if (ns.isNotBlank() && extName.isNotBlank()) {
                        val compatMeta = openVsxClient
                            .fetchDetail(ns, extName, version = null, allowUnsupportedFallback = false)
                            .getOrNull()
                        val metaTp = OpenVsxClient.normalizeTargetPlatform(compatMeta?.targetPlatform)
                        val diskTp = OpenVsxClient.normalizeTargetPlatform(diskMatch.targetPlatform)
                        val isNewerOrDifferentPlatform = compatMeta != null &&
                            !compatMeta.downloadUrl.isNullOrBlank() &&
                            OpenVsxClient.isSupportedTargetPlatform(metaTp) &&
                            (diskTp != metaTp || !diskMatch.version.equals(compatMeta.version, ignoreCase = true))
                        if (isNewerOrDifferentPlatform) {
                            installTasks.add(
                                InstallTask(
                                    manifestIndex = idx,
                                    isAutoMigration = true,
                                    preResolvedMeta = compatMeta
                                )
                            )
                        }
                    }
                }
            }
        }

        // Also seed missing extensionDependencies / extensionPack declared by already-installed enabled extensions
        for (diskExt in onDisk) {
            val diskKey = ExtensionSyncManager.baseIdLower(diskExt.id)
            val enabledOverride = workingPending[diskKey]
            val manifestEntry = workingManifest.firstOrNull { it.baseIdLower() == diskKey }
            val isEnabled = enabledOverride ?: (manifestEntry?.enabled ?: diskExt.enabled)
            if (isEnabled) {
                enqueueDeclaredDependencies(readDeclaredExtensionDependencies(diskExt.folder))
            }
        }

        var cursor = 0
        while (cursor < installTasks.size) {
            val task = installTasks[cursor]
            val totalToInstall = installTasks.size
            val manifestIdx = task.manifestIndex
            val ext = workingManifest[manifestIdx]
            val ordinal = cursor + 1
            cursor++
            var displayName = ext.name.ifBlank { ext.id }
            var doneOrSkipped = false

            while (!doneOrSkipped) {
                val stageTitle = if (task.isAutoMigration) {
                    "Migrating compatible build $ordinal/$totalToInstall ($displayName)"
                } else {
                    "Installing extensions $ordinal/$totalToInstall ($displayName)"
                }
                onStage(stageTitle, 0f, "Fetching metadata...")
                try {
                    val baseId = ext.id.trim().substringBefore('@')
                    val ns = baseId.substringBefore('.')
                    val name = baseId.substringAfter('.', "")
                    if (ns.isBlank() || name.isBlank()) {
                        throw OpenVsxException("Invalid extension ID: ${ext.id}")
                    }
                    val targetVersion = if (task.isAutoMigration) null else ext.version.trim().ifBlank { null }
                    val meta = task.preResolvedMeta ?: openVsxClient.fetchDetail(
                        namespace = ns,
                        name = name,
                        version = targetVersion,
                        allowUnsupportedFallback = !ext.forceReinstall && !task.isAutoMigration
                    ).getOrThrow()
                        ?: throw OpenVsxException("Extension ${ext.id} was not found on Open VSX.")
                    if (meta.displayName.isNotBlank()) {
                        displayName = meta.displayName
                    }
                    val downloadUrl = meta.downloadUrl?.takeIf { it.isNotBlank() }
                        ?: throw OpenVsxException("No VSIX download URL provided for $displayName.")

                    val vsixFile = File(tmpDir, "${baseId.lowercase()}-${System.nanoTime()}.vsix")
                    try {
                        val expectedTotal = meta.sizeBytes ?: -1L
                        val downloadResult = openVsxClient.downloadVsix(downloadUrl, vsixFile) { downloaded, total ->
                            val denom = if (total > 0L) total else expectedTotal
                            val fraction = if (denom > 0L) {
                                (downloaded.toFloat() / denom.toFloat()).coerceIn(0f, 1f)
                            } else {
                                null
                            }
                            val detailText = if (denom > 0L) {
                                "${OpenVsxClient.formatSize(downloaded)} / ${OpenVsxClient.formatSize(denom)}"
                            } else {
                                OpenVsxClient.formatSize(downloaded)
                            }
                            onStage(stageTitle, fraction, detailText)
                        }
                        downloadResult.getOrThrow()

                        onStage(stageTitle, 1f, "Unpacking...")
                        val installed = installVsixFromFile(
                            vsixFile = vsixFile,
                            extensionsDir = extensionsDir,
                            fallbackId = baseId,
                            fallbackVersion = meta.version,
                            targetPlatform = meta.targetPlatform
                        )
                        workingManifest[manifestIdx] = ext.copy(
                            id = installed.id,
                            version = installed.version,
                            name = meta.displayName.ifBlank { displayName },
                            sizeBytes = installed.sizeBytes,
                            downloadUrl = meta.downloadUrl,
                            iconUrl = meta.iconUrl ?: ext.iconUrl,
                            targetPlatform = installed.targetPlatform,
                            forceReinstall = false
                        )
                        val installedKey = ExtensionSyncManager.baseIdLower(installed.id)
                        if (installedKey.isNotEmpty() && !workingPending.containsKey(installedKey)) {
                            workingPending[installedKey] = ext.enabled
                        }
                        if (ext.enabled) {
                            val pkgDeps = readDeclaredExtensionDependencies(installed.folder)
                            enqueueDeclaredDependencies(meta.dependencies + meta.bundledExtensions + pkgDeps)
                        }
                        doneOrSkipped = true
                    } finally {
                        if (vsixFile.exists()) vsixFile.delete()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (task.isAutoMigration || task.isAutoDependency) {
                        Log.w(TAG, "Skipping auto-resolved dependency/migration for ${ext.id}: ${e.message}")
                        if (task.isAutoDependency) {
                            workingManifest[manifestIdx] = ext.copy(forceReinstall = false)
                        }
                        doneOrSkipped = true
                    } else {
                        val ovxEx = e as? OpenVsxException
                        val message = e.message ?: "Failed to install ${ext.id}"
                        Log.w(TAG, "Extension reconcile failure for ${ext.id}: $message", e)
                        when (
                            onFailurePrompt(
                                ext.id,
                                displayName,
                                message,
                                ovxEx?.isOffline == true,
                                ovxEx?.isRateLimited == true
                            )
                        ) {
                            ReconcileDecision.RETRY -> Unit
                            ReconcileDecision.SKIP -> {
                                workingManifest[manifestIdx] = ext.copy(forceReinstall = false)
                                doneOrSkipped = true
                            }
                            ReconcileDecision.CANCEL -> return ReconcileResult.Cancelled
                        }
                    }
                }
            }
        }

        // Repair any legacy "undefined" / missing targetPlatform entries in extensions.json without re-downloading
        repairRegistryTargetPlatforms(extensionsDir, diskByLower.values)

        // Refresh disk sizes & compat reports after installs
        onDisk = ExtensionSyncManager.scanExtensionsFolder(extensionsDir)
        val refreshedByLower = onDisk.associateBy { ExtensionSyncManager.baseIdLower(it.id) }
        val finalManifest = workingManifest.map { item ->
            val d = refreshedByLower[item.baseIdLower()]
            if (d != null) {
                item.copy(
                    version = item.version.ifBlank { d.version },
                    sizeBytes = d.sizeBytes,
                    targetPlatform = d.targetPlatform ?: item.targetPlatform,
                    forceReinstall = false
                )
            } else {
                item.copy(forceReinstall = false)
            }
        }

        // Filter out auto-added dependency stubs that were never actually installed on disk
        val cleanedFinalManifest = finalManifest.filter { item ->
            refreshedByLower[item.baseIdLower()] != null ||
                instance.effectiveManifest().any { it.baseIdLower() == item.baseIdLower() }
        }

        val updatedRecord = if (persistToStore) {
            InstanceStore.updateExtensionState(
                context = context,
                id = instance.id,
                manifest = cleanedFinalManifest,
                deletedExtensionIds = emptyList(),
                pendingEnablementOverrides = workingPending
            ) ?: instance.copy(
                extensionsManifest = cleanedFinalManifest,
                deletedExtensionIds = emptyList(),
                pendingEnablementOverrides = workingPending
            )
        } else {
            instance.copy(
                extensionsManifest = cleanedFinalManifest,
                deletedExtensionIds = emptyList(),
                pendingEnablementOverrides = workingPending
            )
        }

        onStage("Starting VSCodium", null, "")
        return ReconcileResult.Success(updatedRecord)
    }

    internal fun readDeclaredExtensionDependencies(extensionDir: File): List<String> {
        val pkgFile = File(extensionDir, "package.json")
        if (!pkgFile.exists() || !pkgFile.isFile) return emptyList()
        return try {
            val obj = JSONObject(pkgFile.readText(Charsets.UTF_8))
            val out = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (field in listOf("extensionDependencies", "extensionPack")) {
                val arr = obj.optJSONArray(field) ?: continue
                for (i in 0 until arr.length()) {
                    val depId = arr.optString(i, "").trim().substringBefore('@').trim()
                    if (OpenVsxClient.isValidExtensionId(depId) && seen.add(depId.lowercase())) {
                        out.add(depId)
                    }
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun shouldProbeCompatibleMigration(diskExt: ExtensionSyncManager.DiskInstalledExtension): Boolean {
        if (diskExt.compatibility?.hasUnsupportedNativeBinary == true) return true
        if (OpenVsxClient.isUnsupportedTargetPlatform(diskExt.targetPlatform)) return true
        return false
    }

    private fun repairRegistryTargetPlatforms(
        extensionsDir: File,
        diskExtensions: Collection<ExtensionSyncManager.DiskInstalledExtension>
    ) {
        val registryFile = File(extensionsDir, REGISTRY_FILE)
        if (!registryFile.exists() || !registryFile.isFile) return
        try {
            val arr = JSONArray(registryFile.readText(Charsets.UTF_8))
            val byLower = diskExtensions.associateBy { ExtensionSyncManager.baseIdLower(it.id) }
            var changed = false
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val id = entry.optJSONObject("identifier")?.optString("id", "")?.trim().orEmpty()
                if (id.isEmpty()) continue
                val meta = entry.optJSONObject("metadata") ?: JSONObject().also {
                    entry.put("metadata", it)
                    changed = true
                }
                val rawTp = meta.optString("targetPlatform", "")
                val normalizedTp = OpenVsxClient.normalizeTargetPlatform(rawTp)
                if (normalizedTp == null) {
                    val diskMatch = byLower[ExtensionSyncManager.baseIdLower(id)]
                    val inferred = inferTargetPlatformFromCompatibility(
                        explicitTargetPlatform = null,
                        report = diskMatch?.compatibility
                    )
                    meta.put("targetPlatform", inferred)
                    changed = true
                }
            }
            if (changed) {
                writeTextAtomic(registryFile, arr.toString())
            }
        } catch (_: Exception) {}
    }

    @JvmOverloads
    fun installVsixFromFile(
        vsixFile: File,
        extensionsDir: File,
        fallbackId: String? = null,
        fallbackVersion: String? = null,
        targetPlatform: String? = null
    ): InstalledVsixResult {
        extensionsDir.mkdirs()
        val stagingDir = File(extensionsDir, ".staging-${UUID.randomUUID()}")
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        try {
            val canonicalStaging = stagingDir.canonicalPath
            val expectedPrefix = if (canonicalStaging.endsWith(File.separator)) canonicalStaging else canonicalStaging + File.separator
            var extractedAny = false

            ZipInputStream(FileInputStream(vsixFile).buffered()).use { zipIn ->
                var entry = zipIn.nextEntry
                while (entry != null) {
                    val rawName = entry.name.replace('\\', '/')
                    if (rawName.startsWith("extension/", ignoreCase = true) || rawName.equals("extension", ignoreCase = true)) {
                        val rel = rawName.removePrefix("extension/").removePrefix("extension").trimStart('/')
                        if (rel.isNotEmpty()) {
                            val outFile = File(stagingDir, rel)
                            val canonicalOut = outFile.canonicalPath
                            if (!canonicalOut.startsWith(expectedPrefix)) {
                                throw SecurityException("Illegal VSIX zip entry path: ${entry.name}")
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { out ->
                                    val buf = ByteArray(BUFFER_SIZE)
                                    var read: Int
                                    while (zipIn.read(buf).also { read = it } != -1) {
                                        out.write(buf, 0, read)
                                    }
                                    out.fd.sync()
                                }
                                extractedAny = true
                            }
                        }
                    }
                    zipIn.closeEntry()
                    entry = zipIn.nextEntry
                }
            }

            if (!extractedAny) {
                throw IllegalStateException("Archive ${vsixFile.name} did not contain an extension/ payload.")
            }

            val pkgFile = File(stagingDir, "package.json")
            val pkg = if (pkgFile.exists()) JSONObject(pkgFile.readText(Charsets.UTF_8)) else JSONObject()
            val publisher = pkg.optString("publisher", "").trim()
            val pkgName = pkg.optString("name", "").trim()
            val id = if (publisher.isNotEmpty() && pkgName.isNotEmpty()) {
                "$publisher.$pkgName"
            } else {
                fallbackId?.substringBefore('@')?.trim().orEmpty()
                    .ifEmpty { throw IllegalStateException("Missing extension publisher/name in package.json") }
            }
            val version = pkg.optString("version", "").trim()
                .ifEmpty { fallbackVersion?.trim().orEmpty() }
                .ifEmpty { "0.0.0" }

            val safeFolderName = sanitizeFolderName("${id.lowercase()}-$version")
            val targetDir = File(extensionsDir, safeFolderName)

            // Remove existing folders for the same extension ID (upgrades or reinstalls)
            val baseLower = id.lowercase()
            extensionsDir.listFiles()?.forEach { child ->
                if (!child.isDirectory || child.name.startsWith(".")) return@forEach
                if (child == targetDir) return@forEach
                val childPkg = File(child, "package.json")
                val childMatches = if (childPkg.exists()) {
                    try {
                        val obj = JSONObject(childPkg.readText(Charsets.UTF_8))
                        val cid = "${obj.optString("publisher", "").trim()}.${obj.optString("name", "").trim()}".lowercase()
                        cid == baseLower
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    child.name.lowercase().startsWith("$baseLower-")
                }
                if (childMatches) {
                    child.deleteRecursively()
                }
            }

            if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }
            if (!stagingDir.renameTo(targetDir)) {
                stagingDir.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            clearObsoleteEntry(File(extensionsDir, OBSOLETE_FILE), safeFolderName)
            ServerInstaller.ensureExtensionsExecutable(extensionsDir)

            val initialCompat = ExtensionBinaryCompatibility.scanExtensionDirectory(
                extensionDir = targetDir,
                extensionId = id,
                version = version,
                recordedTargetPlatform = OpenVsxClient.normalizeTargetPlatform(targetPlatform),
                bypassCache = true
            )
            val resolvedPlatform = inferTargetPlatformFromCompatibility(
                explicitTargetPlatform = targetPlatform,
                report = initialCompat
            )
            val finalCompat = if (resolvedPlatform != initialCompat.recordedTargetPlatform) {
                ExtensionBinaryCompatibility.scanExtensionDirectory(
                    extensionDir = targetDir,
                    extensionId = id,
                    version = version,
                    recordedTargetPlatform = resolvedPlatform,
                    bypassCache = true
                )
            } else {
                initialCompat
            }

            upsertExtensionsRegistryEntry(
                extensionsDir = extensionsDir,
                id = id,
                version = version,
                folder = targetDir,
                targetPlatform = resolvedPlatform
            )

            val diskSize = ExtensionSyncManager.calculateDirectorySizeBytes(targetDir)
            return InstalledVsixResult(
                id = id,
                version = version,
                folder = targetDir,
                sizeBytes = diskSize,
                targetPlatform = resolvedPlatform,
                compatibility = finalCompat
            )
        } finally {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    internal fun inferTargetPlatformFromCompatibility(
        explicitTargetPlatform: String?,
        report: ExtensionBinaryCompatibility.ExtensionCompatibilityReport?
    ): String {
        val normalizedExplicit = OpenVsxClient.normalizeTargetPlatform(explicitTargetPlatform)
        if (normalizedExplicit != null) return normalizedExplicit
        if (report != null) {
            val issue = report.primaryIssue
            if (issue != null) {
                return when {
                    issue.libc == ExtensionBinaryCompatibility.LibcType.MUSL && issue.arch == "aarch64" -> "alpine-arm64"
                    issue.libc == ExtensionBinaryCompatibility.LibcType.MUSL && issue.arch == "x86_64" -> "alpine-x64"
                    issue.kind == ExtensionBinaryCompatibility.BinaryKind.WINDOWS_PE && issue.arch == "x86_64" -> "win32-x64"
                    issue.kind == ExtensionBinaryCompatibility.BinaryKind.WINDOWS_PE && issue.arch == "aarch64" -> "win32-arm64"
                    issue.kind == ExtensionBinaryCompatibility.BinaryKind.MACHO && issue.arch.contains("arm64") -> "darwin-arm64"
                    issue.kind == ExtensionBinaryCompatibility.BinaryKind.MACHO -> "darwin-x64"
                    issue.arch == "x86_64" -> "linux-x64"
                    issue.arch == "arm32" -> "linux-armhf"
                    else -> OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
                }
            }
            if (report.hasSupportedGlibcBinary) {
                return OpenVsxClient.TARGET_PLATFORM_LINUX_ARM64
            }
        }
        return OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
    }

    fun removeExtensionFromDisk(extensionsDir: File, extensionId: String): Boolean {
        if (!extensionsDir.exists() || !extensionsDir.isDirectory) return false
        val baseLower = ExtensionSyncManager.baseIdLower(extensionId)
        if (baseLower in ExtensionSyncManager.BUNDLED_HELPER_IDS) return false

        var removedAny = false
        val obsoleteToAdd = mutableListOf<String>()
        extensionsDir.listFiles()?.forEach { child ->
            if (!child.isDirectory || child.name.startsWith(".")) return@forEach
            val childPkg = File(child, "package.json")
            val matches = if (childPkg.exists()) {
                try {
                    val obj = JSONObject(childPkg.readText(Charsets.UTF_8))
                    val cid = "${obj.optString("publisher", "").trim()}.${obj.optString("name", "").trim()}".lowercase()
                    cid == baseLower
                } catch (_: Exception) {
                    child.name.lowercase().startsWith("$baseLower-")
                }
            } else {
                child.name.lowercase().startsWith("$baseLower-")
            }
            if (matches) {
                val deleted = child.deleteRecursively()
                if (!deleted && child.exists()) {
                    obsoleteToAdd.add(child.name)
                }
                removedAny = true
            }
        }
        if (obsoleteToAdd.isNotEmpty()) {
            markObsoleteEntries(File(extensionsDir, OBSOLETE_FILE), obsoleteToAdd)
        }
        pruneExtensionsRegistryEntry(extensionsDir, baseLower)
        return removedAny
    }

    private fun cleanupObsoleteFolders(extensionsDir: File) {
        val obsoleteFile = File(extensionsDir, OBSOLETE_FILE)
        val obsolete = ExtensionSyncManager.readObsoleteSet(obsoleteFile)
        if (obsolete.isEmpty()) return
        val remaining = mutableListOf<String>()
        for (folderName in obsolete) {
            val dir = File(extensionsDir, folderName)
            if (dir.exists()) {
                if (!dir.deleteRecursively()) {
                    remaining.add(folderName)
                }
            }
        }
        if (remaining.isEmpty()) {
            obsoleteFile.delete()
        } else {
            val obj = JSONObject()
            for (name in remaining) obj.put(name, true)
            writeTextAtomic(obsoleteFile, obj.toString())
        }
    }

    private fun markObsoleteEntries(obsoleteFile: File, folderNames: List<String>) {
        val obj = try {
            if (obsoleteFile.exists()) JSONObject(obsoleteFile.readText(Charsets.UTF_8)) else JSONObject()
        } catch (_: Exception) {
            JSONObject()
        }
        for (name in folderNames) {
            obj.put(name, true)
        }
        writeTextAtomic(obsoleteFile, obj.toString())
    }

    private fun clearObsoleteEntry(obsoleteFile: File, folderName: String) {
        if (!obsoleteFile.exists()) return
        try {
            val obj = JSONObject(obsoleteFile.readText(Charsets.UTF_8))
            if (obj.has(folderName)) {
                obj.remove(folderName)
                if (obj.length() == 0) {
                    obsoleteFile.delete()
                } else {
                    writeTextAtomic(obsoleteFile, obj.toString())
                }
            }
        } catch (_: Exception) {}
    }

    @JvmOverloads
    internal fun upsertExtensionsRegistryEntry(
        extensionsDir: File,
        id: String,
        version: String,
        folder: File,
        targetPlatform: String = OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
    ) {
        val registryFile = File(extensionsDir, REGISTRY_FILE)
        val baseLower = id.trim().substringBefore('@').lowercase()
        val effectiveTargetPlatform = OpenVsxClient.normalizeTargetPlatform(targetPlatform)
            ?: OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
        val arr = try {
            if (registryFile.exists()) JSONArray(registryFile.readText(Charsets.UTF_8)) else JSONArray()
        } catch (_: Exception) {
            JSONArray()
        }
        val filtered = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val itemId = item.optJSONObject("identifier")?.optString("id", "")?.trim()?.lowercase().orEmpty()
            if (itemId != baseLower) {
                filtered.put(item)
            }
        }
        val entry = JSONObject().apply {
            put("identifier", JSONObject().apply {
                put("id", id.trim().substringBefore('@'))
            })
            put("version", version)
            put("location", JSONObject().apply {
                put("\$mid", 1)
                put("path", folder.absolutePath)
                put("scheme", "file")
            })
            put("relativeLocation", folder.name)
            put("metadata", JSONObject().apply {
                put("installedTimestamp", System.currentTimeMillis())
                put("source", "openvsx")
                put("targetPlatform", effectiveTargetPlatform)
                put("updated", false)
                put("isPreReleaseVersion", false)
            })
        }
        filtered.put(entry)
        writeTextAtomic(registryFile, filtered.toString())
    }

    internal fun pruneExtensionsRegistryEntry(extensionsDir: File, baseIdLower: String) {
        val registryFile = File(extensionsDir, REGISTRY_FILE)
        if (!registryFile.exists()) return
        try {
            val arr = JSONArray(registryFile.readText(Charsets.UTF_8))
            val filtered = JSONArray()
            var changed = false
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val itemId = item.optJSONObject("identifier")?.optString("id", "")?.trim()?.lowercase().orEmpty()
                if (itemId == baseIdLower) {
                    changed = true
                } else {
                    filtered.put(item)
                }
            }
            if (changed) {
                writeTextAtomic(registryFile, filtered.toString())
            }
        } catch (_: Exception) {}
    }

    private fun writeTextAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun sanitizeFolderName(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
}
