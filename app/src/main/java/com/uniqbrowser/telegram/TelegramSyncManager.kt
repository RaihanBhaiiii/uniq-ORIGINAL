package com.uniqbrowser.telegram

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.uniqbrowser.store.HistoryStore
import com.uniqbrowser.sync.ProfileStore
import com.uniqbrowser.telegram.core.BackupManifest
import com.uniqbrowser.telegram.core.CloudHistoryEngine
import com.uniqbrowser.telegram.core.HistoryMerge
import com.uniqbrowser.telegram.core.HistoryRecord
import com.uniqbrowser.telegram.core.HistoryRepository
import com.uniqbrowser.telegram.core.KvStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import java.io.File

enum class TelegramAuthStage {
    IDLE,
    INITIALIZING,
    WAITING_PHONE,
    WAITING_CODE,
    WAITING_PASSWORD,
    READY,
    ERROR
}

/** Observable state for the Cloud Sync screen. */
data class TelegramSyncState(
    val stage: TelegramAuthStage = TelegramAuthStage.IDLE,
    val accountName: String = "",
    val accountPhone: String = "",
    val accountUsername: String = "",
    val connected: Boolean = false,
    val vaultTitle: String = "",
    val vaultChatId: Long = 0L,
    val usingSavedMessages: Boolean = false,
    val masterConfigured: Boolean = false,
    val unlocked: Boolean = false,
    val autoBackup: Boolean = true,
    val lastSyncAt: Long = 0L,
    val lastRestoreAt: Long = 0L,
    val batchCount: Int = 0,
    val recordCount: Int = 0,
    val pendingBatches: Int = 0,
    val syncing: Boolean = false,
    val progress: Int = 0,
    val statusText: String = "",
    val error: String = ""
)

/**
 * Android glue between the TDLib client, the pure sync engine, encrypted local
 * secrets and the UI/worker. All network work runs off the main thread.
 */
