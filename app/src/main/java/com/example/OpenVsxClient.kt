package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * UI/form item representing a selected or synced VSCodium extension.
 *
 * - [id]: Canonical `publisher.extension` identifier (with optional `@version` suffix).
 * - [name]: Display name when known, falling back to [id] until metadata loads.
 * - [sizeBytes]: VSIX download size in bytes if known, or `null` when unknown.
 * - [isInstalled]: `true` when reported as currently installed in the instance.
 * - [inDesiredSet]: `true` when included in the form's desired startup list (`preinstalledExtensions`).
 */
data class SelectedExtension(
    val id: String,
    val name: String = id,
    val sizeBytes: Long? = null,
    val isInstalled: Boolean = false,
    val inDesiredSet: Boolean = true
)

data class OpenVsxSearchResult(
    val id: String,
    val namespace: String,
    val name: String,
    val displayName: String,
    val version: String,
    val iconUrl: String?,
    val downloadUrl: String?,
    val sizeBytes: Long? = null
)

/**
 * Free Open VSX HTTP client, response parser, extension ID validator, and size formatter/cache.
 */
class OpenVsxClient(
    private val httpTransport: HttpTransport = DefaultHttpTransport(),
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS
) {
    interface HttpTransport {
        fun getText(url: String, timeoutMs: Int): String
        fun headContentLength(url: String, timeoutMs: Int): Long?
        fun getBytes(url: String, timeoutMs: Int): ByteArray?
    }

    class DefaultHttpTransport : HttpTransport {
        override fun getText(url: String, timeoutMs: Int): String {
            val conn = openFollowedConnection(url, method = "GET", timeoutMs = timeoutMs)
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code from Open VSX")
                }
                return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }

        override fun headContentLength(url: String, timeoutMs: Int): Long? {
            val conn = openFollowedConnection(url, method = "HEAD", timeoutMs = timeoutMs)
            return try {
                val code = conn.responseCode
                if (code in 200..299) {
                    conn.contentLengthLong.takeIf { it > 0L }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }

        override fun getBytes(url: String, timeoutMs: Int): ByteArray? {
            val conn = openFollowedConnection(url, method = "GET", timeoutMs = timeoutMs)
            return try {
                val code = conn.responseCode
                if (code in 200..299) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    bytes.takeIf { it.isNotEmpty() && it.size <= MAX_ICON_BYTES }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }

        private fun openFollowedConnection(
            initialUrl: String,
            method: String,
            timeoutMs: Int
        ): HttpURLConnection {
            var currentUrl = initialUrl
            var redirects = 0
            while (true) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", if (method == "GET") "application/json,image/*,*/*" else "*/*")
                    setRequestProperty("User-Agent", "VSCodium-Android")
                }
                val code = conn.responseCode
                if (code in 300..399 && redirects < MAX_REDIRECTS) {
                    val location = conn.getHeaderField("Location")?.trim()
                    conn.disconnect()
                    if (location.isNullOrEmpty()) {
                        throw IllegalStateException("Redirect without Location header ($code)")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                return conn
            }
        }
    }

    private val sizeCache = ConcurrentHashMap<String, Long>()
    private val iconCache = ConcurrentHashMap<String, ByteArray>()

    suspend fun search(query: String, size: Int = DEFAULT_SEARCH_LIMIT): Result<List<OpenVsxSearchResult>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        return withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "$BASE_API_URL/-/search?query=$encoded&size=$size"
                val raw = httpTransport.getText(url, timeoutMs)
                parseSearchResponse(raw)
            }
        }
    }

    suspend fun fetchMetadata(extensionId: String): Result<OpenVsxSearchResult?> {
        val trimmed = extensionId.trim()
        if (!isValidExtensionId(trimmed)) {
            return Result.success(null)
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val baseId = trimmed.substringBefore('@')
                val version = trimmed.substringAfter('@', "").ifBlank { "latest" }
                val namespace = baseId.substringBefore('.')
                val name = baseId.substringAfter('.')
                val encodedNs = URLEncoder.encode(namespace, "UTF-8")
                val encodedName = URLEncoder.encode(name, "UTF-8")
                val encodedVersion = URLEncoder.encode(version, "UTF-8")
                val url = "$BASE_API_URL/$encodedNs/$encodedName/$encodedVersion"
                val raw = httpTransport.getText(url, timeoutMs)
                val parsed = parseExtensionDetailResponse(raw) ?: return@runCatching null
                val resolvedSize = parsed.sizeBytes ?: resolveSizeBytes(
                    id = parsed.id,
                    version = parsed.version,
                    downloadUrl = parsed.downloadUrl
                )
                if (resolvedSize != null && parsed.version.isNotBlank()) {
                    sizeCache[cacheKey(parsed.id, parsed.version)] = resolvedSize
                }
                parsed.copy(
                    id = trimmed,
                    sizeBytes = resolvedSize
                )
            }
        }
    }

    suspend fun resolveSizeBytes(
        id: String,
        version: String,
        downloadUrl: String?,
        apiSizeBytes: Long? = null
    ): Long? {
        val key = cacheKey(id, version)
        if (apiSizeBytes != null && apiSizeBytes > 0L) {
            sizeCache[key] = apiSizeBytes
            return apiSizeBytes
        }
        sizeCache[key]?.let { cached ->
            if (cached > 0L) return cached
        }
        if (downloadUrl.isNullOrBlank()) return null

        return withContext(Dispatchers.IO) {
            val measured = try {
                httpTransport.headContentLength(downloadUrl, timeoutMs)
            } catch (_: Exception) {
                null
            }
            if (measured != null && measured > 0L) {
                sizeCache[key] = measured
                measured
            } else {
                null
            }
        }
    }

    suspend fun fetchIconBytes(iconUrl: String?): ByteArray? {
        val url = iconUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return null
        iconCache[url]?.let { return it }
        return withContext(Dispatchers.IO) {
            val bytes = try {
                httpTransport.getBytes(url, timeoutMs)
            } catch (_: Exception) {
                null
            }
            if (bytes != null) {
                iconCache[url] = bytes
            }
            bytes
        }
    }

    fun clearCachesForTest() {
        sizeCache.clear()
        iconCache.clear()
    }

    companion object {
        private const val BASE_API_URL = "https://open-vsx.org/api"
        const val DEFAULT_SEARCH_LIMIT = 5
        const val DEFAULT_TIMEOUT_MS = 5000
        private const val MAX_REDIRECTS = 4
        private const val MAX_ICON_BYTES = 512 * 1024

        private val EXTENSION_ID_REGEX = Regex(
            "^[a-zA-Z0-9][a-zA-Z0-9-]*\\.[a-zA-Z0-9][a-zA-Z0-9._-]*(?:@[0-9]+(?:\\.[0-9]+)*(?:-[a-zA-Z0-9._-]+)?)?$"
        )

        private fun cacheKey(id: String, version: String): String =
            "${id.trim().substringBefore('@').lowercase()}@${version.trim().ifBlank { "latest" }}"

        fun isValidExtensionId(raw: String): Boolean =
            EXTENSION_ID_REGEX.matches(raw.trim())

        fun validateExtensionId(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return "Enter an extension ID (publisher.name)."
            }
            if (!isValidExtensionId(trimmed)) {
                return "Invalid extension ID \"$trimmed\" (expected publisher.name)."
            }
            return null
        }

        /**
         * Parses a newline-separated `publisher.extension` string into [SelectedExtension] items,
         * preserving order and deduplicating case-insensitively.
         */
        fun parseExtensionsString(raw: String): List<SelectedExtension> {
            val out = mutableListOf<SelectedExtension>()
            val seen = mutableSetOf<String>()
            for (rawLine in raw.lines()) {
                val id = rawLine.trim()
                if (id.isEmpty()) continue
                if (seen.add(id.lowercase())) {
                    out.add(
                        SelectedExtension(
                            id = id,
                            name = id,
                            sizeBytes = null,
                            isInstalled = false,
                            inDesiredSet = true
                        )
                    )
                }
            }
            return out
        }

        /**
         * Converts the selected extension list back into the newline-separated `publisher.extension`
         * string in the same order for [InstanceRecord.preinstalledExtensions].
         *
         * Only extensions marked [SelectedExtension.inDesiredSet] are emitted; installed-but-not-in-form
         * items remain read-only/status items until explicitly added to the desired set.
         */
        fun toExtensionsString(list: List<SelectedExtension>): String =
            list.asSequence()
                .filter { it.inDesiredSet }
                .map { it.id.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")

        fun toExtensionIdList(list: List<SelectedExtension>): List<String> {
            val out = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (item in list) {
                if (!item.inDesiredSet) continue
                val id = item.id.trim()
                if (id.isNotEmpty() && seen.add(id.lowercase())) {
                    out.add(id)
                }
            }
            return out
        }

        /**
         * Formats byte size as KB or MB with one decimal (e.g. `2.5 MB`, `512.0 KB`),
         * or `"size unknown"` when [sizeBytes] is null or non-positive.
         */
        fun formatSize(sizeBytes: Long?): String {
            if (sizeBytes == null || sizeBytes <= 0L) return "size unknown"
            val oneMb = 1024.0 * 1024.0
            return if (sizeBytes < 1024L * 1024L) {
                String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0)
            } else {
                String.format(Locale.US, "%.1f MB", sizeBytes / oneMb)
            }
        }

        /**
         * Formats the aggregate total line below the selected extensions list:
         * `"Total extension size: X.X MB"`, appending `" + unknown"` when any item has an unknown size.
         */
        fun formatTotalSize(list: List<SelectedExtension>): String {
            var totalBytes = 0L
            var hasUnknown = false
            for (item in list) {
                val sz = item.sizeBytes
                if (sz != null && sz > 0L) {
                    totalBytes += sz
                } else {
                    hasUnknown = true
                }
            }
            val mbStr = String.format(Locale.US, "%.1f MB", totalBytes / (1024.0 * 1024.0))
            return if (hasUnknown) {
                "Total extension size: $mbStr + unknown"
            } else {
                "Total extension size: $mbStr"
            }
        }

        /**
         * Parses a recorded `/api/-/search` Open VSX response.
         * Real response shape verified live (`extensions[]`: `namespace`, `name`, `displayName`,
         * `version`, `files.icon`, `files.download`). Note: `files.download` is a VSIX URL, never a byte size.
         */
        fun parseSearchResponse(rawJson: String): List<OpenVsxSearchResult> {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("extensions") ?: return emptyList()
            val out = mutableListOf<OpenVsxSearchResult>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val parsed = parseExtensionObject(obj) ?: continue
                if (seen.add(parsed.id.lowercase())) {
                    out.add(parsed)
                }
            }
            return out
        }

        /**
         * Parses a single-extension response (`/api/{namespace}/{name}/latest` or `/{version}`).
         * Extracts real `downloadSizes` map when present in the API response.
         */
        fun parseExtensionDetailResponse(rawJson: String): OpenVsxSearchResult? {
            val obj = JSONObject(rawJson)
            if (obj.has("error") && !obj.has("name")) return null
            return parseExtensionObject(obj)
        }

        private fun parseExtensionObject(obj: JSONObject): OpenVsxSearchResult? {
            val namespace = obj.optString("namespace", "").trim()
            val name = obj.optString("name", "").trim()
            if (namespace.isEmpty() || name.isEmpty()) return null
            val id = "$namespace.$name"
            val displayName = obj.optString("displayName", "").trim().ifEmpty { name }
            val version = obj.optString("version", "").trim()
            val filesObj = obj.optJSONObject("files")
            val iconUrl = filesObj?.optString("icon", "")?.trim()?.takeIf { it.isNotEmpty() }
            val downloadUrl = filesObj?.optString("download", "")?.trim()?.takeIf { it.isNotEmpty() }
            val sizeBytes = extractDownloadSizeBytes(obj)
            return OpenVsxSearchResult(
                id = id,
                namespace = namespace,
                name = name,
                displayName = displayName,
                version = version,
                iconUrl = iconUrl,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes
            )
        }

        /**
         * Extracts real byte size from `downloadSizes` map if present on Open VSX detail responses
         * (`downloadSizes["universal"]` when universal, or `downloadSizes["linux-arm64"]` / first positive value).
         */
        internal fun extractDownloadSizeBytes(obj: JSONObject): Long? {
            val sizesObj = obj.optJSONObject("downloadSizes") ?: return null
            val targetPlatform = obj.optString("targetPlatform", "").trim()
            val preferredKeys = listOfNotNull(
                targetPlatform.takeIf { it.isNotEmpty() },
                "universal",
                "linux-arm64"
            )
            for (k in preferredKeys) {
                val value = sizesObj.optLong(k, -1L)
                if (value > 0L) return value
            }
            val keys = sizesObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = sizesObj.optLong(key, -1L)
                if (value > 0L) return value
            }
            return null
        }
    }
}
