package com.example

/**
 * Checks the installed Android System WebView Chromium major version against the
 * minimum recommended version for VS Code's modern CSS/JS workbench.
 *
 * Adapted cleanly from VSCodroid's WebViewVersion concept (MIT License).
 */
object WebViewVersionGuard {
    const val MINIMUM_CHROME_MAJOR = 125

    fun parseMajorVersion(versionName: String?): Int? {
        if (versionName.isNullOrBlank()) return null
        return versionName.trim().substringBefore('.').toIntOrNull()
    }

    fun isOutdated(versionName: String?): Boolean {
        val major = parseMajorVersion(versionName) ?: return false
        return major < MINIMUM_CHROME_MAJOR
    }

    fun shouldShowWarningOncePerVersion(versionName: String?, lastWarnedVersion: String?): Boolean {
        if (versionName.isNullOrBlank()) return false
        if (!isOutdated(versionName)) return false
        return versionName != lastWarnedVersion
    }
}
