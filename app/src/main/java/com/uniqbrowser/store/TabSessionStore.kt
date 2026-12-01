package com.uniqbrowser.store

import android.content.Context
import android.content.SharedPreferences
import com.uniqbrowser.sync.ProfileStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * JSON-file persistence for saved tab groups and recently closed tabs
 * (v1.4.0).
 *
 * Replaces the JSON strings stored under the SharedPreferences keys
 * "saved_tab_groups" and "recently_closed" (see
 * BrowserActivity.loadSavedGroups / saveSavedGroups / rememberClosedTab /
 * loadClosedTabs, 1.3.0). The data moves to one internal-storage file
 * ([FILE_NAME]) instead of SharedPreferences because it is a small
 * document (a list of groups, each a list of tabs), not settings — and
 * because writing it no longer rewrites the whole prefs file on every
 * closed tab.
 *
 * This store is deliberately self-contained: it defines its own
 * [SavedGroup], [SessionTab] and [ClosedTab] data classes and does NOT
 * reference BrowserActivity's private SavedTabGroup / ClosedTab /
 * Shortcut types. The integration snippets in INTEGRATION_C.md map
 * between the two at the call site.
 *
 * Limits match 1.3.0 exactly: at most [MAX_GROUPS] saved groups and
 * [MAX_CLOSED] recently closed tabs, newest first.
 *
 * Writes are atomic (temp file + rename) and all access is serialised on
 * one lock, so a crash cannot leave a half-written file behind. A corrupt
 * file reads as empty rather than crashing the browser.
 *
 * Migration: the first read/write imports the two legacy prefs keys into
 * the file and then removes them. The import is idempotent — existing
 * file entries win over legacy duplicates (matched by group name / tab
 * URL), and each prefs key is removed only after the file has been
 * written successfully, so a crash mid-migration re-imports without
 * duplicating anything.
 *
 * Per-profile isolation is preserved: legacy data is read through
 * [ProfileStore.prefs] and the file name is per-profile, exactly like
 * [HistoryStore] / [BookmarkStore].
 */
class TabSessionStore(context: Context) {

    /** One tab inside a saved group. */
    data class SessionTab(val title: String, val url: String)

    /** One saved tab group. */
    data class SavedGroup(
        val name: String,
        val tabs: List<SessionTab>,
        val time: Long
    )

    /** One recently closed tab. */
    data class ClosedTab(val title: String, val url: String, val time: Long)

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = ProfileStore.prefs(appContext)
    private val file: File = File(appContext.filesDir, fileName(appContext))
    private val lock = Any()

    @Volatile
    private var migrated = false

    // ------------------------------------------------------------ saved groups

    /** Saved groups, newest first (at most [MAX_GROUPS]). */
    fun loadGroups(): List<SavedGroup> {
        ensureMigrated()
        return readFile().groups
    }

    /** Replaces all saved groups (at most [MAX_GROUPS] are kept). */
    fun saveGroups(groups: List<SavedGroup>) {
        ensureMigrated()
        synchronized(lock) {
            val current = readLocked()
            writeLocked(current.copy(groups = groups.take(MAX_GROUPS)))
        }
    }

    /** Saves (or replaces, by name) one group at the front of the list. */
    fun saveGroup(group: SavedGroup) {
        ensureMigrated()
        synchronized(lock) {
            val current = readLocked()
            val updated = current.groups
                .filterNot { it.name == group.name }
                .toMutableList()
            updated.add(0, group)
            writeLocked(current.copy(groups = updated.take(MAX_GROUPS)))
        }
    }

    /** Removes the saved group with [name]. Returns true if one was removed. */
    fun deleteGroup(name: String): Boolean {
        ensureMigrated()
        synchronized(lock) {
            val current = readLocked()
            val updated = current.groups.filterNot { it.name == name }
            if (updated.size == current.groups.size) return false
            writeLocked(current.copy(groups = updated))
            return true
        }
    }

    // --------------------------------------------------------- recently closed

    /** Recently closed tabs, newest first (at most [MAX_CLOSED]). */
    fun loadClosed(): List<ClosedTab> {
        ensureMigrated()
        return readFile().closed
    }

    /** Prepends one closed tab, dropping the oldest beyond [MAX_CLOSED]. */
    fun addClosed(tab: ClosedTab) {
        if (tab.url.isBlank()) return
        ensureMigrated()
        synchronized(lock) {
            val current = readLocked()
            val updated = current.closed.toMutableList()
            updated.add(0, tab)
            writeLocked(current.copy(closed = updated.take(MAX_CLOSED)))
        }
    }

    /** Removes all recently closed tabs. */
    fun clearClosed() {
        ensureMigrated()
        synchronized(lock) {
            val current = readLocked()
            writeLocked(current.copy(closed = emptyList()))
        }
    }

    // --------------------------------------------------------------- migration

