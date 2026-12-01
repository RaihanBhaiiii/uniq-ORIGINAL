package com.uniqbrowser.refactor

/**
 * Pure-Kotlin download filename helpers (v1.4.0).
 *
 * Used by the download auto-rename feature. In 1.3.0 the only dedup
 * logic was DownloadCenter.uniqueFile, which worked on java.io.File and
 * produced "base (1).ext" names; this object is the testable core of
 * that rule — it works on names and on a set of already-used names, with
 * no Android classes and no filesystem access, so it is covered by
 * plain JVM tests (see DownloadNameHelperTest).
 *
 * Callers: sanitise the suggested name with [sanitize], then resolve
 * collisions with [uniqueName] against the names already present in the
 * target folder (or the in-progress download list). DownloadCenter
 * keeps its File-based uniqueFile for the actual file creation; the
 * two must agree on the "(n)" numbering, and they do.
 */
object DownloadNameHelper {

    /** Maximum filename length (bytes are not counted; chars are). */
    const val MAX_LENGTH = 200

    private val ILLEGAL_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    /**
     * Makes [name] safe to use as a filename on Android / Windows:
     * characters illegal on either platform and ASCII control characters
     * become '_', surrounding whitespace and trailing dots/spaces are
     * stripped (Windows rejects names ending in '.' or ' '), and the
     * result is capped at [MAX_LENGTH] characters with the extension
     * preserved. A name that sanitises to nothing becomes "download".
     * The extension itself is never altered apart from truncation.
     */
    fun sanitize(name: String): String {
        val replaced = buildString(name.length) {
            for (ch in name) {
                append(
                    if (ch in ILLEGAL_CHARS || ch.code < 0x20 || ch.code == 0x7F) '_' else ch
                )
            }
        }
        val cleaned = replaced.trim().trimEnd('.', ' ')
        if (cleaned.isEmpty()) return "download"
        if (cleaned.length <= MAX_LENGTH) return cleaned
        val (base, extension) = split(cleaned)
        if (extension.isEmpty()) return cleaned.take(MAX_LENGTH)
        val keepBase = MAX_LENGTH - extension.length - 1
        if (keepBase <= 0) return cleaned.take(MAX_LENGTH)
        return base.take(keepBase) + "." + extension
    }

    /**
     * Splits [name] into base and extension at the last dot. There is no
     * extension when the name has no dot, starts with a dot (".hidden"),
     * or ends with a dot ("file."). The dot itself is not included in
     * either part.
     */
    fun split(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return name to ""
        return name.substring(0, dot) to name.substring(dot + 1)
    }

    /**
     * Returns a name that does not collide with [existing], using the
     * same numbering DownloadCenter.uniqueFile used in 1.3.0:
     * "report.pdf" -> "report (1).pdf" -> "report (2).pdf", and
     * "notes" -> "notes (1)". [desired] is returned unchanged when it
     * is free. At most 99 numbered variants are tried; if all are taken
     * the "(100)" form is returned as a deterministic last resort (the
     * caller should still check the filesystem before writing).
     */
    fun uniqueName(desired: String, existing: Set<String>): String =
        uniqueName(desired) { candidate -> candidate in existing }

    /** Same as [uniqueName] with a caller-supplied existence check. */
    fun uniqueName(desired: String, exists: (String) -> Boolean): String {
        if (!exists(desired)) return desired
        val (base, extension) = split(desired)
        for (index in 1..99) {
            val candidate = if (extension.isEmpty()) {
                "$base ($index)"
            } else {
                "$base ($index).$extension"
            }
            if (!exists(candidate)) return candidate
        }
        return if (extension.isEmpty()) "$base (100)" else "$base (100).$extension"
    }
}
