package com.uniqbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlToolsTest {

    @Test
    fun `typed addresses are recognised as urls`() {
        assertTrue(UrlTools.looksLikeUrl("https://example.com"))
        assertTrue(UrlTools.looksLikeUrl("HTTP://example.com/path"))
        assertTrue(UrlTools.looksLikeUrl("example.com"))
        assertTrue(UrlTools.looksLikeUrl("sub.example.co.uk/path?q=1"))
        assertTrue(UrlTools.looksLikeUrl("localhost:8080"))
        assertTrue(UrlTools.looksLikeUrl("192.168.1.5"))
    }

    @Test
    fun `search terms are not urls`() {
        assertFalse(UrlTools.looksLikeUrl("hacker news"))
        assertFalse(UrlTools.looksLikeUrl(""))
        assertFalse(UrlTools.looksLikeUrl("   "))
        assertFalse(UrlTools.looksLikeUrl(".hidden"))
        assertFalse(UrlTools.looksLikeUrl("what is 2.5 cm"))
    }

    @Test
    fun `private and local hosts are detected`() {
        assertTrue(UrlTools.isLocalAddress("localhost"))
        assertTrue(UrlTools.isLocalAddress("localhost:3000"))
        assertTrue(UrlTools.isLocalAddress("my-router.local"))
        assertTrue(UrlTools.isLocalAddress("10.1.2.3"))
        assertTrue(UrlTools.isLocalAddress("127.0.0.1:8080"))
        assertTrue(UrlTools.isLocalAddress("172.16.0.9"))
        assertTrue(UrlTools.isLocalAddress("172.31.255.254"))
        assertTrue(UrlTools.isLocalAddress("192.168.0.4"))
        assertTrue(UrlTools.isLocalAddress("169.254.10.1"))
        assertTrue(UrlTools.isLocalAddress("http://192.168.1.1/admin"))
        assertTrue(UrlTools.isLocalAddress("user@10.0.0.1:22"))
    }

    @Test
    fun `public hosts are not local`() {
        assertFalse(UrlTools.isLocalAddress("example.com"))
        assertFalse(UrlTools.isLocalAddress("8.8.8.8"))
        assertFalse(UrlTools.isLocalAddress("172.15.0.1"))
        assertFalse(UrlTools.isLocalAddress("172.32.0.1"))
        assertFalse(UrlTools.isLocalAddress("192.169.0.1"))
        assertFalse(UrlTools.isLocalAddress(""))
    }

    @Test
    fun `local addresses keep http while public ones get https`() {
        assertEquals("https://example.com", UrlTools.normalizeUrl("example.com"))
        assertEquals("https://example.com/a", UrlTools.normalizeUrl("example.com/a"))
        assertEquals("http://192.168.0.2", UrlTools.normalizeUrl("192.168.0.2"))
        assertEquals("http://localhost:8080", UrlTools.normalizeUrl("localhost:8080"))
        assertEquals("https://example.com", UrlTools.normalizeUrl("https://example.com"))
        assertEquals("http://example.com", UrlTools.normalizeUrl("http://example.com"))
    }
}
