package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

data class RemoteTab(val title: String, val url: String)

data class RemoteDevice(
    val id: String,
    val name: String,
    val platform: String,
    val lastActiveAt: Long,
    val tabs: List<RemoteTab>,
    val isCurrent: Boolean = false
)

data class ReceivedTab(val url: String, val title: String, val from: String)

data class SyncHealth(
    val status: String,
    val lastSyncedAt: Long,
    val lastPushAt: Long,
    val payloadBytes: Int,
    val remoteBytes: Int,
    val devices: Int,
    val gistUrl: String,
    val recovery: Boolean,
    val vaultUnlocked: Boolean,
    val remoteVault: Boolean,
    val error: String
)

class BrowserSyncManager(
    context: Context,
    private val prefs: SharedPreferences,
    private val listener: Listener
) {
    interface Listener {
        fun onSyncStateChanged()
        fun onRemoteApplied(received: List<ReceivedTab>)
        fun onAccountChanged()
        fun onDeviceRevoked() {}
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val telegram = TelegramSyncManager(appContext)

    @Volatile
    private var lastErr: String = ""

    @Volatile
    private var started: Boolean = false

    fun isSignedIn(): Boolean = telegram.isSignedIn()

    fun accountName(): String =
        if (isSignedIn()) telegram.sessionStore.loadSessionPhone().orEmpty().ifBlank { "Telegram Cloud" } else ""

    fun accountLogin(): String =
        if (isSignedIn()) "Telegram MTProto" else ""

    fun avatarUrl(): String = ""

    fun gistUrl(): String = ""

    fun isBusy(): Boolean = telegram.isBusy()

    fun lastError(): String = lastErr

    fun stateText(): String = when {
        !isSignedIn() -> "Not signed in"
        isBusy() -> "Syncing with Telegram"
        lastErr.isNotBlank() -> lastErr
        else -> "Synced via AppSyncVault"
    }

    fun lastSyncedLabel(): String {
        val ts = telegram.sessionStore.lastSyncAt
        if (ts <= 0L) return "Never"
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ts))
    }

    fun deviceId(): String = telegram.sessionStore.deviceId()

    fun start() {
        if (started) return
        started = true
        if (isSignedIn()) telegram.ensureStarted()
    }

    fun stop() {
        started = false
    }

    fun onWindowFocused() {
        if (isSignedIn()) schedulePush()
    }

    fun syncEverything(): Boolean = prefs.getBoolean(KEY_SYNC_ALL, true)

    fun setSyncEverything(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SYNC_ALL, enabled).apply()
        listener.onSyncStateChanged()
    }

    fun categoryEnabled(name: String): Boolean =
        if (syncEverything()) true else prefs.getBoolean(KEY_CAT_PREFIX + name, name == CAT_HISTORY)

    fun setCategoryEnabled(name: String, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CAT_PREFIX + name, enabled).apply()
        listener.onSyncStateChanged()
    }

    fun syncKey(): String = telegram.sessionStore.getSecret(SyncWorker.KEY_MASTER_PASSWORD).orEmpty()

    fun hasRemoteVault(): Boolean = telegram.sessionStore.vaultChatId != 0L

    fun health(): SyncHealth = SyncHealth(
        status = stateText(),
        lastSyncedAt = telegram.sessionStore.lastSyncAt,
        lastPushAt = telegram.sessionStore.lastSyncAt,
        payloadBytes = 0,
        remoteBytes = 0,
        devices = if (isSignedIn()) 1 else 0,
        gistUrl = "",
        recovery = hasRemoteVault(),
        vaultUnlocked = syncKey().isNotBlank(),
        remoteVault = hasRemoteVault(),
        error = lastErr
    )

    fun markSettingsChanged() {
        if (isSignedIn() && categoryEnabled(CAT_SETTINGS)) schedulePush()
    }

    fun beginOAuthFlow(): String = ""

    fun cancelOAuthFlow() {}

    fun cancelDeviceSignIn() {}

    fun beginDeviceSignIn(
        onCode: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        telegram.ensureStarted()
        onError("Use Telegram Phone / OTP / 2FA sign-in in TelegramSyncManager.")
    }

    fun completeOAuthCallback(
        code: String?,
        state: String?,
        oauthError: String?,
        onError: (String) -> Unit,
        onDone: () -> Unit
    ) {
        onError("GitHub OAuth has been replaced by Telegram MTProto Cloud Sync.")
    }

    fun signOut() {
        scope.launch {
            telegram.mtprotoClient.logOutLocalOnly()
            lastErr = ""
            listener.onAccountChanged()
            listener.onSyncStateChanged()
        }
    }

    fun pullNow() {
        if (!isSignedIn()) return
        val password = syncKey()
        if (password.isBlank()) {
            lastErr = "Master Password required"
            listener.onSyncStateChanged()
            return
        }
        scope.launch {
            val result = telegram.recoverFromCloud(password)
            lastErr = result.exceptionOrNull()?.message.orEmpty()
            listener.onSyncStateChanged()
        }
    }

    fun syncNow() {
        if (!isSignedIn()) return
        val password = syncKey()
        if (password.isBlank()) {
            lastErr = "Master Password required"
            listener.onSyncStateChanged()
            return
        }
        scope.launch {
            val result = telegram.syncIncremental(password)
            lastErr = result.exceptionOrNull()?.message.orEmpty()
            listener.onSyncStateChanged()
        }
    }

    fun schedulePush() {
        if (isSignedIn()) SyncWorker.enqueueNow(appContext)
    }

    fun otherDevices(): List<RemoteDevice> = emptyList()

    fun currentDevice(): RemoteDevice = RemoteDevice(
        id = deviceId(),
        name = Build.MODEL.ifBlank { "Android" },
        platform = "Android",
        lastActiveAt = telegram.sessionStore.lastSyncAt,
        tabs = emptyList(),
        isCurrent = true
    )

    fun removeDevice(id: String) {}

    fun sendTab(url: String, title: String, targetDeviceId: String) {}

    companion object {
        const val CAT_BOOKMARKS = "bookmarks"
        const val CAT_HISTORY = "history"
        const val CAT_TABS = "tabs"
        const val CAT_PASSWORDS = "passwords"
        const val CAT_SETTINGS = "settings"

        private const val KEY_SYNC_ALL = "tg_sync_all"
        private const val KEY_CAT_PREFIX = "tg_sync_cat_"
    }
}
