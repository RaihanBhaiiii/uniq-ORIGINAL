package com.uniqbrowser.privacy

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONArray

/**
 * Per-site privacy controls (v1.4, workstream B).
 *
 * Three independent controls, all stored per host in SharedPreferences
 * ("uniq14_site_privacy"):
 *  1. Third-party cookies — applied per WebView via
 *     [CookieManager.setAcceptThirdPartyCookies]. The app default (set in
 *     BrowserActivity.createWebView, line 2060) is OFF; this helper lets a
 *     single site opt back in when it breaks without third-party cookies.
 *  2. Fingerprinting reduction — WebSettings hardening applied per WebView:
 *     form-data saving off and (where the app's desktop/mobile toggle is not
 *     in play) the stock user agent. These are per-site because some sites
 *     break with a reduced surface.
 *  3. Clear-on-exit — hosts whose cookies (and, on demand, cache) are wiped
 *     when their tabs close. CookieManager only clears globally, so
 *     clear-on-exit removes *all* cookies when any listed host's last tab
 *     closes and the caller confirms no other listed host is still open —
 *     see [clearSiteDataOnTabClose] docs.
 *
 * Wiring (see INTEGRATION_B.md): call [applyToWebView] from
 * BrowserActivity.createWebView (line 2035) after the existing
 * setAcceptThirdPartyCookies line; call [clearSiteDataOnTabClose] from the
 * tab-close path.
 */
object SitePrivacy {

    const val PREFS_NAME = "uniq14_site_privacy"
    const val KEY_THIRD_PARTY = "uniq14_privacy_third_party_json"
    const val KEY_FINGERPRINT = "uniq14_privacy_fingerprint_json"
    const val KEY_CLEAR_ON_EXIT = "uniq14_privacy_clear_on_exit_json"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun hostSet(context: Context, key: String): Set<String> {
        val raw = prefs(context).getString(key, null) ?: return emptySet()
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

    private fun saveHostSet(context: Context, key: String, hosts: Set<String>) {
        val array = JSONArray()
        hosts.sorted().forEach { array.put(it) }
        prefs(context).edit().putString(key, array.toString()).apply()
    }

    private fun setHostFlag(context: Context, key: String, host: String, value: Boolean): Boolean {
        val clean = host.trim().lowercase()
        if (clean.isBlank()) return false
        val current = hostSet(context, key).toMutableSet()
        val changed = if (value) current.add(clean) else current.remove(clean)
        if (changed) saveHostSet(context, key, current)
        return changed
    }

    // ------------------------------------------------ third-party cookies

    /** Hosts allowed third-party cookies (everyone else gets the app default: off). */
    fun thirdPartyAllowedHosts(context: Context): Set<String> =
        hostSet(context, KEY_THIRD_PARTY)

    fun isThirdPartyAllowed(context: Context, host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return thirdPartyAllowedHosts(context).contains(host.lowercase())
    }

    fun setThirdPartyAllowed(context: Context, host: String, allowed: Boolean): Boolean =
        setHostFlag(context, KEY_THIRD_PARTY, host, allowed)

    // ------------------------------------------- fingerprinting reduction

    /** Hosts with fingerprinting reduction on. */
    fun fingerprintReducedHosts(context: Context): Set<String> =
        hostSet(context, KEY_FINGERPRINT)

    fun isFingerprintReduced(context: Context, host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return fingerprintReducedHosts(context).contains(host.lowercase())
    }

    fun setFingerprintReduced(context: Context, host: String, reduced: Boolean): Boolean =
        setHostFlag(context, KEY_FINGERPRINT, host, reduced)

    // ------------------------------------------------------- clear on exit

    /** Hosts whose site data is wiped when their last tab closes. */
    fun clearOnExitHosts(context: Context): Set<String> =
        hostSet(context, KEY_CLEAR_ON_EXIT)

    fun isClearOnExit(context: Context, host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return clearOnExitHosts(context).contains(host.lowercase())
    }

    fun setClearOnExit(context: Context, host: String, clear: Boolean): Boolean =
        setHostFlag(context, KEY_CLEAR_ON_EXIT, host, clear)

    // ------------------------------------------------------------ applying

    /**
     * Applies the per-site settings for [host] to [webView]. Call after the
     * WebView is created (createWebView) and again after navigation when the
     * host changes. [defaultUserAgent] is the app's normal UA string: when
     * fingerprint reduction is on for this host, form-data saving is turned
     * off and the UA is left at the stock value (the caller passes the stock
     * UA so the desktop-site toggle is not clobbered for other hosts).
     */
    @JvmStatic
    fun applyToWebView(
        context: Context,
        webView: WebView,
        host: String?,
        defaultUserAgent: String? = null
    ) {
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(
                webView, isThirdPartyAllowed(context, host)
            )
        } catch (_: Throwable) {
        }
        try {
            val settings: WebSettings = webView.settings
            if (isFingerprintReduced(context, host)) {
                settings.saveFormData = false
                // Do not invent a reduced UA string: keep the stock UA the
                // app already uses, so the site sees a normal browser.
                if (defaultUserAgent != null) settings.userAgentString = defaultUserAgent
            } else {
                settings.saveFormData = true
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Clear-on-exit for [closedHost]: wipes cookies (and, when
     * [clearCache] is true, the WebView cache) if [closedHost] is listed and
     * no tab for a listed host is still open ([otherListedHostsOpen]).
     *
     * CookieManager.removeAllCookies is global — Android offers no
     * per-host cookie removal — so this deliberately waits until the last
     * listed host's tab is gone before wiping, and the wipe then covers
     * every cookie. The caller passes [otherListedHostsOpen] = true when
     * any other clear-on-exit host still has an open tab.
     */
    @JvmStatic
    fun clearSiteDataOnTabClose(
        context: Context,
        webView: WebView?,
        closedHost: String?,
        otherListedHostsOpen: Boolean,
        clearCache: Boolean = false,
        onDone: (() -> Unit)? = null
    ) {
        if (closedHost.isNullOrBlank() || !isClearOnExit(context, closedHost)) {
            onDone?.invoke()
            return
        }
        if (otherListedHostsOpen) {
            onDone?.invoke()
            return
        }
        try {
            CookieManager.getInstance().removeAllCookies {
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                }
                if (clearCache) {
                    try {
                        webView?.clearCache(true)
                    } catch (_: Throwable) {
                    }
                }
                onDone?.invoke()
            }
        } catch (_: Throwable) {
            onDone?.invoke()
        }
    }
}
