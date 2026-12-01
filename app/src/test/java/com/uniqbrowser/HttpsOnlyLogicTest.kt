package com.uniqbrowser

import com.uniqbrowser.refactor.HttpsOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the HTTPS-only decision logic in
 * refactor/HttpsOnly (part of UrlNormalizer.kt). No Android classes are
 * used here, so these run under `gradle :app:testDebugUnitTest` with
 * JUnit only.
 *
 * 1.3.0 had no HTTPS-only behaviour, so there is no legacy behaviour to
 * preserve — these tests pin the rules documented on [HttpsOnly]:
 * public http:// upgrades, local hosts and non-http schemes do not.
 */
class HttpsOnlyLogicTest {

    @Test
    fun `public http urls upgrade to https`() {
        assertTrue(HttpsOnly.shouldUpgrade("http://example.com"))
        assertTrue(HttpsOnly.shouldUpgrade("http://example.com:80/a?b=1#frag"))
        assertEquals("https://example.com", HttpsOnly.upgradeUrl("http://example.com"))
        assertEquals(
            "https://example.com:80/a?b=1#frag",
            HttpsOnly.upgradeUrl("http://example.com:80/a?b=1#frag")
        )
        assertEquals("https://example.com", HttpsOnly.upgradeIfNeeded("http://example.com"))
    }

    @Test
    fun `uppercase http scheme still upgrades and only the scheme changes`() {
        assertTrue(HttpsOnly.shouldUpgrade("HTTP://Example.COM/Path"))
        assertEquals("https://Example.COM/Path", HttpsOnly.upgradeUrl("HTTP://Example.COM/Path"))
    }

    @Test
    fun `https urls do not upgrade`() {
        assertFalse(HttpsOnly.shouldUpgrade("https://example.com"))
        assertNull(HttpsOnly.upgradeUrl("https://example.com"))
        assertEquals("https://example.com", HttpsOnly.upgradeIfNeeded("https://example.com"))
    }

    @Test
    fun `non-http schemes do not upgrade`() {
        assertFalse(HttpsOnly.shouldUpgrade("intent://example.com#Intent;end"))
        assertFalse(HttpsOnly.shouldUpgrade("data:text/html,hello"))
        assertFalse(HttpsOnly.shouldUpgrade("file:///sdcard/page.html"))
        assertFalse(HttpsOnly.shouldUpgrade("about:blank"))
        assertFalse(HttpsOnly.shouldUpgrade("ftp://example.com/file"))
        assertNull(HttpsOnly.upgradeUrl("about:blank"))
    }

    @Test
    fun `local and private hosts are exempt`() {
        assertFalse(HttpsOnly.shouldUpgrade("http://localhost"))
        assertFalse(HttpsOnly.shouldUpgrade("http://localhost:8080/admin"))
        assertFalse(HttpsOnly.shouldUpgrade("http://127.0.0.1:8080"))
        assertFalse(HttpsOnly.shouldUpgrade("http://10.0.0.5"))
        assertFalse(HttpsOnly.shouldUpgrade("http://172.16.0.9"))
        assertFalse(HttpsOnly.shouldUpgrade("http://192.168.1.1"))
        assertFalse(HttpsOnly.shouldUpgrade("http://169.254.10.1"))
        assertFalse(HttpsOnly.shouldUpgrade("http://my-router.local"))
        assertFalse(HttpsOnly.shouldUpgrade("http://[::1]/"))
        assertNull(HttpsOnly.upgradeUrl("http://localhost:3000"))
        assertEquals(
            "http://localhost:3000",
            HttpsOnly.upgradeIfNeeded("http://localhost:3000")
        )
    }

    @Test
    fun `public-looking addresses that are not local do upgrade`() {
        assertTrue(HttpsOnly.shouldUpgrade("http://8.8.8.8"))
        assertTrue(HttpsOnly.shouldUpgrade("http://172.15.0.1"))
        assertTrue(HttpsOnly.shouldUpgrade("http://192.169.0.1"))
    }

    @Test
    fun `blank and schemeless input does not upgrade`() {
        assertFalse(HttpsOnly.shouldUpgrade(""))
        assertFalse(HttpsOnly.shouldUpgrade("   "))
        assertFalse(HttpsOnly.shouldUpgrade("example.com"))
        assertNull(HttpsOnly.upgradeUrl(""))
        assertEquals("example.com", HttpsOnly.upgradeIfNeeded("example.com"))
    }
}
