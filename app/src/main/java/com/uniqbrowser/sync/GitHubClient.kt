package com.uniqbrowser.sync

import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// GitHub's public authorization step uses an external browser. The client secret stays on
// the Cloudflare Worker, which exchanges the short-lived authorization code for a token.

data class GitHubUser(val login: String, val name: String, val avatarUrl: String)

data class GistRef(val id: String, val htmlUrl: String)

data class GistPayload(val ref: GistRef, val content: String)

// One-time code handed out for GitHub's device flow. GitHub returns the token to whoever polls
// with the device code, so no client secret and no server-side exchange are involved.
data class DeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int
)

sealed class DevicePoll {
    data class Token(val token: String) : DevicePoll()
    object Pending : DevicePoll()
    object SlowDown : DevicePoll()
}

class SyncHttpException(
    val status: Int,
    val body: String
) : Exception("GitHub HTTP $status")

object GitHubClient {
    const val CLIENT_ID = "Ov23li6Z4OndP3Z85mEW"
    const val SCOPE = "gist"
    const val SYNC_FILE = "browser-sync-v1.json"
    const val CALLBACK_URI = "com.uniqbrowser://oauth/callback"
    const val WORKER_URL = "https://uniq-github-oauth.tipuraihanff.workers.dev"

    private const val AUTHORIZATION_URL = "https://github.com/login/oauth/authorize"
    private const val TOKEN_EXCHANGE_URL = "$WORKER_URL/exchange"
    private const val API = "https://api.github.com"

    // Device flow: no client secret, so this path never touches the Worker.
    const val DEVICE_VERIFICATION_URI = "https://github.com/login/device"
    private const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    private const val DEVICE_TOKEN_URL = "https://github.com/login/oauth/access_token"

    fun authorizationUrl(state: String, codeChallenge: String): String =
        Uri.parse(AUTHORIZATION_URL).buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", CALLBACK_URI)
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("prompt", "select_account")
            .build()
            .toString()

    fun exchangeAuthorizationCode(code: String, codeVerifier: String): String {
        val body = JSONObject()
            .put("code", code)
            .put("redirect_uri", CALLBACK_URI)
            .put("code_verifier", codeVerifier)
        val responseText = try {
            request(TOKEN_EXCHANGE_URL, "POST", null, body)
        } catch (failure: SyncHttpException) {
            val workerError = try {
                JSONObject(failure.body).optString("error")
                    .takeIf { it.isNotBlank() && it != "null" }
            } catch (_: Throwable) {
                null
            }
            throw IllegalStateException(
                workerError ?: "OAuth exchange service returned HTTP ${failure.status}."
            )
        }
        val response = try {
            JSONObject(responseText)
        } catch (_: Throwable) {
            throw IllegalStateException(
                "OAuth exchange service returned an invalid response. Deploy the Worker script " +
                    "and configure GITHUB_CLIENT_SECRET."
            )
        }
        return response.optString("access_token")
            .takeIf { it.isNotBlank() && it != "null" }
            ?: throw IllegalStateException(
                response.optString("error").ifBlank { "Cloudflare did not return a GitHub token." }
            )
    }

