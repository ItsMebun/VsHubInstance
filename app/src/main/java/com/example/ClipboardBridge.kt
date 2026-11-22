package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface

/**
 * Exposes Android Clipboard read/write operations to the local VSCodium workbench
 * via a per-session random bridge token, avoiding WebView Async Clipboard permission denials.
 *
 * Adapted from VSCodroid (MIT License, https://github.com/rmyndharis/VSCodroid).
 */
class ClipboardBridge(
    private val context: Context,
    private val bridgeToken: String
) {
    companion object {
        private const val TAG = "ClipboardBridge"
        const val JS_INTERFACE_NAME = "VSCodiumClipboardBridge"

        internal fun canCoerceWithoutProviderRead(hasTextMime: Boolean, hasUri: Boolean): Boolean =
            hasTextMime && !hasUri
    }

    private val clipboardManager: ClipboardManager?
        get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    @JavascriptInterface
    fun copyToClipboard(authToken: String?, text: String?): Boolean {
        if (!isAuthorized(authToken) || text == null) return false
        return try {
            val manager = clipboardManager ?: return false
            val clip = ClipData.newPlainText("VSCodium", text)
            manager.setPrimaryClip(clip)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write to Android clipboard", e)
            false
        }
    }

    @JavascriptInterface
    fun readFromClipboard(authToken: String?): String? {
        if (!isAuthorized(authToken)) return null
        return try {
            val manager = clipboardManager ?: return null
            val clip = manager.primaryClip
            if (clip == null || clip.itemCount == 0) return null
            val item = clip.getItemAt(0)
            // Only coerce styled/HTML text clips that carry no URI so file-manager URIs never trigger provider I/O.
            item.text?.toString() ?: if (offersTextWithoutReading(clip, item)) {
                item.coerceToText(context).toString()
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read from Android clipboard", e)
            null
        }
    }

    @JavascriptInterface
    fun hasClipboardText(authToken: String?): Boolean {
        if (!isAuthorized(authToken)) return false
        return try {
            val manager = clipboardManager ?: return false
            val clip = manager.primaryClip ?: return false
            if (clip.itemCount == 0) return false
            val item = clip.getItemAt(0)
            item.text != null || offersTextWithoutReading(clip, item)
        } catch (e: Exception) {
            false
        }
    }

    private fun offersTextWithoutReading(clip: ClipData, item: ClipData.Item): Boolean {
        val hasTextMime = clip.description?.hasMimeType("text/*") == true
        return canCoerceWithoutProviderRead(hasTextMime, item.uri != null)
    }

    private fun isAuthorized(authToken: String?): Boolean {
        if (authToken.isNullOrEmpty() || authToken.length != bridgeToken.length) return false
        var diff = 0
        for (i in bridgeToken.indices) {
            diff = diff or (authToken[i].code xor bridgeToken[i].code)
        }
        return diff == 0
    }
}
