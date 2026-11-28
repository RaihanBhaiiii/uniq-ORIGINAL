package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import com.uniqbrowser.SecureStore
import org.json.JSONArray
import org.json.JSONObject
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
    val tabs: List<RemoteTab>
)

data class ReceivedTab(val url: String, val title: String, val from: String)

// Drives GitHub sync for the active profile: device flow sign-in, the private gist,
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
    }

    @Volatile
    private var busy = false

    @Volatile
    private var errorText = ""

    private var started = false

    @Volatile
    private var deviceFlowCancelled = false

    // Every sign-in attempt gets a generation number; a newer attempt (or a cancel)
    // makes older polling threads stop touching the account.
    @Volatile
    private var flowGeneration = 0

    @Volatile
    private var pollingActive = false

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
        resumePendingSignIn()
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
        prefs.edit().putBoolean(categoryKey(CAT_PASSWORDS), true).apply()
        publish()
        schedulePush()
        callback(null)
    }

    fun markSettingsChanged() {
        prefs.edit().putLong(KEY_SETTINGS_AT, System.currentTimeMillis()).apply()
        schedulePush()
    }

    // ------------------------------------------------------------- device flow

    fun startDeviceFlow(
        onCode: (DeviceCode) -> Unit,
        onError: (String) -> Unit,
        onDone: () -> Unit
    ) {
        flowGeneration += 1
        val generation = flowGeneration
        deviceFlowCancelled = false
        thread(name = "uniq-device-flow") {
            val code = try {
                GitHubClient.requestDeviceCode()
            } catch (t: Throwable) {
                val message = describe(t)
                main.post { onError(message) }
                return@thread
            }
            savePendingFlow(code)
            main.post { onCode(code) }
            pollForToken(code, generation, onError, onDone)
        }
    }

    // Signing in has to survive the user leaving Uniq to approve the code on GitHub (or
    // Android reclaiming the process): the pending device code is remembered and polling
    // picks it up again on the next start.
    fun resumePendingSignIn() {
        if (isSignedIn()) {
            clearPendingFlow()
            return
        }
        if (pollingActive) return
        val code = loadPendingFlow() ?: return
        flowGeneration += 1
        val generation = flowGeneration
        deviceFlowCancelled = false
        thread(name = "uniq-device-flow-resume") {
            pollForToken(code, generation, {}, {})
        }
    }

    private fun pollForToken(
        code: DeviceCode,
        generation: Int,
        onError: (String) -> Unit,
        onDone: () -> Unit
    ) {
        pollingActive = true
        try {
            var interval = code.interval.coerceAtLeast(5).toLong()
            val startedAt = System.currentTimeMillis()
            while (generation == flowGeneration && !deviceFlowCancelled &&
                System.currentTimeMillis() - startedAt < code.expiresIn * 1000L
            ) {
                try {
                    Thread.sleep(interval * 1000L)
                } catch (_: InterruptedException) {
                    return
                }
                if (generation != flowGeneration || deviceFlowCancelled) return
                val result = try {
                    GitHubClient.pollDeviceToken(code.deviceCode)
                } catch (t: Throwable) {
                    val message = describe(t)
                    main.post { onError(message) }
                    return
                }
                val granted = result.token
                if (!granted.isNullOrBlank()) {
                    clearPendingFlow()
                    val failure = finishSignIn(granted)
                    main.post { if (failure == null) onDone() else onError(failure) }
                    return
                }
                when (result.error) {
                    "authorization_pending" -> Unit
                    "slow_down" -> interval += 5
                    "expired_token" -> {
                        clearPendingFlow()
                        main.post { onError("That code expired. Start again for a new one.") }
                        return
                    }
                    "access_denied" -> {
                        clearPendingFlow()
                        main.post { onError("Sign-in was cancelled on GitHub.") }
                        return
                    }
                    else -> {
                        main.post {
                            onError("GitHub said: " + (result.error ?: "unknown error"))
                        }
                        return
                    }
                }
            }
            if (generation == flowGeneration && !deviceFlowCancelled) {
                clearPendingFlow()
                main.post { onError("That code expired. Start again for a new one.") }
            }
        } finally {
            if (generation == flowGeneration) pollingActive = false
        }
    }

    fun cancelDeviceFlow() {
        deviceFlowCancelled = true
        clearPendingFlow()
    }

    private fun savePendingFlow(code: DeviceCode) {
        val payload = JSONObject()
            .put("device_code", code.deviceCode)
            .put("interval", code.interval)
            .put("expires_at", System.currentTimeMillis() + code.expiresIn * 1000L)
        prefs.edit().putString(KEY_PENDING_FLOW, payload.toString()).apply()
    }

    private fun loadPendingFlow(): DeviceCode? {
        val raw = prefs.getString(KEY_PENDING_FLOW, null) ?: return null
        return try {
            val json = JSONObject(raw)
            val device = json.optString("device_code")
            if (device.isBlank()) return null
            val expiresAt = json.optLong("expires_at")
            if (expiresAt in 1..System.currentTimeMillis()) {
                clearPendingFlow()
                return null
            }
            DeviceCode(
                deviceCode = device,
                userCode = "",
                verificationUri = "https://github.com/login/device",
                expiresIn = 900,
                interval = json.optInt("interval", 5)
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun clearPendingFlow() {
        prefs.edit().remove(KEY_PENDING_FLOW).apply()
    }

    fun signOut() {
        cancelDeviceFlow()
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
                .apply()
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
                prefs.edit().putLong(KEY_LAST_SYNCED, System.currentTimeMillis()).apply()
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
                val payload = buildPayload()
                GitHubClient.updateGist(token, gistId, payload.toString())
                lastPushedAt = System.currentTimeMillis()
                prefs.edit().putLong(KEY_LAST_SYNCED, lastPushedAt).apply()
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
        val merged = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: JSONObject()
        merged.put(
            deviceId(),
            JSONObject()
                .put("deviceName", deviceName())
                .put("platform", platformName())
                .put("lastActiveAt", System.currentTimeMillis())
                .put("openTabs", openTabsJson())
        )
        return merged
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
        val snapshot = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: JSONObject()
        val keys = remote.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id == own) continue
            val entry = remote.optJSONObject(id) ?: continue
            val existing = snapshot.optJSONObject(id)
            if (existing == null ||
                entry.optLong("lastActiveAt") >= existing.optLong("lastActiveAt")
            ) {
                snapshot.put(id, entry)
            }
        }
        prefs.edit().putString(KEY_REMOTE_DEVICES, snapshot.toString()).apply()
    }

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
        val devices = parseObject(prefs.getString(KEY_REMOTE_DEVICES, null)) ?: return emptyList()
        val own = deviceId()
        val result = mutableListOf<RemoteDevice>()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id == own) continue
            val item = devices.optJSONObject(id) ?: continue
            val tabs = mutableListOf<RemoteTab>()
            val openTabs = item.optJSONArray("openTabs")
            if (openTabs != null) {
                for (index in 0 until openTabs.length()) {
                    val tab = openTabs.optJSONObject(index) ?: continue
                    val url = tab.optString("url")
                    if (url.isBlank()) continue
                    tabs.add(RemoteTab(tab.optString("title"), url))
                }
            }
            result.add(
                RemoteDevice(
                    id = id,
                    name = item.optString("deviceName").ifBlank { "A synced device" },
                    platform = item.optString("platform"),
                    lastActiveAt = item.optLong("lastActiveAt"),
                    tabs = tabs
                )
            )
        }
        return result.sortedByDescending { it.lastActiveAt }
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

        private const val PLAIN_PREFIX = "plain:"
        private const val KEY_PENDING_FLOW = "sync_pending_flow"
        private const val KEY_TOKEN = "sync_token"
        private const val KEY_LOGIN = "sync_login"
        private const val KEY_NAME = "sync_name"
        private const val KEY_AVATAR = "sync_avatar"
        private const val KEY_GIST = "sync_gist_id"
        private const val KEY_GIST_URL = "sync_gist_url"
        private const val KEY_LAST_SYNCED = "sync_last_at"
        private const val KEY_SETTINGS_AT = "sync_settings_at"
        private const val KEY_DEVICE_ID = "sync_device_id"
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
