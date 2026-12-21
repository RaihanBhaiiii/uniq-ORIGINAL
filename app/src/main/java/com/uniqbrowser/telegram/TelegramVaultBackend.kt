package com.uniqbrowser.telegram

import android.content.Context
import com.uniqbrowser.telegram.core.CloudHistoryEngine
import com.uniqbrowser.telegram.core.KvStore
import com.uniqbrowser.telegram.core.TelegramException
import com.uniqbrowser.telegram.core.VaultBackend
import com.uniqbrowser.telegram.core.VaultInfo
import com.uniqbrowser.telegram.core.VaultMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * Telegram implementation of the vault storage boundary.
 *
 * The vault is a private channel named "AppSyncVault". It is looked up before
 * anything is created (saved id -> main chat list -> server search), so two
 * devices never create duplicate vaults. If channels cannot be created or
 * posted to, Saved Messages is used as a safe fallback.
 */
class TelegramVaultBackend(
    private val appContext: Context,
    private val client: TelegramTdlibClient,
    private val kv: KvStore
) : VaultBackend {

    private val vaultLock = Mutex()
    private val uploadDir = File(appContext.cacheDir, "tg_vault_upload").apply { mkdirs() }

    @Volatile
    private var cachedVault: VaultInfo? = null

    override suspend fun ensureVault(): VaultInfo = vaultLock.withLock {
        val me = client.send(TdApi.GetMe())
        cachedVault?.let { info ->
            verifyChat(info.chatId, me.id)?.let { return it }
            cachedVault = null
        }
        val saved = kv.getString(CloudHistoryEngine.KEY_VAULT_CHAT)?.toLongOrNull() ?: 0L
        if (saved != 0L) {
            verifyChat(saved, me.id)?.let { info ->
                cachedVault = info
                return info
            }
            kv.putString(CloudHistoryEngine.KEY_VAULT_CHAT, null)
        }
        findExistingVault()?.let { info ->
            cachedVault = info
            kv.putString(CloudHistoryEngine.KEY_VAULT_CHAT, info.chatId.toString())
            kv.putString(CloudHistoryEngine.KEY_VAULT_TITLE, info.title)
            return info
        }
        // Create the channel once. FLOOD_WAIT is waited out; other permission
        // failures fall back to Saved Messages.
        val created = try {
            createVaultWithFloodRetry()
        } catch (_: Throwable) {
            null
        }
        if (created != null) {
            val info = VaultInfo(created.id, created.title, false)
            cachedVault = info
            kv.putString(CloudHistoryEngine.KEY_VAULT_CHAT, info.chatId.toString())
            kv.putString(CloudHistoryEngine.KEY_VAULT_TITLE, info.title)
            return info
        }
        val fallback = verifyChat(me.id, me.id)
            ?: VaultInfo(me.id, "Saved Messages", true)
        cachedVault = fallback
        kv.putString(CloudHistoryEngine.KEY_VAULT_CHAT, fallback.chatId.toString())
        kv.putString(CloudHistoryEngine.KEY_VAULT_TITLE, fallback.title)
        fallback
    }

    private suspend fun createVaultWithFloodRetry(): TdApi.Chat {
        var waited = false
        while (true) {
            try {
                return client.send(
                    TdApi.CreateNewSupergroupChat(
                        TelegramConfig.VAULT_TITLE,
                        false,
                        true,
                        TelegramConfig.VAULT_DESCRIPTION,
                        null,
                        0,
                        false
                    ),
                    45_000L
                )
            } catch (e: TelegramException) {
                if (e.isFloodWait && !waited) {
                    waited = true
                    delay((e.floodWaitSeconds.coerceAtMost(60)).toLong() * 1000L)
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun findExistingVault(): VaultInfo? {
        // 1. Main chat list.
        runCatching { client.send(TdApi.LoadChats(TdApi.ChatListMain(), 100), 20_000L) }
        val ids = LinkedHashSet<Long>()
        runCatching {
            val chats = client.send(TdApi.GetChats(TdApi.ChatListMain(), 200), 25_000L)
            chats.chatIds?.forEach { ids.add(it) }
        }
        // 2. Server-side chat search by title.
        runCatching {
            val found = client.send(TdApi.SearchChatsOnServer(TelegramConfig.VAULT_TITLE, null, 50), 25_000L)
            found.chatIds?.forEach { ids.add(it) }
        }
        for (id in ids) {
            val chat = runCatching { client.send(TdApi.GetChat(id), 15_000L) }.getOrNull() ?: continue
            if (isVaultChat(chat)) return VaultInfo(chat.id, chat.title, false)
        }
        return null
    }

    private fun isVaultChat(chat: TdApi.Chat): Boolean =
        chat.title == TelegramConfig.VAULT_TITLE && chat.type is TdApi.ChatTypeSupergroup

    private suspend fun verifyChat(chatId: Long, myUserId: Long): VaultInfo? {
        if (chatId == myUserId) return VaultInfo(myUserId, "Saved Messages", true)
        val chat = runCatching { client.send(TdApi.GetChat(chatId), 15_000L) }.getOrNull() ?: return null
        if (!isVaultChat(chat)) return null
        // Verify we can actually read the vault before reusing it.
        return try {
            client.send(TdApi.GetChatHistory(chatId, 0L, 0, 1, false), 15_000L)
            VaultInfo(chat.id, chat.title, false)
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun chatId(): Long = ensureVault().chatId

    override suspend fun listMessages(): List<VaultMessage> {
        val chatId = chatId()
        val result = ArrayList<VaultMessage>()
        val seen = HashSet<Long>()
        var fromMessageId = 0L
        var guard = 0
        while (guard++ < 40 && result.size < 4000) {
            val page = client.send(
                TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false),
                30_000L
            )
            val messages = page.messages ?: break
            if (messages.isEmpty()) break
            var added = 0
            for (message in messages) {
                if (seen.add(message.id)) {
                    result.add(convert(message))
                    added++
                }
            }
            val lastId = messages.last().id
            if (messages.size < 100 || lastId == fromMessageId || added == 0) break
            fromMessageId = lastId
        }
        result.sortWith(
            compareByDescending<VaultMessage> { it.dateSeconds }.thenByDescending { it.messageId }
        )
        return result
    }

    override suspend fun getPinnedMessage(): VaultMessage? {
        return try {
            convert(client.send(TdApi.GetChatPinnedMessage(chatId()), 15_000L))
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun sendText(text: String): Long {
        val chatId = chatId()
        val content = TdApi.InputMessageText(
            TdApi.FormattedText(text, emptyArray()),
            TdApi.LinkPreviewOptions(true, null, false, false, false),
            true
        )
        val sent = client.send(TdApi.SendMessage(chatId, null, null, null, null, content), 30_000L)
        return client.awaitMessageSent(sent).id
    }

    override suspend fun uploadDocument(fileName: String, caption: String, bytes: ByteArray): Long {
        val chatId = chatId()
        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        val part = File(uploadDir, safeName + "." + System.nanoTime() + ".part")
        try {
            part.writeBytes(bytes)
            val document = TdApi.InputMessageDocument(
                TdApi.InputDocument(TdApi.InputFileLocal(part.absolutePath), null, false),
                TdApi.FormattedText(caption, emptyArray())
            )
            val sent = client.send(
                TdApi.SendMessage(chatId, null, null, null, null, document),
                30_000L
            )
            val finalMessage = client.awaitMessageSent(sent, 180_000L)
            return finalMessage.id
        } finally {
            runCatching { part.delete() }
        }
    }

    override suspend fun downloadDocument(messageId: Long): ByteArray? {
        val chatId = chatId()
        return try {
            val message = client.send(TdApi.GetMessage(chatId, messageId), 25_000L)
            val content = message.content as? TdApi.MessageDocument ?: return null
            val fileId = content.document.document.id
            val file = client.downloadFile(fileId)
            val path = file.local.path
            if (path.isNullOrBlank()) return null
            val local = File(path)
            if (!local.exists()) return null
            local.readBytes()
        } catch (e: TelegramException) {
            if (e.code == 404) null else throw e
        }
    }

    override suspend fun pinMessage(messageId: Long): Boolean {
        return try {
            client.send(TdApi.PinChatMessage(chatId(), messageId, true, false), 15_000L)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun deleteMessages(messageIds: List<Long>): Boolean {
        if (messageIds.isEmpty()) return true
        return try {
            client.send(TdApi.DeleteMessages(chatId(), messageIds.toLongArray(), true), 20_000L)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun convert(message: TdApi.Message): VaultMessage {
        val dateSeconds = message.date.toLong()
        return when (val content = message.content) {
            is TdApi.MessageDocument -> VaultMessage(
                messageId = message.id,
                dateSeconds = dateSeconds,
                isDocument = true,
                fileName = content.document.fileName ?: "",
                caption = content.caption?.text ?: ""
            )
            is TdApi.MessageText -> VaultMessage(
                messageId = message.id,
                dateSeconds = dateSeconds,
                isDocument = false,
                text = content.text?.text ?: ""
            )
            else -> VaultMessage(
                messageId = message.id,
                dateSeconds = dateSeconds,
                isDocument = false
            )
        }
    }

    fun resetCache() {
        cachedVault = null
    }
}
