package com.uniqbrowser.privacy

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Have I Been Pwned breach check, k-anonymity style (v1.4, workstream B).
 *
 * The password is SHA-1 hashed *on the device*; only the first 5 hex
 * characters of that hash are sent to
 * https://api.haveibeenpwned.com/range/{prefix}. The API returns every
 * suffix sharing that prefix, and the match is done locally. The full
 * password and the full hash NEVER leave the device, are never logged, and
 * are never stored. No API key is needed for the range endpoint.
 *
 * Network runs on Dispatchers.IO via [checkPassword]; callers must pass a
 * scope (never the main thread). A password is checked only when the user
 * explicitly asks (e.g. from the passwords panel) — never automatically.
 *
 * Wiring (see INTEGRATION_B.md): call [checkPassword] from the passwords
 * panel (showPasswordsPanel, line 8938) per saved login on user request,
 * and show the outcome with [buildResultPanel].
 */
object BreachCheck {

    private const val API_BASE = "https://api.haveibeenpwned.com/range/"
    private const val PREFIX_LENGTH = 5
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    sealed class Result {
        /** Password was found in [breachCount] breaches. */
        data class Breached(val breachCount: Int) : Result()

        /** Password was not found in any known breach. */
        object NotFound : Result()

        /** The check could not run (offline, API error, …). */
        data class Error(val reason: String) : Result()
    }

    /**
     * SHA-1 hex (uppercase) of [password], computed locally. Exposed for
     * tests only — callers should use [checkPassword], which never exposes
     * the hash outside this object.
     */
    fun sha1Hex(password: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val bytes = digest.digest(password.toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            bytes.forEach { b -> append(String.format("%02X", b)) }
        }
    }

    /**
     * Checks [password] against HIBP. Only the first 5 hex chars of the
     * local SHA-1 are transmitted. The callback fires on the main thread.
     * [password] is not retained after the call returns.
     */
    @JvmStatic
    fun checkPassword(
        password: String,
        scope: CoroutineScope,
        onResult: (Result) -> Unit
    ) {
        scope.launch(Dispatchers.IO) {
            val result = runCatching { checkPasswordBlocking(password) }
                .getOrElse { Result.Error(it.message ?: "Check failed") }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    /** Blocking form of [checkPassword]; call only off the main thread. */
    fun checkPasswordBlocking(password: String): Result {
        if (password.isEmpty()) return Result.Error("Password is empty")
        val fullHash = sha1Hex(password)
        val prefix = fullHash.substring(0, PREFIX_LENGTH)
        val suffix = fullHash.substring(PREFIX_LENGTH)
        val connection = try {
            (URL(API_BASE + prefix).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "UniqBrowser-BreachCheck")
                setRequestProperty("Add-Padding", "true")
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
        } catch (e: Throwable) {
            return Result.Error("Could not reach the breach service (${e.message})")
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return Result.Error("Breach service returned ${connection.responseCode}")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            var count = 0
            var found = false
            body.lineSequence().forEach { line ->
                val parts = line.split(":")
                if (parts.size == 2 && parts[0].equals(suffix, ignoreCase = true)) {
                    found = true
                    count = parts[1].trim().toIntOrNull() ?: 0
                }
            }
            if (found) Result.Breached(count) else Result.NotFound
        } catch (e: Throwable) {
            Result.Error("Could not read the breach service response (${e.message})")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Small results panel for [result]: green "not found", red breach count
     * with a "change this password" hint, or grey error text. [host] labels
     * which login was checked; the password itself is never displayed.
     */
    @JvmStatic
    fun buildResultPanel(context: Context, host: String, result: Result): View {
        val dark = isDark(context)
        val fg = if (dark) Color.rgb(232, 234, 237) else Color.rgb(32, 33, 36)
        val muted = if (dark) Color.rgb(154, 160, 166) else Color.rgb(95, 99, 104)
        val okGreen = if (dark) Color.rgb(129, 201, 149) else Color.rgb(24, 128, 56)
        val badRed = if (dark) Color.rgb(242, 139, 130) else Color.rgb(176, 0, 32)
        val bg = if (dark) Color.rgb(32, 33, 36) else Color.WHITE
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        panel.addView(TextView(context).apply {
            text = "Breach check — $host"
            textSize = 17f
            setTextColor(fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val (message, color) = when (result) {
            is Result.Breached -> (
                "This password appeared in ${result.breachCount} known data " +
                    "breach${if (result.breachCount == 1) "" else "es"}. " +
                    "Change it on $host, and anywhere else you reused it."
                ) to badRed
            Result.NotFound ->
                "This password was not found in any known data breach." to okGreen
            is Result.Error ->
                "Could not check right now: ${result.reason}" to muted
        }
        panel.addView(TextView(context).apply {
            text = message
            textSize = 14f
            setTextColor(color)
            setPadding(0, dp(8), 0, 0)
        })
        panel.addView(TextView(context).apply {
            text = "Checked with Have I Been Pwned using k-anonymity: only the first 5 characters of the password's hash left this device."
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(10), 0, 0)
        })
        return panel
    }

    private fun isDark(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
