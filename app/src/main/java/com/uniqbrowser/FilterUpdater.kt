package com.uniqbrowser

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads Brave's own adblock-rust data directly; no Uniq-hosted rules manifest is used. */
object FilterUpdater {
    private const val BRAVE_COMMITS_URL =
        "https://api.github.com/repos/brave/adblock-rust/commits?path=data%2Fbrave&per_page=1"
    private const val BRAVE_RAW_BASE = "https://raw.githubusercontent.com/brave/adblock-rust"
    private val RULE_LISTS = listOf(
        "brave-main-list.txt",
        "brave-unbreak.txt",
        "coin-miners.txt"
    )

    private const val MAX_RULES_BYTES = 16 * 1024 * 1024
    private const val MAX_RESOURCES_BYTES = 4 * 1024 * 1024
    private const val CHECK_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    private const val DIR = "filter-rules"
    private const val RULES_FILE = "filters.txt"
    private const val RESOURCES_FILE = "brave-resources.json"
    private const val KEY_REVISION = "brave_filter_revision"
    private const val KEY_CHECKED_AT = "filters_checked_at"
    private const val KEY_APPLIED_AT = "filters_applied_at"
    private val revisionPattern = Regex("^[0-9a-f]{40}$")

    data class Rules(val text: String, val resources: String)
    data class Outcome(val applied: Boolean, val message: String)

    /** The current Brave snapshot, falling back to any verified legacy snapshot or APK assets. */
    fun load(context: Context, prefs: SharedPreferences): Rules {
        val revision = prefs.getString(KEY_REVISION, null)
        if (revision != null && revisionPattern.matches(revision)) {
            readSnapshot(File(File(context.filesDir, DIR), revision))?.let { return it }
        }
        // Older app versions stored the same Brave files directly under files/filter-rules.
        readSnapshot(File(context.filesDir, DIR))?.let { return it }
        return bundledOnly(context)
    }

    fun bundledOnly(context: Context): Rules = Rules(
        text = readAsset(context, RULES_FILE),
        resources = readAsset(context, RESOURCES_FILE)
    )

    fun lastCheckedAt(prefs: SharedPreferences): Long = prefs.getLong(KEY_CHECKED_AT, 0L)

    fun dueForCheck(prefs: SharedPreferences): Boolean =
        System.currentTimeMillis() - lastCheckedAt(prefs) >= CHECK_INTERVAL_MS

    /** A silent refresh must not download several megabytes over a metered connection. */
    fun onUnmeteredNetwork(context: Context): Boolean = try {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = manager?.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    } catch (_: Throwable) {
        false
    }

    /** Runs off the main thread. A bad response or rejected list leaves the prior rules active. */
    fun check(context: Context, prefs: SharedPreferences): Outcome {
        if (!onUnmeteredNetwork(context)) return Outcome(false, "Waiting for Wi-Fi")
        return try {
            val revision = fetchLatestRevision()
            prefs.edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
            val currentRevision = prefs.getString(KEY_REVISION, null)
            if (revision == currentRevision &&
                readSnapshot(File(File(context.filesDir, DIR), revision)) != null
            ) {
                return Outcome(false, "Brave rules are current")
            }

            val rulesBytes = ByteArrayOutputStream()
            RULE_LISTS.forEachIndexed { index, name ->
                val part = fetchBraveFile("$revision/data/brave/$name", MAX_RULES_BYTES)
                val extraNewline = if (index == 0) 0 else 1
                require(rulesBytes.size() + part.size + extraNewline <= MAX_RULES_BYTES) {
                    "Brave's filter rules are larger than the supported limit"
                }
                if (index > 0) rulesBytes.write('\n'.code)
                rulesBytes.write(part)
            }
            val resourcesBytes = fetchBraveFile(
                "$revision/data/brave/brave-resources.json",
                MAX_RESOURCES_BYTES
            )
            val rulesText = String(rulesBytes.toByteArray(), Charsets.UTF_8)
            val resourcesText = String(resourcesBytes, Charsets.UTF_8)
            require(rulesText.length >= 4096 && rulesText.contains("||")) {
                "Brave's filter response looks empty"
            }
            require(JSONArray(resourcesText).length() > 0) {
                "Brave's resource file is empty"
            }

            val revisionDir = File(File(context.filesDir, DIR), revision)
            require(revisionDir.isDirectory || revisionDir.mkdirs()) {
                "Could not prepare filter-rule storage"
            }
            writeAtomically(File(revisionDir, RULES_FILE), rulesBytes.toByteArray())
            writeAtomically(File(revisionDir, RESOURCES_FILE), resourcesBytes)

            // Swap the in-memory engine only after both upstream files are downloaded and valid.
            if (!NativeAdBlocker.nativeInit(rulesText, resourcesText)) {
                return Outcome(false, "Brave's new rules were rejected by the blocker")
            }
            val now = System.currentTimeMillis()
            val saved = prefs.edit()
                .putString(KEY_REVISION, revision)
                .putLong(KEY_CHECKED_AT, now)
                .putLong(KEY_APPLIED_AT, now)
                .commit()
            if (!saved) return Outcome(false, "Could not save Brave's rules revision")
            trimOldSnapshots(File(context.filesDir, DIR), revision)
            Outcome(true, "Brave's rules updated to ${revision.take(7)}")
        } catch (failure: Throwable) {
            Outcome(false, failure.message ?: "Brave's filter update failed")
        }
    }

