package com.uniqbrowser.privacy

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray

/**
 * HTTPS-only mode (v1.4, workstream B).
 *
 * Rewrites `http://` navigations to `https://` before they load, with a
 * per-site exception list (hosts the user explicitly allowed to stay on
 * HTTP) stored in SharedPreferences ("uniq14_https_only"). The upgrade is
 * best-effort: if the HTTPS version fails to load, the WebView's own error
 * handling takes over — this helper never silently falls back to HTTP
 * itself, because a silent fallback would defeat the feature.
 *
 * Wiring (see INTEGRATION_B.md): in BrowserActivity.navigate() (line 3654)
 * and in WebViewClient.shouldOverrideUrlLoading (line 2089), pass the
 * target URL through [upgradeUrl] before loading; the per-site exception
 * toggle lives next to the site-permissions panel.
 */
object HttpsOnly {

    const val PREFS_NAME = "uniq14_https_only"
    const val KEY_ENABLED = "uniq14_https_only_enabled"
    const val KEY_EXCEPTIONS = "uniq14_https_only_exceptions_json"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Hosts the user exempted from upgrading (lower-cased, no scheme). */
    fun exceptions(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_EXCEPTIONS, null) ?: return emptySet()
        return try {
            val array = JSONArray(raw)
            val out = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val host = array.optString(i).trim().lowercase()
                if (host.isNotBlank()) out.add(host)
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun isExcepted(context: Context, host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return exceptions(context).contains(host.lowercase())
    }

    /** Adds [host] to the exception list. Returns false when already present. */
    fun addException(context: Context, host: String): Boolean {
        val clean = host.trim().lowercase()
        if (clean.isBlank()) return false
        val current = exceptions(context).toMutableSet()
        if (!current.add(clean)) return false
        saveExceptions(context, current)
        return true
    }

    fun removeException(context: Context, host: String): Boolean {
        val current = exceptions(context).toMutableSet()
        if (!current.remove(host.trim().lowercase())) return false
        saveExceptions(context, current)
        return true
    }

    private fun saveExceptions(context: Context, hosts: Set<String>) {
        val array = JSONArray()
        hosts.sorted().forEach { array.put(it) }
        prefs(context).edit().putString(KEY_EXCEPTIONS, array.toString()).apply()
    }

    /**
     * Upgrades an `http://` URL to `https://` when HTTPS-only is enabled
     * and the host is not excepted. Returns the original URL unchanged in
     * every other case (already HTTPS, non-web scheme, disabled, excepted).
     * Local/private hosts are never upgraded (see refactor.HttpsOnly).
     * Pure function of (prefs, url) — safe to call from navigate(),
     * shouldOverrideUrlLoading, and intent handling alike.
     */
    @JvmStatic
    fun upgradeUrl(context: Context, url: String): String {
        if (!isEnabled(context)) return url
        // One tested rule for "is this URL upgradable": local/private hosts
        // (localhost, LAN IPs, *.local, …) are exempt — they usually have no
        // valid TLS certificate, so upgrading would break them. The check is
        // case-insensitive on the scheme; the original casing is preserved.
        if (!com.uniqbrowser.refactor.HttpsOnly.shouldUpgrade(url)) return url
        val host = try {
            Uri.parse(url).host
        } catch (_: Throwable) {
            null
        }
        if (isExcepted(context, host)) return url
        return "https://" + url.trim().substring("http://".length)
    }

    /** True when [url] is an http:// URL that [upgradeUrl] would upgrade. */
    @JvmStatic
    fun wouldUpgrade(context: Context, url: String): Boolean =
        upgradeUrl(context, url) != url
}
