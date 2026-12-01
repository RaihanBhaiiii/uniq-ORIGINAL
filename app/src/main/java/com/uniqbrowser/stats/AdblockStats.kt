package com.uniqbrowser.stats

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ad-block statistics (v1.4, workstream B).
 *
 * Counters live in memory for the cheap per-request path and are flushed to
 * SharedPreferences (prefs file "uniq14_adblock_stats") so totals survive a
 * restart. Per-host counts are capped so one hostile page cannot grow the
 * stored JSON without bound.
 *
 * Wiring (see INTEGRATION_B.md): BrowserActivity.shouldInterceptRequest,
 * immediately after `if (!blocked) return null` (line 2082), call
 * `AdblockStats.recordBlocked(applicationContext, requestUrl)`.
 * That call is only reached when the native blocker actually blocked, so the
 * counters count real blocks, not requests.
 */
object AdblockStats {

    const val PREFS_NAME = "uniq14_adblock_stats"
    const val KEY_TOTAL = "uniq14_adblock_total"
    const val KEY_TODAY = "uniq14_adblock_today"
    const val KEY_TODAY_DATE = "uniq14_adblock_today_date"
    const val KEY_HOSTS = "uniq14_adblock_hosts_json"
    const val KEY_ENABLED = "uniq14_adblock_stats_enabled"

    private const val MAX_HOSTS = 50
    private const val MAX_PER_HOST_STORED = 999_999

    @Volatile private var total: Long = -1L
    @Volatile private var today: Long = -1L
    private var todayDate: String = ""
    private val hostCounts = LinkedHashMap<String, Long>()
    private val lock = Any()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Cheap, thread-safe entry point for the intercept path. Never throws. */
    @JvmStatic
    fun recordBlocked(context: Context, url: String) {
        recordBlocked(context, url, hostOf(url))
    }

    /** Same as [recordBlocked] when the caller already knows the host. */
    @JvmStatic
    fun recordBlocked(context: Context, url: String, host: String?) {
        try {
            if (!isEnabled(context)) return
            ensureLoaded(context)
            val cleanHost = host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return
            synchronized(lock) {
                total++
                val key = todayKey()
                if (todayDate != key) {
                    todayDate = key
                    today = 0L
                }
                today++
                val next = ((hostCounts[cleanHost] ?: 0L) + 1L).coerceAtMost(MAX_PER_HOST_STORED.toLong())
                hostCounts.remove(cleanHost)
                hostCounts[cleanHost] = next
                // Keep the map bounded: drop the smallest entry when over the cap.
                while (hostCounts.size > MAX_HOSTS) {
                    val smallest = hostCounts.minByOrNull { it.value }?.key ?: break
                    hostCounts.remove(smallest)
                }
            }
            persistAsync(context)
        } catch (_: Throwable) {
            // Stats must never break page loading.
        }
    }

    fun totalBlocked(context: Context): Long {
        ensureLoaded(context)
        return synchronized(lock) { total }
    }

    fun todayBlocked(context: Context): Long {
        ensureLoaded(context)
        return synchronized(lock) {
            if (todayDate != todayKey()) 0L else today
        }
    }

    /** Top blocked hosts, most-blocked first, at most [limit] entries. */
    fun topHosts(context: Context, limit: Int = 10): List<Pair<String, Long>> {
        ensureLoaded(context)
        return synchronized(lock) {
            hostCounts.entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }
        }
    }

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun reset(context: Context) {
        synchronized(lock) {
            total = 0L
            today = 0L
            todayDate = todayKey()
            hostCounts.clear()
        }
        prefs(context).edit().clear().apply()
        prefs(context).edit().putBoolean(KEY_ENABLED, true).apply()
    }

    private fun ensureLoaded(context: Context) {
        if (total >= 0L) return
        synchronized(lock) {
            if (total >= 0L) return
            val p = prefs(context)
            total = p.getLong(KEY_TOTAL, 0L)
            val key = todayKey()
            todayDate = p.getString(KEY_TODAY_DATE, key) ?: key
            today = if (todayDate == key) p.getLong(KEY_TODAY, 0L) else 0L
            hostCounts.clear()
            try {
                val obj = JSONObject(p.getString(KEY_HOSTS, "{}") ?: "{}")
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val host = keys.next()
                    hostCounts[host] = obj.optLong(host, 0L)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun persistAsync(context: Context) {
        // apply() is async already; called from the WebView IO thread, never main.
        try {
            val snapshot: Map<String, Long>
            val totalSnap: Long
            val todaySnap: Long
            val dateSnap: String
            synchronized(lock) {
                snapshot = LinkedHashMap(hostCounts)
                totalSnap = total
                todaySnap = today
                dateSnap = todayDate
            }
            val obj = JSONObject()
            snapshot.forEach { (host, count) -> obj.put(host, count) }
            prefs(context).edit()
                .putLong(KEY_TOTAL, totalSnap)
                .putLong(KEY_TODAY, todaySnap)
                .putString(KEY_TODAY_DATE, dateSnap)
                .putString(KEY_HOSTS, obj.toString())
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun hostOf(url: String): String? = try {
        android.net.Uri.parse(url).host?.lowercase(Locale.ROOT)
    } catch (_: Throwable) {
        null
    }

    /**
     * Dashboard panel: totals, today's count, top blocked hosts, and an
     * on/off toggle. Self-contained programmatic Views (no BrowserActivity
     * helpers); colours follow the system night mode. [onToggle] receives the
     * new enabled state; pass `null` to hide the toggle.
     */
    @JvmStatic
    fun buildDashboardPanel(
        context: Context,
        onToggle: ((Boolean) -> Unit)? = null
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
            text = "Ad blocking"
            textSize = 20f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        panel.addView(TextView(context).apply {
            text = "Trackers and ads blocked by Uniq"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(12))
        })

        fun statRow(label: String, value: String): View =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                addView(TextView(context).apply {
                    text = label
                    textSize = 15f
                    setTextColor(fg)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(context).apply {
                    text = value
                    textSize = 15f
                    setTextColor(fg)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
            }

        panel.addView(statRow("Blocked today", formatCount(todayBlocked(context))))
        panel.addView(statRow("Blocked all time", formatCount(totalBlocked(context))))

        val top = topHosts(context)
        if (top.isNotEmpty()) {
            panel.addView(TextView(context).apply {
                text = "Top blocked hosts"
                textSize = 13f
                setTextColor(muted)
                setPadding(0, dp(12), 0, dp(4))
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            top.forEach { (host, count) ->
                panel.addView(statRow(host, formatCount(count)))
            }
        } else {
            panel.addView(TextView(context).apply {
                text = "Nothing blocked yet in this session."
                textSize = 14f
                setTextColor(muted)
                setPadding(0, dp(8), 0, 0)
            })
        }

        if (onToggle != null) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, 0)
            }
            row.addView(TextView(context).apply {
                text = "Count blocked requests"
                textSize = 15f
                setTextColor(fg)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val toggle = Switch(context).apply {
                isChecked = isEnabled(context)
                setOnCheckedChangeListener { _, checked ->
                    setEnabled(context, checked)
                    onToggle(checked)
                }
            }
            row.addView(toggle)
            panel.addView(row)
        }
        return panel
    }

    fun formatCount(count: Long): String = when {
        count >= 1_000_000L -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 1_000L -> String.format(Locale.US, "%.1fK", count / 1_000.0)
        else -> count.toString()
    }

    private fun isDark(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
