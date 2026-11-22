package com.example

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log

/**
 * Coordinates Android 11+ (API 30+) MANAGE_EXTERNAL_STORAGE checks and Settings navigation
 * across cold-start prompting in HubActivity and the Open Folder fallback flow in InstanceActivity.
 */
object AllFilesAccessHelper {
    private const val TAG = "AllFilesAccessHelper"

    @Volatile
    internal var hasRequestedAllFilesAccessThisProcess: Boolean = false

    @Volatile
    internal var externalStorageManagerOverride: (() -> Boolean)? = null

    fun hasAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        externalStorageManagerOverride?.let { return it() }
        return try {
            Environment.isExternalStorageManager()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query isExternalStorageManager()", e)
            false
        }
    }

    fun buildInitialDocumentsTreeUri(): Uri =
        DocumentsContract.buildDocumentUri(
            StoragePathResolver.EXTERNAL_STORAGE_AUTHORITY,
            "primary:${Environment.DIRECTORY_DOCUMENTS}"
        )

    fun resolveExternalStorageRootPath(): String? {
        return try {
            Environment.getExternalStorageDirectory()?.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve external storage directory", e)
            null
        }
    }

    fun requestOnColdStartIfNeeded(
        context: Context,
        starter: (Intent) -> Unit = { context.startActivity(it) }
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (hasRequestedAllFilesAccessThisProcess || hasAllFilesAccess()) return false
        hasRequestedAllFilesAccessThisProcess = true
        Log.i(TAG, "Requesting All files access once for this process on cold start")
        return launchSettings(context, starter)
    }

    fun launchSettings(
        context: Context,
        starter: (Intent) -> Unit = { context.startActivity(it) }
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val appIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        try {
            starter(appIntent)
            return true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Per-app All files access Settings action not found; trying generic settings", e)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open per-app All files access settings; trying fallback", e)
        }

        val fallbackIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        return try {
            starter(fallbackIntent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.e(TAG, "All files access settings activity not found", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open fallback All files access settings", e)
            false
        }
    }
}
