package com.example

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight persistent crash, WebView console error, and server-exit ring logger.
 * Writes under `filesDir/logs/vscodium_crash.log` so diagnostics work without ADB access.
 */
object CrashLogger {
    private const val TAG = "CrashLogger"
    private const val LOG_DIR_NAME = "logs"
    private const val LOG_FILE_NAME = "vscodium_crash.log"
    private const val MAX_LOG_BYTES = 128 * 1024L
    private const val KEEP_LINES_ON_ROTATE = 250

    private val lock = Any()
    private val defaultHandlerInstalled = AtomicBoolean(false)

    private fun utcTimestamp(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    internal fun logFile(context: Context): File {
        val dir = File(context.filesDir, LOG_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, LOG_FILE_NAME)
    }

    fun installDefaultHandler(context: Context) {
        if (!defaultHandlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext ?: context
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                log(
                    context = appContext,
                    category = "UNCAUGHT_EXCEPTION",
                    message = "Thread=${thread.name} (${throwable.javaClass.simpleName}: ${throwable.message})",
                    throwable = throwable
                )
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun log(
        context: Context?,
        category: String,
        message: String,
        throwable: Throwable? = null
    ) {
        val cleanCategory = category.trim().ifEmpty { "APP" }
        val cleanMessage = message.trim()
        val entry = buildString {
            append('[')
            append(utcTimestamp())
            append("] [")
            append(cleanCategory)
            append("] ")
            append(cleanMessage)
            if (throwable != null) {
                append('\n')
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                append(sw.toString().trimEnd())
            }
        }

        if (throwable != null) {
            Log.e(TAG, "[$cleanCategory] $cleanMessage", throwable)
        } else {
            Log.w(TAG, "[$cleanCategory] $cleanMessage")
        }

        if (context == null) return
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            try {
                val file = logFile(appContext)
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    val kept = file.readLines(Charsets.UTF_8).takeLast(KEEP_LINES_ON_ROTATE)
                    file.writeText(kept.joinToString("\n") + "\n", Charsets.UTF_8)
                }
                file.appendText(entry + "\n", Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }
    }

    fun readTail(context: Context?, maxLines: Int = 50): String {
        if (context == null || maxLines <= 0) return ""
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            return try {
                val file = logFile(appContext)
                if (!file.exists()) return ""
                file.readLines(Charsets.UTF_8).takeLast(maxLines).joinToString("\n")
            } catch (_: Throwable) {
                ""
            }
        }
    }
}
