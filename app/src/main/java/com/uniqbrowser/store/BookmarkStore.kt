package com.uniqbrowser.store

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.uniqbrowser.sync.ProfileStore
import org.json.JSONArray

/**
 * SQLite-backed store for bookmarks and the reading list (v1.4.0).
 *
 * Replaces the JSON strings stored under the SharedPreferences keys
 * "bookmarks" and "reading_list" (see BrowserActivity.loadSavedPages /
 * saveSavedPages, 1.3.0). Both lists share one table, distinguished by the
 * [SavedPageEntry.kind] column, because they already shared one data shape
 * and one pair of load/save functions in 1.3.0.
 *
 * Preserved from the legacy format, per entry: id, title, url, time,
 * updatedAt, and the deleted tombstone flag kept from the legacy sync schema
 * (sync/BrowserSyncManager.kt merges by id + updatedAt, so those fields
 * must survive the move — they do, unchanged). List order is preserved via
 * [SavedPageEntry.position], the entry's index in the legacy JSON array
 * (newest first, as 1.3.0 wrote it).
 *
 * Migration: the first read/write lazily imports both legacy prefs keys and
 * then removes them. The import is idempotent — rows are inserted with
 * INSERT OR IGNORE and each prefs key is removed only after its rows are
 * committed, so a crash mid-migration re-imports without duplicating rows.
 *
 * Per-profile isolation is preserved: legacy data is read through
 * [ProfileStore.prefs] and the database file is per-profile, exactly like
 * [HistoryStore].
 */
class BookmarkStore(context: Context) {

    /** Kind values stored in the [SavedPageEntry.kind] column. */
    object Kind {
        const val BOOKMARK = "bookmark"
        const val READING_LIST = "reading_list"
    }

    /**
     * One bookmark or reading-list entry.
     *
     * [id] is the sync identity (legacy fallback "bm_" + url hash, as in
     * 1.3.0 loadSavedPages). [deleted] is a sync tombstone, not a hard
     * delete: [loadLive] hides tombstoned rows, [load] returns them too so
     * sync can still propagate the deletion. [position] is the display
     * order within its kind (0 = first shown).
     */
    data class SavedPageEntry(
        val id: String,
        val title: String,
        val url: String,
        val time: Long,
        val updatedAt: Long = 0L,
        val deleted: Boolean = false,
        val kind: String = Kind.BOOKMARK,
        val position: Int = 0
    )

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = ProfileStore.prefs(appContext)
    private val helper = Helper(appContext, databaseName(appContext))
    private val lock = Any()

    @Volatile
    private var migrated = false

    /** All entries of one kind, in display order (stored sort order, then time). */
    fun load(kind: String): List<SavedPageEntry> {
        ensureMigrated()
        return query("kind = ?", arrayOf(kind), "sort_order ASC, time DESC")
    }

    /** Entries of one kind that are not tombstoned, in display order. */
    fun loadLive(kind: String): List<SavedPageEntry> =
        load(kind).filter { !it.deleted && it.url.isNotBlank() }

    /** All entries of both kinds, in display order within each kind. */
    fun loadAll(): List<SavedPageEntry> {
        ensureMigrated()
        return query(null, null, "kind ASC, sort_order ASC, time DESC")
    }

    /** True when [url] is saved (and not tombstoned) in [kind]. */
    fun isSaved(kind: String, url: String): Boolean =
        url.isNotBlank() && loadLive(kind).any { it.url == url }

