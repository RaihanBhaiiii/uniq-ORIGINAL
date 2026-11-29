package com.uniqbrowser

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

// The filter rules ship inside the APK, so they are exactly as old as the build. This keeps a
// verified copy in app storage and hands it to the native engine only after its SHA-256 matched
// the manifest and the engine accepted it, so a bad, partial or tampered download can never
// leave the browser without a blocker: on any failure the bundled rules stay in use.
object FilterUpdater {
    // Served by the project's own Cloudflare Worker. It only ever proxies filter files from the
    // Brave adblock-rust snapshot pinned in the Worker, so the app accepts content from one host.
    const val MANIFEST_URL =
        "https://uniq-github-oauth.tipuraihanff.workers.dev/filters/manifest.json"
    private const val ALLOWED_HOST = "uniq-github-oauth.tipuraihanff.workers.dev"

    private const val MAX_RULES_BYTES = 16 * 1024 * 1024
    private const val MAX_RESOURCES_BYTES = 4 * 1024 * 1024
    private const val CHECK_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    private const val DIR = "filter-rules"
    private const val RULES_FILE = "filters.txt"
    private const val RESOURCES_FILE = "brave-resources.json"

    private const val KEY_VERSION = "filters_version"
    private const val KEY_CHECKED_AT = "filters_checked_at"
    private const val KEY_APPLIED_AT = "filters_applied_at"

    data class Rules(
        val text: String,
        val resources: String,
        val version: Int,
        val updatedAt: Long
    )

    data class Outcome(val applied: Boolean, val message: String)

    /** Rules to load at startup: the verified update when there is one, else the APK's copy. */
    fun load(context: Context, prefs: SharedPreferences): Rules {
        val dir = File(context.filesDir, DIR)
        val rules = File(dir, RULES_FILE)
        val resources = File(dir, RESOURCES_FILE)
        if (rules.isFile && resources.isFile) {
            try {
                val text = rules.readText()
                val resourceText = resources.readText()
                if (text.isNotBlank() && resourceText.isNotBlank()) {
                    return Rules(
                        text = text,
                        resources = resourceText,
                        version = prefs.getInt(KEY_VERSION, 0),
                        updatedAt = prefs.getLong(KEY_APPLIED_AT, 0L)
                    )
                }
            } catch (_: Throwable) {
                // Fall through to the bundled copy.
            }
        }
        return Rules(
            text = readAsset(context, RULES_FILE),
            resources = readAsset(context, RESOURCES_FILE),
            version = 0,
            updatedAt = 0L
        )
    }

    fun bundledOnly(context: Context, prefs: SharedPreferences): Rules = Rules(
        text = readAsset(context, RULES_FILE),
        resources = readAsset(context, RESOURCES_FILE),
        version = 0,
        updatedAt = prefs.getLong(KEY_APPLIED_AT, 0L)
    )

    fun installedVersion(prefs: SharedPreferences): Int = prefs.getInt(KEY_VERSION, 0)

    fun installedAt(prefs: SharedPreferences): Long = prefs.getLong(KEY_APPLIED_AT, 0L)

    fun lastCheckedAt(prefs: SharedPreferences): Long = prefs.getLong(KEY_CHECKED_AT, 0L)

    fun dueForCheck(prefs: SharedPreferences): Boolean =
        System.currentTimeMillis() - lastCheckedAt(prefs) > CHECK_INTERVAL_MS

    // A silent weekly check must not spend mobile data: the rules are a few megabytes.
    fun onUnmeteredNetwork(context: Context): Boolean = try {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = manager?.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    } catch (_: Throwable) {
        false
    }