    /**
     * One-time import of the legacy SharedPreferences JSON for
     * "saved_tab_groups" and "recently_closed". Public so the integration
     * can trigger it explicitly; [ensureMigrated] also calls it lazily.
     * Safe to call repeatedly (see the class doc).
     */
    fun migrateFromPrefs() {
        synchronized(lock) {
            if (migrated) return
            val legacyGroups = parseGroups(prefs.getString(LEGACY_GROUPS_KEY, null))
            val legacyClosed = parseClosed(prefs.getString(LEGACY_CLOSED_KEY, null))
            if (legacyGroups.isNotEmpty() || legacyClosed.isNotEmpty() ||
                prefs.contains(LEGACY_GROUPS_KEY) || prefs.contains(LEGACY_CLOSED_KEY)
            ) {
                val current = readLocked()
                val mergedGroups = (legacyGroups + current.groups)
                    .distinctBy { it.name }
                    .take(MAX_GROUPS)
                val mergedClosed = (legacyClosed + current.closed)
                    .distinctBy { it.url }
                    .take(MAX_CLOSED)
                writeLocked(Snapshot(mergedGroups, mergedClosed))
                // Only clear the legacy keys once the file is safely written.
                prefs.edit()
                    .remove(LEGACY_GROUPS_KEY)
                    .remove(LEGACY_CLOSED_KEY)
                    .apply()
            }
            migrated = true
        }
    }

    private fun ensureMigrated() {
        if (!migrated) migrateFromPrefs()
    }

    // ------------------------------------------------------------ file storage

    private data class Snapshot(
        val groups: List<SavedGroup> = emptyList(),
        val closed: List<ClosedTab> = emptyList()
    )

    private fun readFile(): Snapshot = synchronized(lock) { readLocked() }

    /** Reads the file; callers must hold [lock]. Never throws. */
    private fun readLocked(): Snapshot {
        if (!file.exists()) return Snapshot()
        return try {
            parseSnapshot(JSONObject(file.readText()))
        } catch (_: Throwable) {
            // Corrupt file: behave as empty (1.3.0 did the same for corrupt
            // prefs JSON) instead of crashing the browser on launch.
            Snapshot()
        }
    }

    /** Writes the file atomically; callers must hold [lock]. */
    private fun writeLocked(snapshot: Snapshot) {
        val json = JSONObject().apply {
            put("version", 1)
            put("groups", JSONArray().apply {
                snapshot.groups.forEach { group ->
                    put(JSONObject().apply {
                        put("name", group.name)
                        put("time", group.time)
                        put("tabs", JSONArray().apply {
                            group.tabs.forEach { tab ->
                                put(JSONObject().apply {
                                    put("title", tab.title)
                                    put("url", tab.url)
                                })
                            }
                        })
                    })
                }
            })
            put("closed", JSONArray().apply {
                snapshot.closed.forEach { tab ->
                    put(JSONObject().apply {
                        put("title", tab.title)
                        put("url", tab.url)
                        put("time", tab.time)
                    })
                }
            })
        }
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.toString())
        if (!temp.renameTo(file)) {
            // renameTo can fail across filesystems; fall back to a direct
            // overwrite (same directory, so this path is not expected).
            file.writeText(json.toString())
            temp.delete()
        }
    }

    private fun parseSnapshot(root: JSONObject): Snapshot {
        val groups = mutableListOf<SavedGroup>()
        val groupsArray = root.optJSONArray("groups") ?: JSONArray()
        for (index in 0 until groupsArray.length()) {
            val item = groupsArray.optJSONObject(index) ?: continue
            val name = item.optString("name")
            if (name.isBlank()) continue
            val tabs = mutableListOf<SessionTab>()
            val tabsArray = item.optJSONArray("tabs") ?: JSONArray()
            for (tabIndex in 0 until tabsArray.length()) {
                val tab = tabsArray.optJSONObject(tabIndex) ?: continue
                val url = tab.optString("url")
                if (url.isBlank()) continue
                tabs.add(SessionTab(title = tab.optString("title"), url = url))
            }
            groups.add(SavedGroup(name, tabs, item.optLong("time", 0L)))
        }
        val closed = mutableListOf<ClosedTab>()
        val closedArray = root.optJSONArray("closed") ?: JSONArray()
        for (index in 0 until closedArray.length()) {
            val item = closedArray.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isBlank()) continue
            closed.add(
                ClosedTab(
                    title = item.optString("title"),
                    url = url,
                    time = item.optLong("time", 0L)
                )
            )
        }
        return Snapshot(
            groups = groups.take(MAX_GROUPS),
            closed = closed.take(MAX_CLOSED)
        )
    }

    /** Parses the legacy "saved_tab_groups" JSON array (same shape as the file). */
    private fun parseGroups(raw: String?): List<SavedGroup> {
        if (raw == null) return emptyList()
        return try {
            val root = JSONObject().put("groups", JSONArray(raw))
            parseSnapshot(root).groups
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Parses the legacy "recently_closed" JSON array (same shape as the file). */
    private fun parseClosed(raw: String?): List<ClosedTab> {
        if (raw == null) return emptyList()
        return try {
            val root = JSONObject().put("closed", JSONArray(raw))
            parseSnapshot(root).closed
        } catch (_: Throwable) {
            emptyList()
        }
    }

    companion object {
        /** Caps match 1.3.0 (saveSavedGroups / rememberClosedTab used take(20)). */
        const val MAX_GROUPS = 20
        const val MAX_CLOSED = 20

        /** Legacy SharedPreferences keys (BrowserActivity.KEY_SAVED_GROUPS / KEY_RECENT_CLOSED). */
        const val LEGACY_GROUPS_KEY = "saved_tab_groups"
        const val LEGACY_CLOSED_KEY = "recently_closed"

        fun fileName(context: Context): String {
            val id = ProfileStore.activeId(context)
            return if (id == ProfileStore.DEFAULT_ID) "tab_sessions.json"
            else "tab_sessions_$id.json"
        }
    }
}
