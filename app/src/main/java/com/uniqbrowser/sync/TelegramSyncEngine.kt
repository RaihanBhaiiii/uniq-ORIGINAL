package com.uniqbrowser.sync

import java.util.ArrayDeque
import org.json.JSONArray
import org.json.JSONObject

data class HistoryRecord(
    val url: String,
    val title: String,
    val timestamp: Long,
    val visitCount: Int = 1
) {
    fun normalizedUrl(): String = url.trim().removeSuffix("/")

    fun toJson(): JSONObject = JSONObject()
        .put("url", url)
        .put("title", title)
        .put("timestamp", timestamp)
        .put("visitCount", visitCount)

    companion object {
        fun fromJson(obj: JSONObject): HistoryRecord? {
            val url = obj.optString("url").trim()
            if (url.isBlank()) return null
            return HistoryRecord(
                url = url,
                title = obj.optString("title", url),
                timestamp = obj.optLong("timestamp", obj.optLong("visitedAt", 0L)),
                visitCount = obj.optInt("visitCount", 1).coerceAtLeast(1)
            )
        }
    }
}

data class CloudIndex(
    val schemaVersion: Int = TelegramConfig.SCHEMA_VERSION,
    val updatedAt: Long,
    val deviceId: String,
    val entryCount: Int,
    val chunkMessageIds: List<Long>
) {
    fun toJsonString(): String = JSONObject()
        .put("schemaVersion", schemaVersion)
        .put("updatedAt", updatedAt)
        .put("deviceId", deviceId)
        .put("entryCount", entryCount)
        .put("chunkMessageIds", JSONArray(chunkMessageIds))
        .toString()

    companion object {
        fun fromJsonString(raw: String): CloudIndex? = try {
            val obj = JSONObject(raw)
            val idsArray = obj.optJSONArray("chunkMessageIds") ?: JSONArray()
            val ids = mutableListOf<Long>()
            for (i in 0 until idsArray.length()) {
                val id = idsArray.optLong(i, 0L)
                if (id != 0L) ids.add(id)
            }
            CloudIndex(
                schemaVersion = obj.optInt("schemaVersion", TelegramConfig.SCHEMA_VERSION),
                updatedAt = obj.optLong("updatedAt", 0L),
                deviceId = obj.optString("deviceId", ""),
                entryCount = obj.optInt("entryCount", 0),
                chunkMessageIds = ids
            )
        } catch (_: Throwable) {
            null
        }
    }
}

object HistoryMerger {
    fun merge(
        local: List<HistoryRecord>,
        remote: List<HistoryRecord>,
        maxRows: Int = TelegramConfig.MAX_HISTORY_ROWS
    ): List<HistoryRecord> {
        val merged = LinkedHashMap<String, HistoryRecord>()
        for (item in local) {
            val key = item.normalizedUrl()
            val existing = merged[key]
            merged[key] = if (existing == null) item else combine(existing, item)
        }
        for (item in remote) {
            val key = item.normalizedUrl()
            val existing = merged[key]
            merged[key] = if (existing == null) item else combine(existing, item)
        }
        return merged.values
            .sortedByDescending { it.timestamp }
            .take(maxRows)
    }

    private fun combine(a: HistoryRecord, b: HistoryRecord): HistoryRecord {
        val newer = if (b.timestamp > a.timestamp) b else a
        val older = if (b.timestamp > a.timestamp) a else b
        val bestTitle = newer.title.ifBlank { older.title }.ifBlank { newer.url }
        return HistoryRecord(
            url = newer.url,
            title = bestTitle,
            timestamp = maxOf(a.timestamp, b.timestamp),
            visitCount = maxOf(a.visitCount, b.visitCount)
        )
    }
}

object IncrementalDiff {
    fun compute(
        current: List<HistoryRecord>,
        lastSynced: Map<String, Long>
    ): List<HistoryRecord> {
        val deduped = LinkedHashMap<String, HistoryRecord>()
        for (record in current) {
            val key = record.normalizedUrl()
            val prev = deduped[key]
            if (prev == null || record.timestamp > prev.timestamp) {
                deduped[key] = record
            }
        }
        return deduped.values
            .filter { record ->
                val seenTs = lastSynced[record.normalizedUrl()]
                seenTs == null || record.timestamp > seenTs
            }
            .sortedByDescending { it.timestamp }
    }

    fun snapshotOf(records: List<HistoryRecord>): Map<String, Long> {
        val map = LinkedHashMap<String, Long>()
        for (record in records) {
            val key = record.normalizedUrl()
            val prev = map[key] ?: 0L
            if (record.timestamp > prev) map[key] = record.timestamp
        }
        return map
    }

    fun serializeRecords(records: List<HistoryRecord>): String {
        val arr = JSONArray()
        for (record in records) arr.put(record.toJson())
        return arr.toString()
    }

    fun parseRecords(raw: String): List<HistoryRecord> = try {
        val arr = JSONArray(raw)
        val out = mutableListOf<HistoryRecord>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            HistoryRecord.fromJson(obj)?.let(out::add)
        }
        out
    } catch (_: Throwable) {
        emptyList()
    }
}

object FloodWaitPolicy {
    private val FLOOD_REGEX = Regex("""FLOOD_WAIT_(\d+)""")
    private val RETRY_AFTER_REGEX = Regex("""retry after (\d+)""", RegexOption.IGNORE_CASE)

    fun parseWaitSeconds(errorMessage: String?): Long? {
        if (errorMessage.isNullOrBlank()) return null
        val match = FLOOD_REGEX.find(errorMessage) ?: RETRY_AFTER_REGEX.find(errorMessage)
        return match?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    fun backoffMillis(attempt: Int, floodWaitSeconds: Long? = null): Long {
        if (floodWaitSeconds != null && floodWaitSeconds > 0L) {
            return (floodWaitSeconds + 1L) * 1000L
        }
        val cappedAttempt = attempt.coerceIn(0, 6)
        return (1_000L shl cappedAttempt).coerceAtMost(60_000L)
    }
}

data class PendingSyncBatch(
    val id: String,
    val records: List<HistoryRecord>,
    val attempts: Int = 0,
    val nextRetryAtMs: Long = 0L
)

class SyncQueue(private val maxBatches: Int = 50) {
    private val queue = ArrayDeque<PendingSyncBatch>()

    @Synchronized
    fun enqueue(batch: PendingSyncBatch) {
        while (queue.size >= maxBatches) queue.removeFirst()
        queue.addLast(batch)
    }

    @Synchronized
    fun nextReady(nowMs: Long): PendingSyncBatch? {
        val item = queue.firstOrNull { it.nextRetryAtMs <= nowMs } ?: return null
        queue.remove(item)
        return item
    }

    @Synchronized
    fun requeueWithBackoff(batch: PendingSyncBatch, nowMs: Long, floodWaitSeconds: Long? = null) {
        val delay = FloodWaitPolicy.backoffMillis(batch.attempts, floodWaitSeconds)
        enqueue(batch.copy(attempts = batch.attempts + 1, nextRetryAtMs = nowMs + delay))
    }

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun isEmpty(): Boolean = queue.isEmpty()
}
