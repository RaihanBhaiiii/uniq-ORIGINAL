# Room migration path (deferred from 1.4.0)

## Why Room was NOT added in 1.4.0

Room was the natural next step for history and bookmarks — the 1.4.0
stores (`store/HistoryStore.kt`, `store/BookmarkStore.kt`) are already
SQLite tables with exactly the shape Room entities would have. It was
deliberately **not** added in this release, for three reasons:

1. **KSP plugin risk.** Room's annotation processing needs KSP
   (`com.google.devtools.ksp`) in the root build, and the KSP version
   must be pinned to the Kotlin version (2.0.21 here). A wrong pin
   breaks the build in ways that only surface at compile time.
2. **No local build verification.** This workstream could not run
   Gradle or assemble the app (CI-only verification). Adding a
   compiler plugin + a new annotation-processing dependency without
   being able to compile it locally would have meant shipping an
   unverified build change — the one class of change that can break
   every build, not just one feature.
3. **No user-visible benefit in 1.4.0.** The hand-written
   `SQLiteOpenHelper` stores already deliver the 1.4.0 goals (1000-row
   history cap, upserts, search, tombstone-preserving bookmark
   storage). Room would have changed the plumbing, not the product.

So 1.4.0 ships the SQLite tables directly, and this document records
the exact migration path so a later release can adopt Room without
re-designing the schema.

## What 1.4.0 already gives Room

| Room concept | 1.4.0 equivalent (already in the repo) |
|---|---|
| `history` entity | `HistoryStore.TABLE` (`url` PK, `title`, `time`, `visit_count`), index `idx_history_time` |
| `saved_pages` entity | `BookmarkStore.TABLE` (composite PK `(id, kind)`, `title`, `url`, `time`, `updated_at`, `deleted`, `sort_order`), indexes `idx_saved_pages_kind`, `idx_saved_pages_url` |
| Migration from prefs JSON | `HistoryStore.migrateFromPrefs()` / `BookmarkStore.migrateFromPrefs()` — idempotent, key removed only after commit |
| Per-profile databases | `HistoryStore.databaseName()` / `BookmarkStore.databaseName()` (`uniq_history[_<id>].db`, `uniq_bookmarks[_<id>].db`) |

The critical constraint for the Room migration: **the database file
names and the table/column names must not change**, or existing 1.4.0
installs lose their data. Room must open the same files.

## Steps to adopt Room (later release)

1. **Add the plugin and dependencies** (coordinator, with a local
   build to verify — do not do this in a CI-only workstream):
   - Root `build.gradle.kts`: `id("com.google.devtools.ksp") version
     "2.0.21-1.0.28" apply false` — the KSP version suffix must match
     Kotlin 2.0.21. Check the KSP release notes for the exact
     `2.0.21-*` build; if Kotlin is bumped first, re-pin KSP to it.
   - `app/build.gradle.kts`: `id("com.google.devtools.ksp")`,
     `implementation("androidx.room:room-runtime:2.7.0")`,
     `implementation("androidx.room:room-ktx:2.7.0")`,
     `ksp("androidx.room:room-compiler:2.7.0")`. (Verify the latest
     2.x version at the time; do not take 2.7.0 on trust.)
   - Run `./gradlew :app:assembleDebug` locally and confirm the
     generated `*_Impl` classes appear before pushing.
2. **Define entities matching the 1.4.0 schema exactly** (sketch
   below). Column names, types, primary keys and indices must match
   the `CREATE TABLE` statements in `HistoryStore` /
   `BookmarkStore`, so Room's schema validation passes against the
   existing databases.
3. **Define DAOs** mirroring the stores' public methods (sketch
   below). Keep the method names and semantics; `BrowserActivity`
   delegation then switches from the stores to the DAOs with no
   behaviour change.
4. **Define the database** with `version = 1` and the same file name
   per profile (the database builder needs the per-profile name —
   keep the `databaseName()` helpers). Because the schema is
   identical, **no `Migration` object is needed** for the 1.4.0 →
   Room step: Room validates the existing file and adopts it.
   (If the schema is changed at the same time, write a real
   `Migration(1, 2)` with `ALTER TABLE` statements and test it
   against a 1.4.0 database file — never `fallbackToDestructiveMigration()`.)
5. **Move the prefs migration into the Room path**: call the existing
   `migrateFromPrefs()` logic once (or re-implement it as a
   one-shot import into the DAOs) before first Room use. The prefs
   keys are already gone on devices that ran 1.4.0, so this only
   matters for devices jumping straight from ≤ 1.3.0.
