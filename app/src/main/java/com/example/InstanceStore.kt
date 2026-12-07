package com.example

import android.content.Context
import android.util.Log
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Atomic JSON store for isolated VSCodium instances.
 *
 * Layout:
 * - Store file: `<filesDir>/instances.json` (versioned schema, atomic write + fd.sync + rename)
 * - Isolated instance directories: `<filesDir>/instances/<uuid>/{user-data,extensions,server-data,home,tmp,ipc}`
 * - Upgraded legacy "Default" instance (`usesLegacyPaths = true`): points to existing
 *   `<filesDir>/vscode/{user-data,extensions,server-data}`, `<filesDir>/home`, `<cacheDir>/tmp`, `<filesDir>/ipc`
 *   with zero copying or data loss.
 */
object InstanceStore {
    private const val TAG = "InstanceStore"
    private const val STORE_FILE_NAME = "instances.json"
    private const val STORE_TMP_NAME = "instances.json.tmp"
    private const val INSTANCES_DIR_NAME = "instances"
    const val SCHEMA_VERSION = 1

    private val lock = Any()

    data class InstancePaths(
        val instanceRoot: File?,
        val userDataDir: File,
        val extensionsDir: File,
        val serverDataDir: File,
        val homeDir: File,
        val tmpDir: File,
        val ipcDir: File
    )

    fun getInstancesRootDir(context: Context): File =
        File(context.filesDir, INSTANCES_DIR_NAME)

    fun resolvePaths(context: Context, instance: InstanceRecord): InstancePaths {
        val filesDir = context.filesDir
        val cacheDir = context.cacheDir

        if (instance.usesLegacyPaths) {
            val vscodeDir = File(filesDir, "vscode")
            return InstancePaths(
                instanceRoot = null,
                userDataDir = File(vscodeDir, "user-data"),
                extensionsDir = File(vscodeDir, "extensions"),
                serverDataDir = File(vscodeDir, "server-data"),
                homeDir = File(filesDir, "home"),
                tmpDir = File(cacheDir, "tmp"),
                ipcDir = File(filesDir, "ipc")
            )
        }

        require(InstanceRecord.isValidUuid(instance.id)) {
            "Invalid instance UUID: ${instance.id}"
        }
        val instancesRoot = getInstancesRootDir(context)
        val instanceRoot = File(instancesRoot, instance.id)
        val canonicalRoot = instancesRoot.canonicalPath
        val canonicalTarget = instanceRoot.canonicalPath
        val expectedPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        if (!canonicalTarget.startsWith(expectedPrefix)) {
            throw SecurityException("Illegal instance path traversal: ${instance.id}")
        }

        return InstancePaths(
            instanceRoot = instanceRoot,
            userDataDir = File(instanceRoot, "user-data"),
            extensionsDir = File(instanceRoot, "extensions"),
            serverDataDir = File(instanceRoot, "server-data"),
            homeDir = File(instanceRoot, "home"),
            tmpDir = File(instanceRoot, "tmp"),
            ipcDir = File(instanceRoot, "ipc")
        )
    }

    internal fun hasLegacyData(filesDir: File): Boolean {
        val legacyMarkers = listOf(
            File(filesDir, "vscode/user-data"),
            File(filesDir, "vscode/server-data"),
            File(filesDir, "vscode/extensions"),
            File(filesDir, "home"),
            File(filesDir, "ipc")
        )
        return legacyMarkers.any { it.exists() }
    }

    fun loadAll(context: Context): List<InstanceRecord> {
        synchronized(lock) {
            ensureMigratedLocked(context)
            return readStoreLocked(context)
        }
    }

    fun findById(context: Context, id: String): InstanceRecord? {
        if (!InstanceRecord.isValidUuid(id)) return null
        return loadAll(context).firstOrNull { it.id == id }
    }

