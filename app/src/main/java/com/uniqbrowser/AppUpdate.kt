package com.uniqbrowser

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

internal data class AppUpdateInfo(
    val latestVersion: String,
    val releaseNotes: String,
    val downloadUrl: String
)

/** Fetches the small Cloudflare Worker manifest and downloads validated update APKs. */
internal object AppUpdate {
    const val UPDATE_JSON_URL = "https://uniq-browser.tipuraihanff.workers.dev/"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun check(currentVersion: String, callback: (AppUpdateInfo?) -> Unit) {
        executor.execute {
            val update = try {
                val connection = (URL(UPDATE_JSON_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5_000
                    readTimeout = 7_000
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/json")
                }
                try {
                    if (connection.responseCode !in 200..299) error("Update check failed")
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    require(body.length <= 64 * 1024) { "Update response is too large" }
                    val json = JSONObject(body)
                    val latest = json.optString("latestVersion").trim()
                    val notes = json.optString("releaseNotes", "").take(8_000)
                    val downloadUrl = json.optString("downloadUrl").trim()
                    val parsedUrl = URL(downloadUrl)
                    if (SemVer.compare(latest, currentVersion) > 0 &&
                        parsedUrl.protocol.equals("https", ignoreCase = true)
                    ) {
                        AppUpdateInfo(latest, notes, downloadUrl)
                    } else {
                        null
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (_: Throwable) {
                // A failed check (including offline startup) never blocks app use.
                null
            }
            mainHandler.post { callback(update) }
        }
    }

    fun download(
        context: Context,
        update: AppUpdateInfo,
        onProgress: (Int?) -> Unit,
        onComplete: (File?, String?) -> Unit
    ) {
        val appContext = context.applicationContext
        executor.execute {
            val directory = File(appContext.cacheDir, "updates")
            val temporaryFile = File(directory, "uniq-update.apk.part")
            val apkFile = File(directory, "uniq-update.apk")
            try {
                val url = URL(update.downloadUrl)
                require(url.protocol.equals("https", ignoreCase = true)) {
                    "The download link must use HTTPS."
                }
                require(directory.exists() || directory.mkdirs()) { "Could not prepare update storage." }
                temporaryFile.delete()

                val connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream")
                }
                try {
                    if (connection.responseCode !in 200..299) {
                        error("Download failed (HTTP ${connection.responseCode}).")
                    }
                    val totalBytes = connection.contentLengthLong
                    var downloadedBytes = 0L
                    var lastProgress = -1
                    mainHandler.post { onProgress(if (totalBytes > 0L) 0 else null) }
                    connection.inputStream.use { input ->
                        temporaryFile.outputStream().buffered().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                downloadedBytes += count
                                if (totalBytes > 0L) {
                                    val progress = ((downloadedBytes * 100L) / totalBytes)
                                        .toInt().coerceIn(0, 99)
                                    if (progress != lastProgress) {
                                        lastProgress = progress
                                        mainHandler.post { onProgress(progress) }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                require(temporaryFile.isFile && temporaryFile.length() > 0L) {
                    "The downloaded file is empty."
                }
                validateApk(appContext, temporaryFile, update.latestVersion)
                apkFile.delete()
                require(temporaryFile.renameTo(apkFile)) { "Could not save the downloaded APK." }
                mainHandler.post {
                    onProgress(100)
                    onComplete(apkFile, null)
                }
            } catch (error: Throwable) {
                temporaryFile.delete()
                mainHandler.post {
                    onComplete(null, error.message?.takeIf { it.isNotBlank() } ?: "Download failed. Try again.")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun validateApk(context: Context, apkFile: File, latestVersion: String) {
        val packageInfo: PackageInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            ?: error("The downloaded file is not a valid Android APK.")
        require(packageInfo.packageName == context.packageName) {
            "This APK is not an update for Uniq."
        }
        val apkVersion = packageInfo.versionName.orEmpty()
        require(SemVer.compare(apkVersion, latestVersion) >= 0) {
            "The APK version is older than the update listed by the server."
        }
        val installedInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val apkCode = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
        val installedCode = if (Build.VERSION.SDK_INT >= 28) installedInfo.longVersionCode else installedInfo.versionCode.toLong()
        require(apkCode > installedCode) {
            "The APK version code must be higher than the installed version."
        }
    }
}

/** Returns a negative/zero/positive value using SemVer 2.0.0 precedence rules. */
private object SemVer {
    private val pattern = Regex(
        """^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$"""
    )

    fun compare(left: String, right: String): Int {
        val a = parse(left) ?: throw IllegalArgumentException("Invalid Semantic Version: $left")
        val b = parse(right) ?: throw IllegalArgumentException("Invalid Semantic Version: $right")
        for (index in 0..2) {
            val compared = a.core[index].compareTo(b.core[index])
            if (compared != 0) return compared
        }
        val ap = a.prerelease
        val bp = b.prerelease
        if (ap == null || bp == null) {
            return when {
                ap == null && bp == null -> 0
                ap == null -> 1
                else -> -1
            }
        }
        for (index in 0 until minOf(ap.size, bp.size)) {
            val x = ap[index]
            val y = bp[index]
            if (x == y) continue
            val xNumeric = x.all { it in '0'..'9' }
            val yNumeric = y.all { it in '0'..'9' }
            return when {
                xNumeric && yNumeric -> BigInteger(x).compareTo(BigInteger(y))
                xNumeric -> -1
                yNumeric -> 1
                else -> x.compareTo(y)
            }
        }
        return ap.size.compareTo(bp.size)
    }

    private data class Parsed(val core: List<BigInteger>, val prerelease: List<String>?)

    private fun parse(version: String): Parsed? {
        val match = pattern.matchEntire(version) ?: return null
        val prerelease = match.groupValues[4].takeIf { it.isNotEmpty() }?.split('.')
        if (prerelease?.any { identifier ->
                identifier.length > 1 && identifier.all { it in '0'..'9' } && identifier.startsWith('0')
            } == true
        ) return null
        return try {
            Parsed(
                listOf(
                    BigInteger(match.groupValues[1]),
                    BigInteger(match.groupValues[2]),
                    BigInteger(match.groupValues[3])
                ),
                prerelease
            )
        } catch (_: NumberFormatException) {
            null
        }
    }
}
