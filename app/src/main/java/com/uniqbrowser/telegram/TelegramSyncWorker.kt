package com.uniqbrowser.telegram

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
import com.uniqbrowser.sync.ProfileStore
import java.util.concurrent.TimeUnit

/**
 * Background history backup. WorkManager's minimum periodic interval is 15
 * minutes. Only runs when automatic backup is on, Telegram is already signed in
 * (session restored by TDLib), and the vault key is available locally.
 */
class TelegramSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val prefs = ProfileStore.prefs(context)
        if (!prefs.getBoolean(TelegramConfig.AUTO_BACKUP_PREF, true)) return Result.success()
        val manager = TelegramSyncManager(context, prefs)
        try {
            if (!manager.awaitReady()) return Result.success()
            if (manager.localDataKeyOrNull() == null) return Result.success()
            val result = manager.syncNow(manual = false)
            return when {
                result.success -> Result.success()
                result.retryable -> Result.retry()
                else -> Result.success()
            }
        } catch (_: Throwable) {
            return Result.retry()
        } finally {
            manager.close()
        }
    }

    companion object {
        const val UNIQUE_PERIODIC_NAME = "uniq_telegram_sync_periodic"
        const val UNIQUE_ONESHOT_NAME = "uniq_telegram_sync_now"
        const val PERIODIC_INTERVAL_MINUTES = 15L

        private fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        @JvmStatic
        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<TelegramSyncWorker>(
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

        @JvmStatic
        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<TelegramSyncWorker>()
                .setConstraints(constraints())
                .setInputData(workDataOf("reason" to "manual"))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_ONESHOT_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
