package com.uniqbrowser.telegram.core

/** Data-safe history merge used by every restore path. */
object HistoryMerge {
    data class Result(
        val merged: List<HistoryRecord>,
        val added: Int,
        val skippedExisting: Int,
        val skippedInvalid: Int
    )

    /**
     * Merges [remote] restored records into [local].
     *
     * - Existing local rows are never overwritten or removed, except when the
     *   final list exceeds [maxRows] (then the oldest rows by original visit
     *   time are trimmed, matching the history store cap).
     * - A remote row whose URL already exists locally is skipped.
     * - Duplicate remote rows for the same URL keep the newest one.
     * - Rows without an http(s) URL or a positive timestamp are rejected.
     */
    fun merge(
        local: List<HistoryRecord>,
        remote: List<HistoryRecord>,
        maxRows: Int = 1000
    ): Result {
        val localUrls = HashSet<String>(local.size * 2)
        local.forEach { localUrls.add(it.url) }
        val accepted = LinkedHashMap<String, HistoryRecord>()
        var skippedExisting = 0
        var skippedInvalid = 0
        for (record in remote) {
            if (!record.isValidForSync()) {
                skippedInvalid++
                continue
            }
            if (record.url in localUrls) {
                skippedExisting++
                continue
            }
            val existing = accepted[record.url]
            if (existing == null) {
                accepted[record.url] = record
            } else {
                skippedExisting++
                if (record.time > existing.time) {
                    accepted[record.url] = record
                }
            }
        }
        val combined = ArrayList<HistoryRecord>(local.size + accepted.size)
        combined.addAll(local)
        combined.addAll(accepted.values)
        val sorted = combined.sortedWith(
            compareByDescending<HistoryRecord> { it.time }.thenBy { it.url }
        )
        val limit = maxRows.coerceAtLeast(1)
        val finalList = if (sorted.size > limit) sorted.take(limit) else sorted
        return Result(
            merged = finalList,
            added = accepted.size,
            skippedExisting = skippedExisting,
            skippedInvalid = skippedInvalid
        )
    }
}
