package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * UI/form item representing a selected or synced VSCodium extension.
 *
 * - [id]: Canonical `publisher.extension` identifier (with optional `@version` suffix).
 * - [name]: Display name when known, falling back to [id] until metadata loads.
 * - [sizeBytes]: VSIX download size or on-disk size in bytes if known, or `null` when unknown.
 * - [isInstalled]: `true` when reported as currently installed on disk in the instance.
 * - [inDesiredSet]: `true` when included in the instance's desired manifest.
 * - [version]: Version string when known.
 * - [enabled]: Whether the extension is enabled in the two-way enablement manifest.
 */
data class SelectedExtension(
    val id: String,
    val name: String = id,
    val sizeBytes: Long? = null,
    val isInstalled: Boolean = false,
    val inDesiredSet: Boolean = true,
    val version: String = "",
    val enabled: Boolean = true,
    val targetPlatform: String? = null,
    val forceReinstall: Boolean = false
)

data class OpenVsxSearchResult(
    val id: String,
    val namespace: String,
    val name: String,
    val displayName: String,
    val version: String,
    val iconUrl: String?,
    val downloadUrl: String?,
    val sizeBytes: Long? = null,
    val downloadCount: Long = 0L,
    val averageRating: Double? = null,
    val reviewCount: Int = 0,
    val description: String = "",
    val readmeUrl: String? = null,
    val license: String? = null,
    val repositoryUrl: String? = null,
    val homepageUrl: String? = null,
    val targetPlatform: String? = null,
    val downloads: Map<String, String> = emptyMap(),
    val allVersions: Map<String, String> = emptyMap(),
    val dependencies: List<String> = emptyList(),
    val bundledExtensions: List<String> = emptyList()
)

data class OpenVsxSearchPage(
    val results: List<OpenVsxSearchResult>,
    val offset: Int,
    val totalSize: Int
) {
    val hasMore: Boolean get() = offset + results.size < totalSize
}

