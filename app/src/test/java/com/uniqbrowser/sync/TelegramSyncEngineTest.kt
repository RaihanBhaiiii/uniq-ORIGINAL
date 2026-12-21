package com.uniqbrowser.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramSyncEngineTest {

    @Test
    fun syncCryptoRoundTripAndUniqueSaltNonce() {
        val plain = """[{"url":"https://example.com","title":"Example","timestamp":1000}]"""
        val enc1 = SyncCrypto.encrypt(plain, "correct-horse-battery-staple")
        val enc2 = SyncCrypto.encrypt(plain, "correct-horse-battery-staple")
        assertNotNull(enc1)
        assertNotNull(enc2)
        assertNotEquals(enc1, enc2)
        assertTrue(enc1!!.startsWith("v2:"))
        assertEquals(plain, SyncCrypto.decrypt(enc1, "correct-horse-battery-staple"))
        assertNull(SyncCrypto.decrypt(enc1, "wrong-password"))
    }

    @Test
    fun historyMergerPreservesLocalAndUnionsRemote() {
        val local = listOf(
            HistoryRecord("https://local.dev", "Local", 200L, 2),
            HistoryRecord("https://shared.dev/", "Old Title", 100L, 1)
        )
        val remote = listOf(
            HistoryRecord("https://shared.dev", "New Title", 500L, 4),
            HistoryRecord("https://cloud.dev", "Cloud", 300L, 1)
        )
        val merged = HistoryMerger.merge(local, remote)
        assertEquals(3, merged.size)
        val shared = merged.first { it.normalizedUrl() == "https://shared.dev" }
        assertEquals("New Title", shared.title)
        assertEquals(500L, shared.timestamp)
        assertEquals(4, shared.visitCount)
        assertTrue(merged.any { it.url == "https://local.dev" })
        assertTrue(merged.any { it.url == "https://cloud.dev" })
    }

    @Test
    fun incrementalDiffDeduplicatesAndFiltersOldRecords() {
        val records = listOf(
            HistoryRecord("https://a.com/", "A old", 100L, 1),
            HistoryRecord("https://a.com", "A new", 200L, 2),
            HistoryRecord("https://b.com", "B seen", 50L, 1)
        )
        val diff = IncrementalDiff.compute(records, mapOf("https://b.com" to 50L))
        assertEquals(1, diff.size)
        assertEquals("A new", diff.first().title)
    }

    @Test
    fun cloudIndexJsonRoundTrip() {
        val original = CloudIndex(
            schemaVersion = 2,
            updatedAt = 123456L,
            deviceId = "dev-1",
            entryCount = 42,
            chunkMessageIds = listOf(10L, 20L, 30L)
        )
        val parsed = CloudIndex.fromJsonString(original.toJsonString())
        assertEquals(original, parsed)
    }

    @Test
    fun floodWaitParsingAndQueueBackoff() {
        assertEquals(17L, FloodWaitPolicy.parseWaitSeconds("FLOOD_WAIT_17"))
        assertEquals(45L, FloodWaitPolicy.parseWaitSeconds("Too Many Requests: retry after 45"))
        assertEquals(18_000L, FloodWaitPolicy.backoffMillis(0, 17L))

        val queue = SyncQueue()
        val batch = PendingSyncBatch("b1", listOf(HistoryRecord("https://x.com", "X", 1L)))
        queue.enqueue(batch)
        val taken = queue.nextReady(0L)
        assertNotNull(taken)
        queue.requeueWithBackoff(taken!!, 1_000L, 10L)
        assertNull(queue.nextReady(5_000L))
        assertNotNull(queue.nextReady(13_000L))
    }
}
