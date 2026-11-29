package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.Base64
import com.uniqbrowser.SecureStore
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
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
        if (name == CAT_PASSWORDS && enabled && vaultPassphrase == null) return false
        prefs.edit().putBoolean(categoryKey(name), enabled).apply()
        publish()
        if (enabled) {
            pullNow()
            schedulePush()
        }
        return true
    }

    fun hasVaultPassphrase(): Boolean = vaultPassphrase != null

    fun hasRemoteVault(): Boolean = prefs.getString(KEY_VAULT, "").orEmpty().isNotBlank()

    fun lockVault() {
        vaultPassphrase = null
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
        val passphrase = vaultPassphrase ?: return ""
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
        }
        if (wrapped.isBlank()) return false
        val passphrase = SyncCrypto.decrypt(wrapped, normalizeRecoveryCode(code)) ?: return false
        vaultPassphrase = passphrase
        prefs.edit()
            .putString(KEY_RECOVERY, wrapped)
            .putBoolean(categoryKey(CAT_PASSWORDS), true)
            .apply()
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

    // A wrong passphrase is detected by trying to decrypt the vault already on the account.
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
        vaultPassphrase = passphrase
        // A recovery code wraps the passphrase it was made for, so a new passphrase makes the
        // old code useless. Drop it rather than leave a wrapper that cannot be opened.
        prefs.edit()
            .putBoolean(categoryKey(CAT_PASSWORDS), true)
            .remove(KEY_RECOVERY)
            .apply()
        publish()
        schedulePush()
        callback(null)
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
            val payload = buildPayload().toString()
            thread(name = "uniq-sync-signout") {
                try {
                    GitHubClient.updateGist(token, gistId, payload)
                } catch (_: Throwable) {
                }
            }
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
                val payload = GitHubClient.getGist(token, gist.id)
                if (payload.content.isNotBlank()) mergeRemote(JSONObject(payload.content))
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
        val found = GitHubClient.findSyncGist(token)
        if (found != null) return found
        return GitHubClient.createGist(token, buildPayload().toString())
    }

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
                val gist = GitHubClient.getGist(token, gistId)
                val remote = if (gist.content.isBlank()) JSONObject() else JSONObject(gist.content)
                val received = mergeRemote(remote)
                prefs.edit()
                    .putLong(KEY_LAST_SYNCED, System.currentTimeMillis())
                    .putInt(KEY_REMOTE_BYTES, gist.content.toByteArray(Charsets.UTF_8).size)
                    .apply()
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
                errorText = describe(t)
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
        busy = true
        errorText = ""
        publish()
        thread(name = "uniq-sync-push") {
            try {
                val payload = buildPayload().toString()
                GitHubClient.updateGist(token, gistId, payload)
                lastPushedAt = System.currentTimeMillis()
                prefs.edit()
                    .putLong(KEY_LAST_SYNCED, lastPushedAt)
                    .putLong(KEY_LAST_PUSH_AT, lastPushedAt)
                    .putInt(KEY_PAYLOAD_BYTES, payload.toByteArray(Charsets.UTF_8).size)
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

    private fun buildPayload(): JSONObject {
        val remote = parseObject(prefs.getString(KEY_REMOTE_SNAPSHOT, null))
        val payload = JSONObject()
        payload.put(
            "meta",
            JSONObject()
                .put("schemaVersion", 1)
                .put("lastSyncedAt", isoNow())
                .put("deviceId", deviceId())
        )
        payload.put(
            "bookmarks",
            if (categoryEnabled(CAT_BOOKMARKS)) readBookmarks()
            else remote?.optJSONArray("bookmarks") ?: JSONArray()
        )
        payload.put(
            "history",
            if (categoryEnabled(CAT_HISTORY)) localHistoryArray()
            else remote?.optJSONArray("history") ?: JSONArray()
        )
        payload.put("devices", buildDevices())
        payload.put(
            "sharedTabs",
            if (categoryEnabled(CAT_TABS)) mergedSharedTabs(remote?.optJSONArray("sharedTabs"))
            else remote?.optJSONArray("sharedTabs") ?: JSONArray()
        )
        payload.put(
            "settings",
            if (categoryEnabled(CAT_SETTINGS)) localSettings()
            else remote?.optJSONObject("settings") ?: JSONObject()
        )
        payload.put("encryptedVault", vaultForPush(remote))
        // The passphrase wrapped under the account's recovery code, so a device that still has
        // the code can unlock the vault without ever knowing the passphrase.
        payload.put("recoveryWrap", prefs.getString(KEY_RECOVERY, "").orEmpty())
        return payload
    }

    private fun vaultForPush(remote: JSONObject?): Any {
        val existing = remote?.opt("encryptedVault") ?: ""
        if (!categoryEnabled(CAT_PASSWORDS)) return existing
        val passphrase = vaultPassphrase ?: return existing
        val vault = JSONObject()
            .put("passwords", passwordsForPush())
            .put("autofill", parseArray(prefs.getString(KEY_AUTOFILL, null)))
        return SyncCrypto.encrypt(vault.toString(), passphrase) ?: existing
    }

    private fun readBookmarks(): JSONArray {
        val array = parseArray(prefs.getString(KEY_BOOKMARKS, null))
        var changed = false
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optString("id").isBlank()) {
                item.put("id", stableId("bm", item.optString("url") + index))
                changed = true
            }
            if (item.optLong("updatedAt") <= 0L) {
                item.put("updatedAt", item.optLong("time", System.currentTimeMillis()))
                changed = true
            }
            if (!item.has("deleted")) item.put("deleted", false)
            if (!item.has("parentId")) item.put("parentId", "")
            if (!item.has("isFolder")) item.put("isFolder", false)
        }
        if (changed) prefs.edit().putString(KEY_BOOKMARKS, array.toString()).apply()
        return array
    }

    private fun localHistoryArray(): JSONArray {
        val result = JSONArray()
        val local = parseArray(prefs.getString(KEY_HISTORY, null))
        for (index in 0 until local.length()) {
            val item = local.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isBlank()) continue
            result.put(
                JSONObject()
                    .put("id", stableId("h", url))
                    .put("url", url)
                    .put("title", item.optString("title"))
                    .put("visitedAt", item.optLong("time"))
                    .put("visitCount", 1)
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

    private fun buildDevices(): JSONObject {
        val merged = pruneDevices(parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: JSONObject())
        val own = merged.optJSONObject(deviceId())
        // A tombstone for this device must survive the heartbeat, otherwise the next push
        // would resurrect a device that just signed out or was removed.
        if (own == null || own.optLong("removedAt") <= 0L) {
            merged.put(
                deviceId(),
                JSONObject()
                    .put("deviceName", deviceName())
                    .put("platform", platformName())
                    .put("lastActiveAt", System.currentTimeMillis())
                    .put("openTabs", openTabsJson())
            )
        }
        prefs.edit().putString(KEY_REMOTE_DEVICES, merged.toString()).apply()
        return merged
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
        val result = JSONArray()
        byId.values.forEach { result.put(it) }
        prefs.edit().putString(KEY_BOOKMARKS, result.toString()).apply()
    }

    private fun mergeHistory(remote: JSONArray?) {
        if (remote == null) return
        val byId = HashMap<String, JSONObject>()
        val local = parseArray(prefs.getString(KEY_HISTORY, null))
        for (index in 0 until local.length()) {
            val item = local.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isBlank()) continue
            val id = stableId("h", url)
            byId[id] = JSONObject()
                .put("title", item.optString("title"))
                .put("url", url)
                .put("time", item.optLong("time"))
                .put("visits", 1)
        }
        for (index in 0 until remote.length()) {
            val item = remote.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isBlank()) continue
            val id = item.optString("id").ifBlank { stableId("h", url) }
            val visitedAt = item.optLong("visitedAt")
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
        val result = JSONArray()
        capped.forEach { entry ->
            result.put(
                JSONObject()
                    .put("title", entry.optString("title"))
                    .put("url", entry.optString("url"))
                    .put("time", entry.optLong("time"))
            )
        }
        prefs.edit().putString(KEY_HISTORY, result.toString()).apply()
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
        val passphrase = vaultPassphrase ?: return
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
                    tabs = tabsOf(item)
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
            tabs = tabsOf(item),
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

    private fun tabsOf(item: JSONObject?): List<RemoteTab> {
        val tabs = mutableListOf<RemoteTab>()
        val openTabs = item?.optJSONArray("openTabs") ?: return tabs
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

    private fun isoNow(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }

    private fun categoryKey(name: String): String = "sync_cat_$name"

    companion object {
        const val CAT_BOOKMARKS = "bookmarks"
        const val CAT_HISTORY = "history"
        const val CAT_TABS = "tabs"
        const val CAT_PASSWORDS = "passwords"
        const val CAT_SETTINGS = "settings"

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

        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_HISTORY = "history"
        private const val KEY_PASSWORDS = "saved_passwords"
        private const val KEY_TABS = "open_tabs"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_ADBLOCK = "adblock_enabled"
    }
}
