package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.Base64
import com.uniqbrowser.SecureStore
import com.uniqbrowser.core.RustCore
import com.uniqbrowser.store.BookmarkStore
import com.uniqbrowser.store.HistoryStore
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import kotlin.concurrent.thread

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

// What the sync health screen shows: only facts the app actually recorded, no estimates.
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

// Drives GitHub sync for the active profile: OAuth sign-in, the private gist,
// merge/tombstone resolution, debounced pushes and the 45-second pull cycle. All network
// calls run on background threads in the app process, never inside the WebView.
class BrowserSyncManager(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val listener: Listener
) {
    interface Listener {
        fun onSyncStateChanged()
        fun onRemoteApplied(received: List<ReceivedTab>)
        fun onAccountChanged()

        // Another device removed this one from the account, so the session ended without
        // the user asking. Reported separately so the UI can say why.
        fun onDeviceRevoked() {}
    }

    @Volatile
    private var busy = false

    @Volatile
    private var errorText = ""

    private var started = false

    private var vaultPassphrase: String? = null
    private val main = Handler(Looper.getMainLooper())
    private var periodic: Runnable? = null
    private var pushRunnable: Runnable? = null
    private var lastPushedAt = 0L

    // The SQLite stores are the source of truth for history and bookmarks (1.5 switch):
    // sync reads and writes them, and so does BrowserActivity, so the two can never drift.
    private val historyStore: HistoryStore by lazy { HistoryStore(context) }
    private val bookmarkStore: BookmarkStore by lazy { BookmarkStore(context) }

    // ------------------------------------------------------------------ account

    fun isSignedIn(): Boolean = token().isNotBlank()

    fun accountName(): String = prefs.getString(KEY_NAME, "").orEmpty()

    fun accountLogin(): String = prefs.getString(KEY_LOGIN, "").orEmpty()

    fun avatarUrl(): String = prefs.getString(KEY_AVATAR, "").orEmpty()

    fun gistUrl(): String = prefs.getString(KEY_GIST_URL, "").orEmpty()

    fun isBusy(): Boolean = busy

    fun lastError(): String = errorText

    fun stateText(): String = when {
        !isSignedIn() -> "Not signed in"
        !syncEverything() -> "Sync paused"
        syncPassphrase() == null && prefs.getBoolean(KEY_V2_REMOTE, false) -> "Sync is locked"
        syncPassphrase() == null -> "Set a sync passphrase"
        busy -> "Syncing..."
        errorText.isNotBlank() -> "Error"
        else -> "Sync is on"
    }

    fun lastSyncedLabel(): String {
        val at = prefs.getLong(KEY_LAST_SYNCED, 0L)
        if (at <= 0L) return "Not synced yet"
        return try {
            DateUtils.getRelativeTimeSpanString(
                at,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            ).toString()
        } catch (_: Throwable) {
            "Not synced yet"
        }
    }

    fun deviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        if (existing.isNotBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    // --------------------------------------------------------------- lifecycle

    fun start() {
        if (started) return
        started = true
        schedulePeriodic()
        pullNow()
    }

    fun stop() {
        started = false
        periodic?.let { main.removeCallbacks(it) }
        periodic = null
        // A push already scheduled by a local edit is allowed to finish, so closing the
        // browser right after bookmarking still reaches GitHub.
    }

    private fun schedulePeriodic() {
        periodic?.let { main.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (!started) return
                pullNow()
                main.postDelayed(this, POLL_MS)
            }
        }
        periodic = runnable
        main.postDelayed(runnable, POLL_MS)
    }

    fun onWindowFocused() {
        if (started) pullNow()
    }

    // ---------------------------------------------------------- sync settings

    fun syncEverything(): Boolean = prefs.getBoolean(KEY_SYNC_ALL, true)

    fun setSyncEverything(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SYNC_ALL, enabled).apply()
        publish()
        if (enabled) {
            pullNow()
            schedulePush()
        }
    }

    fun categoryEnabled(name: String): Boolean =
        prefs.getBoolean(categoryKey(name), name != CAT_PASSWORDS)

    fun setCategoryEnabled(name: String, enabled: Boolean): Boolean {
        if (name == CAT_PASSWORDS && enabled && syncPassphrase() == null) return false
        prefs.edit().putBoolean(categoryKey(name), enabled).apply()
        publish()
        if (enabled) {
            pullNow()
            schedulePush()
        }
        return true
    }

    fun hasVaultPassphrase(): Boolean = syncPassphrase() != null

    /**
     * The sync passphrase for this device: in memory while the app runs, or unsealed
     * from the Keystore-sealed copy saved when it was set, so background sync keeps
     * working after a restart without asking again. The passphrase itself is never
     * stored in plaintext and never uploaded. Null when no passphrase has been set
     * on this device, or when the user locked the vault.
     */
    fun syncPassphrase(): String? {
        vaultPassphrase?.let { return it }
        val sealed = prefs.getString(KEY_PASSPHRASE_SEALED, "").orEmpty()
        if (sealed.isBlank()) return null
        return SecureStore.open(sealed)?.takeIf { it.isNotBlank() }?.also { vaultPassphrase = it }
    }

    fun hasRemoteVault(): Boolean = prefs.getString(KEY_VAULT, "").orEmpty().isNotBlank()

    fun lockVault() {
        vaultPassphrase = null
        // Dropping the sealed copy stops background sync too: a locked vault must stay
        // locked until the passphrase is entered again, on this device as well.
        prefs.edit().remove(KEY_PASSPHRASE_SEALED).apply()
        publish()
    }

    // --------------------------------------------------------- health + recovery

    fun recoveryConfigured(): Boolean = prefs.getString(KEY_RECOVERY, "").orEmpty().isNotBlank()

    /**
     * Wraps the currently unlocked passphrase under a fresh recovery code and shares the wrapper
     * with the account. Returns the code to show once, or an empty string when the vault is
     * locked and there is therefore no passphrase to wrap.
     */
    fun createRecoveryCode(): String {
        val passphrase = syncPassphrase() ?: return ""
        val code = newRecoveryCode()
        val wrapped = SyncCrypto.encrypt(passphrase, code) ?: return ""
        if (wrapped.isBlank()) return ""
        prefs.edit().putString(KEY_RECOVERY, wrapped).apply()
        schedulePush()
        publish()
        return code
    }

    /** True when the code opened the wrapped passphrase and the vault is usable again. */
    fun adoptRecoveryCode(code: String): Boolean {
        val wrapped = prefs.getString(KEY_RECOVERY, "").orEmpty().ifBlank {
            parseObject(prefs.getString(KEY_REMOTE_SNAPSHOT, null))
                ?.optString("recoveryWrap").orEmpty()
        }.ifBlank {
            parseObject(prefs.getString(KEY_V2_MANIFEST, null))
                ?.optString("recoveryWrap").orEmpty()
        }
        if (wrapped.isBlank()) return false
        val passphrase = SyncCrypto.decrypt(wrapped, normalizeRecoveryCode(code)) ?: return false
        vaultPassphrase = passphrase
        val editor = prefs.edit()
            .putString(KEY_RECOVERY, wrapped)
            .putBoolean(categoryKey(CAT_PASSWORDS), true)
        val sealed = SecureStore.seal(passphrase)
        if (sealed.isNotBlank()) editor.putString(KEY_PASSPHRASE_SEALED, sealed)
        editor.apply()
        publish()
        pullNow()
        return true
    }

    // Crockford-style alphabet without 0/O and 1/I/L, so a code read off paper is unambiguous.
    private fun newRecoveryCode(): String {
        val alphabet = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
        val random = SecureRandom()
        val chars = CharArray(RECOVERY_CHARS)
        for (index in chars.indices) chars[index] = alphabet[random.nextInt(alphabet.length)]
        return String(chars).chunked(5).joinToString("-")
    }

    private fun normalizeRecoveryCode(raw: String): String =
        raw.uppercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
            .chunked(5)
            .joinToString("-")

    fun health(): SyncHealth = SyncHealth(
        status = stateText(),
        lastSyncedAt = prefs.getLong(KEY_LAST_SYNCED, 0L),
        lastPushAt = prefs.getLong(KEY_LAST_PUSH_AT, 0L),
        payloadBytes = prefs.getInt(KEY_PAYLOAD_BYTES, 0),
        remoteBytes = prefs.getInt(KEY_REMOTE_BYTES, 0),
        devices = otherDevices().size + 1,
        gistUrl = gistUrl(),
        recovery = recoveryConfigured(),
        vaultUnlocked = hasVaultPassphrase(),
        remoteVault = hasRemoteVault(),
        error = errorText
    )

    // A wrong passphrase is detected by trying to decrypt what the account already holds:
    // the password vault, then every other encrypted collection cached from the last pull.
    // Nothing is merged or uploaded until a passphrase proves it can open the account's data.
    fun setPassphrase(passphrase: String, callback: (String?) -> Unit) {
        if (passphrase.length < 6) {
            callback("Use at least 6 characters.")
            return
        }
        val existing = prefs.getString(KEY_VAULT, "").orEmpty()
        if (existing.isNotBlank() && SyncCrypto.decrypt(existing, passphrase) == null) {
            callback("That passphrase does not unlock the vault on this account.")
            return
        }
        if (!remoteDecryptsWith(passphrase)) {
            callback("That passphrase does not unlock the sync data on this account.")
            return
        }
        vaultPassphrase = passphrase
        // A recovery code wraps the passphrase it was made for, so a new passphrase makes the
        // old code useless. Drop it rather than leave a wrapper that cannot be opened.
        val editor = prefs.edit()
            .putBoolean(categoryKey(CAT_PASSWORDS), true)
            .remove(KEY_RECOVERY)
        // The passphrase is sealed with the Android Keystore key (same as the GitHub token),
        // so background sync can still decrypt after a restart. It is never stored in
        // plaintext and never uploaded; locking the vault removes this copy.
        val sealed = SecureStore.seal(passphrase)
        if (sealed.isNotBlank()) editor.putString(KEY_PASSPHRASE_SEALED, sealed)
        editor.apply()
        errorText = ""
        publish()
        pullNow()
        schedulePush()
        callback(null)
    }

    /** True when [passphrase] opens every encrypted collection cached from the account. */
    private fun remoteDecryptsWith(passphrase: String): Boolean {
        val files = parseObject(prefs.getString(KEY_V2_FILES, null)) ?: return true
        for (name in V2_COLLECTION_FILES) {
            val blob = files.optString(name)
            if (blob.isBlank()) continue
            if (SyncCrypto.decrypt(blob, passphrase) == null) return false
        }
        return true
    }

    fun markSettingsChanged() {
        prefs.edit().putLong(KEY_SETTINGS_AT, System.currentTimeMillis()).apply()
        schedulePush()
    }

    // ------------------------------------------------------------- OAuth + PKCE

    fun beginOAuthFlow(): String {
        val verifier = randomOAuthValue()
        val state = randomOAuthValue()
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val sealedVerifier = SecureStore.seal(verifier)
        val storedVerifier = if (sealedVerifier.isNotBlank()) {
            "sealed:$sealedVerifier"
        } else {
            // Short-lived fallback in app-private profile preferences if Keystore is unavailable.
            "plain:$verifier"
        }
        prefs.edit()
            .putString(KEY_OAUTH_STATE, state)
            .putString(KEY_OAUTH_VERIFIER, storedVerifier)
            .putLong(KEY_OAUTH_STARTED_AT, System.currentTimeMillis())
            .apply()
        return GitHubClient.authorizationUrl(state, challenge)
    }

    fun cancelOAuthFlow() {
        clearPendingOAuth()
    }

    // ------------------------------------------------------- device-code sign-in

    // GitHub's device flow hands the token to whoever polls with the device code, so it needs
    // no client secret and no exchange service: the user approves a short code in a browser and
    // this thread collects the token. Nothing about the browser handoff above is reused.
    @Volatile
    private var deviceSignInActive = false

    fun cancelDeviceSignIn() {
        deviceSignInActive = false
    }

    fun beginDeviceSignIn(
        onCode: (DeviceCode) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        cancelDeviceSignIn()
        deviceSignInActive = true
        thread(name = "uniq-device-signin") {
            try {
                val code = GitHubClient.requestDeviceCode()
                if (!deviceSignInActive) return@thread
                main.post { onCode(code) }
                var interval = code.intervalSeconds
                val deadline = System.currentTimeMillis() + code.expiresInSeconds * 1000L
                while (deviceSignInActive && System.currentTimeMillis() < deadline) {
                    Thread.sleep(interval * 1000L)
                    if (!deviceSignInActive) return@thread
                    when (val poll = GitHubClient.pollDeviceToken(code.deviceCode)) {
                        is DevicePoll.Token -> {
                            val failure = finishSignIn(poll.token)
                            deviceSignInActive = false
                            main.post { if (failure == null) onDone() else onError(failure) }
                            return@thread
                        }
                        DevicePoll.SlowDown -> interval += 5
                        DevicePoll.Pending -> Unit
                    }
                }
                val stillWaiting = deviceSignInActive
                deviceSignInActive = false
                if (stillWaiting) {
                    main.post { onError("That sign-in code expired. Start again.") }
                }
            } catch (t: Throwable) {
                val wasActive = deviceSignInActive
                deviceSignInActive = false
                if (wasActive) main.post { onError(describeCodeSignIn(t)) }
            }
        }
    }

    private fun describeCodeSignIn(t: Throwable): String = when {
        t is SyncHttpException && t.status == 404 -> "This GitHub app does not allow code sign-in."
        t is SyncHttpException && t.status == 403 -> "GitHub refused the code request."
        t is SyncHttpException -> "GitHub returned HTTP ${t.status}."
        else -> t.message ?: "GitHub sign-in failed."
    }

    fun completeOAuthCallback(
        code: String?,
        state: String?,
        oauthError: String?,
        onError: (String) -> Unit,
        onDone: () -> Unit
    ) {
        val expectedState = prefs.getString(KEY_OAUTH_STATE, "").orEmpty()
        val storedVerifier = prefs.getString(KEY_OAUTH_VERIFIER, "").orEmpty()
        val startedAt = prefs.getLong(KEY_OAUTH_STARTED_AT, 0L)
        clearPendingOAuth()

        fun fail(message: String) {
            main.post { onError(message) }
        }

        val stateMatches = expectedState.isNotBlank() && !state.isNullOrBlank() &&
            MessageDigest.isEqual(
                expectedState.toByteArray(Charsets.UTF_8),
                state.toByteArray(Charsets.UTF_8)
            )
        if (!stateMatches) {
            fail("GitHub sign-in could not be verified. Try again.")
            return
        }
        if (System.currentTimeMillis() - startedAt !in 0..OAUTH_TIMEOUT_MS) {
            fail("That GitHub sign-in expired. Start again.")
            return
        }
        if (!oauthError.isNullOrBlank()) {
            fail(if (oauthError == "access_denied") {
                "Sign-in was cancelled on GitHub."
            } else {
                "GitHub sign-in failed: $oauthError"
            })
            return
        }
        if (code.isNullOrBlank()) {
            fail("GitHub did not return an authorization code. Try again.")
            return
        }
        val verifier = when {
            storedVerifier.startsWith("sealed:") ->
                SecureStore.open(storedVerifier.removePrefix("sealed:"))
            storedVerifier.startsWith("plain:") -> storedVerifier.removePrefix("plain:")
            else -> null
        }
        if (verifier.isNullOrBlank()) {
            fail("The sign-in could not be resumed securely. Start again.")
            return
        }

        thread(name = "uniq-oauth-exchange") {
            try {
                val token = GitHubClient.exchangeAuthorizationCode(code, verifier)
                val failure = finishSignIn(token)
                main.post { if (failure == null) onDone() else onError(failure) }
            } catch (t: Throwable) {
                val message = describe(t)
                main.post { onError(message) }
            }
        }
    }

    private fun randomOAuthValue(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    private fun clearPendingOAuth() {
        prefs.edit()
            .remove(KEY_OAUTH_STATE)
            .remove(KEY_OAUTH_VERIFIER)
            .remove(KEY_OAUTH_STARTED_AT)
            .apply()
    }

    // Signing out leaves a tombstone for this device and pushes it before the token is
    // dropped, so the device disappears from every other device's list instead of lingering
    // as "last active three weeks ago". The push is best effort: an offline device still
    // signs out locally, and its entry ages out of the list on its own.
    fun signOut() {
        val token = token()
        val gistId = prefs.getString(KEY_GIST, "").orEmpty()
        if (token.isNotBlank() && gistId.isNotBlank()) {
            markDeviceRemoved(deviceId())
            val passphrase = syncPassphrase()
            if (passphrase != null) {
                thread(name = "uniq-sync-signout") {
                    try {
                        val remoteFiles = try {
                            GitHubClient.getGistFiles(token, gistId)
                        } catch (_: Throwable) {
                            emptyMap()
                        }
                        GitHubClient.updateGistFiles(
                            token,
                            gistId,
                            buildV2Files(passphrase, remoteFiles)
                        )
                    } catch (_: Throwable) {
                    }
                }
            }
            // Without a passphrase the tombstone cannot be pushed; the device ages out
            // of the list on its own instead (see pruneDevices).
        }
        clearLocalAccount()
    }

    private fun clearLocalAccount() {
        clearPendingOAuth()
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LOGIN)
            .remove(KEY_NAME)
            .remove(KEY_AVATAR)
            .remove(KEY_GIST)
            .remove(KEY_GIST_URL)
            .remove(KEY_PASSPHRASE_SEALED)
            .remove(KEY_V2_MIGRATED)
            .remove(KEY_V2_FILES)
            .remove(KEY_V2_MANIFEST)
            .remove(KEY_V2_REMOTE)
            .remove(KEY_REMOTE_DEVICE_TABS)
            .apply()
        vaultPassphrase = null
        errorText = ""
        val active = ProfileStore.active(context)
        if (active != null) {
            ProfileStore.update(
                context,
                active.copy(signedIn = false, login = "", name = "", avatarUrl = "")
            )
        }
        main.post {
            listener.onAccountChanged()
            listener.onSyncStateChanged()
        }
    }

    private fun finishSignIn(token: String): String? {
        return try {
            val user = GitHubClient.getUser(token)
            // Keep the account even if a later step fails: signing in succeeded the moment
            // GitHub handed over a token.
            prefs.edit()
                .putString(KEY_TOKEN, storeToken(token))
                .putString(KEY_LOGIN, user.login)
                .putString(KEY_NAME, user.name)
                .putString(KEY_AVATAR, user.avatarUrl)
                .putLong(KEY_SIGNED_IN_AT, System.currentTimeMillis())
                .apply()
            // Signing back in un-hides this device if it was removed earlier.
            forgetOwnRemoval()
            val active = ProfileStore.active(context)
            if (active != null) {
                ProfileStore.update(
                    context,
                    active.copy(
                        signedIn = true,
                        login = user.login,
                        name = user.name,
                        avatarUrl = user.avatarUrl,
                        label = user.name.ifBlank { user.login }
                    )
                )
            }
            errorText = ""
            main.post {
                listener.onAccountChanged()
                listener.onSyncStateChanged()
            }
            val gist = ensureGist(token)
            if (gist == null) {
                errorText = "Signed in, but the sync gist could not be created."
                publish()
                return errorText
            }
            prefs.edit()
                .putString(KEY_GIST, gist.id)
                .putString(KEY_GIST_URL, gist.htmlUrl)
                .apply()
            try {
                val files = GitHubClient.getGistFiles(token, gist.id)
                adoptRemoteFiles(files)
                if (!files.containsKey(V2_MANIFEST_FILE) &&
                    files.containsKey(GitHubClient.SYNC_FILE)
                ) {
                    // A legacy plaintext gist: its data merges in plain sight (no passphrase
                    // needed to read it) and is re-uploaded encrypted on the next push, once
                    // a passphrase is set. The plaintext file is deleted by that push.
                    val legacy = files[GitHubClient.SYNC_FILE].orEmpty()
                    if (legacy.isNotBlank()) mergeRemote(JSONObject(legacy))
                    seedDeviceTabsFromLegacy()
                    prefs.edit().putBoolean(KEY_V2_MIGRATED, true).apply()
                }
            } catch (_: Throwable) {
            }
            pushInternal(force = true)
            null
        } catch (t: Throwable) {
            describe(t)
        }
    }

    // The Keystore is the normal path. A device with a broken Keystore would silently
    // store an empty token and look signed out forever, so fall back to app-private
    // prefs (still inside the app sandbox) and decode it in token().
    private fun storeToken(token: String): String {
        val sealed = SecureStore.seal(token)
        if (sealed.isNotBlank()) return sealed
        return PLAIN_PREFIX + android.util.Base64.encodeToString(
            token.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
    }

    // ---------------------------------------------------------------- gist io

    private fun token(): String {
        val raw = prefs.getString(KEY_TOKEN, "").orEmpty()
        if (raw.startsWith(PLAIN_PREFIX)) {
            return try {
                String(
                    android.util.Base64.decode(raw.substring(PLAIN_PREFIX.length), android.util.Base64.NO_WRAP),
                    Charsets.UTF_8
                )
            } catch (_: Throwable) {
                ""
            }
        }
        return SecureStore.open(raw).orEmpty()
    }

    private fun ensureGist(token: String): GistRef? {
        val stored = prefs.getString(KEY_GIST, "").orEmpty()
        if (stored.isNotBlank()) {
            return GistRef(stored, prefs.getString(KEY_GIST_URL, "").orEmpty())
        }
        // An existing account may already hold a v2 gist (manifest) or a legacy v1 gist.
        GitHubClient.findGistWithFile(token, V2_MANIFEST_FILE)?.let { return it }
        GitHubClient.findGistWithFile(token, GitHubClient.SYNC_FILE)?.let { return it }
        return GitHubClient.createGistWithFiles(
            token,
            mapOf(V2_MANIFEST_FILE to emptyManifestJson())
        )
    }

    /** A manifest with no collections yet — the collections appear on the first push. */
    private fun emptyManifestJson(): String = JSONObject()
        .put("schemaVersion", 2)
        .put("deviceId", deviceId())
        .put("updatedAt", JSONObject())
        .put("devices", JSONArray())
        .toString()

    fun pullNow() {
        if (!isSignedIn() || !syncEverything() || busy) return
        val token = token()
        val gistId = prefs.getString(KEY_GIST, "").orEmpty()
        if (token.isBlank() || gistId.isBlank()) return
        busy = true
        errorText = ""
        publish()
        thread(name = "uniq-sync-pull") {
            try {
                val files = GitHubClient.getGistFiles(token, gistId)
                val passphrase = syncPassphrase()
                if (passphrase == null) {
                    // Remember what the account holds so a passphrase entered later can be
                    // checked against it — but merge nothing until this device can decrypt.
                    adoptRemoteFiles(files)
                    errorText = if (files.containsKey(V2_MANIFEST_FILE)) {
                        "Sync is locked — enter your sync passphrase to resume."
                    } else {
                        "Set a sync passphrase to start encrypted sync."
                    }
                    busy = false
                    publish()
                    return@thread
                }
                val received: List<ReceivedTab>
                if (files.containsKey(V2_MANIFEST_FILE)) {
                    received = mergeRemoteV2(files, passphrase)
                    prefs.edit()
                        .putLong(KEY_LAST_SYNCED, System.currentTimeMillis())
                        .putInt(
                            KEY_REMOTE_BYTES,
                            files.values.sumOf { it.toByteArray(Charsets.UTF_8).size }
                        )
                        .apply()
                } else if (files.containsKey(GitHubClient.SYNC_FILE)) {
                    migrateV1ToV2(files)
                    received = emptyList()
                    // The merged data goes up encrypted on the next push.
                    schedulePush()
                } else {
                    // Nothing on the account yet: the first sync uploads this device's data.
                    received = emptyList()
                    schedulePush()
                }
                busy = false
                main.post {
                    listener.onSyncStateChanged()
                    listener.onRemoteApplied(received)
                }
            } catch (t: Throwable) {
                if (t is SyncHttpException && t.status == 404) {
                    prefs.edit().remove(KEY_GIST).apply()
                }
                busy = false
                errorText = when (t) {
                    is WrongPassphraseException ->
                        "Wrong passphrase — sync is paused. Enter the right passphrase to resume."
                    else -> describe(t)
                }
                publish()
            }
        }
    }

    fun syncNow() {
        pullNow()
        schedulePush()
    }

    // Local edits are batched: the 3-second debounce turns a burst of bookmark or tab
    // changes into one PATCH.
    fun schedulePush() {
        if (!isSignedIn() || !syncEverything()) return
        pushRunnable?.let { main.removeCallbacks(it) }
        val runnable = Runnable {
            pushRunnable = null
            pushInternal(force = false)
        }
        pushRunnable = runnable
        main.postDelayed(runnable, PUSH_DELAY_MS)
    }

    private fun pushInternal(force: Boolean) {
        val token = token()
        val gistId = prefs.getString(KEY_GIST, "").orEmpty()
        if (token.isBlank() || gistId.isBlank()) return
        if (!syncEverything() && !force) return
        if (busy) {
            schedulePush()
            return
        }
        if (!force && System.currentTimeMillis() - lastPushedAt < PUSH_DELAY_MS) {
            schedulePush()
            return
        }
        val passphrase = syncPassphrase()
        if (passphrase == null) {
            errorText = if (prefs.getBoolean(KEY_V2_REMOTE, false)) {
                "Sync is locked — enter your sync passphrase to resume."
            } else {
                "Set a sync passphrase to start encrypted sync."
            }
            publish()
            return
        }
        busy = true
        errorText = ""
        publish()
        thread(name = "uniq-sync-push") {
            try {
                val remoteFiles = try {
                    GitHubClient.getGistFiles(token, gistId)
                } catch (_: Throwable) {
                    emptyMap()
                }
                val files = buildV2Files(passphrase, remoteFiles)
                GitHubClient.updateGistFiles(token, gistId, files)
                lastPushedAt = System.currentTimeMillis()
                val stored = JSONObject()
                files.forEach { (name, content) ->
                    if (content != null && name in V2_COLLECTION_FILES) stored.put(name, content)
                }
                prefs.edit()
                    .putLong(KEY_LAST_SYNCED, lastPushedAt)
                    .putLong(KEY_LAST_PUSH_AT, lastPushedAt)
                    .putInt(
                        KEY_PAYLOAD_BYTES,
                        files.values.sumOf { it?.toByteArray(Charsets.UTF_8)?.size ?: 0 }
                    )
                    .putString(KEY_V2_FILES, stored.toString())
                    .putBoolean(KEY_V2_MIGRATED, true)
                    .apply()
                busy = false
                publish()
            } catch (t: Throwable) {
                if (t is SyncHttpException && t.status == 404) {
                    prefs.edit().remove(KEY_GIST).apply()
                }
                busy = false
                errorText = describe(t)
                publish()
            }
        }
    }

    private fun publish() {
        main.post {
            try {
                listener.onSyncStateChanged()
            } catch (_: Throwable) {
            }
        }
    }

    private fun describe(t: Throwable): String = when {
        t is SyncHttpException && t.status == 401 -> "GitHub rejected the saved token. Sign in again."
        t is SyncHttpException && t.status == 403 -> "GitHub refused the request or the rate limit was hit."
        t is SyncHttpException && t.status == 404 -> "The sync gist is missing; it will be recreated."
        t is SyncHttpException -> "GitHub returned HTTP ${t.status}."
        else -> t.message ?: "Sync failed"
    }

    // ---------------------------------------------------------------- payload

    /** The password vault as plaintext JSON — encrypted by the caller before it leaves the device. */
    private fun vaultJson(): JSONObject = JSONObject()
        .put("passwords", passwordsForPush())
        .put("autofill", parseArray(prefs.getString(KEY_AUTOFILL, null)))

    private fun readBookmarks(): JSONArray {
        val array = JSONArray()
        bookmarkStore.load(BookmarkStore.Kind.BOOKMARK).forEach { entry ->
            array.put(
                JSONObject()
                    .put("id", entry.id.ifBlank { "bm_" + entry.url.hashCode().toString(16) })
                    .put("title", entry.title)
                    .put("url", entry.url)
                    .put("time", entry.time)
                    .put("updatedAt", if (entry.updatedAt > 0L) entry.updatedAt else entry.time)
                    .put("deleted", entry.deleted)
                    .put("parentId", "")
                    .put("isFolder", false)
            )
        }
        return array
    }

    private fun localHistoryArray(): JSONArray {
        val result = JSONArray()
        historyStore.load().forEach { entry ->
            result.put(
                JSONObject()
                    .put("id", stableId("h", entry.url))
                    .put("url", entry.url)
                    .put("title", entry.title)
                    .put("visitedAt", entry.time)
                    .put("visitCount", entry.visitCount)
            )
        }
        return result
    }

    private fun localSettings(): JSONObject {
        val theme = when (prefs.getInt(KEY_THEME, 0)) {
            2 -> "dark"
            1 -> "light"
            else -> "system"
        }
        return JSONObject()
            .put("theme", theme)
            .put("homepage", prefs.getString(KEY_HOMEPAGE, ""))
            .put("searchEngine", prefs.getString(KEY_SEARCH_ENGINE, "Google"))
            .put("adBlockEnabled", prefs.getBoolean(KEY_ADBLOCK, true))
            .put("customFlags", parseObject(prefs.getString(KEY_FLAGS, null)) ?: JSONObject())
            .put(
                "updatedAt",
                prefs.getLong(KEY_SETTINGS_AT, prefs.getLong(KEY_LAST_SYNCED, 0L))
            )
    }

    // ------------------------------------------------------------------ v2 envelope
    //
    // One private gist, one encrypted file per collection, plus a plaintext manifest.
    // The manifest holds versions, per-collection updatedAt and the device registry —
    // never browsing data. Every collection file is SyncCrypto ciphertext (PBKDF2 +
    // AES-GCM under the user's sync passphrase), so GitHub only ever sees opaque blobs.

    private fun collectionEnabled(file: String): Boolean = when (file) {
        V2_BOOKMARKS_FILE -> categoryEnabled(CAT_BOOKMARKS)
        V2_HISTORY_FILE -> categoryEnabled(CAT_HISTORY)
        V2_TABS_FILE -> categoryEnabled(CAT_TABS)
        V2_SETTINGS_FILE -> categoryEnabled(CAT_SETTINGS)
        V2_PASSWORDS_FILE -> categoryEnabled(CAT_PASSWORDS)
        else -> false
    }

    /** The device registry for the manifest: id, name, platform, last active, tombstones. */
    private fun buildManifestDevices(): JSONObject {
        val merged = pruneDevices(parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: JSONObject())
        val own = merged.optJSONObject(deviceId())
        // A tombstone for this device must survive the heartbeat, otherwise the next push
        // would resurrect a device that just signed out or was removed.
        if (own == null || own.optLong("removedAt") <= 0L) {
            merged.put(
                deviceId(),
                JSONObject()
                    .put("id", deviceId())
                    .put("deviceName", deviceName())
                    .put("platform", platformName())
                    .put("lastActiveAt", System.currentTimeMillis())
            )
        }
        prefs.edit().putString(KEY_REMOTE_DEVICES, merged.toString()).apply()
        return merged
    }

    /**
     * The files for one v2 push. A collection that is switched off is not re-uploaded:
     * the remote ciphertext is carried forward untouched, so turning a category off
     * never deletes another device's data. A failed encryption never deletes the
     * remote copy either — the remote blob is kept instead.
     */
    private fun buildV2Files(passphrase: String, remoteFiles: Map<String, String>): Map<String, String?> {
        val result = LinkedHashMap<String, String?>()
        val remoteManifest = parseObject(remoteFiles[V2_MANIFEST_FILE])
        val remoteUpdated = remoteManifest?.optJSONObject("updatedAt")
        val updatedAt = JSONObject()

        val plainCollections = mapOf(
            V2_BOOKMARKS_FILE to
                (if (categoryEnabled(CAT_BOOKMARKS)) readBookmarks().toString() else null),
            V2_HISTORY_FILE to
                (if (categoryEnabled(CAT_HISTORY)) localHistoryArray().toString() else null),
            V2_SETTINGS_FILE to
                (if (categoryEnabled(CAT_SETTINGS)) localSettings().toString() else null)
        )
        val collectionCategory = mapOf(
            V2_BOOKMARKS_FILE to CAT_BOOKMARKS,
            V2_HISTORY_FILE to CAT_HISTORY,
            V2_SETTINGS_FILE to CAT_SETTINGS
        )
        for ((name, plain) in plainCollections) {
            val category = collectionCategory.getValue(name)
            if (plain != null) {
                val encrypted = SyncCrypto.encrypt(plain, passphrase) ?: remoteFiles[name]
                if (encrypted != null) result[name] = encrypted
                updatedAt.put(category, System.currentTimeMillis())
            } else if (remoteFiles[name] != null) {
                result[name] = remoteFiles[name]
                remoteUpdated?.optLong(category)?.let { updatedAt.put(category, it) }
            }
        }
        if (categoryEnabled(CAT_TABS)) {
            val encrypted = SyncCrypto.encrypt(
                tabsFileJson(passphrase, remoteFiles).toString(),
                passphrase
            ) ?: remoteFiles[V2_TABS_FILE]
            if (encrypted != null) result[V2_TABS_FILE] = encrypted
            updatedAt.put(CAT_TABS, System.currentTimeMillis())
        } else if (remoteFiles[V2_TABS_FILE] != null) {
            result[V2_TABS_FILE] = remoteFiles[V2_TABS_FILE]
            remoteUpdated?.optLong(CAT_TABS)?.let { updatedAt.put(CAT_TABS, it) }
        }
        if (categoryEnabled(CAT_PASSWORDS)) {
            val encrypted = SyncCrypto.encrypt(vaultJson().toString(), passphrase)
                ?: remoteFiles[V2_PASSWORDS_FILE]
            if (encrypted != null) result[V2_PASSWORDS_FILE] = encrypted
            updatedAt.put(CAT_PASSWORDS, System.currentTimeMillis())
        } else if (remoteFiles[V2_PASSWORDS_FILE] != null) {
            result[V2_PASSWORDS_FILE] = remoteFiles[V2_PASSWORDS_FILE]
            remoteUpdated?.optLong(CAT_PASSWORDS)?.let { updatedAt.put(CAT_PASSWORDS, it) }
        }

        val devices = buildManifestDevices()
        val devicesArray = JSONArray()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            devices.optJSONObject(id)?.let { devicesArray.put(it) }
        }
        result[V2_MANIFEST_FILE] = JSONObject()
            .put("schemaVersion", 2)
            .put("deviceId", deviceId())
            .put("updatedAt", updatedAt)
            .put("devices", devicesArray)
            // The recovery wrapper is ciphertext under a code only the user holds, so
            // it is safe in the plaintext manifest — and it must live here, or a new
            // device could never offer "unlock with recovery code". Never blank a
            // wrapper this device did not create.
            .put(
                "recoveryWrap",
                prefs.getString(KEY_RECOVERY, "").orEmpty()
                    .ifBlank { remoteManifest?.optString("recoveryWrap").orEmpty() }
            )
            .toString()

        // The legacy plaintext file goes away once its data lives in the encrypted files.
        if (prefs.getBoolean(KEY_V2_MIGRATED, false) &&
            remoteFiles.containsKey(GitHubClient.SYNC_FILE)
        ) {
            result[GitHubClient.SYNC_FILE] = null
        }
        return result
    }

    /** The tabs file: every device's open tabs (keyed by device id) plus shared tabs. */
    private fun tabsFileJson(passphrase: String, remoteFiles: Map<String, String>): JSONObject {
        val devices = JSONObject()
        // Other devices' open tabs survive our push: carry them forward from the remote
        // copy and from the last pull.
        remoteFiles[V2_TABS_FILE]?.let { blob ->
            SyncCrypto.decrypt(blob, passphrase)?.let { plain ->
                parseObject(plain)?.optJSONObject("devices")?.let { remoteDevices ->
                    val keys = remoteDevices.keys()
                    while (keys.hasNext()) {
                        val id = keys.next()
                        if (id != deviceId()) devices.put(id, remoteDevices.optJSONObject(id))
                    }
                }
            }
        }
        parseObject(prefs.getString(KEY_REMOTE_DEVICE_TABS, null))?.let { known ->
            val keys = known.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                if (id != deviceId() && !devices.has(id)) {
                    devices.put(id, JSONObject().put("openTabs", known.optJSONArray(id)))
                }
            }
        }
        devices.put(deviceId(), JSONObject().put("openTabs", openTabsJson()))
        return JSONObject()
            .put("devices", devices)
            .put("sharedTabs", mergedSharedTabs(remoteSharedTabs(passphrase, remoteFiles)))
    }

    private fun remoteSharedTabs(passphrase: String, remoteFiles: Map<String, String>): JSONArray? {
        val blob = remoteFiles[V2_TABS_FILE] ?: return null
        val plain = SyncCrypto.decrypt(blob, passphrase) ?: return null
        return parseObject(plain)?.optJSONArray("sharedTabs")
    }

    /** Remembers what the account holds (without decrypting) so a passphrase entered
     * later can be checked against it, and so disabled categories survive the next push. */
    private fun adoptRemoteFiles(files: Map<String, String>) {
        val hasV2 = files.containsKey(V2_MANIFEST_FILE)
        prefs.edit().putBoolean(KEY_V2_REMOTE, hasV2).apply()
        if (!hasV2) return
        val stored = JSONObject()
        for (name in V2_COLLECTION_FILES) {
            files[name]?.let { stored.put(name, it) }
        }
        prefs.edit().putString(KEY_V2_FILES, stored.toString()).apply()
    }

    /**
     * Merges a v2 pull. Every enabled collection is decrypted BEFORE any of them is
     * merged: a wrong passphrase aborts the whole pull, so bad credentials can never
     * clobber local data. Returns tabs sent to this device.
     */
    private fun mergeRemoteV2(files: Map<String, String>, passphrase: String): List<ReceivedTab> {
        adoptRemoteFiles(files)
        val manifest = parseObject(files[V2_MANIFEST_FILE])
        if (manifest != null) {
            prefs.edit().putString(KEY_V2_MANIFEST, manifest.toString()).apply()
            mergeManifestDevices(manifest.optJSONArray("devices"))
            // Keep the account's recovery wrapper, so a device that still has the code
            // can unlock the vault without ever knowing the passphrase.
            val recoveryWrap = manifest.optString("recoveryWrap")
            if (recoveryWrap.isNotBlank() &&
                prefs.getString(KEY_RECOVERY, "").orEmpty().isBlank()
            ) {
                prefs.edit().putString(KEY_RECOVERY, recoveryWrap).apply()
            }
        }
        val decrypted = HashMap<String, String>()
        for (name in V2_COLLECTION_FILES) {
            val blob = files[name] ?: continue
            if (!collectionEnabled(name)) continue
            decrypted[name] = SyncCrypto.decrypt(blob, passphrase)
                ?: throw WrongPassphraseException()
        }
        decrypted[V2_BOOKMARKS_FILE]?.let { mergeBookmarks(parseArray(it)) }
        decrypted[V2_HISTORY_FILE]?.let { mergeHistory(parseArray(it)) }
        var received: List<ReceivedTab> = emptyList()
        decrypted[V2_TABS_FILE]?.let { received = mergeTabsFile(JSONObject(it)) }
        decrypted[V2_SETTINGS_FILE]?.let { mergeSettings(JSONObject(it)) }
        files[V2_PASSWORDS_FILE]?.let { blob ->
            if (collectionEnabled(CAT_PASSWORDS)) mergeVault(blob)
        }
        return received
    }

    private fun mergeManifestDevices(array: JSONArray?) {
        if (array == null) return
        val devices = JSONObject()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            devices.put(id, item)
        }
        mergeDevices(devices)
    }

    private fun mergeTabsFile(root: JSONObject): List<ReceivedTab> {
        val devices = root.optJSONObject("devices")
        val tabsByDevice = JSONObject()
        if (devices != null) {
            val keys = devices.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val entry = devices.optJSONObject(id) ?: continue
                tabsByDevice.put(id, entry.optJSONArray("openTabs") ?: JSONArray())
            }
        }
        prefs.edit().putString(KEY_REMOTE_DEVICE_TABS, tabsByDevice.toString()).apply()
        return mergeSharedTabs(root.optJSONArray("sharedTabs"))
    }

    /** One-time v1 -> v2 migration: the plaintext file merges in, then the next push
     * re-uploads everything encrypted and deletes the plaintext file. */
    private fun migrateV1ToV2(files: Map<String, String>) {
        val legacy = files[GitHubClient.SYNC_FILE].orEmpty()
        if (legacy.isNotBlank()) {
            try {
                mergeRemote(JSONObject(legacy))
            } catch (_: Throwable) {
                // A corrupt legacy file must not wipe local data: leave everything as
                // it is and try again on the next pull.
                return
            }
            seedDeviceTabsFromLegacy()
        }
        prefs.edit().putBoolean(KEY_V2_MIGRATED, true).apply()
    }

    /** Carries the legacy devices' open tabs into the v2 per-device tab store. */
    private fun seedDeviceTabsFromLegacy() {
        val devices = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: return
        val tabs = JSONObject()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = devices.optJSONObject(id) ?: continue
            entry.optJSONArray("openTabs")?.let { tabs.put(id, it) }
        }
        prefs.edit().putString(KEY_REMOTE_DEVICE_TABS, tabs.toString()).apply()
    }

    // Removed devices are kept as tombstones for a while so the removal reaches devices that
    // were offline when it happened; anything that has not synced in a month is gone for good.
    private fun pruneDevices(devices: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        val staleBefore = now - STALE_DEVICE_MS
        val tombstoneBefore = now - REMOVED_DEVICE_MS
        val own = deviceId()
        val drop = mutableListOf<String>()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val item = devices.optJSONObject(id)
            if (item == null) {
                drop.add(id)
                continue
            }
            val removedAt = item.optLong("removedAt")
            if (removedAt > 0L) {
                if (removedAt < tombstoneBefore) drop.add(id)
            } else if (id != own && item.optLong("lastActiveAt") < staleBefore) {
                drop.add(id)
            }
        }
        drop.forEach { devices.remove(it) }
        return devices
    }

    private fun mergedSharedTabs(remote: JSONArray?): JSONArray {
        val local = parseArray(prefs.getString(KEY_SHARED, null))
        val byId = LinkedHashMap<String, JSONObject>()
        for (index in 0 until local.length()) {
            val item = local.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (id.isNotBlank()) byId[id] = item
        }
        if (remote != null) {
            for (index in 0 until remote.length()) {
                val item = remote.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                val existing = byId[id]
                if (existing == null ||
                    item.optLong("createdAt") > existing.optLong("createdAt")
                ) {
                    byId[id] = item
                }
            }
        }
        val capped = byId.values
            .sortedByDescending { it.optLong("createdAt") }
            .take(200)
        val result = JSONArray()
        capped.forEach { result.put(it) }
        prefs.edit().putString(KEY_SHARED, result.toString()).apply()
        return result
    }

    private fun passwordsForPush(): JSONArray {
        val local = parseArray(prefs.getString(KEY_PASSWORDS, null))
        val known = parseStringArray(prefs.getString(KEY_KNOWN_PASSWORDS, null)).toMutableSet()
        val now = System.currentTimeMillis()
        val result = JSONArray()
        val origins = mutableSetOf<String>()
        for (index in 0 until local.length()) {
            val item = local.optJSONObject(index) ?: continue
            val host = item.optString("host")
            if (host.isBlank()) continue
            val origin = host.lowercase(Locale.ROOT)
            origins.add(origin)
            val password = SecureStore.open(item.optString("secret")).orEmpty()
            if (password.isBlank()) continue
            val updated = item.optLong("updatedAt").takeIf { it > 0L }
                ?: item.optLong("time", now)
            result.put(
                JSONObject()
                    .put("id", "pw_$origin")
                    .put("origin", host)
                    .put("username", item.optString("username"))
                    .put("password", password)
                    .put("updatedAt", updated)
                    .put("deleted", false)
            )
        }
        known.filter { it.isNotBlank() && it !in origins }.take(200).forEach { origin ->
            result.put(
                JSONObject()
                    .put("id", "pw_$origin")
                    .put("origin", origin)
                    .put("username", "")
                    .put("password", "")
                    .put("updatedAt", now)
                    .put("deleted", true)
            )
        }
        prefs.edit()
            .putString(KEY_KNOWN_PASSWORDS, JSONArray(origins.toList()).toString())
            .apply()
        return result
    }

    // ----------------------------------------------------------- merging pull

    private fun mergeRemote(remote: JSONObject): List<ReceivedTab> {
        // The recovery wrapper is ciphertext under a code only the user holds, so keeping the
        // account's copy lets a new device offer "unlock with recovery code" before it has
        // ever seen the passphrase.
        val recoveryWrap = remote.optString("recoveryWrap")
        if (recoveryWrap.isNotBlank() &&
            prefs.getString(KEY_RECOVERY, "").orEmpty().isBlank()
        ) {
            prefs.edit().putString(KEY_RECOVERY, recoveryWrap).apply()
        }
        if (categoryEnabled(CAT_BOOKMARKS)) mergeBookmarks(remote.optJSONArray("bookmarks"))
        if (categoryEnabled(CAT_HISTORY)) mergeHistory(remote.optJSONArray("history"))
        mergeDevices(remote.optJSONObject("devices"))
        val received = mergeSharedTabs(remote.optJSONArray("sharedTabs"))
        if (categoryEnabled(CAT_SETTINGS)) mergeSettings(remote.optJSONObject("settings"))
        if (categoryEnabled(CAT_PASSWORDS)) mergeVault(remote.opt("encryptedVault"))
        prefs.edit().putString(KEY_REMOTE_SNAPSHOT, remote.toString()).apply()
        return received
    }

    private fun mergeBookmarks(remote: JSONArray?) {
        if (remote == null) return
        val local = readBookmarks()
        // The merge runs in the Rust core; the Kotlin implementation below stays as the
        // fallback for builds where libuniqcore is unavailable.
        val rustMerged = RustCore.mergeBookmarks(local.toString(), remote.toString())
        if (rustMerged != null) {
            val array = parseArray(rustMerged)
            val entries = mutableListOf<BookmarkStore.SavedPageEntry>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                val time = item.optLong("time")
                entries.add(
                    BookmarkStore.SavedPageEntry(
                        id = item.optString("id").ifBlank { "bm_" + url.hashCode().toString(16) },
                        title = item.optString("title"),
                        url = url,
                        time = time,
                        updatedAt = item.optLong("updatedAt").takeIf { it > 0L } ?: time,
                        deleted = item.optBoolean("deleted"),
                        kind = BookmarkStore.Kind.BOOKMARK,
                        position = index
                    )
                )
            }
            bookmarkStore.replace(BookmarkStore.Kind.BOOKMARK, entries)
            return
        }
        val byId = LinkedHashMap<String, JSONObject>()
        for (index in 0 until local.length()) {
            val item = local.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (id.isNotBlank()) byId[id] = item
        }
        for (index in 0 until remote.length()) {
            val item = remote.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            val existing = byId[id]
            if (existing == null ||
                item.optLong("updatedAt") > existing.optLong("updatedAt")
            ) {
                byId[id] = item
            }
        }
        val entries = mutableListOf<BookmarkStore.SavedPageEntry>()
        byId.values.forEachIndexed { index, item ->
            val url = item.optString("url")
            if (url.isBlank()) return@forEachIndexed
            val time = item.optLong("time")
            entries.add(
                BookmarkStore.SavedPageEntry(
                    id = item.optString("id").ifBlank { "bm_" + url.hashCode().toString(16) },
                    title = item.optString("title"),
                    url = url,
                    time = time,
                    updatedAt = item.optLong("updatedAt").takeIf { it > 0L } ?: time,
                    deleted = item.optBoolean("deleted"),
                    kind = BookmarkStore.Kind.BOOKMARK,
                    position = index
                )
            )
        }
        bookmarkStore.replace(BookmarkStore.Kind.BOOKMARK, entries)
    }

    private fun mergeHistory(remote: JSONArray?) {
        if (remote == null) return
        // Visits recorded before the reader last cleared history must not be merged
        // back from the gist, or clearing history only lasted until the next pull.
        val clearedAt = historyStore.clearedAt()
        // The merge runs in the Rust core; the Kotlin implementation below stays as the
        // fallback for builds where libuniqcore is unavailable.
        val localJson = JSONArray()
        historyStore.load().forEach { entry ->
            localJson.put(
                JSONObject()
                    .put("id", stableId("h", entry.url))
                    .put("url", entry.url)
                    .put("title", entry.title)
                    .put("time", entry.time)
                    .put("visits", entry.visitCount)
            )
        }
        val rustMerged = RustCore.mergeHistory(
            localJson.toString(), remote.toString(), clearedAt, HISTORY_LIMIT
        )
        if (rustMerged != null) {
            val array = parseArray(rustMerged)
            val entries = mutableListOf<HistoryStore.HistoryEntry>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                entries.add(
                    HistoryStore.HistoryEntry(
                        title = item.optString("title"),
                        url = url,
                        time = item.optLong("time"),
                        visitCount = item.optInt("visits", 1).coerceAtLeast(1)
                    )
                )
            }
            historyStore.replace(entries)
            return
        }
        val byId = HashMap<String, JSONObject>()
        historyStore.load().forEach { entry ->
            byId[stableId("h", entry.url)] = JSONObject()
                .put("title", entry.title)
                .put("url", entry.url)
                .put("time", entry.time)
                .put("visits", entry.visitCount)
        }
        for (index in 0 until remote.length()) {
            val item = remote.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isBlank()) continue
            val id = item.optString("id").ifBlank { stableId("h", url) }
            val visitedAt = item.optLong("visitedAt")
            if (visitedAt <= clearedAt) continue
            val existing = byId[id]
            val existingTime = existing?.optLong("time") ?: 0L
            if (existing == null || visitedAt > existingTime) {
                byId[id] = JSONObject()
                    .put("title", item.optString("title"))
                    .put("url", url)
                    .put("time", visitedAt)
                    .put(
                        "visits",
                        maxOf(existing?.optInt("visits") ?: 1, item.optInt("visitCount", 1))
                    )
            }
        }
        val capped = byId.values.sortedByDescending { it.optLong("time") }.take(HISTORY_LIMIT)
        historyStore.replace(capped.map { entry ->
            HistoryStore.HistoryEntry(
                title = entry.optString("title"),
                url = entry.optString("url"),
                time = entry.optLong("time"),
                visitCount = entry.optInt("visits", 1).coerceAtLeast(1)
            )
        })
    }

    private fun mergeDevices(remote: JSONObject?) {
        if (remote == null) return
        val own = deviceId()
        val snapshot = pruneDevices(parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: JSONObject())
        var revoked = false
        val keys = remote.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = remote.optJSONObject(id) ?: continue
            if (id == own) {
                val removedAt = entry.optLong("removedAt")
                // Ignore the tombstone this device wrote itself before signing back in.
                if (removedAt > 0L && removedAt >= prefs.getLong(KEY_SIGNED_IN_AT, 0L)) {
                    revoked = true
                }
                continue
            }
            val existing = snapshot.optJSONObject(id)
            if (existing == null || deviceVersion(entry) >= deviceVersion(existing)) {
                snapshot.put(id, entry)
            }
        }
        prefs.edit().putString(KEY_REMOTE_DEVICES, snapshot.toString()).apply()
        if (revoked) {
            clearLocalAccount()
            main.post { listener.onDeviceRevoked() }
        }
    }

    private fun deviceVersion(item: JSONObject): Long =
        maxOf(item.optLong("lastActiveAt"), item.optLong("removedAt"))

    private fun mergeSharedTabs(remote: JSONArray?): List<ReceivedTab> {
        val merged = mergedSharedTabs(remote)
        val opened = parseStringArray(prefs.getString(KEY_OPENED_SHARES, null)).toMutableSet()
        val received = mutableListOf<ReceivedTab>()
        val devices = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null))
        for (index in 0 until merged.length()) {
            val item = merged.optJSONObject(index) ?: continue
            val id = item.optString("id")
            val target = item.optString("targetDeviceId")
            val from = item.optString("fromDevice")
            val url = item.optString("url")
            if (id.isBlank() || url.isBlank()) continue
            if (target != deviceId() || from == deviceId()) continue
            if (!opened.add(id)) continue
            val fromName = devices?.optJSONObject(from)?.optString("deviceName")
                ?.takeIf { it.isNotBlank() } ?: "another device"
            val title = item.optString("title").ifBlank { url }
            received.add(ReceivedTab(url, title, fromName))
        }
        val capped = opened.toList().takeLast(500)
        prefs.edit()
            .putString(KEY_OPENED_SHARES, JSONArray(capped).toString())
            .apply()
        return received
    }

    private fun mergeSettings(remote: JSONObject?) {
        if (remote == null) return
        val remoteAt = remote.optLong("updatedAt", 0L)
        val localAt = prefs.getLong(KEY_SETTINGS_AT, 0L)
        if (remoteAt <= localAt) return
        val editor = prefs.edit()
        when (remote.optString("theme")) {
            "dark" -> editor.putInt(KEY_THEME, 2)
            "light" -> editor.putInt(KEY_THEME, 1)
            "system" -> editor.putInt(KEY_THEME, 0)
        }
        remote.optString("searchEngine").takeIf { it.isNotBlank() }?.let {
            editor.putString(KEY_SEARCH_ENGINE, it)
        }
        if (remote.has("adBlockEnabled")) {
            editor.putBoolean(KEY_ADBLOCK, remote.optBoolean("adBlockEnabled", true))
        }
        remote.optString("homepage").takeIf { it.isNotBlank() }?.let {
            editor.putString(KEY_HOMEPAGE, it)
        }
        remote.optJSONObject("customFlags")?.let {
            editor.putString(KEY_FLAGS, it.toString())
        }
        editor.putLong(KEY_SETTINGS_AT, remoteAt).apply()
    }

    private fun mergeVault(value: Any?) {
        val blob = when (value) {
            is String -> value
            is JSONObject -> value.optString("data")
            else -> ""
        }
        if (blob.isBlank()) return
        prefs.edit().putString(KEY_VAULT, blob).apply()
        val passphrase = syncPassphrase() ?: return
        val plain = SyncCrypto.decrypt(blob, passphrase) ?: return
        val vault = try {
            JSONObject(plain)
        } catch (_: Throwable) {
            return
        }
        mergeLocalPasswords(vault.optJSONArray("passwords"))
        vault.optJSONArray("autofill")?.let {
            prefs.edit().putString(KEY_AUTOFILL, it.toString()).apply()
        }
    }

    private fun mergeLocalPasswords(remote: JSONArray?) {
        if (remote == null) return
        val local = parseArray(prefs.getString(KEY_PASSWORDS, null))
        val result = LinkedHashMap<String, JSONObject>()
        for (index in 0 until local.length()) {
            val item = local.optJSONObject(index) ?: continue
            val host = item.optString("host")
            if (host.isBlank()) continue
            result[host.lowercase(Locale.ROOT)] = item
        }
        val known = mutableSetOf<String>()
        for (index in 0 until remote.length()) {
            val item = remote.optJSONObject(index) ?: continue
            val rawOrigin = item.optString("origin")
            val origin = rawOrigin.lowercase(Locale.ROOT)
            if (origin.isBlank()) continue
            known.add(origin)
            val updated = item.optLong("updatedAt")
            val existing = result[origin]
            val existingUpdated = existing?.let {
                it.optLong("updatedAt").takeIf { value -> value > 0L }
                    ?: it.optLong("time")
            } ?: 0L
            if (item.optBoolean("deleted")) {
                if (existing == null || updated >= existingUpdated) result.remove(origin)
            } else if (existing == null || updated > existingUpdated) {
                val secret = SecureStore.seal(item.optString("password"))
                if (secret.isNotBlank()) {
                    result[origin] = JSONObject()
                        .put("host", rawOrigin)
                        .put("username", item.optString("username"))
                        .put("secret", secret)
                        .put("time", updated)
                        .put("updatedAt", updated)
                }
            }
        }
        val array = JSONArray()
        result.values.forEach { array.put(it) }
        prefs.edit().putString(KEY_PASSWORDS, array.toString()).apply()
        prefs.edit()
            .putString(
                KEY_KNOWN_PASSWORDS,
                JSONArray((known + result.keys).toList()).toString()
            )
            .apply()
    }

    // --------------------------------------------------------------- devices

    fun otherDevices(): List<RemoteDevice> {
        val devices = pruneDevices(parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: return emptyList())
        val own = deviceId()
        val result = mutableListOf<RemoteDevice>()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id == own) continue
            val item = devices.optJSONObject(id) ?: continue
            if (item.optLong("removedAt") > 0L) continue
            result.add(
                RemoteDevice(
                    id = id,
                    name = item.optString("deviceName").ifBlank { "A synced device" },
                    platform = item.optString("platform"),
                    lastActiveAt = item.optLong("lastActiveAt"),
                    tabs = tabsOf(id)
                )
            )
        }
        return result.sortedByDescending { it.lastActiveAt }
    }

    fun currentDevice(): RemoteDevice {
        val item = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null))
            ?.optJSONObject(deviceId())
        return RemoteDevice(
            id = deviceId(),
            name = item?.optString("deviceName").orEmpty().ifBlank { deviceName() },
            platform = item?.optString("platform").orEmpty().ifBlank { platformName() },
            lastActiveAt = item?.optLong("lastActiveAt") ?: 0L,
            tabs = tabsOf(deviceId()),
            isCurrent = true
        )
    }

    // Removing a device stores a tombstone instead of dropping the key, so every other
    // device learns the entry is gone; the removed device signs itself out on its next pull.
    fun removeDevice(id: String) {
        if (id.isBlank() || id == deviceId() || !isSignedIn()) return
        markDeviceRemoved(id)
        // Tabs addressed to or from that device can never be delivered now.
        prefs.edit()
            .putString(
                KEY_SHARED,
                dropSharesFor(parseArray(prefs.getString(KEY_SHARED, null)), id).toString()
            )
            .apply()
        pushInternal(force = true)
        publish()
    }

    private fun markDeviceRemoved(id: String) {
        val snapshot = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: JSONObject()
        val now = System.currentTimeMillis()
        val entry = snapshot.optJSONObject(id) ?: JSONObject()
        entry.put("removedAt", now)
        entry.put("lastActiveAt", now)
        entry.remove("openTabs")
        if (entry.optString("deviceName").isBlank()) entry.put("deviceName", deviceName())
        if (entry.optString("platform").isBlank()) entry.put("platform", platformName())
        snapshot.put(id, entry)
        prefs.edit().putString(KEY_REMOTE_DEVICES, snapshot.toString()).apply()
    }

    private fun forgetOwnRemoval() {
        val snapshot = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: return
        val own = snapshot.optJSONObject(deviceId()) ?: return
        if (own.optLong("removedAt") <= 0L) return
        snapshot.remove(deviceId())
        prefs.edit().putString(KEY_REMOTE_DEVICES, snapshot.toString()).apply()
    }

    private fun dropSharesFor(array: JSONArray, id: String): JSONArray {
        val result = JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optString("targetDeviceId") == id) continue
            if (item.optString("fromDevice") == id) continue
            result.put(item)
        }
        return result
    }

    private fun tabsOf(deviceId: String): List<RemoteTab> {
        val tabs = mutableListOf<RemoteTab>()
        val openTabs = parseObject(prefs.getString(KEY_REMOTE_DEVICE_TABS, null))
            ?.optJSONArray(deviceId) ?: return tabs
        for (index in 0 until openTabs.length()) {
            val tab = openTabs.optJSONObject(index) ?: continue
            val url = tab.optString("url")
            if (url.isBlank()) continue
            tabs.add(RemoteTab(tab.optString("title"), url))
        }
        return tabs
    }

    fun sendTab(url: String, title: String, targetDeviceId: String) {
        if (!isSignedIn() || url.isBlank() || targetDeviceId.isBlank()) return
        val entry = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("fromDevice", deviceId())
            .put("targetDeviceId", targetDeviceId)
            .put("url", url)
            .put("title", title)
            .put("createdAt", System.currentTimeMillis())
        val array = parseArray(prefs.getString(KEY_SHARED, null))
        array.put(entry)
        prefs.edit().putString(KEY_SHARED, array.toString()).apply()
        schedulePush()
    }

    // --------------------------------------------------------------- helpers

    private fun openTabsJson(): JSONArray {
        val result = JSONArray()
        val saved = parseArray(prefs.getString(KEY_TABS, null))
        for (index in 0 until saved.length()) {
            val item = saved.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            result.put(
                JSONObject()
                    .put("id", stableId("tab", url + index))
                    .put("title", item.optString("title").ifBlank { url })
                    .put("url", url)
                    .put("favicon", "")
            )
        }
        return result
    }

    private fun deviceName(): String = try {
        (Build.MODEL ?: "").ifBlank { "Android device" }
    } catch (_: Throwable) {
        "Android device"
    }

    private fun platformName(): String = "Android " + (Build.VERSION.RELEASE ?: "")

    private fun parseArray(raw: String?): JSONArray {
        if (raw.isNullOrBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    private fun parseObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return try {
            JSONObject(raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseStringArray(raw: String?): List<String> {
        val array = parseArray(raw)
        val result = mutableListOf<String>()
        for (index in 0 until array.length()) {
            val value = array.optString(index)
            if (value.isNotBlank()) result.add(value)
        }
        return result
    }

    private fun stableId(prefix: String, value: String): String {
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-1")
                .digest(value.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder()
            digest.take(8).forEach { byte ->
                hex.append(String.format(Locale.US, "%02x", byte))
            }
            prefix + "_" + hex
        } catch (_: Throwable) {
            prefix + "_" + value.hashCode().toString()
        }
    }

    private fun categoryKey(name: String): String = "sync_cat_$name"

    companion object {
        const val CAT_BOOKMARKS = "bookmarks"
        const val CAT_HISTORY = "history"
        const val CAT_TABS = "tabs"
        const val CAT_PASSWORDS = "passwords"
        const val CAT_SETTINGS = "settings"

        // v2 sync files in the one private gist. Every collection is SyncCrypto
        // ciphertext; only the manifest is plaintext, and it holds no browsing data.
        const val V2_MANIFEST_FILE = "uniq-sync-manifest.json"
        const val V2_BOOKMARKS_FILE = "bookmarks.enc"
        const val V2_HISTORY_FILE = "history.enc"
        const val V2_TABS_FILE = "tabs.enc"
        const val V2_SETTINGS_FILE = "settings.enc"
        const val V2_PASSWORDS_FILE = "passwords.enc"
        val V2_COLLECTION_FILES = listOf(
            V2_BOOKMARKS_FILE, V2_HISTORY_FILE, V2_TABS_FILE,
            V2_SETTINGS_FILE, V2_PASSWORDS_FILE
        )

        private const val POLL_MS = 45_000L
        private const val PUSH_DELAY_MS = 3_000L
        private const val HISTORY_LIMIT = 1_000
        private const val OAUTH_TIMEOUT_MS = 10L * 60L * 1000L

        private const val PLAIN_PREFIX = "plain:"
        private const val KEY_OAUTH_STATE = "sync_oauth_state"
        private const val KEY_OAUTH_VERIFIER = "sync_oauth_verifier"
        private const val KEY_OAUTH_STARTED_AT = "sync_oauth_started_at"
        private const val KEY_TOKEN = "sync_token"
        private const val KEY_LOGIN = "sync_login"
        private const val KEY_NAME = "sync_name"
        private const val KEY_AVATAR = "sync_avatar"
        private const val KEY_GIST = "sync_gist_id"
        private const val KEY_GIST_URL = "sync_gist_url"
        private const val KEY_LAST_SYNCED = "sync_last_at"
        private const val KEY_SETTINGS_AT = "sync_settings_at"
        private const val KEY_DEVICE_ID = "sync_device_id"
        private const val KEY_RECOVERY = "sync_recovery_wrap"
        private const val KEY_LAST_PUSH_AT = "sync_last_push_at"
        private const val KEY_PAYLOAD_BYTES = "sync_payload_bytes"
        private const val KEY_REMOTE_BYTES = "sync_remote_bytes"
        private const val RECOVERY_CHARS = 25
        private const val KEY_SIGNED_IN_AT = "sync_signed_in_at"
        private const val STALE_DEVICE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val REMOVED_DEVICE_MS = 90L * 24L * 60L * 60L * 1000L
        private const val KEY_REMOTE_DEVICES = "sync_remote_devices"
        private const val KEY_SHARED = "sync_shared_tabs"
        private const val KEY_OPENED_SHARES = "sync_opened_shares"
        private const val KEY_VAULT = "sync_vault"
        private const val KEY_KNOWN_PASSWORDS = "sync_known_passwords"
        private const val KEY_AUTOFILL = "autofill"
        private const val KEY_REMOTE_SNAPSHOT = "sync_snapshot"
        private const val KEY_SYNC_ALL = "sync_all"
        private const val KEY_HOMEPAGE = "sync_homepage"
        private const val KEY_FLAGS = "sync_flags"

        private const val KEY_V2_MIGRATED = "sync_v2_migrated"
        private const val KEY_V2_FILES = "sync_v2_files"
        private const val KEY_V2_MANIFEST = "sync_v2_manifest"
        private const val KEY_V2_REMOTE = "sync_v2_remote_seen"
        private const val KEY_PASSPHRASE_SEALED = "sync_passphrase_sealed"
        private const val KEY_REMOTE_DEVICE_TABS = "sync_remote_device_tabs"

        private const val KEY_PASSWORDS = "saved_passwords"
        private const val KEY_TABS = "open_tabs"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_ADBLOCK = "adblock_enabled"
    }
}

/** Thrown when an encrypted sync file cannot be opened with the current passphrase. */
private class WrongPassphraseException : Exception("Wrong sync passphrase")
