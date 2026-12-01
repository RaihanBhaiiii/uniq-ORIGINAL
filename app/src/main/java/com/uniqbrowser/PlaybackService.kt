package com.uniqbrowser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.uniqbrowser.media.PlaybackControls

/**
 * Keeps playback alive while Uniq is in the background or the screen is locked.
 * The WebView owns the actual audio; this service holds a partial wake lock and a
 * low-importance ongoing notification so Android does not freeze or reclaim the app.
 *
 * v1.4: the notification gains Play/Pause and Stop actions. Play/Pause is a
 * broadcast the activity's MediaControlReceiver handles (it toggles the page
 * media via JavaScript); Stop is handled here so it works even after the
 * activity is gone. The activity reports the playing state on every start
 * via EXTRA_PLAYING so the action label stays correct.
 */
class PlaybackService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var playing: Boolean = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            stopSelf()
            return START_NOT_STICKY
        }
        playing = intent?.getBooleanExtra(EXTRA_PLAYING, true) ?: true
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        acquireWakeLock()
        return START_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wakeLock = null
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Uniq:BackgroundPlayback").apply {
            setReferenceCounted(false)
            try {
                acquire(MAX_WAKE_LOCK_MS)
            } catch (_: Throwable) {
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Background playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shown while a video keeps playing in the background"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Tapping Play/Pause asks the activity to toggle the page media; the
        // activity then restarts this service with the new EXTRA_PLAYING, so
        // the label flips. Desired state is the opposite of the current one.
        val playPause = PlaybackControls.playPausePendingIntent(this, !playing)
        val stop = PendingIntent.getService(
            this,
            3,
            Intent(this, PlaybackService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (playing) "Video playing in the background" else "Video paused")
            .setContentText("Tap to return to Uniq")
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause" else "Play",
                playPause
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "uniq_background_playback"
        const val NOTIFICATION_ID = 1107
        const val MAX_WAKE_LOCK_MS = 4 * 60 * 60 * 1000L

        /** Start-intent extra: the playing state the notification should show. */
        const val EXTRA_PLAYING = "com.uniqbrowser.extra.MEDIA_PLAYING"

        /** Start-intent action handled in-service: stop playback entirely. */
        const val ACTION_STOP_SERVICE = "com.uniqbrowser.action.MEDIA_STOP_SERVICE"
    }
}
