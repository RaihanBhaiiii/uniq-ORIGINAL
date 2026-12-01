package com.uniqbrowser.media

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * Media controls for background playback (v1.4, workstream B).
 *
 * This file does NOT replace PlaybackService.kt. It holds the action
 * constants, the intent builders, and the [MediaControlReceiver] that
 * BrowserActivity registers. The FULL replacement content of
 * PlaybackService.kt (same class/package, wake-lock and channel behaviour
 * intact, plus a Stop action and a Play/Pause broadcast action on its
 * notification) is in INTEGRATION_B.md §3 — the coordinator applies it
 * because PlaybackService.kt itself is outside this stream's owned files.
 *
 * Flow: notification action -> broadcast [ACTION_PLAY_PAUSE] /
 * [ACTION_STOP] -> [MediaControlReceiver] -> callback into BrowserActivity,
 * which pauses/resumes the WebView media (via its PlaybackBridge) or stops
 * the service. The receiver never touches the WebView directly: it only
 * forwards to the callbacks the activity supplies at registration time.
 */
object PlaybackControls {

    /** Toggle play/pause for the page's media. */
    const val ACTION_PLAY_PAUSE = "com.uniqbrowser.action.MEDIA_PLAY_PAUSE"

    /** Stop background playback entirely (also stops PlaybackService). */
    const val ACTION_STOP = "com.uniqbrowser.action.MEDIA_STOP"

    /** Extra on ACTION_PLAY_PAUSE carrying the state the UI should show. */
    const val EXTRA_PLAYING = "com.uniqbrowser.extra.MEDIA_PLAYING"

    /** Broadcast the activity listens for when the user taps Play/Pause. */
    @JvmStatic
    fun playPauseIntent(context: Context, playing: Boolean): Intent =
        Intent(ACTION_PLAY_PAUSE).setPackage(context.packageName)
            .putExtra(EXTRA_PLAYING, playing)

    /** Broadcast the activity listens for when the user taps Stop. */
    @JvmStatic
    fun stopIntent(context: Context): Intent =
        Intent(ACTION_STOP).setPackage(context.packageName)

    /** PendingIntent for the notification's Play/Pause action button. */
    @JvmStatic
    fun playPausePendingIntent(context: Context, playing: Boolean): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 1, playPauseIntent(context, playing), flags)
    }

    /** PendingIntent for the notification's Stop action button. */
    @JvmStatic
    fun stopPendingIntent(context: Context): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 2, stopIntent(context), flags)
    }

    /** IntentFilter matching both media-control broadcasts. */
    @JvmStatic
    fun intentFilter(): IntentFilter = IntentFilter().apply {
        addAction(ACTION_PLAY_PAUSE)
        addAction(ACTION_STOP)
    }

    /**
     * Receiver BrowserActivity registers (see INTEGRATION_B.md §3).
     * [onPlayPause] receives the *desired* playing state (true = resume);
     * [onStop] fires when the user stops playback from the notification.
     * Both run on the main thread (receiver registered with the activity).
     */
    class MediaControlReceiver(
        private val onPlayPause: (playing: Boolean) -> Unit,
        private val onStop: () -> Unit
    ) : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PLAY_PAUSE -> {
                    val playing = intent.getBooleanExtra(EXTRA_PLAYING, false)
                    try {
                        onPlayPause(playing)
                    } catch (_: Throwable) {
                    }
                }
                ACTION_STOP -> {
                    try {
                        onStop()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    /**
     * Registers the receiver on [context] (an Activity). Returns the receiver
     * so the caller can unregister it in onDestroy. On API 33+ the receiver
     * is exported=false (these broadcasts are explicit to our own package).
     * The [registerReceiver] overload with flags is API 26+; below 26 the
     * two-arg form is used.
     */
    @JvmStatic
    fun register(
        context: Context,
        onPlayPause: (Boolean) -> Unit,
        onStop: () -> Unit
    ): MediaControlReceiver {
        val receiver = MediaControlReceiver(onPlayPause, onStop)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(
                    receiver, intentFilter(), Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, intentFilter())
            }
        } catch (_: Throwable) {
        }
        return receiver
    }

    @JvmStatic
    fun unregister(context: Context, receiver: MediaControlReceiver?) {
        if (receiver == null) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: Throwable) {
        }
    }
}
