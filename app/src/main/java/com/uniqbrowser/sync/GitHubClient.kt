package com.uniqbrowser.sync

import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

// GitHub's public authorization step uses an external browser. The client secret stays on
// the Cloudflare Worker, which exchanges the short-lived authorization code for a token.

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
    const val CALLBACK_URI = "com.uniqbrowser://oauth/callback"
    const val WORKER_URL = "https://uniq-github-oauth.tipuraihanff.workers.dev"

    private const val AUTHORIZATION_URL = "https://github.com/login/oauth/authorize"
    private const val TOKEN_EXCHANGE_URL = "$WORKER_URL/exchange"
    private const val API = "https://api.github.com"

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
