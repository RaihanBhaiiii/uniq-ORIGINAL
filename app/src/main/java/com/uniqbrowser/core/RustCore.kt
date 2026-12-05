package com.uniqbrowser.core

/**
 * JNI bridge to the Rust core (`rust-core`, packaged as libuniqcore.so).
 *
 * Every call returns null when the library is missing or the core rejects its input, and
 * the Kotlin caller then runs its own implementation. That keeps debug builds without
 * cargo, and devices where the library failed to load, working exactly as before.
 */
internal object RustCore {

    val available: Boolean = try {
        System.loadLibrary("uniqcore")
        true
    } catch (_: Throwable) {
        false
    }

    // Instance methods on a Kotlin object: the JNI symbols are
    // Java_com_uniqbrowser_core_RustCore_<name> in rust-core/src/lib.rs.
    private external fun nativeMergeHistory(
        local: String,
        remote: String,
        clearedAt: Long,
        limit: Int
    ): String

    private external fun nativeMergeBookmarks(local: String, remote: String): String

    private external fun nativeVersion(): String

    /** Version of the loaded core, or "" when it is not available. */
    fun version(): String =
        if (!available) "" else try {
            nativeVersion()
        } catch (_: Throwable) {
            ""
        }

    /**
     * Merges local and remote history in Rust. Returns the merged JSON array
     * (`{title, url, time, visits}` newest first), or null to use the Kotlin fallback.
     */
    fun mergeHistory(local: String, remote: String, clearedAt: Long, limit: Int): String? {
        if (!available) return null
        return try {
            nativeMergeHistory(local, remote, clearedAt, limit).takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Merges local and remote bookmarks in Rust. Returns the merged JSON array, or null to
     * use the Kotlin fallback.
     */
    fun mergeBookmarks(local: String, remote: String): String? {
        if (!available) return null
        return try {
            nativeMergeBookmarks(local, remote).takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }
}