    private fun fetchLatestRevision(): String {
        val connection = openGithub(BRAVE_COMMITS_URL, apiRequest = true)
        try {
            if (connection.responseCode != 200) {
                throw IllegalStateException("Brave update check HTTP ${connection.responseCode}")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            require(body.length <= 128 * 1024) { "Brave's commit response is too large" }
            val commits = JSONArray(body)
            val revision = commits.optJSONObject(0)?.optString("sha").orEmpty().lowercase()
            require(revisionPattern.matches(revision)) { "Brave's latest rules revision is invalid" }
            return revision
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchBraveFile(path: String, maxBytes: Int): ByteArray {
        val connection = openGithub("$BRAVE_RAW_BASE/$path", apiRequest = false)
        try {
            if (connection.responseCode != 200) {
                throw IllegalStateException("Brave filter file HTTP ${connection.responseCode}")
            }
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            connection.inputStream.use { input ->
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (count == 0) continue
                    require(output.size() + count <= maxBytes) {
                        "Brave's filter file is larger than the supported limit"
                    }
                    output.write(chunk, 0, count)
                }
            }
            return output.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun openGithub(url: String, apiRequest: Boolean): HttpURLConnection {
        val parsed = URL(url)
        require(parsed.protocol == "https" &&
            parsed.host in setOf("api.github.com", "raw.githubusercontent.com") &&
            parsed.userInfo == null
        ) { "Only Brave's official GitHub hosts are allowed" }
        return (parsed.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("User-Agent", "UniqBrowser Android")
            setRequestProperty(
                "Accept",
                if (apiRequest) "application/vnd.github+json" else "text/plain, application/json"
            )
            if (apiRequest) setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
    }

    private fun readSnapshot(directory: File): Rules? = try {
        val rulesFile = File(directory, RULES_FILE)
        val resourcesFile = File(directory, RESOURCES_FILE)
        if (!rulesFile.isFile || !resourcesFile.isFile ||
            rulesFile.length() !in 4096L..MAX_RULES_BYTES.toLong() ||
            resourcesFile.length() !in 2L..MAX_RESOURCES_BYTES.toLong()
        ) {
            null
        } else {
            val text = rulesFile.readText(Charsets.UTF_8)
            val resources = resourcesFile.readText(Charsets.UTF_8)
            if (text.contains("||") && JSONArray(resources).length() > 0) Rules(text, resources) else null
        }
    } catch (_: Throwable) {
        null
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
            target.delete()
            require(temp.renameTo(target)) { "Could not save Brave's filter data" }
        }
    }

    private fun trimOldSnapshots(directory: File, currentRevision: String) {
        val snapshots = directory.listFiles()
            ?.filter { it.isDirectory && revisionPattern.matches(it.name) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        var keptPrevious = false
        snapshots.forEach { snapshot ->
            if (snapshot.name == currentRevision) return@forEach
            if (!keptPrevious) keptPrevious = true else snapshot.deleteRecursively()
        }
    }
}
