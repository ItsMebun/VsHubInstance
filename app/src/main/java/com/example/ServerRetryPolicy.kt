package com.example

import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Pure retry, failure-classification, and backoff strategy for [ServerProcess].
 *
 * Keeps crash restarts bounded with jitter, resets the crash budget once a server run
 * stays healthy past [HEALTHY_UPTIME_RESET_MS], and stops immediately on permanent errors
 * instead of wasting startup retries.
 */
object ServerRetryPolicy {
    enum class FailureKind {
        TRANSIENT,
        PERMANENT
    }

    const val MAX_RETRIES = 4
    const val BASE_BACKOFF_MS = 800L
    const val MAX_BACKOFF_MS = 10_000L
    const val HEALTHY_UPTIME_RESET_MS = 60_000L
    const val READINESS_TIMEOUT_MS = 60_000L

    private val PERMANENT_EXIT_CODES = setOf(126, 127)

    private val PERMANENT_STDERR_MARKERS = listOf(
        "checksum mismatch",
        "cannot execute binary file",
        "cannot link executable",
        "not found: needed by",
        "exec format error",
        "eacces",
        "enoexec",
        "bad option",
        "invalid flag",
        "server main entry file not found",
        "syntaxerror:"
    )

    fun classifyFailure(
        exitCode: Int,
        stderrTail: String,
        serverMainExists: Boolean = true,
        nodeExecutableValid: Boolean = true
    ): FailureKind {
        if (!serverMainExists || !nodeExecutableValid) {
            return FailureKind.PERMANENT
        }
        if (exitCode in PERMANENT_EXIT_CODES) {
            return FailureKind.PERMANENT
        }
        val lower = stderrTail.lowercase()
        if (PERMANENT_STDERR_MARKERS.any { lower.contains(it) }) {
            return FailureKind.PERMANENT
        }
        return FailureKind.TRANSIENT
    }

    /**
     * Computes exponential backoff with +/-25% jitter for 1-based [attempt].
     * [randomUnit] must be in [0.0, 1.0].
     */
    fun computeBackoffMs(attempt: Int, randomUnit: Double = Math.random()): Long {
        val safeAttempt = attempt.coerceAtLeast(1)
        val exp = (safeAttempt - 1).coerceAtMost(6)
        val raw = (BASE_BACKOFF_MS shl exp).coerceAtMost(MAX_BACKOFF_MS)
        val jitterFactor = 0.75 + 0.50 * randomUnit.coerceIn(0.0, 1.0)
        return min(MAX_BACKOFF_MS, (raw * jitterFactor).roundToLong()).coerceAtLeast(250L)
    }

    fun shouldResetCrashCounter(readyAtMs: Long, exitedAtMs: Long): Boolean {
        if (readyAtMs <= 0L || exitedAtMs <= readyAtMs) return false
        return (exitedAtMs - readyAtMs) >= HEALTHY_UPTIME_RESET_MS
    }
}
