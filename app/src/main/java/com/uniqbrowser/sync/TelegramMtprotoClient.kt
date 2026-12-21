package com.uniqbrowser.sync

import android.content.Context
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi

class TelegramMtprotoClient(
    context: Context,
    private val sessionStore: KeystoreSessionStore
) {
    sealed interface AuthState {
        data object Idle : AuthState
        data object WaitPhone : AuthState
        data object WaitCode : AuthState
        data object WaitPassword : AuthState
        data object Ready : AuthState
        data class Error(val message: String) : AuthState
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _authState = MutableStateFlow<AuthState>(AuthState.Idle)
    val authState: StateFlow<AuthState> = _authState

    @Volatile
    private var client: Client? = null

    fun start() {
        if (client != null) return
        if (!TelegramConfig.isConfigured()) {
            _authState.value = AuthState.Error("TELEGRAM_API_ID / TELEGRAM_API_HASH not configured in local.properties")
            return
        }
        client = Client.create(
            { obj -> onUpdate(obj) },
            { err -> _authState.value = AuthState.Error(err?.message ?: "TDLib error") },
            { err -> _authState.value = AuthState.Error(err?.message ?: "TDLib fatal error") }
        )
    }

    private fun onUpdate(obj: TdApi.Object) {
        if (obj is TdApi.UpdateAuthorizationState) {
            handleAuthState(obj.authorizationState)
        }
    }

    private fun handleAuthState(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                val dbDir = File(appContext.filesDir, "tdlib_sync").apply { mkdirs() }
                val filesDir = File(dbDir, "files").apply { mkdirs() }
                val params = TdApi.SetTdlibParameters().apply {
                    useTestDc = false
                    databaseDirectory = dbDir.absolutePath
                    filesDirectory = filesDir.absolutePath
                    useFileDatabase = true
                    useChatInfoDatabase = true
                    useMessageDatabase = true
                    useSecretChats = false
                    apiId = TelegramConfig.apiId
                    apiHash = TelegramConfig.apiHash
                    systemLanguageCode = "en"
                    deviceModel = "UniqBrowser-Android"
                    applicationVersion = "1.7.0"
                }
                scope.launch { sendWithFloodWait(params) }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> _authState.value = AuthState.WaitPhone
            is TdApi.AuthorizationStateWaitCode -> _authState.value = AuthState.WaitCode
            is TdApi.AuthorizationStateWaitPassword -> _authState.value = AuthState.WaitPassword
            is TdApi.AuthorizationStateReady -> {
                sessionStore.isLoggedIn = true
                _authState.value = AuthState.Ready
            }
            is TdApi.AuthorizationStateClosed -> {
                client = null
                _authState.value = AuthState.Idle
            }
            else -> Unit
        }
    }

    suspend fun submitPhoneNumber(phone: String): Result<Unit> = runCatching {
        sendWithFloodWait(TdApi.SetAuthenticationPhoneNumber(phone.trim(), null))
        sessionStore.saveSessionPhone(phone.trim())
    }

    suspend fun submitAuthCode(code: String): Result<Unit> = runCatching {
        sendWithFloodWait(TdApi.CheckAuthenticationCode(code.trim()))
    }

    suspend fun submit2FAPassword(password: String): Result<Unit> = runCatching {
        sendWithFloodWait(TdApi.CheckAuthenticationPassword(password))
    }

    suspend fun logOutLocalOnly(): Result<Unit> = runCatching {
        sessionStore.clearLocalSessionOnly()
        sendWithFloodWait(TdApi.LogOut())
    }

    suspend fun ensureVaultChatId(): Long {
        val cached = sessionStore.vaultChatId
        if (cached != 0L) return cached

        val found = findPrivateVaultChannel()
        if (found != null) {
            sessionStore.vaultChatId = found
            return found
        }

        val created = try {
            val chat = sendWithFloodWait(
                TdApi.CreateNewSupergroupChat(
                    TelegramConfig.VAULT_CHANNEL_TITLE,
                    false,
                    true,
                    "Uniq Browser encrypted sync vault",
                    null,
                    0,
                    false
                )
            ) as? TdApi.Chat
            chat?.id
        } catch (_: Throwable) {
            null
        }

        if (created != null && created != 0L) {
            sessionStore.vaultChatId = created
            return created
        }

        val me = sendWithFloodWait(TdApi.GetMe()) as TdApi.User
        val savedChat = sendWithFloodWait(TdApi.CreatePrivateChat(me.id, false)) as TdApi.Chat
        sessionStore.vaultChatId = savedChat.id
        return savedChat.id
    }

    private suspend fun findPrivateVaultChannel(): Long? {
        val chats = sendWithFloodWait(TdApi.GetChats(TdApi.ChatListMain(), 100)) as? TdApi.Chats
            ?: return null
        for (chatId in chats.chatIds) {
            val chat = sendWithFloodWait(TdApi.GetChat(chatId)) as? TdApi.Chat ?: continue
            if (chat.title == TelegramConfig.VAULT_CHANNEL_TITLE) return chat.id
        }
        return null
    }

    suspend fun postTaggedText(chatId: Long, tag: String, payload: String): Long {
        val body = "$tag\n$payload"
        val content = TdApi.InputMessageText(TdApi.FormattedText(body, emptyArray()), null, false)
        val sent = sendWithFloodWait(TdApi.SendMessage(chatId, null, null, null, null, content)) as TdApi.Message
        return sent.id
    }

    suspend fun fetchRecentTaggedTexts(chatId: Long, tag: String, limit: Int = 50): List<Pair<Long, String>> {
        val history = sendWithFloodWait(
            TdApi.GetChatHistory(chatId, 0L, 0, limit, false)
        ) as? TdApi.Messages ?: return emptyList()
        val out = mutableListOf<Pair<Long, String>>()
        for (msg in history.messages) {
            val text = (msg.content as? TdApi.MessageText)?.text?.text ?: continue
            if (text.startsWith("$tag\n")) {
                out.add(msg.id to text.removePrefix("$tag\n"))
            }
        }
        return out
    }

    suspend fun fetchMessageText(chatId: Long, messageId: Long): String? {
        val msg = sendWithFloodWait(TdApi.GetMessage(chatId, messageId)) as? TdApi.Message ?: return null
        return (msg.content as? TdApi.MessageText)?.text?.text
    }

    private suspend fun sendWithFloodWait(fn: TdApi.Function<*>): TdApi.Object {
        val active = client ?: error("Telegram client is not started")
        var attempt = 0
        while (true) {
            val deferred = CompletableDeferred<TdApi.Object>()
            active.send(fn) { result -> deferred.complete(result) }
            val result = deferred.await()
            if (result is TdApi.Error) {
                val waitSec = FloodWaitPolicy.parseWaitSeconds(result.message)
                if (waitSec != null && attempt < 5) {
                    delay(FloodWaitPolicy.backoffMillis(attempt, waitSec))
                    attempt++
                    continue
                }
                error("TDLib error ${result.code}: ${result.message}")
            }
            return result
        }
    }
}