6. **Delete `HistoryStore` / `BookmarkStore`** only after the DAOs
   are wired in and the manual migration test (see
   `docs/UPGRADE_1.4.md`) passes against a 1.4.0 install. Keep
   `TabSessionStore` as-is — it is a JSON document, not a table,
   and Room would add nothing for it.

## Entity / DAO sketch

```kotlin
// Entities — column names and keys MUST match the 1.4.0 CREATE TABLEs.
@Entity(
    tableName = "history",
    indices = [Index(value = ["time"])]
)
data class HistoryEntity(
    @PrimaryKey val url: String,
    val title: String = "",
    val time: Long = 0L,
    @ColumnInfo(name = "visit_count") val visitCount: Int = 1
)

@Entity(
    tableName = "saved_pages",
    primaryKeys = ["id", "kind"],
    indices = [
        Index(value = ["kind", "sort_order"]),
        Index(value = ["kind", "url"])
    ]
)
data class SavedPageEntity(
    val id: String,
    val kind: String,           // "bookmark" | "reading_list"
    val title: String = "",
    val url: String,
    val time: Long = 0L,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
    val deleted: Boolean = false,
    @ColumnInfo(name = "sort_order") val position: Int = 0
)

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history ORDER BY time DESC")
    fun loadAll(): List<HistoryEntity>

    @Query("SELECT * FROM history WHERE title LIKE :pattern ESCAPE '\\' " +
           "OR url LIKE :pattern ESCAPE '\\' ORDER BY time DESC LIMIT 100")
    fun search(pattern: String): List<HistoryEntity>

    // Upsert: repeat visits bump visit_count, as HistoryStore.record does.
    @Query("INSERT INTO history(url, title, time, visit_count) VALUES (:url, :title, :time, 1) " +
           "ON CONFLICT(url) DO UPDATE SET title = excluded.title, " +
           "time = excluded.time, visit_count = history.visit_count + 1")
    fun record(url: String, title: String, time: Long)

    @Query("DELETE FROM history WHERE url NOT IN " +
           "(SELECT url FROM history ORDER BY time DESC LIMIT 1000)")
    fun trimToCap()

    @Query("DELETE FROM history WHERE url = :url")
    fun delete(url: String)

    @Query("DELETE FROM history")
    fun clear()
}

@Dao
interface SavedPageDao {
    @Query("SELECT * FROM saved_pages WHERE kind = :kind ORDER BY sort_order ASC, time DESC")
    fun load(kind: String): List<SavedPageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(entry: SavedPageEntity)

    @Query("DELETE FROM saved_pages WHERE kind = :kind")
    fun deleteKind(kind: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(entries: List<SavedPageEntity>)   // used by replace(kind, …)

    @Query("UPDATE saved_pages SET deleted = :deleted, updated_at = :updatedAt " +
           "WHERE id = :id AND kind = :kind")
    fun setDeleted(id: String, kind: String, deleted: Boolean, updatedAt: Long)
}
```

Notes on the sketch:

- `HistoryDao.record` uses the same `ON CONFLICT … DO UPDATE`
  statement as `HistoryStore.record`, including the `visit_count`
  increment — a plain `@Insert(onConflict = REPLACE)` would reset
  the count to 1 on every repeat visit.
- `SavedPageDao` keeps `replace(kind, entries)` as
  delete-kind-then-insertAll inside a `@Transaction` wrapper; the
  per-entry `sort_order` is assigned from list order by the caller,
  as `BookmarkStore.replace` does today.
- The `deleted` column is stored as INTEGER 0/1 in SQLite; Room
  maps `Boolean` to that automatically — no converter needed.
- `TabSessionStore` has no Room equivalent in this plan; leave it
  alone.

## Risks to re-check at migration time

- KSP/Kotlin version pinning (the reason for deferral) — re-verify
  against the Kotlin version in use at that time.
- Room schema validation is strict: a column added, renamed, or
  retyped without a matching `Migration` fails at runtime on
  existing installs. Validate against a real 1.4.0 database file,
  not just a fresh install.
- Room's default threading: DAO calls on the main thread throw
  unless `allowMainThreadQueries()` is set (do not set it — call
  from a background thread or use `room-ktx` suspend DAOs /
  `Flow`). The 1.4.0 stores have the same discipline informally;
  Room enforces it.
