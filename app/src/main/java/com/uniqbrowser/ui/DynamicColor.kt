package com.uniqbrowser.ui

import android.app.WallpaperManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.widget.TextView

/**
 * Workstream A — DynamicColor (Uniq v1.4).
 *
 * Wallpaper accent extraction, AMOLED pure-black theme colours, and reader
 * font choices. Self-contained: it only reads Context / SharedPreferences
 * and returns plain colours / Typefaces — the caller (BrowserActivity)
 * decides when to apply them. It never touches BrowserActivity's private
 * colour getters; the fallback values below intentionally match them
 * (light accent rgb(26,115,232), dark accent rgb(138,180,248)).
 */
object DynamicColor {

    // ---- v1.4 preference keys (all prefixed "uniq14_") -----------------------
    const val KEY_DYNAMIC_COLOR = "uniq14_dynamic_color"
    const val KEY_AMOLED_THEME = "uniq14_amoled_theme"
    const val KEY_READER_FONT = "uniq14_reader_font"
    const val KEY_READER_LINE_SPACING = "uniq14_reader_line_spacing"

    /** Fallbacks matching BrowserActivity's existing accent getters. */
    val FALLBACK_ACCENT_LIGHT: Int = Color.rgb(26, 115, 232)
    val FALLBACK_ACCENT_DARK: Int = Color.rgb(138, 180, 248)

    /** Standard (non-AMOLED) dark/light colours, matching BrowserActivity. */
    val STANDARD_BG_DARK: Int = Color.rgb(32, 33, 36)
    val STANDARD_SURFACE_DARK: Int = Color.rgb(48, 50, 54)
    val STANDARD_RAISED_DARK: Int = Color.rgb(63, 66, 71)
    val STANDARD_BG_LIGHT: Int = Color.WHITE
    val STANDARD_SURFACE_LIGHT: Int = Color.rgb(241, 243, 244)
    val STANDARD_RAISED_LIGHT: Int = Color.rgb(232, 234, 237)

    data class ThemeColors(val bg: Int, val surface: Int, val raised: Int)

    /**
     * Wallpaper accent colour.
     *
     * API 26+ only: [WallpaperManager.getWallpaperColors] does not exist
     * below O, so older devices always get the fallback. Returns null when
     * dynamic colour is disabled in prefs or no wallpaper colour is
     * available, so the caller can fall back to its existing accent.
     */
    fun wallpaperAccent(context: Context, prefs: SharedPreferences?, darkMode: Boolean): Int? {
        if (prefs?.getBoolean(KEY_DYNAMIC_COLOR, false) != true) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return try {
            val manager = WallpaperManager.getInstance(context)
            val colors = manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            colors?.primaryColor?.toArgb()
        } catch (_: Throwable) {
            null
        } ?: if (darkMode) FALLBACK_ACCENT_DARK else FALLBACK_ACCENT_LIGHT
    }

    /**
     * Accent colour with the wallpaper override applied when enabled and
     * available; otherwise the existing static accent.
     */
    fun accent(context: Context, prefs: SharedPreferences?, darkMode: Boolean): Int {
        return wallpaperAccent(context, prefs, darkMode)
            ?: if (darkMode) FALLBACK_ACCENT_DARK else FALLBACK_ACCENT_LIGHT
    }

    /**
     * AMOLED theme colours. When [prefs] has [KEY_AMOLED_THEME] on *and*
     * [darkMode] is true, the background is pure black (pixels off) with
     * near-black surface/raised colours. Otherwise returns the standard
     * colours matching BrowserActivity's getters.
     */
    fun themeColors(prefs: SharedPreferences?, darkMode: Boolean): ThemeColors {
        val amoled = prefs?.getBoolean(KEY_AMOLED_THEME, false) == true && darkMode
        return if (amoled) {
            ThemeColors(
                bg = Color.BLACK,
                surface = Color.rgb(16, 16, 18),
                raised = Color.rgb(28, 28, 32)
            )
        } else if (darkMode) {
            ThemeColors(
                bg = STANDARD_BG_DARK,
                surface = STANDARD_SURFACE_DARK,
                raised = STANDARD_RAISED_DARK
            )
        } else {
            ThemeColors(
                bg = STANDARD_BG_LIGHT,
                surface = STANDARD_SURFACE_LIGHT,
                raised = STANDARD_RAISED_LIGHT
            )
        }
    }

    fun isAmoledEnabled(prefs: SharedPreferences?): Boolean =
        prefs?.getBoolean(KEY_AMOLED_THEME, false) == true

    fun isDynamicColorEnabled(prefs: SharedPreferences?): Boolean =
        prefs?.getBoolean(KEY_DYNAMIC_COLOR, false) == true

    // ---- Reader fonts ---------------------------------------------------------

    enum class ReaderFont(val prefValue: String) {
        SERIF("serif"),
        SANS("sans"),
        MONO("mono");

        companion object {
            fun fromPref(value: String?): ReaderFont =
                entries.firstOrNull { it.prefValue == value } ?: SERIF
        }
    }

    fun readerFont(prefs: SharedPreferences?): ReaderFont =
        ReaderFont.fromPref(prefs?.getString(KEY_READER_FONT, ReaderFont.SERIF.prefValue))

    fun typefaceFor(font: ReaderFont): Typeface = when (font) {
        ReaderFont.SERIF -> Typeface.SERIF
        ReaderFont.SANS -> Typeface.SANS_SERIF
        ReaderFont.MONO -> Typeface.MONOSPACE
    }

    /**
     * Reader line-spacing multiplier from prefs (stored as a float).
     * Default 1.5; coerced to 1.0..2.0 so a corrupt value cannot break layout.
     */
    fun readerLineSpacing(prefs: SharedPreferences?): Float =
        (prefs?.getFloat(KEY_READER_LINE_SPACING, 1.5f) ?: 1.5f).coerceIn(1.0f, 2.0f)

    /**
     * Applies the user's reader font + line spacing to a reader TextView.
     * Call after the reader overlay builds its body TextView.
     */
    fun applyToReaderText(textView: TextView, prefs: SharedPreferences?) {
        textView.typeface = typefaceFor(readerFont(prefs))
        textView.setLineSpacing(0f, readerLineSpacing(prefs))
    }

    /** Persist a reader font choice. */
    fun saveReaderFont(prefs: SharedPreferences, font: ReaderFont) {
        prefs.edit().putString(KEY_READER_FONT, font.prefValue).apply()
    }

    /** Persist a reader line-spacing multiplier (1.0..2.0). */
    fun saveReaderLineSpacing(prefs: SharedPreferences, multiplier: Float) {
        prefs.edit().putFloat(KEY_READER_LINE_SPACING, multiplier.coerceIn(1.0f, 2.0f)).apply()
    }
}
