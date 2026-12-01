package com.uniqbrowser

import com.uniqbrowser.refactor.UrlNormalizer
import com.uniqbrowser.refactor.UrlNormalizer.Resolved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for UrlNormalizer. No Android classes are used here, so
 * these run under `gradle :app:testDebugUnitTest` with JUnit only.
 * Behaviour mirrors UrlToolsTest (1.3.0) and BrowserActivity.resolveAddress.
 */
class UrlNormalizerTest {

    @Test
    fun `typed addresses are recognised as urls`() {
        assertTrue(UrlNormalizer.isUrl("https://example.com"))
        assertTrue(UrlNormalizer.isUrl("HTTP://example.com/path"))
        assertTrue(UrlNormalizer.isUrl("example.com"))
        assertTrue(UrlNormalizer.isUrl("sub.example.co.uk/path?q=1"))
        assertTrue(UrlNormalizer.isUrl("localhost:8080"))
        assertTrue(UrlNormalizer.isUrl("192.168.1.5"))
    }

    @Test
    fun `search terms are not urls`() {
        assertFalse(UrlNormalizer.isUrl("hacker news"))
        assertFalse(UrlNormalizer.isUrl(""))
        assertFalse(UrlNormalizer.isUrl("   "))
        assertFalse(UrlNormalizer.isUrl(".hidden"))
        assertFalse(UrlNormalizer.isUrl("what is 2.5 cm"))
        assertTrue(UrlNormalizer.isSearchQuery("hacker news"))
        assertFalse(UrlNormalizer.isSearchQuery(""))
        assertFalse(UrlNormalizer.isSearchQuery("example.com"))
    }

    @Test
    fun `normalise adds https and keeps explicit schemes`() {
        assertEquals("https://example.com", UrlNormalizer.normalize("example.com"))
        assertEquals("https://example.com/a", UrlNormalizer.normalize("example.com/a"))
        assertEquals("http://192.168.0.2", UrlNormalizer.normalize("192.168.0.2"))
        assertEquals("http://localhost:8080", UrlNormalizer.normalize("localhost:8080"))
        assertEquals("https://example.com", UrlNormalizer.normalize("https://example.com"))
        assertEquals("http://example.com", UrlNormalizer.normalize("http://example.com"))
        assertEquals("https://example.com", UrlNormalizer.normalize("  example.com  "))
        assertEquals("", UrlNormalizer.normalize("   "))
    }

    @Test
    fun `resolve returns urls and search urls`() {
        val engine = "https://www.google.com/search?q="
        assertEquals(
            Resolved.Url("https://example.com"),
            UrlNormalizer.resolve("example.com", engine)
        )
        assertEquals(
            Resolved.Url("http://example.com"),
            UrlNormalizer.resolve("http://example.com", engine)
        )
        assertEquals(
            Resolved.Search(engine + "hacker%20news", "hacker news"),
            UrlNormalizer.resolve("hacker news", engine)
        )
        assertEquals(Resolved.Blank, UrlNormalizer.resolve("", engine))
        assertEquals(Resolved.Blank, UrlNormalizer.resolve("   ", engine))
    }

    @Test
    fun `search queries are encoded like Uri encode`() {
        assertEquals("hacker%20news", UrlNormalizer.encodeQuery("hacker news"))
        assertEquals("a%26b%3Fc", UrlNormalizer.encodeQuery("a&b?c"))
        assertEquals("caf%C3%A9", UrlNormalizer.encodeQuery("café"))
        assertEquals("plain", UrlNormalizer.encodeQuery("plain"))
    }

    @Test
    fun `hostOf strips scheme userinfo port path and query`() {
        assertEquals("example.com", UrlNormalizer.hostOf("https://user@example.com:8443/a?b=1#c"))
        assertEquals("example.com", UrlNormalizer.hostOf("EXAMPLE.COM/path"))
        assertEquals("::1", UrlNormalizer.hostOf("http://[::1]:8080/"))
        assertEquals("192.168.0.1", UrlNormalizer.hostOf("192.168.0.1:8080"))
        assertEquals("", UrlNormalizer.hostOf(""))
    }

    @Test
    fun `displayHost drops scheme and www`() {
        assertEquals("example.com", UrlNormalizer.displayHost("https://www.example.com/"))
        assertEquals("example.com", UrlNormalizer.displayHost("http://example.com/a"))
        assertEquals("sub.example.com", UrlNormalizer.displayHost("https://sub.example.com"))
        // Non-http schemes and bare input are returned unchanged.
        assertEquals("about:blank", UrlNormalizer.displayHost("about:blank"))
        assertEquals("example.com", UrlNormalizer.displayHost("example.com"))
    }
}
