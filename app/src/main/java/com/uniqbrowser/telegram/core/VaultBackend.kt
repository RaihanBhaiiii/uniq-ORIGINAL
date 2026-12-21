package com.uniqbrowser.telegram.core

/** Result of opening or creating the private Telegram vault. */
data class VaultInfo(
    val chatId: Long,
    val title: String,
    val isSavedMessagesFallback: Boolean
)

/** One message in the vault, normalised from TDLib for the sync engine. */
data class VaultMessage(
    val messageId: Long,
    val dateSeconds: Long,
    val isDocument: Boolean,
    val fileName: String = "",
    val caption: String = "",
    val text: String = ""
)

/**
 * Cloud storage boundary for the history sync engine. Telegram implements it
 * in [com.uniqbrowser.telegram.TelegramVaultBackend]; tests use an in-memory fake.
 */
interface VaultBackend {
    /** Finds the existing private channel, creates it once, or falls back to Saved Messages. */
    suspend fun ensureVault(): VaultInfo

    /** All messages currently in the vault, newest first. */
    suspend fun listMessages(): List<VaultMessage>

    /** The pinned message, if the chat has one. */
    suspend fun getPinnedMessage(): VaultMessage?

    /** Sends a plain text message (used for the public, wrapped key envelope). */
    suspend fun sendText(text: String): Long

    /** Uploads an encrypted document and returns its final Telegram message id. */
    suspend fun uploadDocument(fileName: String, caption: String, bytes: ByteArray): Long

    /** Downloads a document by message id. Returns null if it is missing. */
    suspend fun downloadDocument(messageId: Long): ByteArray?

    /** Pins a message. Returns false when pinning is not permitted; the caller must recover. */
    suspend fun pinMessage(messageId: Long): Boolean

    /** Deletes messages (used when replacing an old wrapped key). Best effort. */
    suspend fun deleteMessages(messageIds: List<Long>): Boolean
}

/** The browser history database, adapts HistoryStore to the sync engine. */
interface HistoryRepository {
    suspend fun loadAll(): List<HistoryRecord>
    suspend fun mergeMissing(records: List<HistoryRecord>): HistoryMerge.Result
}

/** Small key/value store (SharedPreferences in the app, a map in tests). */
interface KvStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}
