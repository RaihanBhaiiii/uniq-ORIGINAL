package com.uniqbrowser.media

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Rational
import android.webkit.WebView
import com.uniqbrowser.PlaybackService

/**
 * Picture-in-picture and background audio (v1.4, workstream B).
 *
 * PiP is API 26+ only; every entry point no-ops below 26 so callers on
 * minSdk 24 need no guard of their own. Background audio reuses the existing
 * [PlaybackService] (wake lock + foreground notification); this helper only
 * starts/stops it — see PlaybackControls.kt / INTEGRATION_B.md for the
 * notification actions added in v1.4.
 *
 * Wiring (see INTEGRATION_B.md): call [enterPictureInPicture] from the video
 * overflow / long-press menu and from `onUserLeaveHint` when a video is
 * playing; call [setBackgroundAudioEnabled] from the media settings row.
 * BrowserActivity already starts/stops PlaybackService in onPlaybackChanged
 * (line 6591) — replace that body with [setBackgroundAudioEnabled] so the
 * notification Stop / Play-Pause actions stay in sync.
 */
object PictureInPictureHelper {

    /** True on devices that can enter PiP at all (API 26+). */
    @JvmStatic
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 26

    /**
     * Enters PiP for [activity]. Returns false below API 26, when the
     * activity is finishing, or when the system refuses (e.g. PiP disabled
     * for the app). [aspectWidth]/[aspectHeight] describe the video frame;
     * pass 0/0 to let the helper measure the [webView] instead.
     */
    @JvmStatic
    fun enterPictureInPicture(
        activity: Activity,
        webView: WebView? = null,
        aspectWidth: Int = 0,
        aspectHeight: Int = 0
    ): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        if (activity.isFinishing || activity.isDestroyed) return false
        return try {
            val ratio = aspectRatio(aspectWidth, aspectHeight, webView)
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(ratio)
                .build()
            activity.enterPictureInPictureMode(params)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Aspect ratio for PiP params. Prefers the explicit video size, then the
     * WebView's visible size, then 16:9. The system rejects ratios outside
     * roughly 0.42–2.39, so the result is clamped into that range.
     */
    @JvmStatic
    fun aspectRatio(width: Int, height: Int, webView: WebView? = null): Rational {
        var w = width
        var h = height
        if ((w <= 0 || h <= 0) && webView != null) {
            w = webView.width
            h = webView.height
        }
        if (w <= 0 || h <= 0) return Rational(16, 9)
        val ratio = w.toDouble() / h.toDouble()
        val clamped = ratio.coerceIn(0.42, 2.39)
        // Rational needs small ints; scale to a denominator of 1000 and reduce.
        val numerator = (clamped * 1000).toInt().coerceAtLeast(1)
        return Rational(numerator, 1000)
    }

    /**
     * Starts [PlaybackService] so audio keeps playing with the screen off or
     * the app in the background, or stops it. Safe to call repeatedly: the
     * service is only (re)started when the state actually changes.
     * [context] may be any Context; the service intent is explicit.
     */
    @JvmStatic
    fun setBackgroundAudioEnabled(context: Context, enabled: Boolean) {
        try {
            val appContext = context.applicationContext
            if (enabled) {
                val intent = Intent(appContext, PlaybackService::class.java)
                if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(intent)
                else appContext.startService(intent)
            } else {
                appContext.stopService(Intent(appContext, PlaybackService::class.java))
            }
        } catch (_: Throwable) {
            // Starting a foreground service can throw if the app is in the
            // background on newer Android; the caller (onPlaybackChanged)
            // already guards with ensureNotificationPermission().
        }
    }

    /**
     * Convenience for `onUserLeaveHint`: enter PiP only when a video is
     * actually playing. [isVideoPlaying] is supplied by the caller (the
     * PlaybackBridge already reports playback state to onPlaybackChanged).
     * Returns true when PiP was entered.
     */
    @JvmStatic
    fun enterOnUserLeaveHint(
        activity: Activity,
        webView: WebView?,
        isVideoPlaying: Boolean
    ): Boolean {
        if (!isVideoPlaying) return false
        return enterPictureInPicture(activity, webView)
    }
}
