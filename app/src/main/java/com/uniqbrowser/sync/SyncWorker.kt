package com.uniqbrowser.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

/**
 * Background sync worker (v1.4, workstream B).
 *
 * Runs GitHub Gist sync while the app is not in the foreground, so bookmarks,
 * history and sent tabs still propagate when the user is away. It calls ONLY
 * the public API of [BrowserSyncManager] — verified against the v1.4 base
 * (commit db6d0a1):
 *
 *   - `BrowserSyncManager(context, prefs, listener)` — public constructor;
 *     prefs come from `ProfileStore.prefs(context)` (the active profile's
 *     prefs file, exactly as BrowserActivity builds it in onCreate).
 *   - `isSignedIn(): Boolean` — skip silently when not signed in.
 *   - `syncNow()` — public; does `pullNow()` + `schedulePush()`.
 *   - `isBusy(): Boolean` / `lastError(): String` — polled to know when the
 *     async pull/push finished.
 *
 * No new public method on BrowserSyncManager was needed. `syncNow()` is
 * asynchronous (pull runs on its own thread, push is debounced 3s on the
 * main Handler), so the worker polls `isBusy()` for up to [MAX_WAIT_MS]
 * before reporting success; if the manager is still busy at the deadline
 * the worker still returns success — the in-flight sync is allowed to
 * finish in the app process, and the next periodic run picks up anything
 * left over. A failure is only reported when the manager records an error
 * AND nothing was synced; transient errors return [Result.retry] so
 * WorkManager backs off instead of burning battery.
 *
 * Schedule: periodic 15 minutes — the WorkManager minimum — with a network
 * constraint (any network; Gist sync is small). Expedited one-shot work is
 * available for "sync now" from the sync panel. Requires approved dep
 * androidx.work:work-runtime-ktx:2.10.0 (coordinator adds it).
 *
 * Wiring (see INTEGRATION_B.md): call [enqueuePeriodic] once from
 * BrowserActivity.onCreate (after `sync = BrowserSyncManager(...)`, line
 * 357) and [enqueueNow] from the sync panel's "Sync now" action. No
 * manifest entry is needed — WorkManager's provider is merged from the
 * library manifest.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val UNIQUE_PERIODIC_NAME = "uniq14_sync_periodic"
        const val UNIQUE_ONESHOT_NAME = "uniq14_sync_now"

        /** WorkManager's minimum periodic interval — do not lower it. */
        const val PERIODIC_INTERVAL_MINUTES = 15L

        /** How long to wait for the async pull/push to settle. */
        const val MAX_WAIT_MS = 60_000L
        private const val POLL_MS = 1_000L

        private fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Idempotent: safe to call on every app start. */
        @JvmStatic
        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                PERIODIC_INTERVAL_MINUTES, TimeUnit.MINUTES
            )
                .setConstraints(constraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        /** Expedited one-shot sync (e.g. "Sync now" button). */
        @JvmStatic
        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints())
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf("uniq14_sync_reason" to "manual"))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_ONESHOT_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }

    override suspend fun doWork(): Result {
        val context = applicationContext
        val manager = try {
            BrowserSyncManager(
                context,
                ProfileStore.prefs(context),
                NoOpSyncListener
            )
        } catch (_: Throwable) {
            return Result.failure()
        }
        if (!manager.isSignedIn()) {
            // Nothing to sync; success so the periodic schedule is not
            // poisoned by retries for a signed-out user.
            return Result.success()
        }
        val lastSyncedBefore = try {
            manager.health().lastSyncedAt
        } catch (_: Throwable) {
            0L
        }
        try {
            manager.syncNow()
        } catch (_: Throwable) {
            return Result.retry()
        }
        // syncNow() is async: wait for the pull/push to settle.
        val deadline = System.currentTimeMillis() + MAX_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            val busy = try {
                manager.isBusy()
            } catch (_: Throwable) {
                false
            }
            if (!busy) break
        }
        val error = try {
            manager.lastError()
        } catch (_: Throwable) {
            ""
        }
        val synced = try {
            manager.health().lastSyncedAt > lastSyncedBefore
        } catch (_: Throwable) {
            false
        }
        return when {
            error.isNotBlank() && !synced -> Result.retry()
            else -> Result.success()
        }
    }

    /** Listener that does nothing: the worker has no UI to update. */
    private object NoOpSyncListener : BrowserSyncManager.Listener {
        override fun onSyncStateChanged() {}
        override fun onRemoteApplied(received: List<ReceivedTab>) {}
        override fun onAccountChanged() {}
    }
}