    fun requestDeviceCode(): DeviceCode {
        val json = JSONObject(
            formPost(DEVICE_CODE_URL, mapOf("client_id" to CLIENT_ID, "scope" to SCOPE))
        )
        val deviceCode = json.optString("device_code")
        val userCode = json.optString("user_code")
        if (deviceCode.isBlank() || userCode.isBlank()) {
            val error = json.optString("error")
            throw IllegalStateException(
                if (error.isBlank()) "GitHub did not return a sign-in code." else "GitHub: $error"
            )
        }
        return DeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = json.optString("verification_uri")
                .takeIf { it.isNotBlank() } ?: DEVICE_VERIFICATION_URI,
            expiresInSeconds = json.optInt("expires_in", 900).coerceIn(60, 3600),
            intervalSeconds = json.optInt("interval", 5).coerceIn(5, 60)
        )
    }

    fun pollDeviceToken(deviceCode: String): DevicePoll {
        val json = JSONObject(
            formPost(
                DEVICE_TOKEN_URL,
                mapOf(
                    "client_id" to CLIENT_ID,
                    "device_code" to deviceCode,
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"
                )
            )
        )
        val token = json.optString("access_token")
        if (token.isNotBlank() && token != "null") return DevicePoll.Token(token)
        return when (json.optString("error")) {
            "authorization_pending", "" -> DevicePoll.Pending
            "slow_down" -> DevicePoll.SlowDown
            "access_denied" -> throw IllegalStateException("Sign-in was cancelled on GitHub.")
            "expired_token" -> throw IllegalStateException("That sign-in code expired. Start again.")
            else -> {
                val description = json.optString("error_description")
                throw IllegalStateException(description.ifBlank { "GitHub sign-in failed." })
            }
        }
    }

    fun getUser(token: String): GitHubUser {
        val json = JSONObject(request("$API/user", "GET", token, null))
        return GitHubUser(
            login = json.optString("login"),
            name = json.optString("name").takeIf { it.isNotBlank() && it != "null" }
                ?: json.optString("login"),
            avatarUrl = json.optString("avatar_url")
        )
    }

    fun findSyncGist(token: String): GistRef? = findGistWithFile(token, SYNC_FILE)

    /** The gist holding the file [filename] — v2 sync looks for the manifest, not the v1 file. */
    fun findGistWithFile(token: String, filename: String): GistRef? {
        val array = org.json.JSONArray(request("$API/gists?per_page=100", "GET", token, null))
        for (index in 0 until array.length()) {
            val gist = array.optJSONObject(index) ?: continue
            val files = gist.optJSONObject("files") ?: continue
            if (files.has(filename)) {
                return GistRef(
                    id = gist.optString("id"),
                    htmlUrl = gist.optString("html_url")
                )
            }
        }
        return null
    }

    /** All files of a gist, by name. Large files come back truncated from the API, so a
     * truncated file is re-fetched from its raw URL. */
    fun getGistFiles(token: String, id: String): Map<String, String> {
        val response = JSONObject(request("$API/gists/$id", "GET", token, null))
        val files = response.optJSONObject("files") ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = files.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val file = files.optJSONObject(name) ?: continue
            var content = file.optString("content")
            if (file.optBoolean("truncated")) {
                val rawUrl = file.optString("raw_url")
                if (rawUrl.isNotBlank()) {
                    content = try {
                        request(rawUrl, "GET", token, null)
                    } catch (_: Throwable) {
                        ""
                    }
                }
            }
            result[name] = content
        }
        return result
    }

    /** Creates a private gist with several files at once (v2 sync: manifest + encrypted files). */
    fun createGistWithFiles(token: String, files: Map<String, String>): GistRef {
        val filesJson = JSONObject()
        files.forEach { (name, content) ->
            filesJson.put(name, JSONObject().put("content", content))
        }
        val body = JSONObject()
            .put("description", "Uniq Browser sync (encrypted, v2)")
            .put("public", false)
            .put("files", filesJson)
        val response = JSONObject(request("$API/gists", "POST", token, body))
        return GistRef(response.optString("id"), response.optString("html_url"))
    }

    /**
     * Updates several gist files in one PATCH. A null value deletes that file — v2 uses
     * this to remove the legacy plaintext v1 file once its data has been re-uploaded
     * encrypted. Only the files in [files] are touched; the rest are left alone.
     */
    fun updateGistFiles(token: String, id: String, files: Map<String, String?>): GistRef {
        val filesJson = JSONObject()
        files.forEach { (name, content) ->
            filesJson.put(
                name,
                if (content == null) JSONObject.NULL
                else JSONObject().put("content", content)
            )
        }
        val body = JSONObject().put("files", filesJson)
        val response = JSONObject(request("$API/gists/$id", "PATCH", token, body))
        return GistRef(response.optString("id", id), response.optString("html_url"))
    }

    fun createGist(token: String, content: String): GistRef {
        val body = JSONObject()
            .put("description", "Uniq Browser sync (browser-sync-v1.json)")
            .put("public", false)
            .put("files", JSONObject().put(SYNC_FILE, JSONObject().put("content", content)))
        val response = JSONObject(request("$API/gists", "POST", token, body))
        return GistRef(response.optString("id"), response.optString("html_url"))
    }

    fun getGist(token: String, id: String): GistPayload {
        val response = JSONObject(request("$API/gists/$id", "GET", token, null))
        val ref = GistRef(id, response.optString("html_url"))
        val file = response.optJSONObject("files")?.optJSONObject(SYNC_FILE)
        return GistPayload(ref, file?.optString("content").orEmpty())
    }

    fun updateGist(token: String, id: String, content: String): GistRef {
        val body = JSONObject()
            .put("files", JSONObject().put(SYNC_FILE, JSONObject().put("content", content)))
        val response = JSONObject(request("$API/gists/$id", "PATCH", token, body))
        return GistRef(response.optString("id", id), response.optString("html_url"))
    }

    // GitHub's OAuth endpoints answer JSON only when asked with an Accept header and a form body.
    private fun formPost(url: String, fields: Map<String, String>): String {
        val body = fields.entries.joinToString("&") { (key, value) ->
            URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 25000
            connection.doOutput = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("User-Agent", "UniqBrowser/1.1 (Android)")
            connection.outputStream.use { output ->
                output.write(body.toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text: String = stream?.let { input ->
                BufferedReader(input.reader()).use { it.readText() }
            }.orEmpty()
            if (status !in 200..299) throw SyncHttpException(status, text)
            return text
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun request(
        url: String,
        method: String,
        token: String?,
        body: JSONObject?
    ): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15000
            connection.readTimeout = 25000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "UniqBrowser/1.1 (Android)")
            if (!token.isNullOrBlank()) {
                connection.setRequestProperty("Authorization", "token $token")
            }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { output ->
                    output.write(body.toString().toByteArray(Charsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text: String = stream?.let { input ->
                BufferedReader(input.reader()).use { it.readText() }
            }.orEmpty()
            if (status !in 200..299) throw SyncHttpException(status, text)
            return text
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
