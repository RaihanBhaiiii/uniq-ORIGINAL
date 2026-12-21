package com.uniqbrowser.telegram

import com.uniqbrowser.telegram.core.HistoryMerge
import com.uniqbrowser.telegram.core.HistoryRecord
import com.uniqbrowser.telegram.core.HistoryRepository
import com.uniqbrowser.telegram.core.KvStore
import com.uniqbrowser.telegram.core.TelegramException
import com.uniqbrowser.telegram.core.VaultBackend
import com.uniqbrowser.telegram.core.VaultInfo
import com.uniqbrowser.telegram.core.VaultMessage

/** In-memory Telegram vault used by the JVM sync-engine tests. */
class FakeVaultBackend(
    var fallbackToSavedMessages: Boolean = false
) : VaultBackend {

    data class Stored(
        val message: VaultMessage,
        val document: ByteArray?
    )

    val messages = LinkedHashMap<Long, Stored>()
    var nextId = 100L
    var date = 1_700_000_000L
    var pinSupported = true
    var pinnedId = 0L
    var createCalls = 0
    var uploadCalls = 0
    var listCalls = 0

    private var vaultCreated = false
    private var savedMessages = false

    var floodRemaining = 0
    var floodSeconds = 2
    var failUploadsRemaining = 0
    var failUploadError: () -> Throwable = { TelegramException(500, "Internal error") }
    var loseUploadReplyOnce = false

    override suspend fun ensureVault(): VaultInfo {
        if (fallbackToSavedMessages) {
            savedMessages = true
            return VaultInfo(SAVED_ID, "Saved Messages", true)
        }
        if (!vaultCreated) {
            vaultCreated = true
            createCalls++
        }
        return VaultInfo(VAULT_ID, "AppSyncVault", false)
    }

    override suspend fun listMessages(): List<VaultMessage> {
        listCalls++
        return messages.values
            .map { it.message }
            .sortedWith(compareByDescending<VaultMessage> { it.dateSeconds }.thenByDescending { it.messageId })
    }

    override suspend fun getPinnedMessage(): VaultMessage? = messages[pinnedId]?.message

    override suspend fun sendText(text: String): Long {
        val id = nextId++
        messages[id] = Stored(VaultMessage(id, date++, false, text = text), null)
        return id
    }

    override suspend fun uploadDocument(fileName: String, caption: String, bytes: ByteArray): Long {
        uploadCalls++
        if (floodRemaining > 0) {
            floodRemaining--
            throw TelegramException(429, "FLOOD_WAIT_$floodSeconds")
        }
        if (failUploadsRemaining > 0) {
            failUploadsRemaining--
            throw failUploadError()
        }
        val id = nextId++
        messages[id] = Stored(
            VaultMessage(id, date++, true, fileName = fileName, caption = caption),
            bytes.copyOf()
        )
        if (loseUploadReplyOnce) {
            loseUploadReplyOnce = false
            throw TelegramException(408, "Timeout")
        }
        return id
    }

    override suspend fun downloadDocument(messageId: Long): ByteArray? =
        messages[messageId]?.document?.copyOf()

    override suspend fun pinMessage(messageId: Long): Boolean {
        if (!pinSupported) return false
        pinnedId = messageId
        return true
    }

    override suspend fun deleteMessages(messageIds: List<Long>): Boolean {
        messageIds.forEach { id ->
            messages.remove(id)
            if (pinnedId == id) pinnedId = 0L
        }
        return true
    }

    fun documentsWithCaptionPrefix(prefix: String): List<Stored> =
        messages.values.filter { it.message.isDocument && it.message.caption.startsWith(prefix) }

    fun textMessagesWithPrefix(prefix: String): List<Stored> =
        messages.values.filter { !it.message.isDocument && it.message.text.startsWith(prefix) }

    fun tamperDocument(messageId: Long) {
        val stored = messages[messageId] ?: return
        val bytes = stored.document?.copyOf() ?: return
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        messages[messageId] = stored.copy(document = bytes)
    }

    fun deleteMessage(messageId: Long) {
        messages.remove(messageId)
        if (pinnedId == messageId) pinnedId = 0L
    }

    companion object {
        const val VAULT_ID = 777L
        const val SAVED_ID = 1L
    }
}

class MapKvStore : KvStore {
    val data = LinkedHashMap<String, String>()
    override fun getString(key: String): String? = data[key]
    override fun putString(key: String, value: String?) {
        if (value == null) data.remove(key) else data[key] = value
    }
}

class FakeHistoryRepository(initial: List<HistoryRecord> = emptyList()) : HistoryRepository {
    val rows = initial.toMutableList()
    var mergeCalls = 0

    override suspend fun loadAll(): List<HistoryRecord> = rows.toList()

    override suspend fun mergeMissing(records: List<HistoryRecord>): HistoryMerge.Result {
        mergeCalls++
        val result = HistoryMerge.merge(rows, records, 1000)
        rows.clear()
        rows.addAll(result.merged)
        return result
    }
}