class TelegramSyncManager(
    context: Context,
    private val prefs: SharedPreferences
) {
    private val appContext = context.applicationContext
    private val secretStore = TelegramSecretStore(appContext)
    private val kv = object : KvStore {
        override fun getString(key: String): String? = prefs.getString(key, null)
        override fun putString(key: String, value: String?) {
            val edit = prefs.edit()
            if (value == null) edit.remove(key) else edit.putString(key, value)
            edit.apply()
        }
    }
    private val historyRepository = AndroidHistoryRepository(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(TelegramSyncState())
    val state: StateFlow<TelegramSyncState> = _state

    @Volatile private var started = false
    private var authJob: Job? = null
    private var accountLoaded = false
    private var autoSyncJob: Job? = null

    private fun client(): TelegramTdlibClient =
        TelegramRuntime.get(appContext, prefs, ProfileStore.activeId(appContext))

    private fun engine(): CloudHistoryEngine =
        CloudHistoryEngine(backend = backend(), history = historyRepository, kv = kv)

    @Volatile private var backendInstance: TelegramVaultBackend? = null

    private fun backend(): TelegramVaultBackend {
        backendInstance?.let { return it }
        synchronized(this) {
            backendInstance?.let { return it }
            val created = TelegramVaultBackend(appContext, client(), kv)
            backendInstance = created
            return created
        }
    }

    /** Starts TDLib and collects authorization state. Safe to call on every resume. */
    fun start() {
        if (started) return
        started = true
        _state.update {
            it.copy(
                masterConfigured = prefs.getBoolean(TelegramConfig.MASTER_CONFIGURED_PREF, false),
                autoBackup = prefs.getBoolean(TelegramConfig.AUTO_BACKUP_PREF, true),
                accountName = prefs.getString(TelegramConfig.ACCOUNT_NAME_PREF, "") ?: "",
                accountPhone = prefs.getString(TelegramConfig.ACCOUNT_PHONE_PREF, "") ?: "",
                accountUsername = prefs.getString(TelegramConfig.ACCOUNT_USERNAME_PREF, "") ?: "",
                unlocked = localDataKeyOrNull() != null
            )
        }
        refreshLocalStats()
        authJob?.cancel()
        authJob = scope.launch {
            try {
                val c = client()
                withContext(Dispatchers.IO) { c.ensureStarted() }
                c.authorization.collect { auth -> handleAuthState(auth) }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        stage = TelegramAuthStage.ERROR,
                        connected = false,
                        error = "Telegram could not start on this device"
                    )
                }
            }
        }
    }

    fun stop() {
        // Keep TDLib alive: the background worker shares the same session, and
        // TDLib restores it automatically when the app returns.
        scope.launch { }
    }

    private suspend fun handleAuthState(auth: TdApi.AuthorizationState?) {
        when (auth) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                _state.update {
                    it.copy(stage = TelegramAuthStage.INITIALIZING, connected = false, statusText = "Starting Telegram\u2026")
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                accountLoaded = false
                _state.update {
                    it.copy(
                        stage = TelegramAuthStage.WAITING_PHONE,
                        connected = false,
                        statusText = "Not connected",
                        error = ""
                    )
                }
            }
            is TdApi.AuthorizationStateWaitCode -> {
                _state.update {
                    it.copy(stage = TelegramAuthStage.WAITING_CODE, statusText = "Enter the login code", error = "")
                }
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                _state.update {
                    it.copy(stage = TelegramAuthStage.WAITING_PASSWORD, statusText = "Enter your Telegram 2FA password", error = "")
                }
            }
            is TdApi.AuthorizationStateReady -> {
                _state.update {
                    it.copy(
                        stage = TelegramAuthStage.READY,
                        connected = true,
                        statusText = "Connected",
                        error = ""
                    )
                }
                loadAccount()
                refreshLocalStats()
            }
            is TdApi.AuthorizationStateLoggingOut,
            is TdApi.AuthorizationStateClosed -> {
                accountLoaded = false
                _state.update {
                    it.copy(
                        stage = TelegramAuthStage.IDLE,
                        connected = false,
                        statusText = "Not connected",
                        accountName = "",
                        accountUsername = "",
                        accountPhone = ""
                    )
                }
            }
            else -> Unit
        }
    }

    private suspend fun loadAccount() {
        if (accountLoaded) return
        try {
            val me = client().getMe()
            val name = listOfNotNull(
                me.firstName?.takeIf { it.isNotBlank() },
                me.lastName?.takeIf { it.isNotBlank() }
            ).joinToString(" ").ifBlank { "Telegram user" }
            val username = me.usernames?.activeUsernames?.firstOrNull().orEmpty()
            accountLoaded = true
            prefs.edit()
                .putString(TelegramConfig.ACCOUNT_NAME_PREF, name)
                .putString(TelegramConfig.ACCOUNT_USERNAME_PREF, username)
                .apply()
            _state.update {
                it.copy(accountName = name, accountUsername = username)
            }
        } catch (e: Throwable) {
            _state.update { it.copy(error = friendly(e)) }
        }
    }

    // ---- Authentication actions ---------------------------------------------

    suspend fun requestPhoneNumber(phone: String) {
        val trimmed = phone.trim()
        if (!trimmed.startsWith("+") || trimmed.length < 7) {
            setError("Enter your phone number with country code, for example +15551234567")
            return
        }
        runAuthAction {
            prefs.edit().putString(TelegramConfig.ACCOUNT_PHONE_PREF, trimmed).apply()
            _state.update { it.copy(accountPhone = trimmed, error = "", statusText = "Sending code\u2026") }
            client().requestPhoneNumber(trimmed)
        }
    }

    suspend fun submitCode(code: String) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) {
            setError("Enter the code Telegram sent you")
            return
        }
        runAuthAction {
            _state.update { it.copy(error = "", statusText = "Checking code\u2026") }
            client().submitCode(trimmed)
        }
    }

    suspend fun submitPassword(password: String) {
        if (password.isEmpty()) {
            setError("Enter your Telegram two-step verification password")
            return
        }
        runAuthAction {
            _state.update { it.copy(error = "", statusText = "Checking password\u2026") }
            client().submitPassword(password)
        }
    }

    private suspend fun runAuthAction(block: suspend () -> Unit) {
        try {
            withContext(Dispatchers.IO) {
                client().ensureStarted()
                block()
            }
        } catch (t: Throwable) {
            _state.update {
                it.copy(error = friendly(t), statusText = "")
            }
        }
    }

    private fun setError(message: String) {
        _state.update { it.copy(error = message) }
    }

    /** Waits for automatic login restoration (used by the background worker). */
    suspend fun awaitReady(timeoutMs: Long = 25_000L): Boolean {
        start()
        return try {
            val c = client()
            withContext(Dispatchers.IO) { c.ensureStarted() }
            val auth = withTimeoutOrNull(timeoutMs) {
                c.authorization.first {
                    it is TdApi.AuthorizationStateReady ||
                        it is TdApi.AuthorizationStateWaitPhoneNumber ||
                        it is TdApi.AuthorizationStateClosed
                }
            }
            if (auth is TdApi.AuthorizationStateReady) {
                loadAccount()
                true
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    // ---- Master password and vault key --------------------------------------

    suspend fun setupMasterPassword(password: String): String {
        if (password.length < CloudHistoryEngine.MIN_PASSWORD_LENGTH) {
            return "Master password must be at least ${CloudHistoryEngine.MIN_PASSWORD_LENGTH} characters"
        }
        if (!_state.value.connected) return "Connect Telegram first"
        return withContext(Dispatchers.IO) {
            val result = engine().initializeVault(password.toCharArray())
            if (!result.success) {
                return@withContext result.error.ifBlank {
                    if (result.alreadyInitialized) "A master password is already set. Unlock or restore instead."
                    else "Could not set up the vault"
                }
            }
            val key = result.dataKey
            if (key == null) return@withContext "Vault key was not created"
            val sealed = secretStore.sealDataKey(key, prefs)
            prefs.edit().putBoolean(TelegramConfig.MASTER_CONFIGURED_PREF, true).apply()
            _state.update {
                it.copy(
                    masterConfigured = true,
                    unlocked = true,
                    error = "",
                    statusText = if (sealed) "Vault ready" else "Vault ready (enter password each launch)"
                )
            }
            refreshLocalStats()
            ""
        }
    }

    suspend fun unlockVault(password: String): String {
        if (!_state.value.connected) return "Connect Telegram first"
        return withContext(Dispatchers.IO) {
            val result = engine().unlockVault(password.toCharArray())
            val key = result.dataKey
            if (!result.success || key == null) {
                return@withContext result.error.ifBlank { "Wrong master password" }
            }
            secretStore.sealDataKey(key, prefs)
            prefs.edit().putBoolean(TelegramConfig.MASTER_CONFIGURED_PREF, true).apply()
            _state.update {
                it.copy(masterConfigured = true, unlocked = true, error = "", statusText = "Vault unlocked")
            }
            refreshLocalStats()
            ""
        }
    }

    suspend fun changeMasterPassword(newPassword: String): String {
        if (newPassword.length < CloudHistoryEngine.MIN_PASSWORD_LENGTH) {
            return "Master password must be at least ${CloudHistoryEngine.MIN_PASSWORD_LENGTH} characters"
        }
        val key = localDataKeyOrNull() ?: return "Unlock the vault first with your current master password"
        return withContext(Dispatchers.IO) {
            val changed = engine().changeMasterPassword(key, newPassword.toCharArray())
            if (changed) {
                _state.update { it.copy(error = "", statusText = "Master password changed") }
                ""
            } else {
                "Could not change the master password. Check the connection and try again."
            }
        }
    }

    fun localDataKeyOrNull(): ByteArray? =
        secretStore.openDataKey(prefs)

    // ---- Synchronization -----------------------------------------------------

    suspend fun syncNow(manual: Boolean): CloudHistoryEngine.SyncResult {
        if (!_state.value.connected) {
            return CloudHistoryEngine.SyncResult(false, error = "Connect Telegram first")
        }
        val key = localDataKeyOrNull()
            ?: return CloudHistoryEngine.SyncResult(false, error = "Unlock the vault with your master password first")
        return syncMutex.withLock {
            _state.update {
                it.copy(
                    syncing = true,
                    progress = 5,
                    statusText = if (manual) "Syncing history\u2026" else "Auto backup\u2026",
                    error = ""
                )
            }
            val result = try {
                withContext(Dispatchers.IO) {
                    engine().syncBatch(key, force = manual)
                }
            } catch (t: Throwable) {
                CloudHistoryEngine.SyncResult(false, error = friendly(t))
            }
            refreshLocalStats()
            _state.update {
                it.copy(
                    syncing = false,
                    progress = 100,
                    statusText = when {
                        result.success && result.nothingToSync -> "Already up to date"
                        result.success -> "Backed up ${result.uploadedRecords} history item" + (if (result.uploadedRecords == 1) "" else "s")
                        else -> "Sync failed"
                    },
                    error = result.error
                )
            }
            result
        }
    }

    suspend fun restoreNow(
        masterPassword: String,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): CloudHistoryEngine.RestoreResult {
        if (!_state.value.connected) {
            return CloudHistoryEngine.RestoreResult(false, error = "Connect Telegram first")
        }
        return syncMutex.withLock {
            _state.update {
                it.copy(syncing = true, progress = 0, statusText = "Starting restore\u2026", error = "")
            }
            val result = try {
                withContext(Dispatchers.IO) {
                    engine().restoreAll(masterPassword.toCharArray()) { percent, message ->
                        _state.update { it.copy(progress = percent, statusText = message) }
                        onProgress(percent, message)
                    }
                }
            } catch (t: Throwable) {
                CloudHistoryEngine.RestoreResult(false, error = friendly(t))
            }
            if (result.batchesRestored > 0) {
                val unlock = withContext(Dispatchers.IO) { engine().unlockVault(masterPassword.toCharArray()) }
                val key = unlock.dataKey
                if (key != null) {
                    secretStore.sealDataKey(key, prefs)
                    prefs.edit().putBoolean(TelegramConfig.MASTER_CONFIGURED_PREF, true).apply()
                }
            }
            refreshLocalStats()
            _state.update {
                it.copy(
                    syncing = false,
                    progress = 100,
                    unlocked = it.unlocked || result.batchesRestored > 0,
                    masterConfigured = it.masterConfigured || result.batchesRestored > 0,
                    statusText = if (result.success) {
                        "Restored ${result.added} new history item" + (if (result.added == 1) "" else "s")
                    } else "Restore failed",
                    error = result.error
                )
            }
            result
        }
    }

    fun setAutoBackup(enabled: Boolean) {
        prefs.edit().putBoolean(TelegramConfig.AUTO_BACKUP_PREF, enabled).apply()
        _state.update { it.copy(autoBackup = enabled) }
        if (enabled) notifyHistoryChanged()
    }

    /** Debounced automatic backup after a local history change. */
    fun notifyHistoryChanged() {
        val snapshot = _state.value
        if (!snapshot.connected || !snapshot.autoBackup || localDataKeyOrNull() == null) return
        autoSyncJob?.cancel()
        autoSyncJob = scope.launch {
            delay(AUTO_SYNC_DEBOUNCE_MS)
            runCatching { syncNow(manual = false) }
        }
    }

    fun refreshLocalStats() {
        val stats = runCatching { engine().localStats() }.getOrNull() ?: return
        _state.update {
            it.copy(
                lastSyncAt = stats.lastSyncAt,
                lastRestoreAt = stats.lastRestoreAt,
                batchCount = stats.batchCount,
                recordCount = stats.recordCount,
                pendingBatches = stats.pendingBatches,
                vaultChatId = stats.vaultChatId,
                vaultTitle = stats.vaultTitle,
                usingSavedMessages = stats.vaultTitle == "Saved Messages",
                masterConfigured = prefs.getBoolean(TelegramConfig.MASTER_CONFIGURED_PREF, false) || it.masterConfigured,
                unlocked = localDataKeyOrNull() != null
            )
        }
    }

    fun cachedManifest(): BackupManifest? = runCatching { engine().cachedManifest() }.getOrNull()

    // ---- Disconnect ----------------------------------------------------------

    suspend fun disconnect() {
        _state.update { it.copy(statusText = "Disconnecting\u2026", error = "") }
        withContext(Dispatchers.IO) {
            runCatching { client().logoutAndClose() }
            TelegramRuntime.reset()
            backendInstance = null
            clearTelegramPrefs()
            deleteTelegramFiles()
        }
        accountLoaded = false
        _state.value = TelegramSyncState(
            stage = TelegramAuthStage.WAITING_PHONE,
            statusText = "Not connected",
            autoBackup = true,
            masterConfigured = false
        )
        // A fresh TDLib client is needed for the next connection.
        started = false
        start()
    }

    private fun clearTelegramPrefs() {
        val edit = prefs.edit()
        prefs.all.keys.filter {
            it.startsWith("tg_") || it.startsWith("uniq14_")
        }.forEach { edit.remove(it) }
        edit.apply()
    }

    private fun deleteTelegramFiles() {
        runCatching {
            val profileId = ProfileStore.activeId(appContext)
            File(appContext.filesDir, TelegramConfig.TDLIB_DIR + "_" + profileId).deleteRecursively()
            File(appContext.cacheDir, "tg_vault_upload").deleteRecursively()
        }
    }

    fun close() {
        authJob?.cancel()
        autoSyncJob?.cancel()
        scope.cancel()
    }

    private fun friendly(t: Throwable): String = when (t) {
        is com.uniqbrowser.telegram.core.TelegramException -> when {
            t.isFloodWait -> "Telegram rate limit: retry in ${t.floodWaitSeconds}s"
            t.code == 400 -> t.message ?: "Telegram rejected the request"
            t.code == 401 -> t.message ?: "Telegram authorization failed"
            else -> t.message ?: "Telegram error ${t.code}"
        }
        else -> t.message?.takeIf { it.isNotBlank() } ?: "Something went wrong"
    }

    companion object {
        private const val AUTO_SYNC_DEBOUNCE_MS = 4_000L
        // One engine operation at a time across UI and background worker instances.
        private val syncMutex = Mutex()
    }
}

/** Connects the SQLite history store to the pure sync engine. */
class AndroidHistoryRepository(context: Context) : HistoryRepository {
    private val store = HistoryStore(context.applicationContext)

    override suspend fun loadAll(): List<HistoryRecord> = withContext(Dispatchers.IO) {
        store.load().map { HistoryRecord(it.url, it.title, it.time, it.visitCount) }
    }

    override suspend fun mergeMissing(records: List<HistoryRecord>): HistoryMerge.Result =
        withContext(Dispatchers.IO) {
            store.importMissing(
                records.map {
                    HistoryStore.HistoryEntry(it.title, it.url, it.time, it.visitCount)
                }
            )
        }
}
