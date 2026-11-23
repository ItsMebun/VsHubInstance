package com.example

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.webkit.WebView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import java.util.Locale
import kotlin.math.pow

/**
 * Synchronizes Android window background, system bar icon luminance contrast,
 * loading screen defaults, dialog styling, and per-upgrade WebView HTTP cache
 * clearing with the active VS Code / Hub theme tokens.
 *
 * Theme color persistence & per-upgrade cache drop concepts adapted from VSCodroid (MIT License).
 */
object ThemeColorHelper {
    private const val PREFS_NAME = "vscodium_ui_prefs"
    private const val KEY_LAST_PAGE_COLOR = "last_page_color"
    private const val KEY_LAST_CACHE_APP_VERSION = "last_cache_app_version"
    private const val KEY_LAST_WARNED_WEBVIEW_VERSION = "last_warned_webview_version"
    private const val KEY_ACCESSORY_COLLAPSED = "touch_accessory_collapsed"

    const val DEFAULT_DARK_BG: Int = 0xFF0F1115.toInt()

    fun isNightMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun hubColors(context: Context): HubExtendedColors =
        if (isNightMode(context)) DarkHubColors else LightHubColors

    fun createHubAlertDialogBuilder(context: Context): AlertDialog.Builder {
        val dialogTheme = if (isNightMode(context)) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        return AlertDialog.Builder(context, dialogTheme)
    }

    fun styleAndShowHubDialog(builder: AlertDialog.Builder, context: Context): AlertDialog {
        val dialog = builder.create()
        dialog.show()
        val palette = hubColors(context)
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val cornerPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            12f,
            context.resources.displayMetrics
        )
        val strokePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            1f,
            context.resources.displayMetrics
        ).toInt().coerceAtLeast(1)

        dialog.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(palette.surface.toArgb())
                cornerRadius = cornerPx
                setStroke(strokePx, palette.outline.toArgb())
            }
        )

        val titleId = context.resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) {
            dialog.findViewById<TextView>(titleId)?.setTextColor(palette.text.toArgb())
        }
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(palette.secondaryText.toArgb())

        val minTouchPx = (48f * density).toInt()
        val positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        val negative = dialog.getButton(DialogInterface.BUTTON_NEGATIVE)
        val neutral = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
        positive?.apply {
            setTextColor(palette.accent.toArgb())
            minimumHeight = minTouchPx
        }
        negative?.apply {
            setTextColor(palette.secondaryText.toArgb())
            minimumHeight = minTouchPx
        }
        neutral?.apply {
            setTextColor(palette.accent.toArgb())
            minimumHeight = minTouchPx
        }
        return dialog
    }

    fun getLastPageColor(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val fallback = if (isNightMode(context)) DEFAULT_DARK_BG else LightHubColors.background.toArgb()
        return prefs.getInt(KEY_LAST_PAGE_COLOR, fallback)
    }

    fun saveLastPageColor(context: Context, @ColorInt color: Int): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_LAST_PAGE_COLOR) && prefs.getInt(KEY_LAST_PAGE_COLOR, DEFAULT_DARK_BG) == color) {
            return false
        }
        prefs.edit().putInt(KEY_LAST_PAGE_COLOR, color).apply()
        return true
    }

    fun isAccessoryBarCollapsed(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACCESSORY_COLLAPSED, false)

    fun setAccessoryBarCollapsed(context: Context, collapsed: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACCESSORY_COLLAPSED, collapsed)
            .apply()
    }

    fun getLastWarnedWebViewVersion(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_WARNED_WEBVIEW_VERSION, null)

    fun setLastWarnedWebViewVersion(context: Context, version: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_WARNED_WEBVIEW_VERSION, version)
            .apply()
    }

    /**
     * Drops WebView disk HTTP cache once after an app version/build change so Chromium
     * does not serve stale `max-age=31536000` `/static/...` workbench bundles.
     */
    fun clearCacheIfAppUpgraded(
        context: Context,
        webView: WebView,
        currentVersionStamp: String
    ): Boolean {
        if (currentVersionStamp.isBlank()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_LAST_CACHE_APP_VERSION, null)
        if (previous == currentVersionStamp) return false

        webView.clearCache(true)
        prefs.edit().putString(KEY_LAST_CACHE_APP_VERSION, currentVersionStamp).apply()
        return true
    }

    /**
     * Computes WCAG 2.x relative luminance to decide if light or dark status/nav bar icons
     * provide higher contrast over [color].
     */
    fun isLightColor(@ColorInt color: Int): Boolean {
        fun channel(component: Int): Double {
            val srgb = component / 255.0
            return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
        }
        val r = channel(Color.red(color))
        val g = channel(Color.green(color))
        val b = channel(Color.blue(color))
        val luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
        return luminance > 0.42
    }

    fun applyEdgeToEdgeBarContrast(activity: Activity, @ColorInt backgroundColor: Int) {
        val lightBg = isLightColor(backgroundColor)
        WindowCompat.getInsetsController(activity.window, activity.window.decorView)?.apply {
            isAppearanceLightStatusBars = lightBg
            isAppearanceLightNavigationBars = lightBg
        }
    }

    fun parseCssColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim().lowercase()
        if (trimmed.startsWith("#")) {
            val hex = trimmed.substring(1)
            return try {
                when (hex.length) {
                    3 -> {
                        val r = "${hex[0]}${hex[0]}"
                        val g = "${hex[1]}${hex[1]}"
                        val b = "${hex[2]}${hex[2]}"
                        Color.parseColor("#ff$r$g$b")
                    }
                    6 -> Color.parseColor("#ff$hex")
                    8 -> {
                        // CSS #RRGGBBAA -> Android #AARRGGBB
                        val rrggbb = hex.substring(0, 6)
                        val aa = hex.substring(6, 8)
                        Color.parseColor("#$aa$rrggbb")
                    }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
        val rgbMatch = Regex("""rgba?\(\s*(\d{1,3})\s*[,\s]\s*(\d{1,3})\s*[,\s]\s*(\d{1,3})""").find(trimmed)
        if (rgbMatch != null) {
            val r = rgbMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
            val g = rgbMatch.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
            val b = rgbMatch.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: return null
            return Color.rgb(r, g, b)
        }
        return null
    }

    fun toCssHex(@ColorInt color: Int): String {
        return String.format(Locale.US, "#%06X", color and 0xFFFFFF)
    }
}
