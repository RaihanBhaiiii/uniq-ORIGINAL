package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Send-to-device history + conflict resolution (v1.4, workstream B).
 *
 * Complements the existing send-tab flow (BrowserActivity.showSendTabPanel,
 * line 8499, which sends via BrowserSyncManager.sendTab): this store keeps
 * a local record of tabs sent to each device (SharedPreferences
 * "uniq14_send_history", JSON array, capped at [MAX_ENTRIES]), so the user
 * can see what was sent where and when — including entries that arrived
 * while the app was closed.
 *
 * The conflict UI covers the merge case BrowserSyncManager resolves by
 * timestamp: when a remote bookmark/history entry is newer than the local
 * one (or vice versa), the caller shows [buildConflictPanel] and applies
 * the user's choice with the returned [Resolution].
 *
 * Wiring (see INTEGRATION_B.md): record each send in showSendTabPanel
 * after `manager.sendTab(...)`; show the conflict panel from the sync
 * health / merge path when a newer-remote entry is detected.
 */
object SendHistory {

    const val PREFS_NAME = "uniq14_send_history"
    const val KEY_ENTRIES = "uniq14_send_history_json"
    const val MAX_ENTRIES = 100

    data class SentTab(
        val deviceId: String,
        val deviceName: String,
        val url: String,
        val title: String,
        val time: Long
    )

    /** What the user chose for a conflicting remote/local entry. */
    enum class Resolution {
        /** Keep the local entry; ignore the remote one. */
        KEEP_MINE,

        /** Replace the local entry with the remote one. */
        KEEP_THEIRS,

        /** Keep both (remote is stored as a second entry). */
        KEEP_BOTH
    }

    /** One conflicting pair: the same logical entry, two versions. */
    data class Conflict(
        val key: String,
        val localTitle: String,
        val localUrl: String,
        val localTime: Long,
        val remoteTitle: String,
        val remoteUrl: String,
        val remoteTime: Long
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Records a sent tab. Newest first; capped at [MAX_ENTRIES]. */
    @JvmStatic
    fun recordSent(
        context: Context,
        deviceId: String,
        deviceName: String,
        url: String,
        title: String
    ) {
        if (url.isBlank() || deviceId.isBlank()) return
        try {
            val entries = load(context).toMutableList()
            entries.removeAll { it.url == url && it.deviceId == deviceId }
            entries.add(
                0,
                SentTab(deviceId, deviceName, url, title, System.currentTimeMillis())
            )
            save(context, entries.take(MAX_ENTRIES))
        } catch (_: Throwable) {
        }
    }

    /** Sent tabs, newest first. */
    @JvmStatic
    fun load(context: Context): List<SentTab> {
        val raw = prefs(context).getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val out = mutableListOf<SentTab>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                out.add(
                    SentTab(
                        deviceId = item.optString("deviceId"),
                        deviceName = item.optString("deviceName"),
                        url = url,
                        title = item.optString("title"),
                        time = item.optLong("time")
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Tabs sent to one device, newest first. */
    @JvmStatic
    fun forDevice(context: Context, deviceId: String): List<SentTab> =
        load(context).filter { it.deviceId == deviceId }

    @JvmStatic
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_ENTRIES).apply()
    }

    private fun save(context: Context, entries: List<SentTab>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("deviceId", entry.deviceId)
                    .put("deviceName", entry.deviceName)
                    .put("url", entry.url)
                    .put("title", entry.title)
                    .put("time", entry.time)
            )
        }
        prefs(context).edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    /**
     * Conflict-resolution panel: shows the local and remote versions of
     * [conflict] side by side with their times, and three buttons — Keep
     * mine / Keep theirs / Keep both. Exactly one of the callbacks fires,
     * with the chosen [Resolution]; the caller applies it (update the local
     * store / accept the remote entry / store both) and dismisses the panel.
     */
    @JvmStatic
    fun buildConflictPanel(
        context: Context,
        conflict: Conflict,
        onResolve: (Resolution) -> Unit
    ): View {
        val dark = isDark(context)
        val fg = if (dark) Color.rgb(232, 234, 237) else Color.rgb(32, 33, 36)
        val muted = if (dark) Color.rgb(154, 160, 166) else Color.rgb(95, 99, 104)
        val bg = if (dark) Color.rgb(32, 33, 36) else Color.WHITE
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        panel.addView(TextView(context).apply {
            text = "Sync conflict"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        panel.addView(TextView(context).apply {
            text = "This entry changed on another device after you changed it here. Choose which version to keep."
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(4), 0, dp(12))
        })

        fun versionBlock(label: String, title: String, url: String, time: Long): View =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(8))
                addView(TextView(context).apply {
                    text = label
                    textSize = 12f
                    setTextColor(muted)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                addView(TextView(context).apply {
                    text = title.ifBlank { url }
                    textSize = 15f
                    setTextColor(fg)
                    setPadding(0, dp(2), 0, 0)
                })
                addView(TextView(context).apply {
                    text = url + "\n" + formatTime(time)
                    textSize = 12f
                    setTextColor(muted)
                    setPadding(0, dp(2), 0, 0)
                })
            }

        val newerIsRemote = conflict.remoteTime > conflict.localTime
        panel.addView(
            versionBlock(
                "Yours" + if (!newerIsRemote) " (newer)" else "",
                conflict.localTitle, conflict.localUrl, conflict.localTime
            )
        )
        panel.addView(
            versionBlock(
                "Other device" + if (newerIsRemote) " (newer)" else "",
                conflict.remoteTitle, conflict.remoteUrl, conflict.remoteTime
            )
        )

        fun button(label: String, resolution: Resolution): Button =
            Button(context).apply {
                text = label
                setOnClickListener { onResolve(resolution) }
            }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row.addView(
            button("Keep mine", Resolution.KEEP_MINE),
            LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) }
        )
        row.addView(
            button("Keep theirs", Resolution.KEEP_THEIRS),
            LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) }
        )
        row.addView(
            button("Keep both", Resolution.KEEP_BOTH),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        panel.addView(row)
        return panel
    }

    private fun formatTime(time: Long): String = try {
        android.text.format.DateUtils.getRelativeTimeSpanString(
            time,
            System.currentTimeMillis(),
            android.text.format.DateUtils.MINUTE_IN_MILLIS
        ).toString()
    } catch (_: Throwable) {
        ""
    }

    private fun isDark(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
