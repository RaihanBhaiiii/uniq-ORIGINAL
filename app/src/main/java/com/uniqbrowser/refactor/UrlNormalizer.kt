package com.uniqbrowser.refactor

import com.uniqbrowser.UrlTools
import java.net.URLEncoder
import java.util.Locale

/**
 * Pure-Kotlin extraction of the omnibox address-resolution rules
 * (v1.4.0).
 *
 * In 1.3.0 this logic lived partly in [UrlTools] (looksLikeUrl /
 * normalizeUrl / isLocalAddress) and partly inline in
 * BrowserActivity.resolveAddress (line ~3618) and the suggestion builder
 * (line ~3074). This object is the single, unit-testable home for it:
 * it has no Android classes, only java.* / kotlin.*, so it is covered by
 * plain JVM tests (see UrlNormalizerTest).
 *
 * The URL-vs-search decision itself is delegated to [UrlTools] so the
 * two do not drift apart; this object adds the pieces that were inline
 * in the activity (blank handling, search-URL building, display host).
 */
object UrlNormalizer {

    /** What typed omnibox input resolves to. */
    sealed class Resolved {
        /** A navigable URL. */
        data class Url(val url: String) : Resolved()

        /** A search URL built from [searchQueryUrl] + the encoded query. */
        data class Search(val url: String, val query: String) : Resolved()

        /** Blank / whitespace-only input: there is nothing to resolve. */
        object Blank : Resolved()
    }

    /** True when the input should be treated as an address, not a search. */
    fun isUrl(input: String): Boolean = UrlTools.looksLikeUrl(input)

    /** True when the input is non-blank text that should be searched. */
    fun isSearchQuery(input: String): Boolean {
        val value = input.trim()
        return value.isNotEmpty() && !UrlTools.looksLikeUrl(value)
    }

    /**
     * Adds a scheme to a bare address, mirroring [UrlTools.normalizeUrl]:
     * an explicit http(s) scheme is kept as typed, local/private addresses
     * get http://, everything else gets https://. Leading/trailing
     * whitespace and control characters are stripped first.
     */
    fun normalize(input: String): String {
        val value = clean(input)
        if (value.isEmpty()) return ""
        return UrlTools.normalizeUrl(value)
    }

    /**
     * Resolves omnibox input the way BrowserActivity.resolveAddress did:
     * URLs normalise, anything else becomes a search against
     * [searchQueryUrl] (the engine's query prefix, e.g.
     * "https://www.google.com/search?q=" — callers pass
     * searchEngine.query, exactly as the activity did).
     */
    fun resolve(input: String, searchQueryUrl: String): Resolved {
        val value = clean(input)
        if (value.isEmpty()) return Resolved.Blank
        return if (UrlTools.looksLikeUrl(value)) {
            Resolved.Url(UrlTools.normalizeUrl(value))
        } else {
            Resolved.Search(searchQueryUrl + encodeQuery(value), value)
        }
    }

    /**
     * Encodes one search query for appending to a search URL, matching
     * android.net.Uri.encode: spaces become %20 (not '+'), and reserved
     * characters such as '&' and '?' are percent-encoded.
     */
    fun encodeQuery(query: String): String =
        URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
            .replace("+", "%20")

    /**
     * The host of whatever was typed: scheme, user info, port, path and
     * query stripped, lower-cased; IPv6 literals unwrapped from brackets.
     * Pure-Kotlin mirror of UrlTools' private hostOf, exposed here so the
     * HTTPS-only rules (and tests) can use it without Android classes.
     */
    fun hostOf(value: String): String {
        var host = value.trim()
        val schemeIndex = host.indexOf("://")
        if (schemeIndex >= 0) host = host.substring(schemeIndex + 3)
        host = host.substringBefore('/').substringBefore('?').substringBefore('#')
        host = host.substringAfterLast('@')
        host = if (host.startsWith("[")) {
            host.substringBefore(']').removePrefix("[")
        } else {
            host.substringBefore(':')
        }
        return host.lowercase(Locale.ROOT)
    }

    /**
     * Chrome-style display host for a URL (scheme and leading "www."
     * removed), without android.net.Uri. Returns the input unchanged when
     * it has no http(s) scheme or no host.
     */
    fun displayHost(url: String): String {
        val value = url.trim()
        val lower = value.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return url
        val host = hostOf(value).removePrefix("www.")
        return host.ifBlank { url }
    }

    /** Strips surrounding whitespace and ASCII control characters. */
    private fun clean(input: String): String =
        input.filter { it.code >= 0x20 && it.code != 0x7F }.trim()
}

/**
 * Pure HTTPS-only decision logic (v1.4.0).
 *
 * 1.3.0 had no HTTPS-only behaviour: an explicitly typed http:// URL was
 * loaded over plain HTTP. This object is the testable core of the
 * HTTPS-only feature — the part that needs no Android classes. The
 * wiring (where navigation / WebViewClient consults it, and the
 * user-facing setting) belongs to the privacy workstream; it calls
 * [upgradeUrl] / [upgradeIfNeeded] and loads the returned URL instead.
 *
 * Rules:
 * - http:// URLs to public hosts upgrade to https://.
 * - https://, non-http schemes (intent:, data:, file:, about:, …) and
 *   blank/invalid input never upgrade.
 * - Local/private hosts (localhost, *.local/.lan/.home/.internal,
 *   10/8, 172.16/12, 192.168/16, 127/8, 169.254/16, ::1) are exempt:
 *   they usually have no valid TLS certificate, so upgrading would
 *   break them. [UrlTools.isLocalAddress] is the authority for that.
 */
object HttpsOnly {

    /** True when [url] is an http:// URL to a public host. */
    fun shouldUpgrade(url: String): Boolean {
        val value = url.trim()
        if (!value.startsWith("http://", ignoreCase = true)) return false
        val host = UrlNormalizer.hostOf(value)
        if (host.isEmpty()) return false
        return !UrlTools.isLocalAddress(value)
    }

    /**
     * The https:// equivalent of [url], or null when no upgrade applies
     * (already https, a non-http scheme, a local host, or blank input).
     * Only the scheme is changed; host, port, path, query and fragment
     * are preserved byte-for-byte, including the original casing.
     */
    fun upgradeUrl(url: String): String? {
        if (!shouldUpgrade(url)) return null
        return "https://" + url.trim().substring("http://".length)
    }

    /** [upgradeUrl] when it applies, otherwise [url] unchanged. */
    fun upgradeIfNeeded(url: String): String = upgradeUrl(url) ?: url
}