    /**
     * Inserts or replaces a single entry (matched by id + kind).
     * Callers that reorder or delete must use [replace] instead so the
     * stored order stays in sync with the list the UI shows.
     */
    fun upsert(entry: SavedPageEntry) {
        ensureMigrated()
        val db = helper.writableDatabase
        // INSERT OR IGNORE + UPDATE instead of UPSERT: ON CONFLICT ... DO UPDATE needs
        // SQLite 3.24, which Android 7-9 (API 24-28) do not ship. On those devices the
        // statement threw, so a saved bookmark was never written.
        db.execSQL(
            "INSERT OR IGNORE INTO $TABLE " +
                "(id, kind, title, url, time, updated_at, deleted, sort_order) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any>(
                entry.id, entry.kind, entry.title, entry.url, entry.time,
                entry.updatedAt, if (entry.deleted) 1 else 0, entry.position
            )
        )
        db.execSQL(
            "UPDATE $TABLE SET title = ?, url = ?, time = ?, updated_at = ?, " +
                "deleted = ?, sort_order = ? WHERE id = ? AND kind = ?",
            arrayOf<Any>(
                entry.title, entry.url, entry.time, entry.updatedAt,
                if (entry.deleted) 1 else 0, entry.position, entry.id, entry.kind
            )
        )
    }

    /**
     * Replaces the whole list of one kind with [entries], in the given
     * order. This is the direct replacement for 1.3.0 saveSavedPages(key,
     * entries): callers keep their existing load-modify-save flow and pass
     * the full list, tombstones included. Positions are assigned from the
     * list order, so a reordered list stays reordered.
     */
    fun replace(kind: String, entries: List<SavedPageEntry>) {
        ensureMigrated()
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, "kind = ?", arrayOf(kind))
            entries.forEachIndexed { index, entry ->
                db.execSQL(
                    "INSERT OR REPLACE INTO $TABLE " +
                        "(id, kind, title, url, time, updated_at, deleted, sort_order) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any>(
                        entry.id.ifBlank { legacyId(entry.url) },
                        kind, entry.title, entry.url, entry.time,
                        if (entry.updatedAt > 0L) entry.updatedAt else entry.time,
                        if (entry.deleted) 1 else 0, index
                    )
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Marks one entry deleted (tombstone) or restores it. */
    fun setDeleted(id: String, kind: String, deleted: Boolean, updatedAt: Long) {
        ensureMigrated()
        helper.writableDatabase.execSQL(
            "UPDATE $TABLE SET deleted = ?, updated_at = ? WHERE id = ? AND kind = ?",
            arrayOf<Any>(if (deleted) 1 else 0, updatedAt, id, kind)
        )
    }

    /** Permanently removes one entry (id + kind). Tombstones should use [setDeleted]. */
    fun delete(id: String, kind: String): Boolean {
        ensureMigrated()
        return helper.writableDatabase.delete(
            TABLE, "id = ? AND kind = ?", arrayOf(id, kind)
        ) > 0
    }

    /**
     * One-time import of the legacy SharedPreferences JSON for both keys
     * ("bookmarks" and "reading_list"). Public so the integration can
     * trigger it explicitly; [ensureMigrated] also calls it lazily. Safe to
     * call repeatedly: rows use INSERT OR IGNORE and each prefs key is
     * removed only after its rows are committed.
     */
    fun migrateFromPrefs() {
        synchronized(lock) {
            if (migrated) return
            migrateKind(LEGACY_BOOKMARKS_KEY, Kind.BOOKMARK)
            migrateKind(LEGACY_READING_LIST_KEY, Kind.READING_LIST)
            migrated = true
        }
    }

    private fun migrateKind(prefsKey: String, kind: String) {
        val raw = prefs.getString(prefsKey, null) ?: return
        val entries = parseLegacy(raw, kind)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            entries.forEach { entry ->
                db.execSQL(
                    "INSERT OR IGNORE INTO $TABLE " +
                        "(id, kind, title, url, time, updated_at, deleted, sort_order) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any>(
                        entry.id, kind, entry.title, entry.url, entry.time,
                        entry.updatedAt, if (entry.deleted) 1 else 0, entry.position
                    )
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        // Only clear the legacy key once the rows are safely stored.
        prefs.edit().remove(prefsKey).apply()
    }

    private fun ensureMigrated() {
        if (!migrated) migrateFromPrefs()
    }

    private fun query(
        selection: String?,
        selectionArgs: Array<String>?,
        orderBy: String
    ): List<SavedPageEntry> {
        val result = mutableListOf<SavedPageEntry>()
        helper.readableDatabase.query(
            TABLE,
            arrayOf("id", "kind", "title", "url", "time", "updated_at", "deleted", "sort_order"),
            selection, selectionArgs, null, null, orderBy
        ).use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow("id")
            val kindIndex = cursor.getColumnIndexOrThrow("kind")
            val titleIndex = cursor.getColumnIndexOrThrow("title")
            val urlIndex = cursor.getColumnIndexOrThrow("url")
            val timeIndex = cursor.getColumnIndexOrThrow("time")
            val updatedIndex = cursor.getColumnIndexOrThrow("updated_at")
            val deletedIndex = cursor.getColumnIndexOrThrow("deleted")
            val orderIndex = cursor.getColumnIndexOrThrow("sort_order")
            while (cursor.moveToNext()) {
                val time = cursor.getLong(timeIndex)
                result.add(
                    SavedPageEntry(
                        id = cursor.getString(idIndex),
                        kind = cursor.getString(kindIndex),
                        title = cursor.getString(titleIndex),
                        url = cursor.getString(urlIndex),
                        time = time,
                        updatedAt = cursor.getLong(updatedIndex).takeIf { it > 0L } ?: time,
                        deleted = cursor.getInt(deletedIndex) != 0,
                        position = cursor.getInt(orderIndex)
                    )
                )
            }
        }
        return result
    }

    /** Parses one legacy JSON array, skipping blank URLs. Order = array order. */
    private fun parseLegacy(raw: String, kind: String): List<SavedPageEntry> {
        val result = mutableListOf<SavedPageEntry>()
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                val time = item.optLong("time")
                result.add(
                    SavedPageEntry(
                        id = item.optString("id").ifBlank { legacyId(url) },
                        title = item.optString("title"),
                        url = url,
                        time = time,
                        updatedAt = item.optLong("updatedAt").takeIf { it > 0L } ?: time,
                        deleted = item.optBoolean("deleted"),
                        kind = kind,
                        position = index
                    )
                )
            }
        } catch (_: Throwable) {
            // Keep the rows that parsed before the failure; the key is still
            // cleared only for rows actually committed (see migrateKind).
            // A fully corrupt array imports nothing, matching 1.3.0
            // loadSavedPages, which returned an empty list on corrupt JSON.
        }
        return result
    }

    private class Helper(context: Context, name: String) :
        SQLiteOpenHelper(context, name, null, DATABASE_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE (" +
                    "id TEXT NOT NULL, " +
                    "kind TEXT NOT NULL, " +
                    "title TEXT NOT NULL DEFAULT '', " +
                    "url TEXT NOT NULL, " +
                    "time INTEGER NOT NULL DEFAULT 0, " +
                    "updated_at INTEGER NOT NULL DEFAULT 0, " +
                    "deleted INTEGER NOT NULL DEFAULT 0, " +
                    "sort_order INTEGER NOT NULL DEFAULT 0, " +
                    "PRIMARY KEY (id, kind))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_saved_pages_kind " +
                    "ON $TABLE(kind, sort_order)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_saved_pages_url " +
                    "ON $TABLE(kind, url)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version 1 is the first SQLite schema; nothing to upgrade yet.
            // Future versions must ALTER the table here, never drop it.
        }
    }

    companion object {
        const val TABLE = "saved_pages"
        const val DATABASE_VERSION = 1

        /** Legacy SharedPreferences keys (BrowserActivity.KEY_BOOKMARKS / KEY_READING_LIST). */
        const val LEGACY_BOOKMARKS_KEY = "bookmarks"
        const val LEGACY_READING_LIST_KEY = "reading_list"

        /** Same fallback id 1.3.0 loadSavedPages used for entries without one. */
        fun legacyId(url: String): String = "bm_" + url.hashCode().toString(16)

        /** Per-profile database file, mirroring ProfileStore.prefsName(). */
        fun databaseName(context: Context): String {
            val id = ProfileStore.activeId(context)
            return if (id == ProfileStore.DEFAULT_ID) "uniq_bookmarks.db"
            else "uniq_bookmarks_$id.db"
        }
    }
}
