package com.example

import android.app.ActivityManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * App-owned active workspace/folder snapshot tracked for an [InstanceRecord].
 */
data class ActiveFolder(
    val path: String,
    val kind: Kind,
    val updatedAt: Long = System.currentTimeMillis()
) {
    enum class Kind(val wireValue: String) {
        FOLDER("folder"),
        WORKSPACE_FILE("workspaceFile");

        companion object {
            fun fromWire(raw: String?): Kind? = when (raw?.trim()) {
                "folder" -> FOLDER
                "workspaceFile" -> WORKSPACE_FILE
                else -> null
            }
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("path", path)
        put("kind", kind.wireValue)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(obj: JSONObject?): ActiveFolder? {
            if (obj == null) return null
            val rawPath = obj.optString("path", "").trim()
            if (rawPath.isEmpty() || !rawPath.startsWith("/")) return null
            val kind = Kind.fromWire(obj.optString("kind", "")) ?: return null
            val updatedAt = obj.optLong("updatedAt", 0L).coerceAtLeast(0L)
            return ActiveFolder(path = rawPath, kind = kind, updatedAt = updatedAt)
        }
    }
}

/**
 * Desired-state manifest entry for a VSCodium extension managed per instance.
 */
data class ManagedExtension(
    val id: String,
    val version: String = "",
    val enabled: Boolean = true,
    val name: String = id,
    val sizeBytes: Long? = null,
    val downloadUrl: String? = null,
    val iconUrl: String? = null,
    val targetPlatform: String? = null,
    val forceReinstall: Boolean = false
) {
    fun baseIdLower(): String = id.trim().substringBefore('@').lowercase()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id.trim().substringBefore('@'))
        if (version.isNotBlank()) put("version", version.trim())
        put("enabled", enabled)
        if (name.isNotBlank() && name != id) put("name", name)
        if (sizeBytes != null && sizeBytes > 0L) put("sizeBytes", sizeBytes)
        if (!downloadUrl.isNullOrBlank()) put("downloadUrl", downloadUrl)
        if (!iconUrl.isNullOrBlank()) put("iconUrl", iconUrl)
        OpenVsxClient.normalizeTargetPlatform(targetPlatform)?.let { put("targetPlatform", it) }
        if (forceReinstall) put("forceReinstall", true)
    }

    companion object {
        fun fromLegacySpec(rawSpec: String): ManagedExtension? {
            val trimmed = rawSpec.trim()
            if (trimmed.isEmpty()) return null
            val baseId = trimmed.substringBefore('@').trim()
            if (baseId.isEmpty()) return null
            val version = trimmed.substringAfter('@', "").trim()
            return ManagedExtension(
                id = baseId,
                version = version,
                enabled = true,
                name = baseId
            )
        }

        fun fromJson(obj: JSONObject?): ManagedExtension? {
            if (obj == null) return null
            val rawId = obj.optString("id", "").trim()
            if (rawId.isEmpty()) return null
            val baseId = rawId.substringBefore('@').trim()
            val version = obj.optString("version", rawId.substringAfter('@', "")).trim()
            val enabled = obj.optBoolean("enabled", true)
            val name = obj.optString("name", "").trim().ifEmpty { baseId }
            val sizeBytes = obj.optLong("sizeBytes", -1L).takeIf { it > 0L }
            val downloadUrl = obj.optString("downloadUrl", "").trim().takeIf { it.isNotEmpty() }
            val iconUrl = obj.optString("iconUrl", "").trim().takeIf { it.isNotEmpty() }
            val targetPlatform = OpenVsxClient.normalizeTargetPlatform(obj.optString("targetPlatform", ""))
            val forceReinstall = obj.optBoolean("forceReinstall", false)
            return ManagedExtension(
                id = baseId,
                version = version,
                enabled = enabled,
                name = name,
                sizeBytes = sizeBytes,
                downloadUrl = downloadUrl,
                iconUrl = iconUrl,
                targetPlatform = targetPlatform,
                forceReinstall = forceReinstall
            )
        }
    }
}

/**
 * Immutable configuration for a single isolated VSCodium instance managed by [InstanceStore].
 */
