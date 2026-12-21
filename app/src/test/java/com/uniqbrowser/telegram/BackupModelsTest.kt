package com.uniqbrowser.telegram

import com.uniqbrowser.telegram.core.BackupBatch
import com.uniqbrowser.telegram.core.BackupManifest
import com.uniqbrowser.telegram.core.BatchPayload
import com.uniqbrowser.telegram.core.HistoryMerge
import com.uniqbrowser.telegram.core.HistoryRecord
import com.uniqbrowser.telegram.core.RetryPolicy
import com.uniqbrowser.telegram.core.SyncQueue
import com.uniqbrowser.telegram.core.TelegramException
import com.uniqbrowser.telegram.core.VaultMarkers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupModelsTest {

    @Test
    fun manifestRoundTripAndRevision() {
        val manifest = BackupManifest(updatedAt = 100L)
        val batch = BackupBatch("b1", 555L, 120L, 3, "abc", 42, "uniq-history-b1.uqenc")
        val updated = manifest.withBatch(batch, 200L)
        assertEquals(1, updated.indexRevision)
        assertEquals(3, updated.totalRecords())
        val parsed = BackupManifest.parse(updated.toJson())
        assertNotNull(parsed)
        assertEquals(updated, parsed)
        // Adding the same batch id again replaces, never duplicates.
        val again = updated.withBatch(batch.copy(messageId = 556L), 300L)
        assertEquals(1, again.batches.size)
        assertEquals(556L, again.batches[0].messageId)
        assertNull(BackupManifest.parse("{\"version\":99}"))
        assertNull(BackupManifest.parse("broken"))
    }

    @Test
    fun batchPayloadRoundTripDropsInvalidRows() {
        val payload = BatchPayload(
            createdAt = 10L,
            records = listOf(
                HistoryRecord("https://a.test", "A", 1000L, 2),
                HistoryRecord("ftp://bad", "Bad", 1000L),
                HistoryRecord("https://b.test", "B", 0L)
            )
        )
        val parsed = BatchPayload.parse(payload.toJson())
        assertNotNull(parsed)
        assertEquals(1, parsed!!.records.size)
        assertEquals("https://a.test", parsed.records[0].url)
        assertEquals(2, parsed.records[0].visitCount)
        assertEquals(1000L, parsed.records[0].time)
        assertNull(BatchPayload.parse("nope"))
    }

    @Test
    fun historyMergeNeverOverwritesLocalRows() {
        val local = listOf(
            HistoryRecord("https://existing.test", "Local title", 500L, 7),
            HistoryRecord("https://old.test", "Old", 100L, 1)
        )
        val remote = listOf(
            HistoryRecord("https://existing.test", "Remote title", 900L, 3),
            HistoryRecord("https://new.test", "New", 900L, 1),
            HistoryRecord("https://new.test", "New duplicate", 200L, 1),
            HistoryRecord("not-a-url", "Bad", 100L),
            HistoryRecord("https://old.test", "Old again", 999L, 1)
        )
        val result = HistoryMerge.merge(local, remote, maxRows = 1000)
        assertEquals(1, result.added)
        assertEquals(3, result.skippedExisting)
        assertEquals(1, result.skippedInvalid)
        val existing = result.merged.first { it.url == "https://existing.test" }
        assertEquals("Local title", existing.title)
        assertEquals(500L, existing.time)
        assertEquals(7, existing.visitCount)
        val added = result.merged.first { it.url == "https://new.test" }
        assertEquals(900L, added.time)
        assertTrue(result.merged.any { it.url == "https://old.test" && it.title == "Old" })
    }

    @Test
    fun historyMergeCapsRowsButKeepsNewest() {
        val local = (1..5).map { HistoryRecord("https://local$it.test", "L$it", it * 10L) }
        val remote = (6..10).map { HistoryRecord("https://remote$it.test", "R$it", it * 10L) }
        val result = HistoryMerge.merge(local, remote, maxRows = 6)
        assertEquals(6, result.merged.size)
        assertEquals("https://remote10.test", result.merged.first().url)
        assertFalse(result.merged.any { it.url == "https://local1.test" })
    }

    @Test
    fun floodWaitParsing() {
        val e = TelegramException(429, "FLOOD_WAIT_17")
        assertTrue(e.isFloodWait)
        assertEquals(17, e.floodWaitSeconds)
        assertTrue(e.isRetryable)
        assertEquals(17_000L, RetryPolicy().delayMs(1, e))
        val plain = TelegramException(400, "PHONE_CODE_INVALID")
        assertFalse(plain.isFloodWait)
        assertFalse(plain.isRetryable)
        assertFalse(RetryPolicy().shouldRetry(1, plain))
        assertTrue(RetryPolicy().shouldRetry(1, TelegramException(500, "Internal error")))
        assertFalse(RetryPolicy(maxAttempts = 3).shouldRetry(3, TelegramException(500, "Internal error")))
    }

    @Test
    fun exponentialBackoffWithoutJitter() {
        val policy = RetryPolicy(maxAttempts = 5, baseDelayMs = 1000, maxDelayMs = 10_000, jitterFraction = 0.0)
        val error = TelegramException(500, "Internal error")
        assertEquals(1000L, policy.delayMs(1, error))
        assertEquals(2000L, policy.delayMs(2, error))
        assertEquals(4000L, policy.delayMs(3, error))
        assertEquals(8000L, policy.delayMs(4, error))
        assertEquals(10_000L, policy.delayMs(5, error))
        // FLOOD_WAIT wins over the local backoff curve.
        assertEquals(4000L, policy.delayMs(1, TelegramException(429, "FLOOD_WAIT_4")))
    }

    @Test
    fun queuePersistsAndBacksOff() {
        val kv = MapKvStore()
        val storage = object : SyncQueue.QueueStorage {
            override fun load(): String? = kv.getString("q")
            override fun save(json: String) { kv.putString("q", json) }
        }
        val queue = SyncQueue(storage)
        val record = HistoryRecord("https://a.test", "A", 1000L)
        queue.enqueue(SyncQueue.Item("b1", 100L, listOf(record)))
        queue.markFailed("b1", 1000L, 2000L, "FLOOD_WAIT_2")
        assertEquals(1, queue.size())
        assertEquals(0, queue.due(1500L).size)
        assertEquals(1, queue.due(3000L).size)
        assertEquals(1, queue.due(0L, force = true).size)

        // A fresh queue instance reads persisted items, attempts and backoff.
        val reloaded = SyncQueue(storage)
        val item = reloaded.items().single()
        assertEquals("b1", item.batchId)
        assertEquals(1, item.attempts)
        assertEquals(3000L, item.nextAttemptAt)
        assertEquals("FLOOD_WAIT_2", item.lastError)
        assertEquals(record, item.records.single())
        reloaded.remove("b1")
        assertEquals(0, SyncQueue(storage).size())
    }

    @Test
    fun markersAndFingerprintAreStable() {
        val record = HistoryRecord("https://a.test", "A", 1000L, 2)
        assertEquals(record.fingerprint(), record.copy().fingerprint())
        assertFalse(record.fingerprint() == record.copy(time = 1001L).fingerprint())
        assertTrue(VaultMarkers.KEY_PREFIX.startsWith("UNIQ_KEY_V1:"))
        assertFalse(record.fingerprint().contains("A"))
    }
}
