package com.example

import android.os.Build
import android.os.FileObserver
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Coordinates file-based IPC in `<ipcDir>` for:
 * - Folder chooser requests from `vscodium-open-folder` (`pick-folder.req` / `pick-folder.res`)
 * - Return to Hub command (`action: "returnToHub"`)
 * - Folder tracker state (`active-folder.json`, `session-epoch.txt`, `flush-folder.req` / `.ack`)
 */
class FolderPickerIpc(
    private val ipcDir: File,
    private val onRequest: (requestId: String) -> Unit,
    private val onReturnToHub: (() -> Unit)?,
    private val onActiveFolderReport: ((report: ActiveFolderReport) -> Unit)? = null,
    private val onOpenExternalUrl: ((url: String) -> Unit)? = null,
    private val onNativeExecError: ((report: NativeExecErrorReport) -> Unit)? = null,
    private val onMissingDep: ((report: MissingDepReport) -> Unit)? = null
) {
    constructor(
        ipcDir: File,
        onRequest: (requestId: String) -> Unit,
        onReturnToHub: (() -> Unit)?
    ) : this(ipcDir, onRequest, onReturnToHub, null, null, null, null)

    constructor(
        ipcDir: File,
        onRequest: (requestId: String) -> Unit
    ) : this(ipcDir, onRequest, null, null, null, null, null)

    data class ActiveFolderReport(
        val folder: ActiveFolder?,
        val epoch: Int
    )

    data class NativeExecErrorReport(
        val id: String,
        val file: String,
        val arch: String,
        val osFormat: String,
        val libc: String,
        val interp: String,
        val reason: String,
        val supported: String,
        val extensionId: String,
        val message: String
    )

    data class MissingDepReport(
        val id: String,
        val kind: String,
        val module: String,
        val extensionId: String,
        val command: String,
        val detail: String
    )

    companion object {
        private const val TAG = "FolderPickerIpc"
        private const val REQ_FILE = "pick-folder.req"
        private const val RES_FILE = "pick-folder.res"
        private const val RES_TMP_FILE = "pick-folder.res.tmp"
        const val OPEN_URL_REQ_FILE = "open-url.req"
        const val NATIVE_EXEC_ERROR_REQ_FILE = "native-exec-error.req"
        const val MISSING_DEP_REQ_FILE = "missing-dep.req"

        const val ACTIVE_FOLDER_FILE = "active-folder.json"
        const val SESSION_EPOCH_FILE = "session-epoch.txt"
        const val FLUSH_REQ_FILE = "flush-folder.req"
        const val FLUSH_ACK_FILE = "flush-folder.ack"

        const val MODE_DIALOG = "dialog"
        const val ACTION_PICK_FOLDER = "pickFolder"
        const val ACTION_RETURN_TO_HUB = "returnToHub"
        const val ACTION_OPEN_URL = "openUrl"
        const val ACTION_NATIVE_EXEC_ERROR = "nativeExecError"
        const val ACTION_MISSING_DEP = "missingDep"

        fun writeAtomicText(target: File, content: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }

        fun writeSessionEpoch(ipcDir: File, epoch: Int) {
            try {
                if (!ipcDir.exists()) ipcDir.mkdirs()
                writeAtomicText(File(ipcDir, SESSION_EPOCH_FILE), epoch.coerceAtLeast(0).toString())
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing session epoch $epoch", e)
            }
        }

        fun hasActiveFolderReport(ipcDir: File): Boolean =
            try {
                File(ipcDir, ACTIVE_FOLDER_FILE).exists()
            } catch (_: Exception) {
                false
            }

        fun readActiveFolderReport(ipcDir: File): ActiveFolderReport? {
            return try {
                val file = File(ipcDir, ACTIVE_FOLDER_FILE)
                if (!file.exists()) return null
                val raw = file.readText(Charsets.UTF_8).trim()
                if (raw.isEmpty()) return null
                val json = JSONObject(raw)
                if (!json.has("epoch")) return null
                val epoch = json.optInt("epoch", -1)
                if (epoch < 0) return null

                if (json.isNull("path")) {
                    return ActiveFolderReport(folder = null, epoch = epoch)
                }
                val parsed = ActiveFolder.fromJson(json) ?: return null
                ActiveFolderReport(folder = parsed, epoch = epoch)
            } catch (_: Exception) {
                null
            }
        }

        fun clearActiveFolderReport(ipcDir: File) {
            try {
                listOf(
                    ACTIVE_FOLDER_FILE,
                    "$ACTIVE_FOLDER_FILE.tmp",
                    FLUSH_REQ_FILE,
                    "$FLUSH_REQ_FILE.tmp",
                    FLUSH_ACK_FILE,
                    "$FLUSH_ACK_FILE.tmp"
                ).forEach { File(ipcDir, it).delete() }
            } catch (_: Exception) {}
        }

        /**
         * Rule R6: Requests an immediate flush from `vscodium-folder-tracker` and waits up to
         * [timeoutMs] (default 1000ms) for its ack. Returns `true` if acked in time, `false` otherwise.
         */
        suspend fun requestTrackerFlushAndAwaitAck(
            ipcDir: File,
            timeoutMs: Long = 1000L
        ): Boolean = withContext(Dispatchers.IO) {
            try {
                if (!ipcDir.exists()) ipcDir.mkdirs()
                val ackFile = File(ipcDir, FLUSH_ACK_FILE)
                val reqFile = File(ipcDir, FLUSH_REQ_FILE)
                ackFile.delete()

                val reqId = "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
                val payload = JSONObject().put("id", reqId).toString()
                writeAtomicText(reqFile, payload)

                val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
                while (System.currentTimeMillis() <= deadline) {
                    if (ackFile.exists()) {
                        val matches = try {
                            val raw = ackFile.readText(Charsets.UTF_8).trim()
                            JSONObject(raw).optString("id") == reqId
                        } catch (_: Exception) {
                            false
                        }
                        if (matches) {
                            ackFile.delete()
                            reqFile.delete()
                            return@withContext true
                        }
                    }
                    delay(25L)
                }
                reqFile.delete()
                false
            } catch (e: Exception) {
                Log.w(TAG, "Tracker flush failed: ${e.message}")
                false
            }
        }
    }

    internal data class ParsedIpcRequest(
        val id: String,
        val action: String
    )

    private var observer: FileObserver? = null
    private var pollerJob: Job? = null
    private val lock = Any()
    @Volatile
    private var lastObservedReportDigest: String? = null

    fun start(scope: CoroutineScope) {
        ensureIpcDir()

        val targetFile = File(ipcDir, REQ_FILE)
        val openUrlReqFile = File(ipcDir, OPEN_URL_REQ_FILE)
        val nativeExecErrReqFile = File(ipcDir, NATIVE_EXEC_ERROR_REQ_FILE)
        val missingDepReqFile = File(ipcDir, MISSING_DEP_REQ_FILE)
        val activeFolderFile = File(ipcDir, ACTIVE_FOLDER_FILE)
        val eventMask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE

        observer = createObserver(eventMask).apply {
            startWatching()
        }

        pollerJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                if (targetFile.exists()) {
                    checkAndProcessRequest()
                }
                if (openUrlReqFile.exists()) {
                    checkAndProcessOpenUrlRequest()
                }
                if (nativeExecErrReqFile.exists()) {
                    checkAndProcessNativeExecErrorRequest()
                }
                if (missingDepReqFile.exists()) {
                    checkAndProcessMissingDepRequest()
                }
                if (activeFolderFile.exists()) {
                    checkActiveFolderReport()
                }
                delay(200)
            }
        }

        scope.launch(Dispatchers.IO) {
            checkAndProcessRequest()
            checkAndProcessOpenUrlRequest()
            checkAndProcessNativeExecErrorRequest()
            checkAndProcessMissingDepRequest()
            checkActiveFolderReport()
        }
    }

    private fun createObserver(eventMask: Int): FileObserver {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(ipcDir, eventMask) {
                override fun onEvent(event: Int, path: String?) {
                    handleObserverEvent(path)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(ipcDir.absolutePath, eventMask) {
                override fun onEvent(event: Int, path: String?) {
                    handleObserverEvent(path)
                }
            }
        }
    }

    private fun handleObserverEvent(path: String?) {
        val currentPoller = pollerJob ?: return
        if (!currentPoller.isActive) return
        if (path == REQ_FILE) {
            checkAndProcessRequest()
        } else if (path == OPEN_URL_REQ_FILE) {
            checkAndProcessOpenUrlRequest()
        } else if (path == NATIVE_EXEC_ERROR_REQ_FILE) {
            checkAndProcessNativeExecErrorRequest()
        } else if (path == MISSING_DEP_REQ_FILE) {
            checkAndProcessMissingDepRequest()
        } else if (path == ACTIVE_FOLDER_FILE) {
            checkActiveFolderReport()
        }
    }

    private fun checkActiveFolderReport() {
        val callback = onActiveFolderReport ?: return
        val file = File(ipcDir, ACTIVE_FOLDER_FILE)
        if (!file.exists()) return
        val digest = try {
            "${file.lastModified()}:${file.readText(Charsets.UTF_8)}"
        } catch (_: Exception) {
            return
        }
        if (digest == lastObservedReportDigest) return
        val report = readActiveFolderReport(ipcDir) ?: return
        lastObservedReportDigest = digest
        callback(report)
    }

    fun stop() {
        observer?.stopWatching()
        observer = null
        pollerJob?.cancel()
        pollerJob = null
    }

    @JvmOverloads
    fun sendResponse(
        requestId: String,
        resolvedPath: String?,
        mode: String? = null,
        defaultPath: String? = null
    ) {
        synchronized(lock) {
            ensureIpcDir()
            val tmpFile = File(ipcDir, RES_TMP_FILE)
            val resFile = File(ipcDir, RES_FILE)

            try {
                val json = JSONObject().apply {
                    put("id", requestId)
                    if (resolvedPath != null) {
                        put("path", resolvedPath)
                    } else {
                        put("path", JSONObject.NULL)
                    }
                    if (!mode.isNullOrBlank()) {
                        put("mode", mode)
                    }
                    if (!defaultPath.isNullOrBlank()) {
                        put("defaultPath", defaultPath)
                    }
                }

                tmpFile.writeText(json.toString(), Charsets.UTF_8)
                if (tmpFile.renameTo(resFile)) {
                    Log.i(TAG, "Successfully wrote IPC response for request $requestId: path=$resolvedPath, mode=$mode")
                } else {
                    tmpFile.copyTo(resFile, overwrite = true)
                    tmpFile.delete()
                    Log.i(TAG, "Copied IPC response for request $requestId: path=$resolvedPath, mode=$mode")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to write IPC response for request $requestId", e)
            }
        }
    }

    private fun checkAndProcessRequest() {
        synchronized(lock) {
            val reqFile = File(ipcDir, REQ_FILE)
            if (!reqFile.exists()) return

            val content = try {
                reqFile.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read request file", e)
                return
            }

            val parsed = parseRequest(content)
            if (parsed == null) {
                val ageMs = System.currentTimeMillis() - reqFile.lastModified()
                if (ageMs in 0L..250L) {
                    return
                }
                try {
                    reqFile.delete()
                } catch (_: Exception) {}
                Log.w(TAG, "Ignored malformed IPC request: $content")
                return
            }

            try {
                reqFile.delete()
            } catch (_: Exception) {}

            if (parsed.action == ACTION_RETURN_TO_HUB) {
                Log.i(TAG, "Received returnToHub IPC request: ${parsed.id}")
                sendResponse(parsed.id, null)
                onReturnToHub?.invoke()
            } else {
                Log.i(TAG, "Received folder picker request: ${parsed.id}")
                onRequest(parsed.id)
            }
        }
    }

    private fun checkAndProcessOpenUrlRequest() {
        val urlToOpen: String? = synchronized(lock) {
            val reqFile = File(ipcDir, OPEN_URL_REQ_FILE)
            if (!reqFile.exists()) return

            val content = try {
                reqFile.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read open-url request file", e)
                return
            }

            val parsedUrl = parseOpenUrlRequest(content)
            if (parsedUrl == null) {
                val ageMs = System.currentTimeMillis() - reqFile.lastModified()
                if (ageMs in 0L..250L) {
                    return
                }
                try {
                    reqFile.delete()
                } catch (_: Exception) {}
                Log.w(TAG, "Ignored malformed open-url IPC request: $content")
                return
            }

            try {
                reqFile.delete()
            } catch (_: Exception) {}
            parsedUrl
        }

        if (urlToOpen != null) {
            Log.i(TAG, "Received openUrl IPC request: $urlToOpen")
            onOpenExternalUrl?.invoke(urlToOpen)
        }
    }

    private fun ensureIpcDir() {
        if (!ipcDir.exists()) {
            ipcDir.mkdirs()
        }
        ipcDir.setReadable(true, true)
        ipcDir.setWritable(true, true)
        ipcDir.setExecutable(true, true)
    }

    internal fun parseRequestId(jsonStr: String): String? = parseRequest(jsonStr)?.id

    internal fun parseRequest(jsonStr: String): ParsedIpcRequest? {
        return try {
            val json = JSONObject(jsonStr)
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val action = json.optString("action", ACTION_PICK_FOLDER).ifBlank { ACTION_PICK_FOLDER }
            ParsedIpcRequest(id = id, action = action)
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseOpenUrlRequest(jsonStr: String): String? {
        return try {
            val json = JSONObject(jsonStr)
            val url = json.optString("url").trim()
            if (url.isEmpty()) return null
            val uri = java.net.URI(url)
            val scheme = uri.scheme?.lowercase()
            if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
                return null
            }
            url
        } catch (_: Exception) {
            null
        }
    }

    private fun checkAndProcessNativeExecErrorRequest() {
        val parsedReport: NativeExecErrorReport? = synchronized(lock) {
            val reqFile = File(ipcDir, NATIVE_EXEC_ERROR_REQ_FILE)
            if (!reqFile.exists()) return
            val content = try {
                reqFile.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read native exec error IPC file", e)
                return
            }
            val parsed = parseNativeExecErrorRequest(content)
            if (parsed == null) {
                val ageMs = System.currentTimeMillis() - reqFile.lastModified()
                if (ageMs in 0L..250L) {
                    return
                }
                try { reqFile.delete() } catch (_: Exception) {}
                Log.w(TAG, "Ignored malformed native-exec-error IPC request: $content")
                return
            }
            try { reqFile.delete() } catch (_: Exception) {}
            parsed
        }
        if (parsedReport != null) {
            Log.w(TAG, "Native binary blocked by runtime shim: ${parsedReport.file} (${parsedReport.reason})")
            onNativeExecError?.invoke(parsedReport)
        }
    }

    internal fun parseNativeExecErrorRequest(jsonStr: String): NativeExecErrorReport? {
        return try {
            val json = JSONObject(jsonStr)
            val file = json.optString("file", "").trim()
            val message = json.optString("message", "").trim()
            if (file.isEmpty() && message.isEmpty()) return null
            NativeExecErrorReport(
                id = json.optString("id", "").trim(),
                file = file,
                arch = json.optString("arch", "unknown").trim(),
                osFormat = json.optString("osFormat", "unknown").trim(),
                libc = json.optString("libc", "unknown").trim(),
                interp = json.optString("interp", "").trim(),
                reason = json.optString("reason", "").trim(),
                supported = json.optString("supported", ExtensionBinaryCompatibility.SUPPORTED_SUMMARY).trim(),
                extensionId = json.optString("extensionId", "").trim(),
                message = message
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun checkAndProcessMissingDepRequest() {
        val parsedReport: MissingDepReport? = synchronized(lock) {
            val reqFile = File(ipcDir, MISSING_DEP_REQ_FILE)
            if (!reqFile.exists()) return
            val content = try {
                reqFile.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read missing-dep IPC file", e)
                return
            }
            val parsed = parseMissingDepRequest(content)
            if (parsed == null) {
                val ageMs = System.currentTimeMillis() - reqFile.lastModified()
                if (ageMs in 0L..250L) {
                    return
                }
                try { reqFile.delete() } catch (_: Exception) {}
                Log.w(TAG, "Ignored malformed missing-dep IPC request: $content")
                return
            }
            try { reqFile.delete() } catch (_: Exception) {}
            parsed
        }
        if (parsedReport != null) {
            Log.i(TAG, "Received missing-dep IPC request: kind=${parsedReport.kind} module=${parsedReport.module}")
            onMissingDep?.invoke(parsedReport)
        }
    }

    internal fun parseMissingDepRequest(jsonStr: String): MissingDepReport? {
        return try {
            val json = JSONObject(jsonStr)
            val module = json.optString("module", "").trim()
            if (module.isEmpty()) return null
            MissingDepReport(
                id = json.optString("id", "").trim(),
                kind = json.optString("kind", "node").trim().ifEmpty { "node" },
                module = module,
                extensionId = json.optString("extensionId", "").trim(),
                command = json.optString("command", "").trim(),
                detail = json.optString("detail", "").trim()
            )
        } catch (_: Exception) {
            null
        }
    }
}
