package com.uniqbrowser.store

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.uniqbrowser.sync.ProfileStore
import com.uniqbrowser.telegram.core.HistoryMerge
import com.uniqbrowser.telegram.core.HistoryRecord
import org.json.JSONArray

/**
 * SQLite-backed history store (v1.4.0).
 *
 * Replaces the JSON string stored under the SharedPreferences key "history"
 * (see BrowserActivity.loadHistory / recordHistory / clearHistory, 1.3.0).
 * The old format was a JSON array of {title, url, time} capped at 300 entries
 * and rewritten in full on every visit; the table below is capped at 1000
 * rows, upserts a repeat visit in place, and counts visits.
 *
 * Threading: [SQLiteOpenHelper] is thread-safe. Callers should still prefer
 * calling [record] off the UI thread (history is recorded from navigation,
 * which runs on the UI thread today — see INTEGRATION_C.md).
 *
 * Migration: the first read/write lazily imports the legacy prefs JSON and
 * then removes the "history" key. The import is idempotent — rows are
 * inserted with INSERT OR IGNORE, and the prefs key is removed only after
 * the import transaction commits, so a crash mid-migration re-imports
 * without duplicating rows and a second run is a no-op (the key is gone).
 *
 * Per-profile isolation is preserved: the legacy data is read through
 * [ProfileStore.prefs], which resolves to "uniq_prefs" (or
 * "uniq_prefs_<profileId>") for the active profile, exactly as
 * BrowserActivity did. The database file itself is per-profile too, so two
 * profiles never share history.
 */
class HistoryStore(context: Context) {

    /** One history row. [visitCount] is new in 1.4.0 (legacy rows import as 1). */
    data class HistoryEntry(
        val title: String,
        val url: String,
        val time: Long,
        val visitCount: Int = 1
    )

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = ProfileStore.prefs(appContext)
    private val helper = Helper(appContext, databaseName(appContext))
    private val lock = Any()

    @Volatile
    private var migrated = false

