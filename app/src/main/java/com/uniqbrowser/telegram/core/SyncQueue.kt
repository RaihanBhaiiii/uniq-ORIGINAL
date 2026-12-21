package com.uniqbrowser.telegram.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent upload queue. Pending encrypted-ready batches survive app restarts
 * and failed/interrupted uploads are retried with backoff instead of being lost
 * or duplicated. Pure JSON so it can be unit tested and stored in prefs/files.
 */
class SyncQueue(private val storage: QueueStorage) {

    interface QueueStorage {
        fun load(): String?
        fun save(json: String)
    }

    data class Item(
        val batchId: String,
        val createdAt: Long,
        val records: List<HistoryRecord>,
        val attempts: Int = 0,
        val nextAttemptAt: Long = 0L,
        val lastError: String = ""
    )

    private val items = LinkedHashMap<String, Item>()
    private val lock = Any()

    init {
        loadFromStorage()
    }

    fun size(): Int = synchronized(lock) { items.size }

    fun items(): List<Item> = synchronized(lock) { items.values.toList() }

    fun enqueue(item: Item) {
        synchronized(lock) {
            if (items.containsKey(item.batchId)) return
            items[item.batchId] = item
            persist()
        }
    }

    fun remove(batchId: String) {
        synchronized(lock) {
            if (items.remove(batchId) != null) persist()
        }
    }

    /** Items whose backoff has elapsed (or all when [force] is true). */
    fun due(now: Long, force: Boolean = false): List<Item> = synchronized(lock) {
        items.values.filter { force || it.nextAttemptAt <= now }
    }

    fun markFailed(batchId: String, now: Long, delayMs: Long, error: String) {
        synchronized(lock) {
            val current = items[batchId] ?: return
            items[batchId] = current.copy(
                attempts = current.attempts + 1,
                nextAttemptAt = now + delayMs.coerceAtLeast(0L),
                lastError = error.take(300)
            )
            persist()
        }
    }

    fun clear() {
        synchronized(lock) {
            items.clear()
            persist()
        }
    }

    private fun loadFromStorage() {
        val raw = storage.load() ?: return
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val batchId = obj.optString("batchId")
                if (batchId.isBlank()) continue
                val records = mutableListOf<HistoryRecord>()
                val recArray = obj.optJSONArray("records") ?: JSONArray()
                for (j in 0 until recArray.length()) {
                    val r = recArray.optJSONObject(j) ?: continue
                    val url = r.optString("url")
                    if (url.isBlank()) continue
                    records.add(
                        HistoryRecord(
                            url = url,
                            title = r.optString("title"),
                            time = r.optLong("time", 0L),
                            visitCount = r.optInt("visitCount", 1)
                        )
                    )
                }
                items[batchId] = Item(
                    batchId = batchId,
                    createdAt = obj.optLong("createdAt", 0L),
                    records = records,
                    attempts = obj.optInt("attempts", 0),
                    nextAttemptAt = obj.optLong("nextAttemptAt", 0L),
                    lastError = obj.optString("lastError")
                )
            }
        } catch (_: Throwable) {
            items.clear()
        }
    }

    private fun persist() {
        val array = JSONArray()
        items.values.forEach { item ->
            val recArray = JSONArray()
            item.records.forEach { r ->
                recArray.put(
                    JSONObject()
                        .put("url", r.url)
                        .put("title", r.title)
                        .put("time", r.time)
                        .put("visitCount", r.visitCount)
                )
            }
            array.put(
                JSONObject()
                    .put("batchId", item.batchId)
                    .put("createdAt", item.createdAt)
                    .put("records", recArray)
                    .put("attempts", item.attempts)
                    .put("nextAttemptAt", item.nextAttemptAt)
                    .put("lastError", item.lastError)
            )
        }
        storage.save(array.toString())
    }
}
