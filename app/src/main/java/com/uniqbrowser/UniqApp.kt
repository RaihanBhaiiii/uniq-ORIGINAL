package com.uniqbrowser

import android.app.Application
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

// Keeps the last uncaught exception on disk so the browser can show it on the next launch.
// Gecko runs its own threads inside this process, so their crashes are captured here too.
class UniqApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrash(this, thread, throwable)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val CRASH_FILE = "last-crash.txt"
        private const val MAX_CHARS = 6000

        private fun writeCrash(context: Context, thread: Thread, throwable: Throwable) {
            val trace = StringWriter()
            throwable.printStackTrace(PrintWriter(trace))
            File(context.filesDir, CRASH_FILE).writeText("Thread: ${thread.name}\n\n$trace")
        }

        fun readLastCrash(context: Context): String? {
            val file = File(context.filesDir, CRASH_FILE)
            if (!file.isFile) return null
            return try {
                file.readText().take(MAX_CHARS)
            } catch (_: Throwable) {
                null
            }
        }

        fun clearLastCrash(context: Context) {
            try {
                File(context.filesDir, CRASH_FILE).delete()
            } catch (_: Throwable) {
            }
        }
    }
}