    fun saveInstance(context: Context, record: InstanceRecord): List<InstanceRecord> {
        require(InstanceRecord.isValidUuid(record.id)) { "Invalid instance UUID: ${record.id}" }
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val nameError = InstanceRecord.validateName(record.name, current, editingId = record.id)
            require(nameError == null) { nameError ?: "Invalid instance name" }

            val idx = current.indexOfFirst { it.id == record.id }
            val normalized = record.copy(name = record.name.trim())
            if (idx >= 0) {
                current[idx] = normalized
            } else {
                current.add(normalized)
            }
            writeStoreAtomicLocked(context, current)
            return current
        }
    }

    fun updatePortIfNeeded(context: Context, instanceId: String, assignedPort: Int) {
        if (assignedPort <= 0 || !InstanceRecord.isValidUuid(instanceId)) return
        synchronized(lock) {
            val current = readStoreLocked(context).toMutableList()
            val idx = current.indexOfFirst { it.id == instanceId }
            if (idx >= 0) {
                val rec = current[idx]
                if (rec.port != assignedPort || rec.stablePort != assignedPort) {
                    current[idx] = rec.copy(port = assignedPort, stablePort = assignedPort)
                    writeStoreAtomicLocked(context, current)
                }
            }
        }
    }

    fun touchLastActive(
        context: Context,
        instanceId: String,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        if (!InstanceRecord.isValidUuid(instanceId) || timestampMs <= 0L) return
        synchronized(lock) {
            val current = readStoreLocked(context).toMutableList()
            val idx = current.indexOfFirst { it.id == instanceId }
            if (idx >= 0 && current[idx].lastActiveAt != timestampMs) {
                current[idx] = current[idx].copy(lastActiveAt = timestampMs)
                writeStoreAtomicLocked(context, current)
            }
        }
    }

    data class UserFieldsPatch(
        val name: String,
        val startFolder: String?,
        val settingsJson: String?,
        val envVars: Map<String, String>,
        val nodeMemoryMb: Int,
        val preinstalledExtensions: List<String>,
        val extensionsManifest: List<ManagedExtension>? = null,
        val deletedExtensionIds: List<String> = emptyList(),
        val pendingEnablementOverrides: Map<String, Boolean>? = null,
        val trustWorkspaceAutomatically: Boolean = InstanceRecord.DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY
    )

    /**
     * Rule R3 & R4: Field-scoped atomic editor save. Reads freshest record under [lock].
     * Only clears [InstanceRecord.activeFolder] and increments [InstanceRecord.folderEpoch]
     * when [UserFieldsPatch.startFolder] actually changes; other user field edits never
     * overwrite concurrent tracker updates to [InstanceRecord.activeFolder].
     */
    fun updateUserFields(
        context: Context,
        id: String,
        patch: UserFieldsPatch
    ): List<InstanceRecord> {
        require(InstanceRecord.isValidUuid(id)) { "Invalid instance UUID: $id" }
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val nameError = InstanceRecord.validateName(patch.name, current, editingId = id)
            require(nameError == null) { nameError ?: "Invalid instance name" }

            val normalizedName = patch.name.trim()
            val normalizedNewStart = patch.startFolder?.trim()?.takeIf { it.isNotEmpty() }
            val idx = current.indexOfFirst { it.id == id }
            val updatedRecord = if (idx >= 0) {
                val existing = current[idx]
                val normalizedPrevStart = existing.startFolder?.trim()?.takeIf { it.isNotEmpty() }
                val startFolderChanged = normalizedNewStart != normalizedPrevStart
                val nextEpoch = if (startFolderChanged) existing.folderEpoch + 1 else existing.folderEpoch
                val nextActive = if (startFolderChanged) null else existing.activeFolder

                val nextManifest = patch.extensionsManifest ?: deriveManifestFromSpecs(
                    specs = patch.preinstalledExtensions,
                    existingManifest = existing.effectiveManifest()
                )
                val nextLegacyExts = if (patch.preinstalledExtensions.isNotEmpty() || patch.extensionsManifest == null) {
                    patch.preinstalledExtensions
                } else {
                    nextManifest.map { if (it.version.isNotBlank()) "${it.id}@${it.version}" else it.id }
                }
                val manifestLowerSet = nextManifest.map { it.baseIdLower() }.toSet()
                val nextDeleted = (existing.deletedExtensionIds + patch.deletedExtensionIds)
                    .map { it.trim().substringBefore('@').lowercase() }
                    .filter { it.isNotEmpty() && it !in manifestLowerSet }
                    .distinct()
                val nextPendingEnable = (patch.pendingEnablementOverrides ?: existing.pendingEnablementOverrides)
                    .filterKeys { it in manifestLowerSet }

                val next = existing.copy(
                    name = normalizedName,
                    startFolder = normalizedNewStart,
                    activeFolder = nextActive,
                    folderEpoch = nextEpoch,
                    settingsJson = patch.settingsJson,
                    envVars = patch.envVars,
                    nodeMemoryMb = patch.nodeMemoryMb,
                    preinstalledExtensions = nextLegacyExts,
                    extensionsManifest = nextManifest,
                    deletedExtensionIds = nextDeleted,
                    pendingEnablementOverrides = nextPendingEnable,
                    trustWorkspaceAutomatically = patch.trustWorkspaceAutomatically
                )
                current[idx] = next
                if (startFolderChanged) {
                    FolderPickerIpc.clearActiveFolderReport(resolvePaths(context, next).ipcDir)
                }
                next
            } else {
                val nextManifest = patch.extensionsManifest ?: deriveManifestFromSpecs(
                    specs = patch.preinstalledExtensions,
                    existingManifest = emptyList()
                )
                val nextLegacyExts = if (patch.preinstalledExtensions.isNotEmpty() || patch.extensionsManifest == null) {
                    patch.preinstalledExtensions
                } else {
                    nextManifest.map { if (it.version.isNotBlank()) "${it.id}@${it.version}" else it.id }
                }
                val manifestLowerSet = nextManifest.map { it.baseIdLower() }.toSet()
                val created = InstanceRecord(
                    id = id,
                    name = normalizedName,
                    startFolder = normalizedNewStart,
                    activeFolder = null,
                    folderEpoch = 0,
                    settingsJson = patch.settingsJson,
                    envVars = patch.envVars,
                    nodeMemoryMb = patch.nodeMemoryMb,
                    preinstalledExtensions = nextLegacyExts,
                    extensionsManifest = nextManifest,
                    deletedExtensionIds = patch.deletedExtensionIds
                        .map { it.trim().substringBefore('@').lowercase() }
                        .filter { it.isNotEmpty() && it !in manifestLowerSet }
                        .distinct(),
                    pendingEnablementOverrides = (patch.pendingEnablementOverrides ?: emptyMap())
                        .filterKeys { it in manifestLowerSet },
                    trustWorkspaceAutomatically = patch.trustWorkspaceAutomatically
                )
                current.add(created)
                created
            }

            writeStoreAtomicLocked(context, current)
            Log.d(TAG, "updateUserFields($id): epoch=${updatedRecord.folderEpoch}, start=${updatedRecord.startFolder}, active=${updatedRecord.activeFolder?.path}")
            return current
        }
    }

    private fun deriveManifestFromSpecs(
        specs: List<String>,
        existingManifest: List<ManagedExtension>
    ): List<ManagedExtension> {
        val existingByLower = existingManifest.associateBy { it.baseIdLower() }
        val out = mutableListOf<ManagedExtension>()
        val seen = mutableSetOf<String>()
        for (raw in specs) {
            val parsed = ManagedExtension.fromLegacySpec(raw) ?: continue
            val key = parsed.baseIdLower()
            if (!seen.add(key)) continue
            val prev = existingByLower[key]
            out.add(
                if (prev != null) {
                    prev.copy(
                        version = parsed.version.ifBlank { prev.version }
                    )
                } else {
                    parsed
                }
            )
        }
        return out
    }

    fun updateExtensionState(
        context: Context,
        id: String,
        manifest: List<ManagedExtension>,
        deletedExtensionIds: List<String>? = null,
        pendingEnablementOverrides: Map<String, Boolean>? = null
    ): InstanceRecord? {
        if (!InstanceRecord.isValidUuid(id)) return null
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val existing = current[idx]
            val dedupedManifest = manifest.distinctBy { it.baseIdLower() }
            val manifestLower = dedupedManifest.map { it.baseIdLower() }.toSet()
            val nextDeleted = (deletedExtensionIds ?: existing.deletedExtensionIds)
                .map { it.trim().substringBefore('@').lowercase() }
                .filter { it.isNotEmpty() && it !in manifestLower }
                .distinct()
            val nextPending = (pendingEnablementOverrides ?: existing.pendingEnablementOverrides)
                .mapKeys { it.key.trim().substringBefore('@').lowercase() }
                .filterKeys { it.isNotEmpty() && it in manifestLower }
            val nextLegacy = dedupedManifest.map {
                if (it.version.isNotBlank()) "${it.id}@${it.version}" else it.id
            }
            val updated = existing.copy(
                preinstalledExtensions = nextLegacy,
                extensionsManifest = dedupedManifest,
                deletedExtensionIds = nextDeleted,
                pendingEnablementOverrides = nextPending
            )
            current[idx] = updated
            writeStoreAtomicLocked(context, current)
            return updated
        }
    }

    fun applyIdeDisabledExtensions(
        context: Context,
        id: String,
        disabledBaseIdsLower: Set<String>
    ): InstanceRecord? {
        if (!InstanceRecord.isValidUuid(id)) return null
        val normalizedDisabled = disabledBaseIdsLower.map { it.trim().substringBefore('@').lowercase() }.toSet()
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val existing = current[idx]
            var changed = false
            val pendingMap = existing.pendingEnablementOverrides
                .mapKeys { it.key.trim().substringBefore('@').lowercase() }
            val updatedManifest = existing.effectiveManifest().map { ext ->
                val pendingOverride = pendingMap[ext.baseIdLower()]
                val shouldBeEnabled = pendingOverride ?: (ext.baseIdLower() !in normalizedDisabled)
                if (ext.enabled != shouldBeEnabled) {
                    changed = true
                    ext.copy(enabled = shouldBeEnabled)
                } else {
                    ext
                }
            }
            if (!changed) {
                return existing
            }
            val updated = existing.copy(
                extensionsManifest = updatedManifest
            )
            current[idx] = updated
            writeStoreAtomicLocked(context, current)
            return updated
        }
    }

    fun markPendingEnablementSynced(context: Context, id: String) {
        if (!InstanceRecord.isValidUuid(id)) return
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return
            val existing = current[idx]
            if (existing.pendingEnablementOverrides.isEmpty()) return
            current[idx] = existing.copy(pendingEnablementOverrides = emptyMap())
            writeStoreAtomicLocked(context, current)
        }
    }

    /**
     * Rule R4 & R5: Field-scoped atomic tracker writer. Drops writes whose [expectedEpoch]
     * does not match the current record's [InstanceRecord.folderEpoch] or whose non-null target
     * is not canonical, absolute, and readable on disk.
     */
    fun updateActiveFolder(
        context: Context,
        id: String,
        value: ActiveFolder?,
        expectedEpoch: Int
    ): Boolean {
        if (!InstanceRecord.isValidUuid(id)) return false
        val validated = if (value != null) {
            val canonical = InstanceRecord.resolveCanonicalTarget(value.path, value.kind)
                ?: return false
            ActiveFolder(
                path = canonical,
                kind = value.kind,
                updatedAt = if (value.updatedAt > 0L) value.updatedAt else System.currentTimeMillis()
            )
        } else {
            null
        }
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val rec = current[idx]
            if (rec.folderEpoch != expectedEpoch) {
                Log.d(TAG, "Dropped stale activeFolder write for $id: reportEpoch=$expectedEpoch, currentEpoch=${rec.folderEpoch}")
                return false
            }
            val currentCanonical = rec.activeFolder?.let { it.path to it.kind }
            val nextCanonical = validated?.let { it.path to it.kind }
            if (currentCanonical == nextCanonical) {
                return true
            }
            current[idx] = rec.copy(activeFolder = validated)
            writeStoreAtomicLocked(context, current)
            return true
        }
    }

    /**
     * Deletes [instanceId] from the store and removes only `filesDir/instances/<id>/` (plus its
     * Chromium WebView profile if multi-profile is supported). External workspaces, configured
     * start folders, and legacy directories outside `instances/<id>/` are never deleted.
     */
    fun deleteInstance(context: Context, instanceId: String): List<InstanceRecord> {
        if (!InstanceRecord.isValidUuid(instanceId)) {
            return loadAll(context)
        }
        synchronized(lock) {
            ensureMigratedLocked(context)
            val current = readStoreLocked(context).toMutableList()
            val updated = current.filterNot { it.id == instanceId }
            writeStoreAtomicLocked(context, updated)

            deleteInstanceDirectorySafely(context, instanceId)
            deleteWebViewProfileSafely(instanceId)
            return updated
        }
    }

    private fun deleteInstanceDirectorySafely(context: Context, instanceId: String) {
        if (!InstanceRecord.isValidUuid(instanceId)) return
        val instancesRoot = getInstancesRootDir(context)
        val targetDir = File(instancesRoot, instanceId)
        try {
            val canonicalRoot = instancesRoot.canonicalPath
            val canonicalTarget = targetDir.canonicalPath
            val expectedPrefix = if (canonicalRoot.endsWith(File.separator)) {
                canonicalRoot
            } else {
                canonicalRoot + File.separator
            }
            if (canonicalTarget.startsWith(expectedPrefix) && targetDir.exists()) {
                targetDir.deleteRecursively()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed deleting instance dir for $instanceId", e)
        }
    }

    private fun deleteWebViewProfileSafely(instanceId: String) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                ProfileStore.getInstance().deleteProfile(profileNameFor(instanceId))
            }
        } catch (e: Throwable) {
            Log.d(TAG, "WebView profile cleanup skipped for $instanceId: ${e.message}")
        }
    }

    fun profileNameFor(instanceId: String): String = "instance_$instanceId"

    fun ensureMigrated(context: Context): List<InstanceRecord> {
        synchronized(lock) {
            ensureMigratedLocked(context)
            return readStoreLocked(context)
        }
    }

    private fun ensureMigratedLocked(context: Context) {
        val storeFile = File(context.filesDir, STORE_FILE_NAME)
        if (storeFile.exists()) return

        val initialList = if (hasLegacyData(context.filesDir)) {
            val (defaultMemMb, _) = InstanceRecord.getDeviceRamBoundsMb(context)
            listOf(
                InstanceRecord(
                    id = UUID.randomUUID().toString(),
                    name = "Default",
                    nodeMemoryMb = defaultMemMb,
                    usesLegacyPaths = true
                )
            )
        } else {
            emptyList()
        }
        writeStoreAtomicLocked(context, initialList)
        if (initialList.isNotEmpty()) {
            Log.i(TAG, "Migrated existing legacy VSCodium directories to 'Default' instance (${initialList.first().id})")
        }
    }

    private fun readStoreLocked(context: Context): List<InstanceRecord> {
        val storeFile = File(context.filesDir, STORE_FILE_NAME)
        if (!storeFile.exists()) return emptyList()
        return try {
            val raw = storeFile.readText(Charsets.UTF_8)
            val root = JSONObject(raw)
            val arr = root.optJSONArray("instances") ?: return emptyList()
            val list = mutableListOf<InstanceRecord>()
            val seenIds = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rec = InstanceRecord.fromJson(obj) ?: continue
                if (seenIds.add(rec.id)) {
                    list.add(rec)
                }
            }
            list
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read $STORE_FILE_NAME", e)
            emptyList()
        }
    }

    private fun writeStoreAtomicLocked(context: Context, instances: List<InstanceRecord>) {
        context.filesDir.mkdirs()
        val target = File(context.filesDir, STORE_FILE_NAME)
        val tmp = File(context.filesDir, STORE_TMP_NAME)

        val root = JSONObject().apply {
            put("version", SCHEMA_VERSION)
            put("instances", JSONArray().apply {
                for (inst in instances) put(inst.toJson())
            })
        }

        val payload = root.toString(2).toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { out ->
            out.write(payload)
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { out ->
                    out.write(payload)
                    out.fd.sync()
                }
                tmp.delete()
            }
        }
    }
}