class OpenVsxException(
    message: String,
    val isOffline: Boolean = false,
    val isRateLimited: Boolean = false,
    val retryAfterSeconds: Int? = null,
    val httpCode: Int? = null,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Free Open VSX HTTP client, response parser, VSIX downloader, extension ID validator, and caches.
 */
class OpenVsxClient(
    private val httpTransport: HttpTransport = DefaultHttpTransport(),
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS
) {
    interface HttpTransport {
        fun getText(url: String, timeoutMs: Int): String
        fun headContentLength(url: String, timeoutMs: Int): Long?
        fun getBytes(url: String, timeoutMs: Int): ByteArray?
        fun downloadFile(
            url: String,
            destFile: File,
            timeoutMs: Int,
            onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
        ) {
            val bytes = getBytes(url, timeoutMs)
                ?: throw OpenVsxException("Failed to download $url")
            destFile.parentFile?.mkdirs()
            FileOutputStream(destFile).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            onProgress?.invoke(bytes.size.toLong(), bytes.size.toLong())
        }
    }

    class DefaultHttpTransport : HttpTransport {
        override fun getText(url: String, timeoutMs: Int): String {
            val conn = openFollowedConnection(url, method = "GET", timeoutMs = timeoutMs, accept = "application/json,text/markdown,text/plain,*/*")
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw buildHttpException(conn, code)
                }
                return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: OpenVsxException) {
                throw e
            } catch (e: IOException) {
                throw classifyIoException(e)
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
            val conn = openFollowedConnection(url, method = "GET", timeoutMs = timeoutMs, accept = "image/*,*/*")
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

        override fun downloadFile(
            url: String,
            destFile: File,
            timeoutMs: Int,
            onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?
        ) {
            val conn = openFollowedConnection(
                initialUrl = url,
                method = "GET",
                timeoutMs = timeoutMs.coerceAtLeast(DOWNLOAD_TIMEOUT_MS),
                accept = "application/octet-stream,application/zip,*/*"
            )
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw buildHttpException(conn, code)
                }
                val totalBytes = conn.contentLengthLong
                destFile.parentFile?.mkdirs()
                val tmp = File(destFile.parentFile, "${destFile.name}.part")
                if (tmp.exists()) tmp.delete()
                var downloaded = 0L
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            downloaded += read
                            onProgress?.invoke(downloaded, totalBytes)
                        }
                        output.fd.sync()
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
                val finalTotal = if (totalBytes > 0L) totalBytes else downloaded
                onProgress?.invoke(downloaded, finalTotal)
            } catch (e: OpenVsxException) {
                throw e
            } catch (e: IOException) {
                throw classifyIoException(e)
            } finally {
                conn.disconnect()
            }
        }

        private fun openFollowedConnection(
            initialUrl: String,
            method: String,
            timeoutMs: Int,
            accept: String = if (method == "GET") "application/json,image/*,*/*" else "*/*"
        ): HttpURLConnection {
            var currentUrl = initialUrl
            var redirects = 0
            while (true) {
                val conn = try {
                    (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = method
                        connectTimeout = timeoutMs
                        readTimeout = timeoutMs
                        instanceFollowRedirects = false
                        setRequestProperty("Accept", accept)
                        setRequestProperty("User-Agent", "VSCodium-Android")
                    }
                } catch (e: IOException) {
                    throw classifyIoException(e)
                }
                val code = try {
                    conn.responseCode
                } catch (e: IOException) {
                    conn.disconnect()
                    throw classifyIoException(e)
                }
                if (code in 300..399 && redirects < MAX_REDIRECTS) {
                    val location = conn.getHeaderField("Location")?.trim()
                    conn.disconnect()
                    if (location.isNullOrEmpty()) {
                        throw OpenVsxException("Redirect without Location header ($code)", httpCode = code)
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                return conn
            }
        }

        private fun buildHttpException(conn: HttpURLConnection, code: Int): OpenVsxException {
            val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
            return if (code == 429) {
                val waitHint = if (retryAfter != null && retryAfter > 0) " Retry after ${retryAfter}s." else ""
                OpenVsxException(
                    message = "Open VSX rate limit reached (HTTP 429).$waitHint",
                    isRateLimited = true,
                    retryAfterSeconds = retryAfter,
                    httpCode = 429
                )
            } else {
                OpenVsxException("Open VSX returned HTTP $code", httpCode = code)
            }
        }

        private fun classifyIoException(e: IOException): OpenVsxException {
            if (e is OpenVsxException) return e
            val offline = e is UnknownHostException ||
                e is java.net.ConnectException ||
                e is java.net.NoRouteToHostException ||
                e is java.net.SocketTimeoutException ||
                (e.message?.contains("Unable to resolve host", ignoreCase = true) == true) ||
                (e.message?.contains("Network is unreachable", ignoreCase = true) == true)
            val msg = if (offline) {
                "Offline or Open VSX unreachable (${e.message ?: "network error"})."
            } else {
                e.message ?: "Network error"
            }
            return OpenVsxException(msg, isOffline = offline, cause = e)
        }
    }

    private val sizeCache = ConcurrentHashMap<String, Long>()
    private val iconCache = ConcurrentHashMap<String, ByteArray>()
    private val detailCache = ConcurrentHashMap<String, OpenVsxSearchResult>()
    private val readmeCache = ConcurrentHashMap<String, String>()

    suspend fun search(query: String, size: Int = DEFAULT_SEARCH_LIMIT): Result<List<OpenVsxSearchResult>> =
        searchPage(query = query, size = size, offset = 0).map { it.results }

    suspend fun searchPage(
        query: String,
        size: Int = BROWSE_PAGE_SIZE,
        offset: Int = 0
    ): Result<OpenVsxSearchPage> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return Result.success(OpenVsxSearchPage(emptyList(), offset = 0, totalSize = 0))
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val safeOffset = offset.coerceAtLeast(0)
                val safeSize = size.coerceIn(1, 50)
                val url = "$BASE_API_URL/-/search?query=$encoded&size=$safeSize&offset=$safeOffset"
                val raw = httpTransport.getText(url, timeoutMs)
                parseSearchPageResponse(raw)
            }
        }
    }

    @JvmOverloads
    suspend fun fetchDetail(
        namespace: String,
        name: String,
        version: String? = null,
        allowUnsupportedFallback: Boolean = true
    ): Result<OpenVsxSearchResult?> {
        val cleanNs = namespace.trim()
        val cleanName = name.trim()
        if (cleanNs.isEmpty() || cleanName.isEmpty()) return Result.success(null)
        val ver = version?.trim().orEmpty()
        val modeTag = if (allowUnsupportedFallback) "any" else "compat"
        val key = "${cleanNs.lowercase()}.${cleanName.lowercase()}@${ver.ifBlank { "latest" }}:$modeTag"
        detailCache[key]?.let { return Result.success(it) }

        return withContext(Dispatchers.IO) {
            runCatching {
                val resolved = resolveCompatibleDetail(
                    cleanNs = cleanNs,
                    cleanName = cleanName,
                    version = ver,
                    allowUnsupportedFallback = allowUnsupportedFallback
                ) ?: return@runCatching null

                val resolvedSize = resolved.sizeBytes ?: resolveSizeBytes(
                    id = resolved.id,
                    version = resolved.version,
                    downloadUrl = resolved.downloadUrl
                )
                if (resolvedSize != null && resolved.version.isNotBlank()) {
                    sizeCache[cacheKey(resolved.id, resolved.version)] = resolvedSize
                }
                val enriched = resolved.copy(sizeBytes = resolvedSize)
                detailCache[key] = enriched
                enriched
            }
        }
    }

    private suspend fun resolveCompatibleDetail(
        cleanNs: String,
        cleanName: String,
        version: String,
        allowUnsupportedFallback: Boolean
    ): OpenVsxSearchResult? {
        // 1. Try platform-specific linux-arm64 endpoint first (/api/{ns}/{name}/linux-arm64[/{ver}]).
        //    Note: Open VSX returns HTTP 404 for universal extensions on platform endpoints.
        val linuxUrl = buildDetailUrl(
            namespace = cleanNs,
            name = cleanName,
            targetPlatform = TARGET_PLATFORM_LINUX_ARM64,
            version = version.ifBlank { null }
        )
        val linuxCandidate = fetchSingleDetailOrNullOn404(linuxUrl)
        if (linuxCandidate != null) {
            val effectiveTp = normalizeTargetPlatform(linuxCandidate.targetPlatform)
                ?: TARGET_PLATFORM_LINUX_ARM64
            if (isSupportedTargetPlatform(effectiveTp) && !linuxCandidate.downloadUrl.isNullOrBlank()) {
                return linuxCandidate.copy(targetPlatform = effectiveTp)
            }
        }

        // 2. Request universal/plain endpoint WITHOUT targetPlatform (/api/{ns}/{name}[/{ver}]).
        //    Note: Plain endpoint tries universal first, then falls back to any platform (e.g. alpine-arm64).
        val plainUrl = buildDetailUrl(
            namespace = cleanNs,
            name = cleanName,
            targetPlatform = null,
            version = version.ifBlank { null }
        )
        val plainCandidate = fetchSingleDetailOrNullOn404(plainUrl) ?: return null
        val plainResolved = resolveFromDownloadsMapIfNeeded(plainCandidate)
        val plainTp = normalizeTargetPlatform(plainResolved.targetPlatform)
            ?: inferTargetPlatformFromPlainResponse(plainResolved)

        if (isSupportedTargetPlatform(plainTp) && !plainResolved.downloadUrl.isNullOrBlank()) {
            return plainResolved.copy(targetPlatform = plainTp)
        }

        // 3. When requesting latest version (version is blank) and the plain endpoint resolved to an
        //    incompatible build (e.g. alpine-arm64 only on latest), scan allVersions newest-first for a
        //    version that DOES ship a linux-arm64 or universal build.
        if (version.isEmpty() && plainResolved.allVersions.isNotEmpty()) {
            val sortedVersions = plainResolved.allVersions.keys
                .asSequence()
                .filter { k ->
                    k.isNotBlank() &&
                        !k.equals("latest", ignoreCase = true) &&
                        !k.equals("pre-release", ignoreCase = true) &&
                        !k.equals(plainResolved.version, ignoreCase = true)
                }
                .sortedWith { a, b -> compareVersions(b, a) }
                .take(MAX_VERSION_PROBE_COUNT)
                .toList()

            for (candVer in sortedVersions) {
                val verLinux = fetchSingleDetailOrNullOn404(
                    buildDetailUrl(cleanNs, cleanName, TARGET_PLATFORM_LINUX_ARM64, candVer)
                )
                if (verLinux != null && !verLinux.downloadUrl.isNullOrBlank()) {
                    val tp = normalizeTargetPlatform(verLinux.targetPlatform) ?: TARGET_PLATFORM_LINUX_ARM64
                    if (isSupportedTargetPlatform(tp)) {
                        return verLinux.copy(targetPlatform = tp)
                    }
                }
                val verPlain = fetchSingleDetailOrNullOn404(
                    buildDetailUrl(cleanNs, cleanName, null, candVer)
                )?.let { resolveFromDownloadsMapIfNeeded(it) }
                if (verPlain != null && !verPlain.downloadUrl.isNullOrBlank()) {
                    val tp = normalizeTargetPlatform(verPlain.targetPlatform)
                        ?: inferTargetPlatformFromPlainResponse(verPlain)
                    if (isSupportedTargetPlatform(tp)) {
                        return verPlain.copy(targetPlatform = tp)
                    }
                }
            }
        }

        // 4. Nothing compatible exists. Update checks must never return unsupported builds;
        //    initial installs fall back to the available build so the warning badge can surface.
        if (!allowUnsupportedFallback) {
            return null
        }
        return plainResolved.copy(targetPlatform = plainTp)
    }

    private fun fetchSingleDetailOrNullOn404(url: String): OpenVsxSearchResult? {
        return try {
            val raw = httpTransport.getText(url, timeoutMs)
            parseExtensionDetailResponse(raw)
        } catch (e: OpenVsxException) {
            if (e.httpCode == 404) {
                null
            } else {
                throw e
            }
        }
    }

    private fun resolveFromDownloadsMapIfNeeded(candidate: OpenVsxSearchResult): OpenVsxSearchResult {
        val currentTp = normalizeTargetPlatform(candidate.targetPlatform)
        if (isSupportedTargetPlatform(currentTp) && !candidate.downloadUrl.isNullOrBlank()) {
            return candidate.copy(targetPlatform = currentTp)
        }
        val dlMap = candidate.downloads
        if (dlMap.isEmpty()) return candidate
        val linuxDl = dlMap[TARGET_PLATFORM_LINUX_ARM64]?.takeIf { it.isNotBlank() }
        if (linuxDl != null) {
            return candidate.copy(
                downloadUrl = linuxDl,
                targetPlatform = TARGET_PLATFORM_LINUX_ARM64
            )
        }
        val uniDl = dlMap[TARGET_PLATFORM_UNIVERSAL]?.takeIf { it.isNotBlank() }
        if (uniDl != null) {
            return candidate.copy(
                downloadUrl = uniDl,
                targetPlatform = TARGET_PLATFORM_UNIVERSAL
            )
        }
        return candidate
    }

    private fun inferTargetPlatformFromPlainResponse(candidate: OpenVsxSearchResult): String? {
        val normalized = normalizeTargetPlatform(candidate.targetPlatform)
        if (normalized != null) return normalized
        // If Open VSX omits targetPlatform on plain endpoint and has no platform-specific downloads, it's universal.
        val nonUniversalDownloadKeys = candidate.downloads.keys.filter { it != TARGET_PLATFORM_UNIVERSAL }
        if (nonUniversalDownloadKeys.isEmpty()) {
            return TARGET_PLATFORM_UNIVERSAL
        }
        return nonUniversalDownloadKeys.firstOrNull()
    }

    @JvmOverloads
    suspend fun fetchMetadata(
        extensionId: String,
        allowUnsupportedFallback: Boolean = true
    ): Result<OpenVsxSearchResult?> {
        val trimmed = extensionId.trim()
        if (!isValidExtensionId(trimmed)) {
            return Result.success(null)
        }
        val baseId = trimmed.substringBefore('@')
        val version = trimmed.substringAfter('@', "").ifBlank { null }
        val namespace = baseId.substringBefore('.')
        val name = baseId.substringAfter('.')
        return fetchDetail(namespace, name, version, allowUnsupportedFallback = allowUnsupportedFallback)
            .map { it?.copy(id = trimmed) }
    }

    suspend fun fetchReadme(readmeUrl: String?): Result<String?> {
        val url = readmeUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return Result.success(null)
        readmeCache[url]?.let { return Result.success(it) }
        return withContext(Dispatchers.IO) {
            runCatching {
                val text = httpTransport.getText(url, timeoutMs)
                readmeCache[url] = text
                text
            }
        }
    }

    suspend fun downloadVsix(
        downloadUrl: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Result<File> {
        return withContext(Dispatchers.IO) {
            runCatching {
                httpTransport.downloadFile(
                    url = downloadUrl,
                    destFile = destFile,
                    timeoutMs = maxOf(timeoutMs, DOWNLOAD_TIMEOUT_MS),
                    onProgress = onProgress
                )
                destFile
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
        detailCache.clear()
        readmeCache.clear()
    }

    companion object {
        private const val BASE_API_URL = "https://open-vsx.org/api"
        const val DEFAULT_SEARCH_LIMIT = 5
        const val BROWSE_PAGE_SIZE = 20
        const val DEFAULT_TIMEOUT_MS = 6000
        const val DOWNLOAD_TIMEOUT_MS = 30000
        private const val MAX_REDIRECTS = 5
        private const val MAX_ICON_BYTES = 512 * 1024
        private const val MAX_VERSION_PROBE_COUNT = 12

        const val TARGET_PLATFORM_LINUX_ARM64 = "linux-arm64"
        const val TARGET_PLATFORM_UNIVERSAL = "universal"

        val KNOWN_TARGET_PLATFORMS: Set<String> = setOf(
            "win32-x64",
            "win32-arm64",
            "win32-ia32",
            "darwin-x64",
            "darwin-arm64",
            "linux-x64",
            "linux-arm64",
            "linux-armhf",
            "alpine-x64",
            "alpine-arm64",
            "web",
            "universal"
        )

        fun normalizeTargetPlatform(raw: String?): String? {
            val trimmed = raw?.trim()?.lowercase().orEmpty()
            if (trimmed.isEmpty() || trimmed == "undefined" || trimmed == "null") {
                return null
            }
            return trimmed
        }

        fun isSupportedTargetPlatform(raw: String?): Boolean {
            val normalized = normalizeTargetPlatform(raw) ?: return false
            return normalized == TARGET_PLATFORM_LINUX_ARM64 || normalized == TARGET_PLATFORM_UNIVERSAL
        }

        fun isUnsupportedTargetPlatform(raw: String?): Boolean {
            val normalized = normalizeTargetPlatform(raw) ?: return false
            return !isSupportedTargetPlatform(normalized)
        }

        fun isMuslTargetPlatform(raw: String?): Boolean {
            val normalized = normalizeTargetPlatform(raw) ?: return false
            return normalized.startsWith("alpine-")
        }

        internal fun buildDetailUrl(
            namespace: String,
            name: String,
            targetPlatform: String? = null,
            version: String? = null
        ): String {
            val encodedNs = URLEncoder.encode(namespace.trim(), "UTF-8")
            val encodedName = URLEncoder.encode(name.trim(), "UTF-8")
            val tp = normalizeTargetPlatform(targetPlatform)
            val ver = version?.trim()?.takeIf { it.isNotEmpty() }
            return buildString {
                append(BASE_API_URL)
                append('/')
                append(encodedNs)
                append('/')
                append(encodedName)
                if (tp != null && tp != TARGET_PLATFORM_UNIVERSAL) {
                    append('/')
                    append(URLEncoder.encode(tp, "UTF-8"))
                }
                if (ver != null) {
                    append('/')
                    append(URLEncoder.encode(ver, "UTF-8"))
                }
            }
        }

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

        fun parseExtensionsString(raw: String): List<SelectedExtension> {
            val out = mutableListOf<SelectedExtension>()
            val seen = mutableSetOf<String>()
            for (rawLine in raw.lines()) {
                val id = rawLine.trim()
                if (id.isEmpty()) continue
                if (seen.add(id.lowercase())) {
                    val base = id.substringBefore('@')
                    val ver = id.substringAfter('@', "")
                    out.add(
                        SelectedExtension(
                            id = id,
                            name = base,
                            sizeBytes = null,
                            isInstalled = false,
                            inDesiredSet = true,
                            version = ver,
                            enabled = true
                        )
                    )
                }
            }
            return out
        }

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

        fun formatSize(sizeBytes: Long?): String {
            if (sizeBytes == null || sizeBytes <= 0L) return "size unknown"
            val oneMb = 1024.0 * 1024.0
            return if (sizeBytes < 1024L * 1024L) {
                String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0)
            } else {
                String.format(Locale.US, "%.1f MB", sizeBytes / oneMb)
            }
        }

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

        fun formatDownloadCount(count: Long): String {
            if (count <= 0L) return "0"
            return when {
                count >= 1_000_000L -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
                count >= 1_000L -> String.format(Locale.US, "%.1fK", count / 1_000.0)
                else -> count.toString()
            }
        }

        fun formatRating(rating: Double?): String? {
            if (rating == null || rating.isNaN() || rating <= 0.0) return null
            return String.format(Locale.US, "%.1f", rating)
        }

        /**
         * Compares two version strings (e.g. `12.4.0` vs `12.3.1`).
         * Returns > 0 if [a] > [b], < 0 if [a] < [b], 0 if equal.
         */
        fun compareVersions(a: String, b: String): Int {
            val cleanA = a.trim().removePrefix("v").substringBefore('-')
            val cleanB = b.trim().removePrefix("v").substringBefore('-')
            val partsA = cleanA.split('.').map { it.toIntOrNull() ?: 0 }
            val partsB = cleanB.split('.').map { it.toIntOrNull() ?: 0 }
            val len = maxOf(partsA.size, partsB.size)
            for (i in 0 until len) {
                val pa = partsA.getOrElse(i) { 0 }
                val pb = partsB.getOrElse(i) { 0 }
                if (pa != pb) return pa.compareTo(pb)
            }
            val preA = a.substringAfter('-', "")
            val preB = b.substringAfter('-', "")
            if (preA.isEmpty() && preB.isNotEmpty()) return 1
            if (preA.isNotEmpty() && preB.isEmpty()) return -1
            return preA.compareTo(preB)
        }

        fun parseSearchPageResponse(rawJson: String): OpenVsxSearchPage {
            val root = JSONObject(rawJson)
            val offset = root.optInt("offset", 0).coerceAtLeast(0)
            val totalSize = root.optInt("totalSize", 0).coerceAtLeast(0)
            val arr = root.optJSONArray("extensions")
                ?: return OpenVsxSearchPage(emptyList(), offset, totalSize)
            val out = mutableListOf<OpenVsxSearchResult>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val parsed = parseExtensionObject(obj) ?: continue
                if (seen.add(parsed.id.lowercase())) {
                    out.add(parsed)
                }
            }
            return OpenVsxSearchPage(
                results = out,
                offset = offset,
                totalSize = maxOf(totalSize, offset + out.size)
            )
        }

        fun parseSearchResponse(rawJson: String): List<OpenVsxSearchResult> =
            parseSearchPageResponse(rawJson).results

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
            val readmeUrl = filesObj?.optString("readme", "")?.trim()?.takeIf { it.isNotEmpty() }
            val targetPlatform = normalizeTargetPlatform(obj.optString("targetPlatform", ""))
            val downloads = parseStringMap(obj.optJSONObject("downloads"), normalizeKeysLower = true)
            val allVersions = parseStringMap(obj.optJSONObject("allVersions"), normalizeKeysLower = false)
            val sizeBytes = extractDownloadSizeBytes(obj)
            val downloadCount = obj.optLong("downloadCount", 0L).coerceAtLeast(0L)
            val avgRating = if (obj.has("averageRating") && !obj.isNull("averageRating")) {
                obj.optDouble("averageRating", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
            } else null
            val reviewCount = obj.optInt("reviewCount", 0).coerceAtLeast(0)
            val description = obj.optString("description", "").trim()
            val license = obj.optString("license", "").trim().takeIf { it.isNotEmpty() }
            val repoUrl = extractRepositoryUrl(obj.opt("repository"))
            val homepageUrl = obj.optString("homepage", "").trim().takeIf { it.isNotEmpty() }
            val dependencies = parseExtensionRefList(obj.optJSONArray("dependencies"))
            val bundledExtensions = parseExtensionRefList(obj.optJSONArray("bundledExtensions"))

            return OpenVsxSearchResult(
                id = id,
                namespace = namespace,
                name = name,
                displayName = displayName,
                version = version,
                iconUrl = iconUrl,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                downloadCount = downloadCount,
                averageRating = avgRating,
                reviewCount = reviewCount,
                description = description,
                readmeUrl = readmeUrl,
                license = license,
                repositoryUrl = repoUrl,
                homepageUrl = homepageUrl,
                targetPlatform = targetPlatform,
                downloads = downloads,
                allVersions = allVersions,
                dependencies = dependencies,
                bundledExtensions = bundledExtensions
            )
        }

        internal fun parseExtensionRefList(arr: org.json.JSONArray?): List<String> {
            if (arr == null || arr.length() == 0) return emptyList()
            val out = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val raw = when (val item = arr.opt(i)) {
                    is String -> item.trim()
                    is JSONObject -> {
                        val ns = item.optString("namespace", "").trim()
                        val ext = item.optString("extension", item.optString("name", "")).trim()
                        val id = item.optString("id", "").trim()
                        when {
                            ns.isNotEmpty() && ext.isNotEmpty() -> "$ns.$ext"
                            id.isNotEmpty() -> id
                            else -> ""
                        }
                    }
                    else -> ""
                }
                val cleanId = raw.substringBefore('@').trim()
                if (isValidExtensionId(cleanId) && seen.add(cleanId.lowercase())) {
                    out.add(cleanId)
                }
            }
            return out
        }

        private fun parseStringMap(obj: JSONObject?, normalizeKeysLower: Boolean): Map<String, String> {
            if (obj == null) return emptyMap()
            val out = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val cleanKey = if (normalizeKeysLower) {
                    normalizeTargetPlatform(rawKey) ?: continue
                } else {
                    rawKey.trim().takeIf { it.isNotEmpty() } ?: continue
                }
                val value = obj.optString(rawKey, "").trim()
                if (value.isNotEmpty()) {
                    out[cleanKey] = value
                }
            }
            return out
        }

        internal fun extractRepositoryUrl(rawRepo: Any?): String? {
            return when (rawRepo) {
                is String -> rawRepo.trim().takeIf { it.isNotEmpty() }
                is JSONObject -> rawRepo.optString("url", "").trim().takeIf { it.isNotEmpty() }
                else -> null
            }?.let { raw ->
                raw.removePrefix("git+")
                    .removeSuffix(".git")
                    .let { if (it.startsWith("http://") || it.startsWith("https://")) it else null }
            }
        }

        internal fun extractDownloadSizeBytes(obj: JSONObject): Long? {
            val sizesObj = obj.optJSONObject("downloadSizes") ?: return null
            val targetPlatform = normalizeTargetPlatform(obj.optString("targetPlatform", ""))
            val preferredKeys = listOfNotNull(
                targetPlatform,
                TARGET_PLATFORM_LINUX_ARM64,
                TARGET_PLATFORM_UNIVERSAL
            ).distinct()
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
