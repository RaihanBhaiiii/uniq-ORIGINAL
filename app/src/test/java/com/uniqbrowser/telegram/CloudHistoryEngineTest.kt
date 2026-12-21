package com.uniqbrowser.telegram

import com.uniqbrowser.telegram.core.CloudHistoryEngine
import com.uniqbrowser.telegram.core.HistoryRecord
import com.uniqbrowser.telegram.core.RetryPolicy
import com.uniqbrowser.telegram.core.TelegramException
import com.uniqbrowser.telegram.core.VaultCrypto
import com.uniqbrowser.telegram.core.VaultMarkers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class CloudHistoryEngineTest {

    private val password = "correct-horse-battery"
    private val fixedNow = 1_700_000_000_000L

    private fun history(count: Int, start: Int = 0): FakeHistoryRepository =
        FakeHistoryRepository(
            (start until start + count).map { index ->
                HistoryRecord(
                    url = "https://site$index.example/page",
                    title = "Page $index",
                    time = 1_600_000_000_000L + index * 1000L,
                    visitCount = 1 + (index % 3)
                )
            }
        )

    private fun engine(
        backend: FakeVaultBackend,
        history: FakeHistoryRepository,
        kv: MapKvStore,
        now: () -> Long = { fixedNow },
        delays: MutableList<Long> = mutableListOf(),
        batchSize: Int = 2,
        maxAttempts: Int = 3
    ): CloudHistoryEngine = CloudHistoryEngine(
        backend = backend,
        history = history,
        kv = kv,
        now = now,
        random = SecureRandom(),
        retryPolicy = RetryPolicy(
            maxAttempts = maxAttempts,
            baseDelayMs = 1000L,
            maxDelayMs = 10_000L,
            jitterFraction = 0.0
        ),
        sleep = { ms -> delays.add(ms) },
        batchSize = batchSize,
        maxRows = 1000,
        keyIterations = 10_000
    )

    private suspend fun initialized(
        backend: FakeVaultBackend = FakeVaultBackend(),
        history: FakeHistoryRepository = FakeHistoryRepository(),
        kv: MapKvStore = MapKvStore(),
        delays: MutableList<Long> = mutableListOf()
    ): Triple<FakeVaultBackend, CloudHistoryEngine, ByteArray> {
        val eng = engine(backend, history, kv, delays = delays)
        val setup = eng.initializeVault(password.toCharArray())
        assertTrue(setup.error, setup.success)
        return Triple(backend, eng, setup.dataKey!!)
    }

    // ---- Auth / vault lifecycle ---------------------------------------------

    @Test
    fun initializeVaultCreatesOneKeyAndManifest() = runBlocking {
        val backend = FakeVaultBackend()
        val kv = MapKvStore()
        val eng = engine(backend, FakeHistoryRepository(), kv)
        val setup = eng.initializeVault(password.toCharArray())
        assertTrue(setup.success)
        assertFalse(setup.alreadyInitialized)
        assertEquals(1, backend.createCalls)
        assertEquals(1, backend.textMessagesWithPrefix(VaultMarkers.KEY_PREFIX).size)
        assertEquals(1, backend.documentsWithCaptionPrefix(VaultMarkers.MANIFEST_PREFIX).size)
        assertNotNull(backend.messages[backend.pinnedId])
        assertEquals(1, backend.pinnedId.let { backend.messages[it]?.message?.caption?.startsWith(VaultMarkers.MANIFEST_PREFIX) }.let { if (it == true) 1 else 0 })
    }

    @Test
    fun initializeVaultRejectsShortPasswordAndSecondSetup() = runBlocking {
        val backend = FakeVaultBackend()
        val kv = MapKvStore()
        val eng = engine(backend, FakeHistoryRepository(), kv)
        val short = eng.initializeVault("short".toCharArray())
        assertFalse(short.success)
        assertTrue(short.error.contains("8"))
        assertTrue(backend.messages.isEmpty())

        val first = eng.initializeVault(password.toCharArray())
        assertTrue(first.success)
        val second = eng.initializeVault("another-password".toCharArray())
        assertFalse(second.success)
        assertTrue(second.alreadyInitialized)
        // The original key envelope is not replaced.
        assertEquals(1, backend.textMessagesWithPrefix(VaultMarkers.KEY_PREFIX).size)
        assertTrue(backend.textMessagesWithPrefix(VaultMarkers.KEY_PREFIX).single().message.text.startsWith(VaultMarkers.KEY_PREFIX))
    }

    @Test
    fun vaultFallsBackToSavedMessages() = runBlocking {
        val backend = FakeVaultBackend(fallbackToSavedMessages = true)
        val (_, eng, key) = initialized(backend = backend, history = history(2))
        val setupInfo = eng.initializeVault(password.toCharArray())
        assertFalse(setupInfo.success)
        val unlock = eng.unlockVault(password.toCharArray())
        assertTrue(unlock.success)
        val sync = eng.syncBatch(key)
        assertTrue(sync.success)
        assertEquals(1, sync.uploadedBatches)
        assertEquals(0, backend.createCalls)
    }

    @Test
    fun secondDeviceReusesExistingVaultWithoutDuplicate() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, engine1, key) = initialized(backend = backend, history = history(3))
        engine1.syncBatch(key)
        assertEquals(1, backend.createCalls)

        // Device 2 has its own prefs and history but the same Telegram account.
        val kv2 = MapKvStore()
        val engine2 = engine(backend, history(1, start = 10), kv2)
        assertTrue(engine2.unlockVault(password.toCharArray()).success)
        val sync2 = engine2.syncBatch(key)
        assertTrue(sync2.success)
        assertEquals(1, backend.createCalls)
        assertEquals(1, sync2.uploadedBatches)
    }

    // ---- Unlock --------------------------------------------------------------

    @Test
    fun unlockRejectsWrongPasswordAndNoVault() = runBlocking {
        val backend = FakeVaultBackend()
        val eng = engine(backend, FakeHistoryRepository(), MapKvStore())
        val noVault = eng.unlockVault(password.toCharArray())
        assertFalse(noVault.success)
        assertTrue(noVault.error.contains("No Telegram vault key"))

        val (_, eng2, key) = initialized(backend = backend)
        val wrong = eng2.unlockVault("wrong-password".toCharArray())
        assertFalse(wrong.success)
        assertNull(wrong.dataKey)
        assertEquals("Wrong master password", wrong.error)
        assertTrue(wrong.envelopes.isNotEmpty())

        val right = eng2.unlockVault(password.toCharArray())
        assertTrue(right.success)
        assertEquals(32, right.dataKey!!.size)
        assertTrue(key.contentEquals(right.dataKey!!))
    }

    // ---- Sync ----------------------------------------------------------------

    @Test
    fun syncEncryptsEverythingAndIsIncremental() = runBlocking {
        val backend = FakeVaultBackend()
        val hist = history(5)
        val kv = MapKvStore()
        val (_, eng, key) = initialized(backend = backend, history = hist, kv = kv)

        val first = eng.syncBatch(key)
        assertTrue(first.error, first.success)
        assertEquals(3, first.uploadedBatches)
        assertEquals(5, first.uploadedRecords)
        assertEquals(0, first.pendingBatches)
        assertEquals(3, first.manifestRevision)

        // Batch documents exist with markers and no plaintext anywhere.
        val batches = backend.documentsWithCaptionPrefix(VaultMarkers.BATCH_PREFIX)
        assertEquals(3, batches.size)
        for (stored in backend.messages.values) {
            val doc = stored.document
            if (doc != null) {
                val text = String(doc, Charsets.ISO_8859_1)
                assertFalse(text.contains("site0.example"))
                assertFalse(text.contains("Page 0"))
                assertEquals("UQE1", String(doc, 0, 4, Charsets.US_ASCII))
            }
            assertFalse(stored.message.caption.contains("site0"))
            assertFalse(stored.message.text.contains("site0"))
        }
        // Only ciphertext and the public wrapped key envelope are stored.
        val texts = backend.messages.values.filter { !it.message.isDocument }.map { it.message.text }
        assertTrue(texts.all { it.startsWith(VaultMarkers.KEY_PREFIX) })
        assertFalse(texts.any { it.contains(password) })

        // Stats reflect the upload.
        val stats = eng.localStats()
        assertEquals(3, stats.batchCount)
        assertEquals(5, stats.recordCount)
        assertEquals(fixedNow, stats.lastSyncAt)

        // Nothing new: no new batch, no new manifest.
        val messagesBefore = backend.messages.size
        val second = eng.syncBatch(key)
        assertTrue(second.success)
        assertTrue(second.nothingToSync)
        assertEquals(0, second.uploadedBatches)
        assertEquals(messagesBefore, backend.messages.size)

        // Add one new row: only that row is uploaded.
        hist.rows.add(0, HistoryRecord("https://new.example/x", "New", 1_600_000_100_000L))
        val third = eng.syncBatch(key)
        assertTrue(third.success)
        assertEquals(1, third.uploadedBatches)
        assertEquals(1, third.uploadedRecords)
        assertEquals(4, third.manifestRevision)
    }

    @Test
    fun syncingWithInvalidKeyFails() = runBlocking {
        val (_, eng, _) = initialized()
        val result = eng.syncBatch(ByteArray(4))
        assertFalse(result.success)
        assertTrue(result.error.contains("locked"))
    }

    @Test
    fun syncKeepsRetryQueueAndRetriesLaterWithoutDuplicates() = runBlocking {
        val backend = FakeVaultBackend()
        val hist = history(2)
        val kv = MapKvStore()
        var clock = fixedNow
        val delays = mutableListOf<Long>()
        val eng = engine(backend, hist, kv, now = { clock }, delays = delays, batchSize = 2)
        val setup = eng.initializeVault(password.toCharArray())
        val key = setup.dataKey!!

        backend.failUploadsRemaining = 10
        val failed = eng.syncBatch(key)
        assertFalse(failed.success)
        assertEquals(1, failed.pendingBatches)
        assertTrue(failed.retryable)
        assertEquals(0, failed.uploadedBatches)
        assertEquals("Internal error", failed.error)
        // maxAttempts = 3: retries waited 1000 ms and 2000 ms.
        assertEquals(listOf(1000L, 2000L), delays)

        // New engine instance: the queue survives an app restart.
        val eng2 = engine(backend, hist, kv, now = { clock }, delays = delays, batchSize = 2)
        val notDue = eng2.syncBatch(key)
        assertTrue(notDue.success)
        assertTrue(notDue.nothingToSync)
        assertEquals(1, notDue.pendingBatches)
        assertEquals(0, backend.documentsWithCaptionPrefix(VaultMarkers.BATCH_PREFIX).size)

        // Still failing after the backoff expires: no duplicate local record is queued.
        clock += 60_000L
        backend.failUploadsRemaining = 1
        engine(backend, hist, kv, now = { clock }, delays = delays, batchSize = 2, maxAttempts = 1).syncBatch(key)
        assertEquals("A pending batch must not create a second queued batch", 1, eng2.localStats().pendingBatches)

        // Recovery: the queued batch uploads exactly once.
        backend.failUploadsRemaining = 0
        clock += 60_000L
        val recovered = engine(backend, hist, kv, now = { clock }, delays = delays, batchSize = 2).syncBatch(key)
        assertTrue(recovered.error, recovered.success)
        assertEquals(1, recovered.uploadedBatches)
        assertEquals(2, recovered.uploadedRecords)
        assertEquals(0, recovered.pendingBatches)
        assertEquals(1, backend.documentsWithCaptionPrefix(VaultMarkers.BATCH_PREFIX).size)
    }

    @Test
    fun interruptedUploadRecoversWithoutDuplicateBatch() = runBlocking {
        val backend = FakeVaultBackend()
        val delays = mutableListOf<Long>()
        val (_, eng, key) = initialized(backend = backend, history = history(2), delays = delays)
        backend.loseUploadReplyOnce = true
        val result = eng.syncBatch(key)
        assertTrue(result.error, result.success)
        assertEquals(1, result.uploadedBatches)
        assertEquals(2, result.uploadedRecords)
        assertEquals(listOf(1000L), delays)
        // The first attempt stored the document and lost the reply; the retry found it.
        assertEquals(1, backend.documentsWithCaptionPrefix(VaultMarkers.BATCH_PREFIX).size)
    }

    @Test
    fun floodWaitHonoredBeforeRetry() = runBlocking {
        val backend = FakeVaultBackend()
        val delays = mutableListOf<Long>()
        val (_, eng, key) = initialized(backend = backend, history = history(2), delays = delays)
        backend.floodRemaining = 1
        backend.floodSeconds = 2
        val result = eng.syncBatch(key)
        assertTrue(result.error, result.success)
        assertEquals(1, result.uploadedBatches)
        assertEquals(listOf(2000L), delays)
        assertEquals(1, backend.documentsWithCaptionPrefix(VaultMarkers.BATCH_PREFIX).size)
    }

    @Test
    fun pinningUnsupportedStillSyncsAndIndexes() = runBlocking {
        val backend = FakeVaultBackend().apply { pinSupported = false }
        val (_, eng, key) = initialized(backend = backend, history = history(2))
        val result = eng.syncBatch(key)
        assertTrue(result.error, result.success)
        assertEquals(0L, backend.pinnedId)
        assertEquals(1, result.totalBatches)
    }

    // ---- Restore -------------------------------------------------------------

    @Test
    fun freshDeviceRestoreMergesWithoutOverwritingOrDuplicating() = runBlocking {
        val backend = FakeVaultBackend()
        val hist1 = history(5)
        val (_, eng1, key) = initialized(backend = backend, history = hist1)
        assertTrue(eng1.syncBatch(key).success)

        // Fresh device: one overlapping URL with different local title/time, plus one local-only row.
        val overlap = hist1.rows[0]
        val localOnly = HistoryRecord("https://local-only.example", "Local", 1_500_000_000_000L, 4)
        val hist2 = FakeHistoryRepository(
            listOf(localOnly, overlap.copy(title = "My local title", time = 1_550_000_000_000L, visitCount = 9))
        )
        val kv2 = MapKvStore()
        val eng2 = engine(backend, hist2, kv2)
        var lastProgress = -1
        val result = eng2.restoreAll(password.toCharArray()) { percent, _ ->
            assertTrue(percent >= lastProgress)
            lastProgress = percent
        }
        assertTrue(result.error, result.success)
        assertEquals("pinned", result.manifestSource)
        assertEquals(3, result.totalBatches)
        assertEquals(3, result.batchesRestored)
        assertEquals(4, result.added)
        assertEquals(1, result.skippedExisting)
        assertEquals(0, result.failedBatches)
        assertEquals(6, hist2.rows.size)
        assertEquals(100, lastProgress)

        // Local overlapping record is untouched.
        val kept = hist2.rows.first { it.url == overlap.url }
        assertEquals("My local title", kept.title)
        assertEquals(1_550_000_000_000L, kept.time)
        assertEquals(9, kept.visitCount)
        assertTrue(hist2.rows.any { it.url == "https://local-only.example" })

        // Restored records keep the original visit timestamps.
        val restored = hist2.rows.first { it.url == hist1.rows[1].url }
        assertEquals(hist1.rows[1].time, restored.time)
        assertEquals(hist1.rows[1].title, restored.title)
        assertEquals(hist1.rows[1].visitCount, restored.visitCount)

        // Restoring again changes nothing.
        val again = eng2.restoreAll(password.toCharArray())
        assertTrue(again.success)
        assertEquals(0, again.added)
        assertEquals(5, again.skippedExisting)
        assertEquals(6, hist2.rows.size)
        assertTrue(eng2.localStats().lastRestoreAt > 0L)
    }

    @Test
    fun restoreWithWrongPasswordTouchesNothing() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, eng1, key) = initialized(backend = backend, history = history(3))
        assertTrue(eng1.syncBatch(key).success)
        val local = FakeHistoryRepository(listOf(HistoryRecord("https://keep.example", "Keep", 1L)))
        val eng2 = engine(backend, local, MapKvStore())
        val result = eng2.restoreAll("wrong-password".toCharArray())
        assertFalse(result.success)
        assertEquals("Wrong master password", result.error)
        assertEquals(0, result.added)
        assertEquals(0, local.mergeCalls)
        assertEquals(1, local.rows.size)
    }

    @Test
    fun restoreRecoversWhenPinnedManifestIsCorrupt() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, eng1, key) = initialized(backend = backend, history = history(4))
        assertTrue(eng1.syncBatch(key).success)
        // Upload a corrupt manifest as the newest message and pin it.
        val corruptId = backend.uploadDocument(
            "uniq-manifest-999.uqenc",
            VaultMarkers.MANIFEST_PREFIX + "999",
            VaultCrypto.encrypt("garbage".toByteArray(), VaultCrypto.newDataKey())
        )
        assertTrue(backend.pinMessage(corruptId))

        val local = FakeHistoryRepository()
        val eng2 = engine(backend, local, MapKvStore())
        val result = eng2.restoreAll(password.toCharArray())
        assertTrue(result.error, result.success)
        assertEquals("scanned", result.manifestSource)
        assertEquals(4, result.added)
        assertEquals(2, result.batchesRestored)
    }

    @Test
    fun restoreRebuildsIndexWhenAllManifestsAreMissing() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, eng1, key) = initialized(backend = backend, history = history(4))
        assertTrue(eng1.syncBatch(key).success)
        backend.messages.values
            .filter { it.message.isDocument && it.message.caption.startsWith(VaultMarkers.MANIFEST_PREFIX) }
            .map { it.message.messageId }
            .forEach { backend.deleteMessage(it) }
        assertTrue(backend.documentsWithCaptionPrefix(VaultMarkers.MANIFEST_PREFIX).isEmpty())

        val local = FakeHistoryRepository()
        val eng2 = engine(backend, local, MapKvStore())
        val result = eng2.restoreAll(password.toCharArray())
        assertTrue(result.error, result.success)
        assertEquals("rebuilt", result.manifestSource)
        assertEquals(4, result.added)
        assertEquals(2, result.batchesRestored)
        assertEquals(4, local.rows.size)
    }

    @Test
    fun restoreSkipsCorruptAndMissingBatchesButRestoresTheRest() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, eng1, key) = initialized(backend = backend, history = history(6))
        assertTrue(eng1.syncBatch(key).success)
        assertEquals(3, backend.documentsWithCaptionPrefix(VaultMarkers.BATCH_PREFIX).size)
        val manifest = eng1.loadManifest(key)!!
        assertEquals(3, manifest.batches.size)
        // Corrupt batch 0 and delete batch 2; batch 1 stays valid.
        backend.tamperDocument(manifest.batches[0].messageId)
        backend.deleteMessage(manifest.batches[2].messageId)

        val local = FakeHistoryRepository()
        val eng2 = engine(backend, local, MapKvStore())
        val result = eng2.restoreAll(password.toCharArray())
        assertTrue(result.success)
        assertEquals(3, result.totalBatches)
        assertEquals(1, result.batchesRestored)
        assertEquals(2, result.failedBatches)
        assertEquals(2, result.added)
        assertTrue(result.error.contains("2 of 3"))
        assertEquals(2, local.rows.size)
    }

    @Test
    fun restoreFailsCleanlyWhenEveryBatchIsCorrupt() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, eng1, key) = initialized(backend = backend, history = history(2), kv = MapKvStore())
        assertTrue(eng1.syncBatch(key).success)
        val manifest = eng1.loadManifest(key)!!
        backend.tamperDocument(manifest.batches.single().messageId)
        val local = FakeHistoryRepository(listOf(HistoryRecord("https://mine.example", "Mine", 5L)))
        val result = engine(backend, local, MapKvStore()).restoreAll(password.toCharArray())
        assertFalse(result.success)
        assertEquals(0, result.added)
        assertEquals(1, result.failedBatches)
        assertTrue(result.error.contains("All batches failed"))
        assertEquals(1, local.rows.size)
    }

    // ---- Key rotation --------------------------------------------------------

    @Test
    fun changeMasterPasswordInvalidatesOldPasswordAndKeepsBackupsReadable() = runBlocking {
        val backend = FakeVaultBackend()
        val (_, eng, key) = initialized(backend = backend, history = history(3))
        assertTrue(eng.syncBatch(key).success)

        val changed = eng.changeMasterPassword(key, "new-master-password".toCharArray())
        assertTrue(changed)
        // Only the new envelope remains.
        assertEquals(1, backend.textMessagesWithPrefix(VaultMarkers.KEY_PREFIX).size)
        assertFalse(eng.unlockVault(password.toCharArray()).success)
        val unlocked = eng.unlockVault("new-master-password".toCharArray())
        assertTrue(unlocked.success)
        assertTrue(key.contentEquals(unlocked.dataKey!!))

        // Old backups still decrypt with the same vault key on a new device.
        val local = FakeHistoryRepository()
        val restored = engine(backend, local, MapKvStore()).restoreAll("new-master-password".toCharArray())
        assertTrue(restored.error, restored.success)
        assertEquals(3, restored.added)
        assertEquals(3, local.rows.size)
    }

    @Test
    fun changeMasterPasswordRejectsShortPassword() = runBlocking {
        val (_, eng, key) = initialized()
        assertFalse(eng.changeMasterPassword(key, "short".toCharArray()))
    }
}
