package com.uniqbrowser.telegram

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.uniqbrowser.telegram.core.TelegramException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Coroutine wrapper around the prebuilt TDLib MTProto client.
 *
 * TDLib keeps its own encrypted session database, so a signed-in user is
 * restored automatically on the next launch without re-entering the phone
 * number or OTP. The database encryption key is sealed with the Android
 * Keystore (see [TelegramSecretStore]).
 */
class TelegramTdlibClient(
    context: Context,
    private val prefs: SharedPreferences,
    private val secretStore: TelegramSecretStore,
    private val profileId: String
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updateFlow = MutableSharedFlow<TdApi.Update>(
        replay = 256,
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val authFlow = MutableStateFlow<TdApi.AuthorizationState?>(null)
    private val initLock = Any()

    @Volatile
    private var native: Client? = null

    @Volatile
    private var closed = false

    val updates: SharedFlow<TdApi.Update> get() = updateFlow
    val authorization: StateFlow<TdApi.AuthorizationState?> get() = authFlow

    /** Starts TDLib once. Safe to call repeatedly. */
    fun ensureStarted() {
        synchronized(initLock) {
            if (native != null || closed) return
            try {
                System.loadLibrary("tdjni")
            } catch (t: Throwable) {
                throw IllegalStateException("Telegram library could not load on this device")
            }
            // Keep native logs at error level only; never print message contents.
            runCatching {
                Client.setLogMessageHandler(1) { _, _ -> }
            }
            val updateHandler = Client.ResultHandler { obj ->
                if (obj is TdApi.Update) dispatchUpdate(obj)
            }
            val exceptionHandler = Client.ExceptionHandler { e ->
                Log.w(TAG, "TDLib callback error: ${e.javaClass.simpleName}")
            }
            native = Client.create(updateHandler, exceptionHandler, exceptionHandler)
        }
    }

    private fun dispatchUpdate(update: TdApi.Update) {
        if (update is TdApi.UpdateAuthorizationState) {
            val state = update.authorizationState
            authFlow.value = state
            if (state is TdApi.AuthorizationStateWaitTdlibParameters) {
                sendTdlibParameters()
            }
        }
        updateFlow.tryEmit(update)
    }

    private fun sendTdlibParameters() {
        val client = native ?: return
        try {
            val baseDir = File(appContext.filesDir, TelegramConfig.TDLIB_DIR + "_" + profileId)
            val dbDir = File(baseDir, "db").apply { mkdirs() }
            val filesDir = File(baseDir, "files").apply { mkdirs() }
            val appVersion = try {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "1.7"
            } catch (_: Throwable) {
                "1.7"
            }
            val parameters = TdApi.SetTdlibParameters(
                false,
                dbDir.absolutePath,
                filesDir.absolutePath,
                secretStore.databaseKey(prefs),
                true,
                true,
                true,
                false,
                TelegramConfig.API_ID,
                TelegramConfig.API_HASH,
                "en",
                Build.MODEL ?: "Android",
                Build.VERSION.RELEASE ?: "Android",
                appVersion
            )
            client.send(parameters, { result ->
                if (result is TdApi.Error) {
                    Log.w(TAG, "TDLib parameters rejected: ${result.code}")
                }
            }, { e -> Log.w(TAG, "TDLib parameters failed: ${e.javaClass.simpleName}") })
        } catch (t: Throwable) {
            Log.w(TAG, "Could not start TDLib: ${t.javaClass.simpleName}")
        }
    }

    /** Sends any TDLib request and awaits its typed result. */
    suspend fun <T : TdApi.Object> send(
        query: TdApi.Function<T>,
        timeoutMs: Long = 30_000L
    ): T {
        val client = native ?: throw IllegalStateException("Telegram is not connected")
        return withTimeout(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                try {
                    client.send(query, { result ->
                        if (!continuation.isActive) return@send
                        if (result is TdApi.Error) {
                            continuation.resumeWithException(TelegramException(result.code, result.message))
                        } else {
                            try {
                                @Suppress("UNCHECKED_CAST")
                                continuation.resume(result as T)
                            } catch (t: Throwable) {
                                continuation.resumeWithException(t)
                            }
                        }
                    }, { e ->
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                TelegramException(500, e.message ?: "Telegram request failed")
                            )
                        }
                    })
                } catch (t: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(t)
                }
            }
        }
    }

    // ---- MTProto authentication ---------------------------------------------

    suspend fun requestPhoneNumber(phone: String) {
        val settings = TdApi.PhoneNumberAuthenticationSettings(
            false, false, false, false, false, null, null
        )
        send(TdApi.SetAuthenticationPhoneNumber(phone, settings))
    }

    suspend fun submitCode(code: String) {
        send(TdApi.CheckAuthenticationCode(code))
    }

    suspend fun submitPassword(password: String) {
        send(TdApi.CheckAuthenticationPassword(password))
    }

    suspend fun getMe(): TdApi.User = send(TdApi.GetMe())

    suspend fun logoutAndClose() {
        try {
            if (native != null && authFlow.value is TdApi.AuthorizationStateReady) {
                send(TdApi.LogOut(), 15_000L)
            }
        } catch (_: Throwable) {
        }
        close()
    }

    fun close() {
        if (closed) return
        closed = true
        val client = native
        native = null
        authFlow.value = null
        scope.cancel()
        if (client != null) {
            runCatching {
                client.send(TdApi.Close(), { _ -> }, { _ -> })
            }
        }
    }

    /**
     * TDLib returns local/pending messages immediately when a file is uploading.
     * Wait for UpdateMessageSendSucceeded so callers get the real cloud message id.
     */
    suspend fun awaitMessageSent(message: TdApi.Message, timeoutMs: Long = 180_000L): TdApi.Message {
        if (message.sendingState !is TdApi.MessageSendingStatePending) return message
        return try {
            withTimeout(timeoutMs) {
                updateFlow
                    .filterIsInstance<TdApi.UpdateMessageSendSucceeded>()
                    .filter { it.oldMessageId == message.id }
                    .first()
                    .message
            }
        } catch (e: TimeoutCancellationException) {
            throw TelegramException(408, "Upload timed out")
        }
    }

    /** Downloads a Telegram file and returns the local File metadata. */
    suspend fun downloadFile(fileId: Int, timeoutMs: Long = 180_000L): TdApi.File {
        val initial = send(TdApi.DownloadFile(fileId, 16, 0L, 0L, false), 30_000L)
        if (initial.local.isDownloadingCompleted && initial.local.path.isNotBlank() &&
            File(initial.local.path).exists()
        ) {
            return initial
        }
        return try {
            withTimeout(timeoutMs) {
                updateFlow
                    .filterIsInstance<TdApi.UpdateFile>()
                    .filter { update ->
                        val f = update.file
                        f.id == fileId &&
                            f.local.isDownloadingCompleted &&
                            f.local.path.isNotBlank() &&
                            File(f.local.path).exists()
                    }
                    .first()
                    .file
            }
        } catch (e: TimeoutCancellationException) {
            throw TelegramException(408, "Download timed out")
        }
    }

    suspend fun cancelDownload(fileId: Int) {
        runCatching { send(TdApi.CancelDownloadFile(fileId, true), 5_000L) }
    }

    /** Waits until the authorization state matches [predicate] or the timeout ends. */
    suspend fun awaitAuthorization(
        timeoutMs: Long,
        predicate: (TdApi.AuthorizationState?) -> Boolean
    ): TdApi.AuthorizationState? {
        val current = authFlow.value
        if (predicate(current)) return current
        return try {
            withTimeout(timeoutMs) { authFlow.first { predicate(it) } }
        } catch (e: TimeoutCancellationException) {
            authFlow.value
        } catch (e: CancellationException) {
            throw e
        }
    }

    companion object {
        private const val TAG = "UniqTelegram"
    }
}

/**
 * One TDLib client per process. The UI and the background worker must share it:
 * TDLib only allows one client on a database directory at a time.
 */
object TelegramRuntime {
    @Volatile
    private var instance: TelegramTdlibClient? = null

    @Volatile
    private var instanceProfileId: String? = null

    fun get(context: Context, prefs: SharedPreferences, profileId: String): TelegramTdlibClient {
        instance?.let { existing ->
            if (instanceProfileId == profileId) return existing
        }
        synchronized(this) {
            val existing = instance
            if (existing != null && instanceProfileId == profileId) return existing
            // A different browser profile has its own Telegram session and vault.
            existing?.close()
            val client = TelegramTdlibClient(context, prefs, TelegramSecretStore(context), profileId)
            instance = client
            instanceProfileId = profileId
            return client
        }
    }

    fun reset() {
        synchronized(this) {
            instance?.close()
            instance = null
            instanceProfileId = null
        }
    }
}