data class InstanceRecord(
    val id: String,
    val name: String,
    val startFolder: String? = null,
    val activeFolder: ActiveFolder? = null,
    val folderEpoch: Int = 0,
    val settingsJson: String? = null,
    val envVars: Map<String, String> = emptyMap(),
    val nodeMemoryMb: Int = DEFAULT_NODE_MEMORY_MB,
    val preinstalledExtensions: List<String> = emptyList(),
    val port: Int = 0,
    val usesLegacyPaths: Boolean = false,
    val stablePort: Int = port,
    val lastActiveAt: Long = 0L,
    val extensionsManifest: List<ManagedExtension> = preinstalledExtensions.mapNotNull { ManagedExtension.fromLegacySpec(it) },
    val deletedExtensionIds: List<String> = emptyList(),
    val pendingEnablementOverrides: Map<String, Boolean> = emptyMap(),
    val trustWorkspaceAutomatically: Boolean = DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY
) {
    data class OpenTarget(
        val path: String,
        val kind: ActiveFolder.Kind
    )

    fun effectiveStablePort(): Int = if (stablePort > 0) stablePort else port

    fun effectiveManifest(): List<ManagedExtension> {
        if (extensionsManifest.isNotEmpty()) return extensionsManifest
        return preinstalledExtensions.mapNotNull { ManagedExtension.fromLegacySpec(it) }
    }

    /**
     * Rule R1: Computes the open target on EVERY open and server spawn, never cached:
     * 1) [activeFolder] if set, canonical, and readable (directory for folder, file for workspaceFile);
     * 2) else [startFolder] if set and valid readable directory;
     * 3) else null (no folder).
     */
    fun resolveOpenTarget(logDebug: ((String) -> Unit)? = null): OpenTarget? {
        val active = activeFolder
        if (active != null) {
            val resolvedActive = resolveCanonicalTarget(active.path, active.kind)
            if (resolvedActive != null) {
                return OpenTarget(resolvedActive, active.kind)
            }
            logDebug?.invoke(
                "Active ${active.kind.wireValue} missing or unreadable (${active.path}); falling back to Start folder."
            )
        }

        val start = resolveCanonicalTarget(startFolder, ActiveFolder.Kind.FOLDER)
        if (start != null) {
            return OpenTarget(start, ActiveFolder.Kind.FOLDER)
        }
        if (!startFolder.isNullOrBlank()) {
            logDebug?.invoke("Start folder missing or unreadable ($startFolder); opening with no folder.")
        }
        return null
    }

    /**
     * Path displayed in the Hub row as what opens next: active (if valid), else start, else null.
     */
    fun displayNextOpenPath(): String? {
        val resolved = resolveOpenTarget()
        if (resolved != null) return resolved.path
        return startFolder?.trim()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val MIN_NAME_LENGTH = 1
        const val MAX_NAME_LENGTH = 40
        const val MIN_NODE_MEMORY_MB = 128
        const val DEFAULT_NODE_MEMORY_MB = 512
        const val DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY = true

        val PROTECTED_ENV_KEYS: Set<String> = setOf(
            "HOME",
            "TMPDIR",
            "PATH",
            "LD_LIBRARY_PATH",
            "NODE_OPTIONS",
            "XDG_CONFIG_HOME",
            "XDG_DATA_HOME",
            "SHELL",
            "TERM",
            "COLORTERM",
            "TERMINFO",
            "SSL_CERT_FILE",
            "OPENSSL_CONF",
            "CURL_CA_BUNDLE",
            "GIT_SSL_CAINFO",
            "GIT_EXEC_PATH",
            "GIT_TEMPLATE_DIR",
            "GIT_CONFIG_NOSYSTEM",
            "NODE_EXTRA_CA_CERTS",
            "VSCODE_NODE",
            "VSCODE_ESM_ENTRYPOINT"
        )

        private val UUID_REGEX = Regex(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
        )
        private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private val EXTENSION_ID_REGEX = Regex(
            "^[a-zA-Z0-9][a-zA-Z0-9-]*\\.[a-zA-Z0-9][a-zA-Z0-9._-]*(?:@[0-9]+(?:\\.[0-9]+)*(?:-[a-zA-Z0-9._-]+)?)?$"
        )

        fun isValidUuid(candidate: String?): Boolean {
            if (candidate.isNullOrBlank()) return false
            if (!UUID_REGEX.matches(candidate)) return false
            return try {
                UUID.fromString(candidate).toString() == candidate
            } catch (_: Exception) {
                false
            }
        }

        fun isProtectedEnvKey(key: String): Boolean {
            val upper = key.trim().uppercase()
            return upper in PROTECTED_ENV_KEYS || upper.startsWith("VSCODIUM_")
        }

        fun getDeviceRamBoundsMb(context: Context): Pair<Int, Int> {
            return try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                am.getMemoryInfo(memInfo)
                val totalMb = (memInfo.totalMem / (1024L * 1024L)).toInt()
                val defaultMb = ServerProcess.computeMaxOldSpaceMb(totalMb, am.isLowRamDevice)
                val maxMb = maxOf(512, totalMb)
                defaultMb to maxMb
            } catch (_: Exception) {
                DEFAULT_NODE_MEMORY_MB to 4096
            }
        }

        fun validateName(
            rawName: String,
            existingInstances: List<InstanceRecord>,
            editingId: String? = null
        ): String? {
            val trimmed = rawName.trim()
            if (trimmed.length < MIN_NAME_LENGTH || trimmed.length > MAX_NAME_LENGTH) {
                return "Name must be 1 to $MAX_NAME_LENGTH characters."
            }
            val duplicate = existingInstances.any {
                it.id != editingId && it.name.trim().equals(trimmed, ignoreCase = true)
            }
            if (duplicate) {
                return "An instance named \"$trimmed\" already exists."
            }
            return null
        }

        fun resolveCanonicalTarget(rawPath: String?, kind: ActiveFolder.Kind): String? {
            val trimmed = rawPath?.trim()?.takeIf { it.isNotEmpty() && it.startsWith("/") } ?: return null
            return try {
                val file = File(trimmed).canonicalFile
                val typeMatches = when (kind) {
                    ActiveFolder.Kind.FOLDER -> file.exists() && file.isDirectory
                    ActiveFolder.Kind.WORKSPACE_FILE -> file.exists() && file.isFile
                }
                if (typeMatches && file.canRead()) file.absolutePath else null
            } catch (_: Exception) {
                null
            }
        }

        fun resolveReadableDirectory(rawFolder: String?): String? =
            resolveCanonicalTarget(rawFolder, ActiveFolder.Kind.FOLDER)

        fun validateStartFolder(rawFolder: String): Pair<String?, String?> {
            val trimmed = rawFolder.trim()
            if (trimmed.isEmpty()) return null to null
            if (!trimmed.startsWith("/")) {
                return null to "Start folder must be an absolute path starting with /."
            }
            val resolved = resolveReadableDirectory(trimmed)
                ?: return null to "Start folder does not exist or is not a readable directory."
            return resolved to null
        }

        fun validateSettingsJson(rawJson: String): Pair<String?, String?> {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return null to null
            return try {
                val obj = JSONObject(trimmed)
                if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
                    null to "Settings JSON must be a JSON object ({ ... })."
                } else {
                    obj.toString(2) to null
                }
            } catch (e: Exception) {
                null to "Invalid JSON: ${e.message ?: "parse error"}"
            }
        }

        fun parseAndValidateEnvVars(rawEnvText: String): Pair<Map<String, String>, String?> {
            val result = linkedMapOf<String, String>()
            val lines = rawEnvText.lines()
            for ((idx, rawLine) in lines.withIndex()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val eqIndex = rawLine.indexOf('=')
                if (eqIndex <= 0) {
                    return emptyMap<String, String>() to "Line ${idx + 1}: expected KEY=VALUE."
                }
                val key = rawLine.substring(0, eqIndex).trim()
                val value = rawLine.substring(eqIndex + 1)
                if (!ENV_KEY_REGEX.matches(key)) {
                    return emptyMap<String, String>() to "Line ${idx + 1}: invalid variable name \"$key\"."
                }
                if (isProtectedEnvKey(key)) {
                    return emptyMap<String, String>() to
                        "\"$key\" is managed by VSCodium for instance isolation and cannot be overridden."
                }
                if (result.containsKey(key)) {
                    return emptyMap<String, String>() to "Duplicate environment variable \"$key\"."
                }
                result[key] = value
            }
            return result to null
        }

        fun formatEnvVars(envVars: Map<String, String>): String {
            return envVars.entries.joinToString("\n") { "${it.key}=${it.value}" }
        }

        fun validateNodeMemoryMb(rawText: String, maxAllowedMb: Int): Pair<Int?, String?> {
            val trimmed = rawText.trim()
            val value = trimmed.toIntOrNull()
                ?: return null to "Enter a numeric memory limit in MB."
            val effectiveMax = maxOf(MIN_NODE_MEMORY_MB, maxAllowedMb)
            if (value < MIN_NODE_MEMORY_MB || value > effectiveMax) {
                return null to "Memory limit must be between $MIN_NODE_MEMORY_MB and $effectiveMax MB."
            }
            return value to null
        }

        fun parseAndValidateExtensions(rawExtText: String): Pair<List<String>, String?> {
            val result = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            val lines = rawExtText.lines()
            for ((idx, rawLine) in lines.withIndex()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (!EXTENSION_ID_REGEX.matches(line)) {
                    return emptyList<String>() to
                        "Line ${idx + 1}: invalid extension ID \"$line\" (expected publisher.name)."
                }
                if (seen.add(line.lowercase())) {
                    result.add(line)
                }
            }
            return result to null
        }

        /**
         * Recursively merges [override] keys into [target] without clobbering unrelated keys.
         */
        fun mergeJsonInto(target: JSONObject, override: JSONObject) {
            val keys = override.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val overrideVal = override.get(key)
                val existingVal = target.opt(key)
                if (overrideVal is JSONObject && existingVal is JSONObject) {
                    mergeJsonInto(existingVal, overrideVal)
                } else {
                    target.put(key, overrideVal)
                }
            }
        }

        fun fromJson(obj: JSONObject): InstanceRecord? {
            val id = obj.optString("id", "").trim()
            if (!isValidUuid(id)) return null
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) return null

            val envMap = linkedMapOf<String, String>()
            val envObj = obj.optJSONObject("envVars")
            if (envObj != null) {
                val keys = envObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!isProtectedEnvKey(k)) {
                        envMap[k] = envObj.optString(k, "")
                    }
                }
            }

            val extList = mutableListOf<String>()
            val extArr = obj.optJSONArray("preinstalledExtensions")
            if (extArr != null) {
                for (i in 0 until extArr.length()) {
                    val ext = extArr.optString(i, "").trim()
                    if (ext.isNotEmpty()) extList.add(ext)
                }
            }

            val manifestList = mutableListOf<ManagedExtension>()
            val manifestArr = obj.optJSONArray("extensionsManifest")
            if (manifestArr != null) {
                val seenIds = mutableSetOf<String>()
                for (i in 0 until manifestArr.length()) {
                    val item = ManagedExtension.fromJson(manifestArr.optJSONObject(i)) ?: continue
                    if (seenIds.add(item.baseIdLower())) {
                        manifestList.add(item)
                    }
                }
            } else {
                val seenIds = mutableSetOf<String>()
                for (spec in extList) {
                    val migrated = ManagedExtension.fromLegacySpec(spec) ?: continue
                    if (seenIds.add(migrated.baseIdLower())) {
                        manifestList.add(migrated)
                    }
                }
            }

            val deletedList = mutableListOf<String>()
            val deletedArr = obj.optJSONArray("deletedExtensionIds")
            if (deletedArr != null) {
                val seenDel = mutableSetOf<String>()
                for (i in 0 until deletedArr.length()) {
                    val delId = deletedArr.optString(i, "").trim().substringBefore('@').lowercase()
                    if (delId.isNotEmpty() && seenDel.add(delId)) {
                        deletedList.add(delId)
                    }
                }
            }

            val pendingEnableMap = linkedMapOf<String, Boolean>()
            val pendingObj = obj.optJSONObject("pendingEnablementOverrides")
            if (pendingObj != null) {
                val keys = pendingObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim().substringBefore('@').lowercase()
                    if (k.isNotEmpty()) {
                        pendingEnableMap[k] = pendingObj.optBoolean(k, true)
                    }
                }
            }

            val effectiveLegacyList = if (extList.isNotEmpty()) {
                extList
            } else {
                manifestList.map { if (it.version.isNotBlank()) "${it.id}@${it.version}" else it.id }
            }

            val legacyPort = obj.optInt("port", 0).coerceAtLeast(0)
            val resolvedStablePort = obj.optInt("stablePort", legacyPort).coerceAtLeast(0)
                .let { if (it > 0) it else legacyPort }
            val effectivePort = if (legacyPort > 0) legacyPort else resolvedStablePort

            val activeFolder = ActiveFolder.fromJson(obj.optJSONObject("activeFolder"))
            val folderEpoch = obj.optInt("folderEpoch", 0).coerceAtLeast(0)

            return InstanceRecord(
                id = id,
                name = name.take(MAX_NAME_LENGTH),
                startFolder = obj.optString("startFolder", "").takeIf { it.isNotBlank() },
                activeFolder = activeFolder,
                folderEpoch = folderEpoch,
                settingsJson = obj.optString("settingsJson", "").takeIf { it.isNotBlank() },
                envVars = envMap,
                nodeMemoryMb = obj.optInt("nodeMemoryMb", DEFAULT_NODE_MEMORY_MB)
                    .coerceAtLeast(MIN_NODE_MEMORY_MB),
                preinstalledExtensions = effectiveLegacyList,
                port = effectivePort,
                usesLegacyPaths = obj.optBoolean("usesLegacyPaths", false),
                stablePort = resolvedStablePort,
                lastActiveAt = obj.optLong("lastActiveAt", 0L).coerceAtLeast(0L),
                extensionsManifest = manifestList,
                deletedExtensionIds = deletedList,
                pendingEnablementOverrides = pendingEnableMap,
                trustWorkspaceAutomatically = obj.optBoolean(
                    "trustWorkspaceAutomatically",
                    DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY
                )
            )
        }
    }

    fun toJson(): JSONObject {
        val persistedPort = effectiveStablePort()
        val manifest = effectiveManifest()
        val syncedLegacy = if (preinstalledExtensions.isNotEmpty() || manifest.isEmpty()) {
            preinstalledExtensions
        } else {
            manifest.map { if (it.version.isNotBlank()) "${it.id}@${it.version}" else it.id }
        }
        return JSONObject().apply {
            put("id", id)
            put("name", name)
            if (!startFolder.isNullOrBlank()) put("startFolder", startFolder)
            if (activeFolder != null) put("activeFolder", activeFolder.toJson())
            put("folderEpoch", folderEpoch)
            if (!settingsJson.isNullOrBlank()) put("settingsJson", settingsJson)
            put("envVars", JSONObject().apply {
                for ((k, v) in envVars) put(k, v)
            })
            put("nodeMemoryMb", nodeMemoryMb)
            put("preinstalledExtensions", JSONArray().apply {
                for (ext in syncedLegacy) put(ext)
            })
            put("extensionsManifest", JSONArray().apply {
                for (entry in manifest) put(entry.toJson())
            })
            if (deletedExtensionIds.isNotEmpty()) {
                put("deletedExtensionIds", JSONArray().apply {
                    for (delId in deletedExtensionIds) put(delId)
                })
            }
            if (pendingEnablementOverrides.isNotEmpty()) {
                put("pendingEnablementOverrides", JSONObject().apply {
                    for ((k, v) in pendingEnablementOverrides) put(k, v)
                })
            }
            put("port", persistedPort)
            put("stablePort", persistedPort)
            if (lastActiveAt > 0L) put("lastActiveAt", lastActiveAt)
            put("usesLegacyPaths", usesLegacyPaths)
            put("trustWorkspaceAutomatically", trustWorkspaceAutomatically)
        }
    }
}
