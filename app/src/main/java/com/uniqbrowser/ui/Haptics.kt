package com.uniqbrowser.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Workstream A — Haptics (Uniq v1.4).
 *
 * Small wrappers around [View.performHapticFeedback] and the [Vibrator].
 * Every call is a no-op when the v1.4 haptics toggle is off. VibrationEffect
 * (API 26+) is guarded; below API 26 the deprecated [Vibrator.vibrate(long)]
 * path is used. No call here throws.
 */
object Haptics {

    /** v1.4 preference key (prefixed "uniq14_"). */
    const val KEY_HAPTICS_ENABLED = "uniq14_haptics_enabled"

    fun isEnabled(prefs: SharedPreferences?): Boolean =
        prefs?.getBoolean(KEY_HAPTICS_ENABLED, true) ?: true

    /** Short tick for a tab closing. */
    fun tabClose(view: View, prefs: SharedPreferences? = null) {
        if (!isEnabled(prefs)) return
        if (!view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)) {
            vibrate(view.context, 12L)
        }
    }

    /** Stronger buzz for a long-press (menu opening). */
    fun longPress(view: View, prefs: SharedPreferences? = null) {
        if (!isEnabled(prefs)) return
        if (!view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)) {
            vibrate(view.context, 25L)
        }
    }

    /** Click tick for toggles (ad-block, theme, desktop site, …). */
    fun toggle(view: View, prefs: SharedPreferences? = null) {
        if (!isEnabled(prefs)) return
        if (!view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)) {
            vibrate(view.context, 10L)
        }
    }

    /** Light tick for a successful action (bookmark saved, tab sent, …). */
    fun confirm(view: View, prefs: SharedPreferences? = null) {
        if (!isEnabled(prefs)) return
        if (!view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)) {
            vibrate(view.context, 15L)
        }
    }

    /** Direct vibrator fallback; [durationMs] is capped at 50 ms. */
    fun vibrate(context: Context, durationMs: Long) {
        try {
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                ?: return
            if (!vibrator.hasVibrator()) return
            val ms = durationMs.coerceIn(1L, 50L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(ms)
            }
        } catch (_: Throwable) {
            // Haptics must never break the action that triggered them.
        }
    }
}
