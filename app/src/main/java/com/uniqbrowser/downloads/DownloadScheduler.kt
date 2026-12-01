package com.uniqbrowser.downloads

import android.content.ContentResolver
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.util.Locale

/**
 * Wi-Fi-only scheduling, speed display and filename dedup for downloads
 * (v1.4, workstream B).
 *
 * This helper does not download anything itself: it answers the three
 * questions DownloadCenter's serial queue needs before starting a task —
 * "may this start now?", "how fast is it going?", and "what should the file
 * be called so it does not overwrite an existing one?".
 *
 * Wiring (see INTEGRATION_B.md): in DownloadCenter.enqueue / the queue's
 * start step, call [shouldStartNow] and defer the task while it returns
 * false (re-check on connectivity change); feed each progress callback
 * through [SpeedTracker] and show [formatSpeed]; resolve the display name
 * with [uniqueDisplayName] before creating the MediaStore entry.
 */
object DownloadScheduler {

    const val PREFS_NAME = "uniq14_downloads"
    const val KEY_WIFI_ONLY = "uniq14_download_wifi_only"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** User setting: only download on unmetered Wi-Fi. Default off. */
    fun isWifiOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(context: Context, wifiOnly: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply()
    }

    /** True when the active network is Wi-Fi (any Wi-Fi, metered or not). */
    @JvmStatic
    fun isOnWifi(context: Context): Boolean {
        val manager = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 23) {
                val network = manager.activeNetwork ?: return false
                val caps = manager.getNetworkCapabilities(network) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            } else {
                @Suppress("DEPRECATION")
                manager.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** True when the active network is unmetered (usually Wi-Fi). */
    @JvmStatic
    fun isUnmetered(context: Context): Boolean {
        val manager = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 23) {
                val network = manager.activeNetwork ?: return false
                val caps = manager.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } else {
                @Suppress("DEPRECATION")
                !manager.isActiveNetworkMetered
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Whether a queued download may start right now. Returns true when
     * Wi-Fi-only is off, or when Wi-Fi-only is on and the device is on
     * Wi-Fi. Callers should defer (not fail) a task while this is false and
     * retry when connectivity changes.
     */
    @JvmStatic
    fun shouldStartNow(context: Context): Boolean {
        if (!isWifiOnly(context)) return true
        return isOnWifi(context)
    }

    /**
     * Download speed tracker: exponential moving average over the bytes
     * reported by the download loop. Feed it from the progress callback with
     * [add]; read [bytesPerSecond] for display. One instance per download
     * task; not thread-safe — call from the single download thread only
     * (DownloadCenter already runs one task at a time).
     */
    class SpeedTracker(
        /** EMA weight for each new sample (0..1); higher = more reactive. */
        private val alpha: Double = 0.3
    ) {
        private var emaBytesPerSecond: Double = 0.0
        private var lastBytes: Long = -1L
        private var lastTimeMs: Long = -1L

        /** Call with the task's cumulative downloaded bytes. */
        fun add(downloadedBytes: Long, nowMs: Long = System.currentTimeMillis()) {
            if (lastBytes < 0L) {
                lastBytes = downloadedBytes
                lastTimeMs = nowMs
                return
            }
            val dtMs = nowMs - lastTimeMs
            if (dtMs <= 0L) return
            val delta = downloadedBytes - lastBytes
            if (delta < 0L) {
                // Restarted / resumed from a new offset: reset the window.
                lastBytes = downloadedBytes
                lastTimeMs = nowMs
                return
            }
            val sample = delta.toDouble() / dtMs * 1000.0
            emaBytesPerSecond = if (emaBytesPerSecond <= 0.0) sample
            else alpha * sample + (1.0 - alpha) * emaBytesPerSecond
            lastBytes = downloadedBytes
            lastTimeMs = nowMs
        }

        val bytesPerSecond: Double get() = emaBytesPerSecond

        /** Human-readable speed, e.g. "1.2 MB/s", "850 KB/s", "—" when idle. */
        fun formatted(): String = formatSpeed(emaBytesPerSecond)

        fun reset() {
            emaBytesPerSecond = 0.0
            lastBytes = -1L
            lastTimeMs = -1L
        }
    }

    /** Human-readable byte rate, e.g. "1.2 MB/s". */
    @JvmStatic
    fun formatSpeed(bytesPerSecond: Double): String {
        if (bytesPerSecond <= 0.0 || bytesPerSecond.isNaN()) return "—"
        return formatBytes(bytesPerSecond.toLong()) + "/s"
    }

    /** Human-readable byte count, e.g. "850 KB", "1.2 MB". */
    @JvmStatic
    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) "${bytes} B"
        else String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    /**
     * Returns a DISPLAY_NAME that does not collide with an existing file in
     * the MediaStore Downloads collection, appending " (1)", " (2)", …
     * before the extension: `report.pdf` -> `report (1).pdf`. When the name
     * has no extension the suffix goes at the end. Runs a MediaStore query,
     * so call off the main thread. [collection] defaults to the Downloads
     * collection on API 29+ and the generic Files collection below 29
     * (MediaStore.Downloads does not exist before API 29).
     */
    @JvmStatic
    fun uniqueDisplayName(
        resolver: ContentResolver,
        displayName: String,
        collection: Uri? = null
    ): String {
        val coll = collection ?: defaultCollection()
        val clean = displayName.trim().ifBlank { "download" }
        if (!exists(resolver, clean, coll)) return clean
        val dot = clean.lastIndexOf('.')
        val base = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        var n = 1
        while (true) {
            val candidate = "$base ($n)$ext"
            if (!exists(resolver, candidate, coll)) return candidate
            n++
            if (n > 10_000) return "$base (${System.currentTimeMillis()})$ext"
        }
    }

    private fun defaultCollection(): Uri =
        if (Build.VERSION.SDK_INT >= 29) MediaStore.Downloads.EXTERNAL_CONTENT_URI
        else MediaStore.Files.getContentUri("external")

    private fun exists(resolver: ContentResolver, name: String, collection: Uri): Boolean {
        return try {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(name),
                null
            )?.use { cursor -> cursor.moveToFirst() } ?: false
        } catch (_: Throwable) {
            false
        }
    }
}