    /**
     * Records a visit. Re-visiting a URL moves it to the top, refreshes its
     * title/time, and bumps [HistoryEntry.visitCount] instead of adding a
     * duplicate row. Non-http(s) URLs are ignored, matching 1.3.0 behaviour.
     * Rows beyond [MAX_ROWS] (oldest first) are dropped.
     */
    fun record(url: String, title: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        ensureMigrated()
        val label = title.ifBlank { url }
        val db = helper.writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            // INSERT OR IGNORE + UPDATE instead of UPSERT: ON CONFLICT ... DO UPDATE
            // needs SQLite 3.24, which Android 7-9 (API 24-28) do not ship, so every
            // visit on those devices threw and history was silently never saved.
            db.execSQL(
                "INSERT OR IGNORE INTO $TABLE (url, title, time, visit_count) VALUES (?, ?, ?, 1)",
                arrayOf<Any>(url, label, now)
            )
            db.execSQL(
                "UPDATE $TABLE SET title = ?, time = ?, visit_count = visit_count + 1 " +
                    "WHERE url = ?",
                arrayOf<Any>(label, now, url)
            )
            db.execSQL(
                "DELETE FROM $TABLE WHERE url NOT IN " +
                    "(SELECT url FROM $TABLE ORDER BY time DESC LIMIT $MAX_ROWS)"
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** All entries, newest first. */
    fun load(): List<HistoryEntry> {
        ensureMigrated()
        val result = mutableListOf<HistoryEntry>()
        helper.readableDatabase.rawQuery(
            "SELECT url, title, time, visit_count FROM $TABLE ORDER BY time DESC",
            null
        ).use { cursor ->
            val urlIndex = cursor.getColumnIndexOrThrow("url")
            val titleIndex = cursor.getColumnIndexOrThrow("title")
            val timeIndex = cursor.getColumnIndexOrThrow("time")
            val countIndex = cursor.getColumnIndexOrThrow("visit_count")
            while (cursor.moveToNext()) {
                result.add(
                    HistoryEntry(
                        title = cursor.getString(titleIndex),
                        url = cursor.getString(urlIndex),
                        time = cursor.getLong(timeIndex),
                        visitCount = cursor.getInt(countIndex)
                    )
                )
            }
        }
        return result
    }

    /** Entries whose title or URL contains [query] (case-insensitive), newest first. */
    fun search(query: String): List<HistoryEntry> {
        ensureMigrated()
        val pattern = "%" + escapeLike(query) + "%"
        val result = mutableListOf<HistoryEntry>()
        helper.readableDatabase.rawQuery(
            "SELECT url, title, time, visit_count FROM $TABLE " +
                "WHERE title LIKE ? ESCAPE '\\' OR url LIKE ? ESCAPE '\\' " +
                "ORDER BY time DESC LIMIT 100",
            arrayOf(pattern, pattern)
        ).use { cursor ->
            val urlIndex = cursor.getColumnIndexOrThrow("url")
            val titleIndex = cursor.getColumnIndexOrThrow("title")
            val timeIndex = cursor.getColumnIndexOrThrow("time")
            val countIndex = cursor.getColumnIndexOrThrow("visit_count")
            while (cursor.moveToNext()) {
                result.add(
                    HistoryEntry(
                        title = cursor.getString(titleIndex),
                        url = cursor.getString(urlIndex),
                        time = cursor.getLong(timeIndex),
                        visitCount = cursor.getInt(countIndex)
                    )
                )
            }
        }
        return result
    }

    /** Number of stored rows. */
    fun count(): Int {
        ensureMigrated()
        helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** Removes one URL from history. Returns true if a row was removed. */
    fun delete(url: String): Boolean {
        ensureMigrated()
        return helper.writableDatabase.delete(TABLE, "url = ?", arrayOf(url)) > 0
    }

    /**
     * When the reader last cleared history. Sync must not merge remote visits older
     * than this back in, otherwise a cleared history reappears on the next pull.
     */
    fun clearedAt(): Long = prefs.getLong(KEY_CLEARED_AT, 0L)

    /** Removes all history and remembers when it was cleared for the sync merge. */
    fun clear() {
        ensureMigrated()
        prefs.edit().putLong(KEY_CLEARED_AT, System.currentTimeMillis()).apply()
        helper.writableDatabase.delete(TABLE, null, null)
    }

    /**
     * Replaces the whole history with [entries] (newest first, at most [MAX_ROWS]).
     * Used by sync after merging remote history: the merged list is already the final
     * state, so a single transaction replaces the table instead of upserting row by
     * row. Times are stored exactly as given — unlike [record], nothing is re-stamped
     * to "now", so a merged remote visit keeps its real visit time.
     */
    fun replace(entries: List<HistoryEntry>) {
        ensureMigrated()
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, null, null)
            entries.take(MAX_ROWS).forEach { entry ->
                db.execSQL(
                    "INSERT OR REPLACE INTO $TABLE " +
                        "(url, title, time, visit_count) VALUES (?, ?, ?, ?)",
                    arrayOf<Any>(entry.url, entry.title, entry.time, entry.visitCount)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Merges restored Telegram backups into local history without overwriting
     * existing rows. Existing URLs are skipped, invalid rows are rejected, and
     * the table keeps at most [MAX_ROWS] newest rows by original visit time.
     * Restored rows keep their real visit timestamp and visit count.
     */
    fun importMissing(entries: List<HistoryEntry>): HistoryMerge.Result {
        ensureMigrated()
        val existing = HashSet<String>()
        helper.readableDatabase.rawQuery("SELECT url FROM $TABLE", null).use { cursor ->
            while (cursor.moveToNext()) existing.add(cursor.getString(0))
        }
        var added = 0
        var skippedExisting = 0
        var skippedInvalid = 0
        val accepted = HashSet<String>()
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (entry in entries) {
                val valid = (entry.url.startsWith("http://") || entry.url.startsWith("https://")) &&
                    entry.time > 0L
                if (!valid) {
                    skippedInvalid++
                    continue
                }
                if (entry.url in existing || entry.url in accepted) {
                    skippedExisting++
                    continue
                }
                db.execSQL(
                    "INSERT OR IGNORE INTO $TABLE (url, title, time, visit_count) VALUES (?, ?, ?, ?)",
                    arrayOf<Any>(
                        entry.url,
                        entry.title.ifBlank { entry.url },
                        entry.time,
                        entry.visitCount.coerceAtLeast(1)
                    )
                )
                accepted.add(entry.url)
                added++
            }
            if (added > 0) {
                db.execSQL(
                    "DELETE FROM $TABLE WHERE url NOT IN " +
                        "(SELECT url FROM $TABLE ORDER BY time DESC LIMIT $MAX_ROWS)"
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val merged = load().map { HistoryRecord(it.url, it.title, it.time, it.visitCount) }
        return HistoryMerge.Result(
            merged = merged,
            added = added,
            skippedExisting = skippedExisting,
            skippedInvalid = skippedInvalid
        )
    }

    /**
     * One-time import of the legacy SharedPreferences JSON history
     * (key [LEGACY_KEY], a JSON array of {title, url, time}, newest first).
     * Public so the integration can trigger it explicitly; [ensureMigrated]
     * also calls it lazily. Safe to call repeatedly: rows use
     * INSERT OR IGNORE, and the prefs key is removed only after the import
     * transaction commits.
     */
    fun migrateFromPrefs() {
        synchronized(lock) {
            if (migrated) return
            val raw = prefs.getString(LEGACY_KEY, null)
            if (raw != null) {
                val imported = parseLegacy(raw)
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    imported.forEach { entry ->
                        db.execSQL(
                            "INSERT OR IGNORE INTO $TABLE " +
                                "(url, title, time, visit_count) VALUES (?, ?, ?, 1)",
                            arrayOf<Any>(entry.url, entry.title, entry.time)
                        )
                    }
                    db.execSQL(
                        "DELETE FROM $TABLE WHERE url NOT IN " +
                            "(SELECT url FROM $TABLE ORDER BY time DESC LIMIT $MAX_ROWS)"
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                // Only clear the legacy key once the rows are safely stored.
                prefs.edit().remove(LEGACY_KEY).apply()
            }
            migrated = true
        }
    }

    private fun ensureMigrated() {
        if (!migrated) migrateFromPrefs()
    }

    /** Parses the legacy JSON array, skipping blank URLs and malformed rows. */
    private fun parseLegacy(raw: String): List<HistoryEntry> {
        val result = mutableListOf<HistoryEntry>()
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                result.add(
                    HistoryEntry(
                        title = item.optString("title"),
                        url = url,
                        time = item.optLong("time"),
                        visitCount = 1
                    )
                )
            }
        } catch (_: Throwable) {
            // Corrupt legacy JSON: keep whatever parsed before the failure
            // (matching 1.3.0 loadHistory, which cleared everything — here we
            // keep the good prefix instead of dropping the user's history).
            // If nothing parsed, result is empty and migration still clears
            // the key, since the data is unrecoverable either way.
        }
        return result
    }

    private fun escapeLike(value: String): String {
        val out = StringBuilder(value.length)
        for (ch in value) {
            if (ch == '\\' || ch == '%' || ch == '_') out.append('\\')
            out.append(ch)
        }
        return out.toString()
    }

    private class Helper(context: Context, name: String) :
        SQLiteOpenHelper(context, name, null, DATABASE_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE (" +
                    "url TEXT PRIMARY KEY NOT NULL, " +
                    "title TEXT NOT NULL DEFAULT '', " +
                    "time INTEGER NOT NULL DEFAULT 0, " +
                    "visit_count INTEGER NOT NULL DEFAULT 1)"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_time ON $TABLE(time DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version 1 is the first SQLite schema; nothing to upgrade yet.
            // Future versions must ALTER the table here, never drop it.
        }
    }

    companion object {
        const val TABLE = "history"
        const val DATABASE_VERSION = 1

        /** New cap in 1.4.0 (was HISTORY_LIMIT = 300 in BrowserActivity). */
        const val MAX_ROWS = 1000

        /** Legacy SharedPreferences key (BrowserActivity.KEY_HISTORY). */
        const val LEGACY_KEY = "history"

        /** Prefs key holding the time history was last cleared. */
        const val KEY_CLEARED_AT = "history_cleared_at"

        /** Per-profile database file, mirroring ProfileStore.prefsName(). */
        fun databaseName(context: Context): String {
            val id = ProfileStore.activeId(context)
            return if (id == ProfileStore.DEFAULT_ID) "uniq_history.db"
            else "uniq_history_$id.db"
        }
    }
}
