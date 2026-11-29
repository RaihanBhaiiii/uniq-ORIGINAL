package com.uniqbrowser

import java.util.Locale

// Address parsing used by the omnibox. It is plain Kotlin with no Android types so the
// rules can be covered by JVM unit tests; the activity only supplies the search engine.
internal object UrlTools {

    fun looksLikeUrl(raw: String): Boolean {
        val value = raw.trim()
        if (value.startsWith("https://", true) || value.startsWith("http://", true)) return true
        if (isLocalAddress(value)) return true
        return value.isNotEmpty() && !value.contains(' ') && value.contains('.') &&
            !value.startsWith(".")
    }

    fun isLocalAddress(value: String): Boolean {
        val host = hostOf(value)
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" ||
            host.endsWith(".local") || host.endsWith(".lan") ||
            host.endsWith(".home") || host.endsWith(".internal")
        ) return true
        val octets = host.split('.')
        if (octets.size != 4 || octets.any { it.isEmpty() || it.any { ch -> !ch.isDigit() } }) return false
        val ip = octets.mapNotNull { it.toIntOrNull() }
        if (ip.size != 4 || ip.any { it !in 0..255 }) return false
        return ip[0] == 10 || ip[0] == 127 ||
            (ip[0] == 172 && ip[1] in 16..31) ||
            (ip[0] == 192 && ip[1] == 168) ||
            (ip[0] == 169 && ip[1] == 254)
    }

    fun normalizeUrl(raw: String): String {
        val value = raw.trim()
        return if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
            value
        } else if (isLocalAddress(value)) {
            "http://$value"
        } else {
            "https://$value"
        }
    }

    // The host of whatever the reader typed: scheme, user info, port, path and query all
    // stripped, lower cased. IPv6 literals are unwrapped from their brackets.
    private fun hostOf(value: String): String {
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
}
