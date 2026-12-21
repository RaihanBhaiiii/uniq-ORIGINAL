package com.uniqbrowser.telegram.core

import org.json.JSONArray
import org.json.JSONObject

/** One history row shared with the browser's SQLite history store. */
data class HistoryRecord(
    val url: String,
    val title: String,
    val time: Long,
    val visitCount: Int = 1
) {
    fun isValidForSync(): Boolean =
        (url.startsWith("http://") || url.startsWith("https://")) && time > 0L

    /** Stable content fingerprint used to avoid uploading the same row twice. */
    fun fingerprint(): String =
        url + "|" + time + "|" + visitCount + "|" + VaultCrypto.sha256(title.toByteArray()).let { digest ->
            digest.take(4).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
}

/** Metadata for one encrypted history batch stored in the Telegram vault. */
data class BackupBatch(
    val id: String,
    val messageId: Long,
    val createdAt: Long,
    val recordCount: Int,
    val sha256: String,
    val sizeBytes: Int,
    val fileName: String,
    val formatVersion: Int = VaultCrypto.FORMAT_VERSION
)

/**
 * Versioned backup manifest. It contains only metadata (batch ids, Telegram
 * message ids, timestamps, counts and hashes) - never raw history or secrets.
 * On Telegram it is stored as an encrypted document and pinned when possible.
 */
data class BackupManifest(
    val version: Int = MANIFEST_VERSION,
    val updatedAt: Long = 0L,
    val indexRevision: Int = 0,
    val batches: List<BackupBatch> = emptyList()
) {
    fun withBatch(batch: BackupBatch, now: Long): BackupManifest {
        val merged = batches.filterNot { it.id == batch.id } + batch
        return copy(
            updatedAt = now,
            indexRevision = indexRevision + 1,
            batches = merged.sortedBy { it.createdAt }
        )
    }

    fun totalRecords(): Int = batches.sumOf { it.recordCount }

    fun toJson(): String {
        val array = JSONArray()
        batches.forEach { b ->
            array.put(
                JSONObject()
                    .put("id", b.id)
                    .put("messageId", b.messageId)
                    .put("createdAt", b.createdAt)
                    .put("recordCount", b.recordCount)
                    .put("sha256", b.sha256)
                    .put("sizeBytes", b.sizeBytes)
                    .put("fileName", b.fileName)
                    .put("formatVersion", b.formatVersion)
            )
        }
        return JSONObject()
            .put("version", version)
            .put("updatedAt", updatedAt)
            .put("indexRevision", indexRevision)
            .put("batches", array)
            .toString()
    }

    companion object {
        const val MANIFEST_VERSION = 1

        fun parse(json: String): BackupManifest? = try {
            val obj = JSONObject(json)
            if (obj.optInt("version", 0) != MANIFEST_VERSION) {
                null
            } else {
                val batches = mutableListOf<BackupBatch>()
                val array = obj.optJSONArray("batches") ?: JSONArray()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val messageId = item.optLong("messageId", 0L)
                    val fileName = item.optString("fileName")
                    if (id.isBlank() || fileName.isBlank()) continue
                    batches.add(
                        BackupBatch(
                            id = id,
                            messageId = messageId,
                            createdAt = item.optLong("createdAt", 0L),
                            recordCount = item.optInt("recordCount", 0),
                            sha256 = item.optString("sha256"),
                            sizeBytes = item.optInt("sizeBytes", 0),
                            fileName = fileName,
                            formatVersion = item.optInt("formatVersion", 1)
                        )
                    )
                }
                BackupManifest(
                    version = MANIFEST_VERSION,
                    updatedAt = obj.optLong("updatedAt", 0L),
                    indexRevision = obj.optInt("indexRevision", 0),
                    batches = batches
                )
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/** Shared markers put in Telegram message text/captions so the vault is self-describing. */
object VaultMarkers {
    const val KEY_PREFIX = "UNIQ_KEY_V1:"
    const val BATCH_PREFIX = "UNIQ_BATCH_V1:"
    const val MANIFEST_PREFIX = "UNIQ_MANIFEST_V1:"
    const val BATCH_FILE_PREFIX = "uniq-history-"
    const val MANIFEST_FILE_PREFIX = "uniq-manifest-"
    const val ENCRYPTED_SUFFIX = ".uqenc"
}

/** Batch payload before encryption. */
data class BatchPayload(
    val createdAt: Long,
    val records: List<HistoryRecord>
) {
    fun toJson(): String {
        val array = JSONArray()
        records.forEach { r ->
            array.put(
                JSONObject()
                    .put("url", r.url)
                    .put("title", r.title)
                    .put("time", r.time)
                    .put("visitCount", r.visitCount)
            )
        }
        return JSONObject()
            .put("formatVersion", VaultCrypto.FORMAT_VERSION)
            .put("createdAt", createdAt)
            .put("records", array)
            .toString()
    }

    companion object {
        fun parse(json: String): BatchPayload? = try {
            val obj = JSONObject(json)
            val records = mutableListOf<HistoryRecord>()
            val array = obj.optJSONArray("records") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val url = item.optString("url")
                val time = item.optLong("time", 0L)
                val validUrl = url.startsWith("http://") || url.startsWith("https://")
                if (!validUrl || time <= 0L) continue
                records.add(
                    HistoryRecord(
                        url = url,
                        title = item.optString("title"),
                        time = time,
                        visitCount = item.optInt("visitCount", 1).coerceAtLeast(1)
                    )
                )
            }
            BatchPayload(obj.optLong("createdAt", 0L), records)
        } catch (_: Throwable) {
            null
        }
    }
}

/** Error type shared by TDLib and test fakes. */
class TelegramException(
    val code: Int,
    message: String,
    val floodWaitSeconds: Int = parseFloodWait(message)
) : Exception(message) {
    val isFloodWait: Boolean get() = code == 429 || floodWaitSeconds > 0

    val isRetryable: Boolean
        get() = isFloodWait || code == 500 || code == 503 || code == 502 || code == 408 ||
            message?.contains("Timeout", ignoreCase = true) == true ||
            message?.contains("Connection", ignoreCase = true) == true ||
            message?.contains("Internal", ignoreCase = true) == true

    companion object {
        private val FLOOD = Regex("FLOOD_WAIT_(\\d+)", RegexOption.IGNORE_CASE)

        fun parseFloodWait(message: String?): Int {
            if (message == null) return 0
            FLOOD.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            Regex("retry after (\\d+)", RegexOption.IGNORE_CASE)
                .find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            return 0
        }
    }
}

/** Exponential backoff with FLOOD_WAIT support. Pure and deterministic when jitter is 0. */
class RetryPolicy(
    val maxAttempts: Int = 4,
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 60_000L,
    val jitterFraction: Double = 0.2
) {
    fun shouldRetry(attempt: Int, error: Throwable): Boolean {
        if (attempt >= maxAttempts) return false
        return when (error) {
            is TelegramException -> error.isRetryable
            else -> false
        }
    }

    /** [attempt] is 1-based. FLOOD_WAIT always wins over the local backoff. */
    fun delayMs(attempt: Int, error: Throwable, random: java.util.Random? = null): Long {
        val flood = (error as? TelegramException)?.floodWaitSeconds ?: 0
        if (flood > 0) return (flood.toLong() * 1000L).coerceIn(0L, maxDelayMs)
        val exponent = (attempt - 1).coerceIn(0, 20)
        val base = (baseDelayMs shl exponent).coerceAtMost(maxDelayMs)
        if (jitterFraction <= 0.0) return base
        val rng = random ?: java.util.Random()
        val span = (base * jitterFraction).toLong().coerceAtLeast(0L)
        return if (span <= 0L) base else base - span + (rng.nextDouble() * span * 2.0).toLong()
    }
}
