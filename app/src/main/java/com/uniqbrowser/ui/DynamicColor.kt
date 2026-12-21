package com.uniqbrowser.ui

import android.app.WallpaperManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.widget.TextView

/**
 * Workstream A — DynamicColor (Uniq v1.4, extended in 1.7 for the premium redesign).
 *
 * Wallpaper accent extraction, user-chosen accent palettes, AMOLED pure-black theme
 * colours, and reader font choices. Self-contained: it only reads Context /
 * SharedPreferences and returns plain colours / Typefaces — the caller
 * (BrowserActivity) decides when to apply them.
 */
object DynamicColor {

    // ---- preference keys (v1.4 keys keep the "uniq14_" prefix) ---------------
    const val KEY_DYNAMIC_COLOR = "uniq14_dynamic_color"
    const val KEY_AMOLED_THEME = "uniq14_amoled_theme"
    const val KEY_ACCENT_COLOR = "uniq14_accent_color"
    const val KEY_READER_FONT = "uniq14_reader_font"
    const val KEY_READER_LINE_SPACING = "uniq14_reader_line_spacing"

    /** Fallbacks used when no custom accent or wallpaper colour is active. */
    val FALLBACK_ACCENT_LIGHT: Int = Color.rgb(37, 99, 235)
    val FALLBACK_ACCENT_DARK: Int = Color.rgb(122, 162, 255)

    // ---- Premium color system ------------------------------------------------
    // Light: soft cool canvas, pure white cards, translucent-feeling raised layer.
    // Dark: deep ink canvas with layered slate surfaces (not flat grey).
    val STANDARD_BG_DARK: Int = Color.rgb(11, 14, 20)
    val STANDARD_SURFACE_DARK: Int = Color.rgb(21, 27, 38)
    val STANDARD_RAISED_DARK: Int = Color.rgb(31, 39, 54)
    val STANDARD_BG_LIGHT: Int = Color.rgb(244, 246, 251)
    val STANDARD_SURFACE_LIGHT: Int = Color.rgb(255, 255, 255)
    val STANDARD_RAISED_LIGHT: Int = Color.rgb(233, 238, 247)

    data class ThemeColors(val bg: Int, val surface: Int, val raised: Int)

    /** One selectable accent palette. Values are ARGB ints for light and dark UI. */
    data class AccentPreset(
        val key: String,
        val label: String,
        val light: Int,
        val dark: Int
    )

    val ACCENT_PRESETS: List<AccentPreset> = listOf(
        AccentPreset("default", "Electric Blue", Color.rgb(37, 99, 235), Color.rgb(122, 162, 255)),
        AccentPreset("violet", "Violet", Color.rgb(124, 58, 237), Color.rgb(182, 156, 255)),
        AccentPreset("emerald", "Emerald", Color.rgb(5, 150, 105), Color.rgb(74, 222, 128)),
        AccentPreset("amber", "Amber", Color.rgb(217, 119, 6), Color.rgb(251, 191, 36)),
        AccentPreset("rose", "Rose", Color.rgb(225, 29, 72), Color.rgb(251, 113, 133)),
        AccentPreset("cyan", "Cyan", Color.rgb(8, 145, 178), Color.rgb(103, 232, 249))
    )

    fun accentPresetKey(prefs: SharedPreferences?): String =
        prefs?.getString(KEY_ACCENT_COLOR, "default") ?: "default"

    fun accentPreset(prefs: SharedPreferences?): AccentPreset =
        ACCENT_PRESETS.firstOrNull { it.key == accentPresetKey(prefs) } ?: ACCENT_PRESETS.first()

    fun saveAccentPreset(prefs: SharedPreferences, key: String) {
        prefs.edit().putString(KEY_ACCENT_COLOR, key).apply()
    }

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
     * Accent colour resolution order:
     * 1. a chosen accent palette (unless set to the default palette),
     * 2. dynamic wallpaper colour when enabled and available,
     * 3. the default accent for the current light/dark mode.
     */
    fun accent(context: Context, prefs: SharedPreferences?, darkMode: Boolean): Int {
        val preset = accentPreset(prefs)
        if (preset.key != "default") return if (darkMode) preset.dark else preset.light
        return wallpaperAccent(context, prefs, darkMode)
            ?: if (darkMode) FALLBACK_ACCENT_DARK else FALLBACK_ACCENT_LIGHT
    }

    /** A soft translucent version of [color] for tinted pills and active states. */
    fun tint(color: Int, alpha: Float): Int = Color.argb(
        (alpha.coerceIn(0f, 1f) * 255f).toInt(),
        Color.red(color), Color.green(color), Color.blue(color)
    )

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
                surface = Color.rgb(12, 13, 16),
                raised = Color.rgb(24, 26, 32)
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