    /**
     * Downloads the manifest and, when it is newer, replaces the stored rules in place. Runs on
     * the calling thread; call it off the main thread. Never throws.
     */
    fun check(context: Context, prefs: SharedPreferences, force: Boolean): Outcome {
        if (!force && !onUnmeteredNetwork(context)) {
            return Outcome(false, "Rules update waits for Wi-Fi")
        }
        return try {
            val manifest = fetchManifest()
            val version = manifest.optInt("version", 0)
            if (version <= 0) return Outcome(false, "Rules manifest is invalid")
            prefs.edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
            if (version <= installedVersion(prefs)) {
                return Outcome(false, "Rules are up to date")
            }
            val rulesEntry = manifest.optJSONObject("rules")
                ?: return Outcome(false, "Rules manifest is incomplete")
            val resourcesEntry = manifest.optJSONObject("resources")
                ?: return Outcome(false, "Rules manifest is incomplete")
            val rulesBytes = download(
                rulesEntry.optString("url"),
                MAX_RULES_BYTES,
                rulesEntry.optString("sha256")
            ) ?: return Outcome(false, "Rule download failed or did not match")
            val resourceBytes = download(
                resourcesEntry.optString("url"),
                MAX_RESOURCES_BYTES,
                resourcesEntry.optString("sha256")
            ) ?: return Outcome(false, "Resource download failed or did not match")
            val rulesText = String(rulesBytes, Charsets.UTF_8)
            val resourcesText = String(resourceBytes, Charsets.UTF_8)
            if (rulesText.length < 4096 || !rulesText.contains("||")) {
                return Outcome(false, "Downloaded rules look empty")
            }
            // The engine swaps atomically, so live pages keep the old rules until this returns.
            if (!NativeAdBlocker.nativeInit(rulesText, resourcesText)) {
                return Outcome(false, "The new rules were rejected by the blocker")
            }
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            writeAtomically(File(dir, RULES_FILE), rulesBytes)
            writeAtomically(File(dir, RESOURCES_FILE), resourceBytes)
            val now = System.currentTimeMillis()
            prefs.edit()
                .putInt(KEY_VERSION, version)
                .putLong(KEY_APPLIED_AT, now)
                .apply()
            Outcome(true, "Rules updated to version $version")
        } catch (failure: Throwable) {
            Outcome(false, failure.message ?: "Rules update failed")
        }
    }

    /** Drops the downloaded copy and reloads the APK's rules into the engine. */
    fun resetToBundled(context: Context, prefs: SharedPreferences): Outcome = try {
        File(context.filesDir, DIR).deleteRecursively()
        prefs.edit().remove(KEY_VERSION).apply()
        val bundled = bundledOnly(context, prefs)
        if (!NativeAdBlocker.nativeInit(bundled.text, bundled.resources)) {
            Outcome(false, "The bundled rules could not be reloaded")
        } else {
            Outcome(true, "Using the rules included in this build")
        }
    } catch (failure: Throwable) {
        Outcome(false, failure.message ?: "Could not restore the bundled rules")
    }

    private fun readAsset(context: Context, name: String): String = try {
        context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Throwable) {
        ""
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
    }

    private fun fetchManifest(): JSONObject {
        val connection = openTrusted(MANIFEST_URL) ?: throw IllegalStateException("Rules host refused")
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            if (connection.responseCode != 200) {
                throw IllegalStateException("Rules manifest HTTP ${connection.responseCode}")
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun download(url: String, maxBytes: Int, sha256: String): ByteArray? {
        if (sha256.length != 64) return null
        val connection = openTrusted(url) ?: return null
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            if (connection.responseCode != 200) return null
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            connection.inputStream.use { stream ->
                while (true) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    if (buffer.size() + read > maxBytes) return null
                    buffer.write(chunk, 0, read)
                }
            }
            val bytes = buffer.toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.joinToString("") { byte -> String.format("%02x", byte) }
            return if (hex.equals(sha256, ignoreCase = true)) bytes else null
        } finally {
            connection.disconnect()
        }
    }

    // Only the project's own Worker may serve rules, and only over HTTPS.
    private fun openTrusted(url: String): HttpURLConnection? {
        val parsed = try {
            URL(url)
        } catch (_: Throwable) {
            return null
        }
        if (parsed.protocol != "https") return null
        if (parsed.host != ALLOWED_HOST) return null
        return (parsed.openConnection() as? HttpURLConnection)?.apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json, text/plain")
            instanceFollowRedirects = false
            useCaches = false
        }
    }
}
