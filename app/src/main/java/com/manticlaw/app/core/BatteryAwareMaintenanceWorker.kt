package com.manticlaw.app.core

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.manticlaw.app.data.local.AppDatabase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Battery-aware background maintenance worker (Google Battery-Historian & WorkManager Best Practices).
 *
 * Runs background maintenance ONLY when the device is:
 *  1. Plugged into charging power
 *  2. Battery level is not low
 *  3. Device is idle (screen off)
 *  4. Connected to an unmetered network (Wi-Fi)
 */
@HiltWorker
class BatteryAwareMaintenanceWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val database: AppDatabase,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "BatteryMaintenance"
        private const val WORK_NAME = "battery_aware_maintenance"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .setRequiresDeviceIdle(true)
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()

            val request = PeriodicWorkRequestBuilder<BatteryAwareMaintenanceWorker>(
                24,
                TimeUnit.HOURS,
                6,
                TimeUnit.HOURS // Flex interval
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Log.i(TAG, "Scheduled 24h BatteryAwareMaintenanceWorker with charging & idle constraints.")
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // runCatchingCancellable, not runCatching: a cancelled worker's
        // CancellationException must propagate — converting it to
        // Result.retry() would tell WorkManager to re-run work the system
        // deliberately cancelled.
        runCatchingCancellable {
            Log.i(TAG, "Starting battery-aware maintenance routine...")

            // 1. Clean stale image cache files (> 7 days old)
            val cacheDir = File(appContext.cacheDir, "image_cache")
            if (cacheDir.exists() && cacheDir.isDirectory) {
                val sevenDaysAgo = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
                cacheDir.listFiles()?.forEach { file ->
                    if (file.lastModified() < sevenDaysAgo) {
                        file.delete()
                    }
                }
            }

            // 2. Trim screenshot directory
            val screenshotsDir = File(appContext.filesDir, "screenshots")
            if (screenshotsDir.exists() && screenshotsDir.isDirectory) {
                val threeDaysAgo = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3)
                screenshotsDir.listFiles()?.forEach { file ->
                    if (file.lastModified() < threeDaysAgo) {
                        file.delete()
                    }
                }
            }

            // 3. Checkpoint SQLite database WAL
            database.openHelper.writableDatabase.execSQL("PRAGMA wal_checkpoint(PASSIVE)")

            Log.i(TAG, "Battery-aware maintenance completed successfully.")
            Result.success()
        }.getOrElse { e ->
            Log.w(TAG, "Battery-aware maintenance failed: ${e.message}", e)
            Result.retry()
        }
    }
}
