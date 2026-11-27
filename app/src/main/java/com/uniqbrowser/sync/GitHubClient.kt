package com.uniqbrowser.sync

import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

// All GitHub traffic runs here, in the app process, so the WebView's CORS rules never apply.
// Only public OAuth client identifiers are used: there is no client secret.

data class DeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresIn: Int,
    val interval: Int
)

data class DeviceTokenResult(val token: String?, val error: String?)

data class GitHubUser(val login: String, val name: String, val avatarUrl: String)

data class GistRef(val id: String, val htmlUrl: String)

data class GistPayload(val ref: GistRef, val content: String)

class SyncHttpException(
    val status: Int,
    val body: String
) : Exception("GitHub HTTP $status")

object GitHubClient {
    const val CLIENT_ID = "Ov23li6Z4OndP3Z85mEW"
    const val SCOPE = "gist"
    const val SYNC_FILE = "browser-sync-v1.json"

    private const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    private const val TOKEN_URL = "https://github.com/login/oauth/access_token"
    private const val API = "https://api.github.com"

    fun requestDeviceCode(): DeviceCode {
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("scope", SCOPE)
        val response = JSONObject(request(DEVICE_CODE_URL, "POST", null, body))
        return DeviceCode(
            deviceCode = response.getString("device_code"),
            userCode = response.getString("user_code"),
            verificationUri = response.optString("verification_uri").takeIf { it.isNotBlank() }
                ?: "https://github.com/login/device",
            expiresIn = response.optInt("expires_in", 900),
            interval = response.optInt("interval", 5)
        )
    }

    // GitHub answers 200 with an "error" field while the user has not approved yet.
    fun pollDeviceToken(deviceCode: String): DeviceTokenResult {
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("device_code", deviceCode)
            .put("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
        val response = JSONObject(request(TOKEN_URL, "POST", null, body))
        val token = response.optString("access_token").takeIf { it.isNotBlank() && it != "null" }
        val error = response.optString("error").takeIf { it.isNotBlank() && it != "null" }
        return DeviceTokenResult(token, error)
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

    fun findSyncGist(token: String): GistRef? {
        val array = org.json.JSONArray(request("$API/gists?per_page=100", "GET", token, null))
        for (index in 0 until array.length()) {
            val gist = array.optJSONObject(index) ?: continue
            val files = gist.optJSONObject("files") ?: continue
            if (files.has(SYNC_FILE)) {
                return GistRef(
                    id = gist.optString("id"),
                    htmlUrl = gist.optString("html_url")
                )
            }
        }
        return null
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
