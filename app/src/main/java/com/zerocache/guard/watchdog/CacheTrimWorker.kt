package com.zerocache.guard.watchdog

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.zerocache.guard.ZeroCacheApp
import com.zerocache.guard.cleaner.PurgeReason
import com.zerocache.guard.scanner.StorageSnapshot
import java.util.concurrent.TimeUnit

/**
 * Module 4 — periodic WorkManager safety net (default: every hour, minimum
 * interval enforced by WorkManager is 15 minutes).
 *
 * Runs even when the interactive watchdog service is stopped (e.g. after a
 * reboot): if free space is below the DataStore threshold or the app's own
 * caches spiked, a purge is orchestrated (Shizuku first, Accessibility fallback).
 */
class CacheTrimWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val container = (applicationContext as ZeroCacheApp).container
            val settings = container.settingsRepository.settingsSnapshot()
            val snapshot: StorageSnapshot = container.storageScanner.refresh()

            val selfCache = snapshot.packages.firstOrNull { it.isSelf }?.cacheBytes ?: 0L

            val report = when {
                snapshot.freeBytes < settings.minFreeBytes ->
                    container.purgeOrchestrator.purge(PurgeReason.LOW_FREE_SPACE)

                selfCache > settings.cacheSpikeBytes ->
                    container.purgeOrchestrator.purge(PurgeReason.CACHE_SPIKE)

                else -> null
            }

            Log.i(TAG, "periodic check: free=${snapshot.freeBytes} report=${report?.summary()}")
            Result.success()
        } catch (t: Throwable) {
            Log.e(TAG, "periodic check failed: ${t.message}", t)
            // Retry with WorkManager's default backoff on transient failures.
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "ZeroCacheTrimWorker"
        private const val UNIQUE_WORK_NAME = "zerocache_periodic_trim"

        /** Idempotent scheduling; safe to call on every Application.onCreate(). */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CacheTrimWorker>(
                1, TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(false)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
