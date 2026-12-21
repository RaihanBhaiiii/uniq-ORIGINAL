package com.uniqbrowser.sync

import android.content.Context
import com.uniqbrowser.store.HistoryStore
import java.util.UUID
import org.json.JSONObject

class TelegramSyncManager(
    context: Context,
    private val historyStore: HistoryStore = HistoryStore(context)
) {
    private val appContext = context.applicationContext
    val sessionStore = KeystoreSessionStore(appContext)
    val mtprotoClient = TelegramMtprotoClient(appContext, sessionStore)
    private val syncQueue = SyncQueue()

    @Volatile
    private var busy = false

    fun isBusy(): Boolean = busy
    fun isSignedIn(): Boolean = sessionStore.isLoggedIn

    fun ensureStarted() {
        mtprotoClient.start()
    }

    suspend fun syncIncremental(masterPassword: String): Result<Int> = runCatching {
        check(isSignedIn()) { "Not signed into Telegram" }
        check(masterPassword.isNotEmpty()) { "Master Password required" }
        busy = true
        try {
            ensureStarted()
            val chatId = mtprotoClient.ensureVaultChatId()
            val localRecords = historyStore.load().map {
                HistoryRecord(it.url, it.title, it.time, it.visitCount)
            }
            val lastSnapshot = loadSnapshotMap()
            val diff = IncrementalDiff.compute(localRecords, lastSnapshot)
            if (diff.isNotEmpty()) {
                syncQueue.enqueue(
                    PendingSyncBatch(
                        id = UUID.randomUUID().toString(),
                        records = diff
                    )
                )
            }

            var uploadedCount = 0
            val now = System.currentTimeMillis()
            val chunkIds = loadExistingChunkIds(chatId, masterPassword).toMutableList()
            while (true) {
                val batch = syncQueue.nextReady(now) ?: break
                try {
                    val plain = IncrementalDiff.serializeRecords(batch.records)
                    val encrypted = SyncCrypto.encrypt(plain, masterPassword)
                        ?: error("Failed to encrypt history batch")
                    val msgId = mtprotoClient.postTaggedText(chatId, TelegramConfig.CHUNK_TAG, encrypted)
                    chunkIds.add(msgId)
                    uploadedCount += batch.records.size
                } catch (err: Throwable) {
                    val flood = FloodWaitPolicy.parseWaitSeconds(err.message)
                    syncQueue.requeueWithBackoff(batch, System.currentTimeMillis(), flood)
                    throw err
                }
            }

            if (uploadedCount > 0) {
                val index = CloudIndex(
                    schemaVersion = TelegramConfig.SCHEMA_VERSION,
                    updatedAt = System.currentTimeMillis(),
                    deviceId = sessionStore.deviceId(),
                    entryCount = localRecords.size,
                    chunkMessageIds = chunkIds.distinct()
                )
                val encryptedIndex = SyncCrypto.encrypt(index.toJsonString(), masterPassword)
                    ?: error("Failed to encrypt cloud index")
                val indexMsgId = mtprotoClient.postTaggedText(chatId, TelegramConfig.INDEX_TAG, encryptedIndex)
                sessionStore.lastIndexMessageId = indexMsgId
                sessionStore.lastSyncAt = index.updatedAt
                saveSnapshotMap(IncrementalDiff.snapshotOf(localRecords))
            }

            uploadedCount
        } finally {
            busy = false
        }
    }

    suspend fun recoverFromCloud(masterPassword: String): Result<Int> = runCatching {
        check(isSignedIn()) { "Not signed into Telegram" }
        check(masterPassword.isNotEmpty()) { "Master Password required" }
        busy = true
        try {
            ensureStarted()
            val chatId = mtprotoClient.ensureVaultChatId()
            val chunkIds = loadExistingChunkIds(chatId, masterPassword)
            val remoteAll = mutableListOf<HistoryRecord>()

            for (msgId in chunkIds) {
                val text = mtprotoClient.fetchMessageText(chatId, msgId) ?: continue
                val encrypted = text.removePrefix("${TelegramConfig.CHUNK_TAG}\n")
                val decrypted = SyncCrypto.decrypt(encrypted, masterPassword) ?: continue
                remoteAll.addAll(IncrementalDiff.parseRecords(decrypted))
            }

            val localRecords = historyStore.load().map {
                HistoryRecord(it.url, it.title, it.time, it.visitCount)
            }
            val merged = HistoryMerger.merge(localRecords, remoteAll, TelegramConfig.MAX_HISTORY_ROWS)
            historyStore.replace(
                merged.map { HistoryStore.HistoryEntry(it.title, it.url, it.timestamp, it.visitCount) }
            )
            saveSnapshotMap(IncrementalDiff.snapshotOf(merged))
            sessionStore.lastSyncAt = System.currentTimeMillis()
            merged.size
        } finally {
            busy = false
        }
    }

    private suspend fun loadExistingChunkIds(chatId: Long, masterPassword: String): List<Long> {
        val indexMessages = mtprotoClient.fetchRecentTaggedTexts(chatId, TelegramConfig.INDEX_TAG, 10)
        for ((_, payload) in indexMessages) {
            val plain = SyncCrypto.decrypt(payload, masterPassword) ?: continue
            val index = CloudIndex.fromJsonString(plain) ?: continue
            return index.chunkMessageIds
        }
        return emptyList()
    }

    private fun saveSnapshotMap(map: Map<String, Long>) {
        val obj = JSONObject()
        map.forEach { (url, ts) -> obj.put(url, ts) }
        sessionStore.saveLastSyncedSnapshot(obj.toString())
    }

    private fun loadSnapshotMap(): Map<String, Long> {
        val raw = sessionStore.loadLastSyncedSnapshot() ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, Long>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optLong(k, 0L)
            }
            map
        } catch (_: Throwable) {
            emptyMap()
        }
    }
}
