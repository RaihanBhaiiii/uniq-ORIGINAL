package com.uniqbrowser

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.uniqbrowser.downloads.DownloadScheduler
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class PublicDownload(
    val id: Long,
    val name: String,
    val url: String,
    val mime: String,
    val status: Int,
    val downloaded: Long,
    val total: Long,
    val paused: Boolean,
    val error: String,
    val uri: String,
    val path: String,
    val time: Long
)

/**
 * Downloads that live in the public Downloads folder.
 *
 * DownloadManager hands the file back to the system when the requesting app is uninstalled:
 * the file it created is removed together with the app. Writing the bytes through MediaStore
 * (Android 10+) or a plain file in the public Downloads folder keeps the finished file on the
 * device after Uniq is gone.
 *
 * The queue is serial, a task can be paused at any point (the partial file is kept) and
 * resumed with an HTTP Range request, and a small JSON record lets the list survive a restart.
 */
object DownloadCenter {
    private const val PREFS = "uniq_downloads"
    private const val KEY_TASKS = "tasks"
    private const val MAX_TASKS = 120

    private val lock = Any()
    private val tasks = mutableListOf<Task>()
    private val listeners = mutableSetOf<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = mutableSetOf<Long>()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "uniq-download").apply { isDaemon = true }
    }
    private val nextId = AtomicLong(System.currentTimeMillis() * 1000L)
    private var appContext: Context? = null
    private var loaded = false

    private class Task(
        val id: Long,
        var url: String,
        var name: String,
        var mime: String,
        var status: Int,
        var downloaded: Long,
        var total: Long,
        var paused: Boolean,
        var error: String,
        var uri: String,
        var path: String,
        var userAgent: String,
        var cookie: String,
        var time: Long,
        var removed: Boolean = false
    )

    fun init(context: Context) {
        val application = context.applicationContext
        synchronized(lock) {
            appContext = application
            if (loaded) return
            loaded = true
            val raw = try {
                application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_TASKS, null)
            } catch (_: Throwable) {
                null
            } ?: return
            try {
                val array = JSONArray(raw)
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optLong("id")
                    if (id == 0L || tasks.any { it.id == id }) continue
                    val status = item.optInt("status", DownloadManager.STATUS_PAUSED)
                    val interrupted = status == DownloadManager.STATUS_RUNNING ||
                        status == DownloadManager.STATUS_PENDING
                    tasks.add(
                        Task(
                            id = id,
                            url = item.optString("url"),
                            name = item.optString("name", "File"),
                            mime = item.optString("mime", "application/octet-stream"),
                            status = if (interrupted) DownloadManager.STATUS_PAUSED else status,
                            downloaded = item.optLong("downloaded", 0L),
                            total = item.optLong("total", -1L),
                            paused = if (interrupted) true else item.optBoolean("paused", false),
                            error = item.optString("error"),
                            uri = item.optString("uri"),
                            path = item.optString("path"),
                            userAgent = item.optString("ua"),
                            cookie = "",
                            time = item.optLong("time", System.currentTimeMillis())
                        )
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun addListener(listener: () -> Unit) {
        synchronized(lock) { listeners.add(listener) }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(lock) { listeners.remove(listener) }
    }

    fun entries(context: Context): List<PublicDownload> {
        init(context)
        synchronized(lock) {
            return tasks.map {
                PublicDownload(
                    id = it.id,
                    name = it.name,
                    url = it.url,
                    mime = it.mime,
                    status = it.status,
                    downloaded = it.downloaded,
                    total = it.total,
                    paused = it.paused,
                    error = it.error,
                    uri = it.uri,
                    path = it.path,
                    time = it.time
                )
            }
        }
    }

    fun enqueue(
        context: Context,
        url: String,
        name: String,
        mime: String?,
        userAgent: String?,
        cookie: String?
    ): Long {
        init(context)
        val id = nextId.incrementAndGet()
        val resolvedMime = mime?.takeIf { it.isNotBlank() } ?: guessMime(name)
        val task = Task(
            id = id,
            url = url,
            name = name,
            mime = resolvedMime,
            status = DownloadManager.STATUS_PENDING,
            downloaded = 0L,
            total = -1L,
            paused = false,
            error = "",
            uri = "",
            path = "",
            userAgent = userAgent.orEmpty(),
            cookie = cookie.orEmpty(),
            time = System.currentTimeMillis()
        )
        synchronized(lock) {
            tasks.add(0, task)
            trimLocked()
            persistLocked()
        }
        notifyListeners()
        schedule(task)
        return id
    }

    fun pause(context: Context, id: Long) {
        init(context)
        val task = find(id) ?: return
        if (task.status == DownloadManager.STATUS_SUCCESSFUL ||
            task.status == DownloadManager.STATUS_FAILED
        ) return
        task.paused = true
        task.status = DownloadManager.STATUS_PAUSED
        synchronized(lock) { persistLocked() }
        notifyListeners()
    }

    fun resume(context: Context, id: Long) {
        init(context)
        val task = find(id) ?: return
        if (task.status == DownloadManager.STATUS_SUCCESSFUL) return
        task.paused = false
        task.error = ""
        task.status = DownloadManager.STATUS_PENDING
        task.removed = false
        synchronized(lock) { persistLocked() }
        notifyListeners()
        schedule(task)
    }

    fun remove(context: Context, id: Long) {
        init(context)
        val task = synchronized(lock) {
            val found = tasks.firstOrNull { it.id == id }
            found?.removed = true
            tasks.removeAll { it.id == id }
            persistLocked()
            found
        } ?: return
        notifyListeners()
        deleteFile(context, task)
    }

    fun openIntent(context: Context, id: Long): Intent? {
        init(context)
        val task = find(id) ?: return null
        val uri = locate(context, task) ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, task.mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun shareIntent(context: Context, id: Long): Intent? {
        init(context)
        val task = find(id) ?: return null
        if (task.status != DownloadManager.STATUS_SUCCESSFUL) return null
        val uri = locate(context, task) ?: return null
        return Intent(Intent.ACTION_SEND).apply {
            type = task.mime.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, task.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    // ---------------------------------------------------------------- internals

    private fun find(id: Long): Task? = synchronized(lock) { tasks.firstOrNull { it.id == id } }

    private fun schedule(task: Task) {
        synchronized(lock) {
            if (task.paused || task.removed) return
            if (!active.add(task.id)) return
        }
        executor.execute {
            try {
                run(task)
            } finally {
                synchronized(lock) { active.remove(task.id) }
                if (!task.paused && !task.removed &&
                    task.status == DownloadManager.STATUS_PENDING
                ) {
                    schedule(task)
                }
            }
        }
    }

    private fun run(task: Task) {
        if (task.removed) return
        if (task.paused) {
            task.status = DownloadManager.STATUS_PAUSED
            persistAndNotify()
            return
        }
        task.status = DownloadManager.STATUS_RUNNING
        task.error = ""
        persistAndNotify()
        var connection: HttpURLConnection? = null
        var output: OutputStream? = null
        try {
            if (task.uri.isBlank() && task.path.isBlank()) createTarget(task)
            var startAt = task.downloaded
            val active = (URL(task.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                if (task.userAgent.isNotBlank()) setRequestProperty("User-Agent", task.userAgent)
                if (task.cookie.isNotBlank()) setRequestProperty("Cookie", task.cookie)
                if (startAt > 0L) setRequestProperty("Range", "bytes=$startAt-")
            }
            connection = active
            val code = active.responseCode
            if (code !in 200..299) error("Server returned HTTP $code")
            val append = startAt > 0L && code == 206
            if (startAt > 0L && !append) {
                // The server ignored the Range request; start the file again.
                task.downloaded = 0L
                startAt = 0L
            }
            val length = active.contentLengthLong
            if (length > 0L) task.total = length + startAt
            output = openOutput(task, append) ?: error("Could not open the download file")
            var lastNotified = 0L
            var lastPersisted = System.currentTimeMillis()
            active.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (task.removed) break
                    if (task.paused) break
                    val count = input.read(buffer)
                    if (count < 0) break
                    output?.write(buffer, 0, count)
                    task.downloaded += count
                    val now = System.currentTimeMillis()
                    if (now - lastNotified > 400L) {
                        lastNotified = now
                        notifyListeners()
                    }
                    if (now - lastPersisted > 3000L) {
                        lastPersisted = now
                        synchronized(lock) { persistLocked() }
                    }
                }
            }
            output?.flush()
            if (task.removed) {
                deleteFile(appContext, task)
                return
            }
            if (task.paused) {
                task.status = DownloadManager.STATUS_PAUSED
                releasePending(task)
                persistAndNotify()
                return
            }
            task.status = DownloadManager.STATUS_SUCCESSFUL
            if (task.total < 0L) task.total = task.downloaded
            releasePending(task)
            persistAndNotify()
        } catch (error: Throwable) {
            if (task.paused) {
                task.status = DownloadManager.STATUS_PAUSED
            } else if (!task.removed) {
                task.status = DownloadManager.STATUS_FAILED
                task.error = error.message ?: "Download failed"
            }
            persistAndNotify()
        } finally {
            try {
                output?.close()
            } catch (_: Throwable) {
            }
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createTarget(task: Task) {
        val context = appContext ?: error("Downloads are not ready")
        if (Build.VERSION.SDK_INT >= 29) {
            // v1.4: do not create a second file with the same display name —
            // the name shown in the downloads list is the name on disk.
            task.name = DownloadScheduler.uniqueDisplayName(context.contentResolver, task.name)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, task.name)
                put(MediaStore.Downloads.MIME_TYPE, task.mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver
                .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create the download file")
            task.uri = uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!directory.exists()) directory.mkdirs()
            val file = uniqueFile(directory, task.name)
            task.name = file.name
            task.path = file.absolutePath
        }
    }

    private fun openOutput(task: Task, append: Boolean): OutputStream? {
        val context = appContext ?: return null
        val uri = task.uri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        if (uri != null) {
            return try {
                context.contentResolver.openOutputStream(uri, if (append) "wa" else "w")
            } catch (_: Throwable) {
                if (append) context.contentResolver.openOutputStream(uri, "a")
                else context.contentResolver.openOutputStream(uri, "w")
            }
        }
        if (task.path.isBlank()) return null
        return FileOutputStream(File(task.path), append)
    }

    private fun releasePending(task: Task) {
        if (Build.VERSION.SDK_INT < 29) return
        val uri = task.uri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) } ?: return
        try {
            val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            appContext?.contentResolver?.update(uri, values, null, null)
        } catch (_: Throwable) {
        }
    }

    private fun locate(context: Context, task: Task): Uri? {
        val uri = task.uri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        if (uri != null) return uri
        val path = task.path.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.exists()) return null
        return try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: Throwable) {
            Uri.fromFile(file)
        }
    }

    private fun deleteFile(context: Context?, task: Task) {
        val uri = task.uri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        if (uri != null) {
            try {
                context?.contentResolver?.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            return
        }
        if (task.path.isNotBlank()) {
            try {
                File(task.path).delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun uniqueFile(directory: File, name: String): File {
        val base = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "")
        var candidate = File(directory, name)
        var index = 1
        while (candidate.exists() && index < 100) {
            val numbered = if (extension.isBlank()) "$base ($index)" else "$base ($index).$extension"
            candidate = File(directory, numbered)
            index++
        }
        return candidate
    }

    private fun guessMime(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isBlank()) return "application/octet-stream"
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private fun trimLocked() {
        if (tasks.size <= MAX_TASKS) return
        val kept = tasks.take(MAX_TASKS).toMutableList()
        tasks.clear()
        tasks.addAll(kept)
    }

    private fun persistAndNotify() {
        synchronized(lock) { persistLocked() }
        notifyListeners()
    }

    private fun persistLocked() {
        val context = appContext ?: return
        val array = JSONArray()
        tasks.take(MAX_TASKS).forEach { task ->
            array.put(JSONObject().apply {
                put("id", task.id)
                put("url", task.url)
                put("name", task.name)
                put("mime", task.mime)
                put("status", task.status)
                put("downloaded", task.downloaded)
                put("total", task.total)
                put("paused", task.paused)
                put("error", task.error)
                put("uri", task.uri)
                put("path", task.path)
                put("ua", task.userAgent)
                put("time", task.time)
            })
        }
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TASKS, array.toString())
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun notifyListeners() {
        val snapshot = synchronized(lock) { listeners.toList() }
        if (snapshot.isEmpty()) return
        mainHandler.post {
            snapshot.forEach { listener ->
                try {
                    listener()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
