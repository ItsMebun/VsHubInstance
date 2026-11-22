package com.example

import android.net.Uri

/**
 * Pure circuit breaker and resume decision helpers for the WebView renderer and navigation.
 */
class WebViewCrashGuard(
    private val maxCrashesInWindow: Int = MAX_CRASHES_IN_WINDOW,
    private val crashWindowMs: Long = CRASH_WINDOW_MS
) {
    enum class ResumeAction {
        NONE,
        PROBE_SERVER,
        RELOAD_WORKBENCH
    }

    companion object {
        const val MAX_CRASHES_IN_WINDOW = 3
        const val CRASH_WINDOW_MS = 60_000L
        const val PROBE_AFTER_BG_MS = 60_000L
        const val RELOAD_AFTER_BG_MS = 300_000L

        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "0.0.0.0", "10.0.2.2")

        fun decideResumeAction(
            backgroundDurationMs: Long,
            hasLoadedWorkbench: Boolean,
            hasPendingExternalFlow: Boolean
        ): ResumeAction {
            if (!hasLoadedWorkbench || hasPendingExternalFlow || backgroundDurationMs < PROBE_AFTER_BG_MS) {
                return ResumeAction.NONE
            }
            return if (backgroundDurationMs >= RELOAD_AFTER_BG_MS) {
                ResumeAction.RELOAD_WORKBENCH
            } else {
                ResumeAction.PROBE_SERVER
            }
        }

        fun isLoopbackUri(uri: Uri?): Boolean {
            if (uri == null) return false
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https" && scheme != "ws" && scheme != "wss") {
                return false
            }
            return isLoopbackHost(uri.host)
        }

        fun isLoopbackUriString(urlString: String?): Boolean {
            if (urlString.isNullOrBlank()) return false
            return try {
                isLoopbackUri(Uri.parse(urlString))
            } catch (_: Exception) {
                false
            }
        }

        fun isLoopbackHost(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            val normalized = host.lowercase().trimEnd('.')
            return normalized in LOOPBACK_HOSTS || normalized.endsWith(".localhost")
        }
    }

    private val crashTimestampsMs = ArrayDeque<Long>()

    @Synchronized
    fun recordCrashAndShouldAutoReload(nowMs: Long): Boolean {
        while (crashTimestampsMs.isNotEmpty() && (nowMs - crashTimestampsMs.first()) > crashWindowMs) {
            crashTimestampsMs.removeFirst()
        }
        crashTimestampsMs.addLast(nowMs)
        return crashTimestampsMs.size < maxCrashesInWindow
    }

    @Synchronized
    fun recentCrashCount(nowMs: Long): Int {
        while (crashTimestampsMs.isNotEmpty() && (nowMs - crashTimestampsMs.first()) > crashWindowMs) {
            crashTimestampsMs.removeFirst()
        }
        return crashTimestampsMs.size
    }

    @Synchronized
    fun reset() {
        crashTimestampsMs.clear()
    }
}
