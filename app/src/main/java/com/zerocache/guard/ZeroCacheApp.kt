package com.zerocache.guard

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import com.zerocache.guard.cleaner.CachePurgeOrchestrator
import com.zerocache.guard.cleaner.ShizukuCacheCleaner
import com.zerocache.guard.core.CacheWiper
import com.zerocache.guard.data.SettingsRepository
import com.zerocache.guard.scanner.StorageScanner
import com.zerocache.guard.watchdog.CacheTrimWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Manual DI container (Hilt intentionally skipped — see root build.gradle.kts).
 * Single instance created in [ZeroCacheApp.onCreate].
 */
class AppContainer(private val app: ZeroCacheApp) {
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsRepository: SettingsRepository = SettingsRepository(app)
    val storageScanner: StorageScanner = StorageScanner(app, settingsRepository)
    val shizukuCleaner: ShizukuCacheCleaner = ShizukuCacheCleaner(app)
    val purgeOrchestrator: CachePurgeOrchestrator =
        CachePurgeOrchestrator(app, storageScanner, shizukuCleaner, settingsRepository)
}

/**
 * Application entry point.
 *
 *  - Module 4 self-purge hook: Application.onCreate wipes all four cache roots.
 *  - Schedules the periodic CacheTrimWorker (WorkManager on-demand init).
 *  - Creates notification channels.
 *  - Module 1: Coil ImageLoader with DISK CACHE DISABLED — thumbnails live in
 *    an in-memory LruCache only, matching the zero-disk policy of the player.
 */
class ZeroCacheApp : Application(), Configuration.Provider, ImageLoaderFactory {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)

        // Module 4: self-purge on every process start.
        container.applicationScope.launch {
            try {
                val freed = CacheWiper.wipeAppCaches(this@ZeroCacheApp, "app_onCreate")
                Log.i(TAG, "onCreate self-purge freed ${freed} bytes")
            } catch (t: Throwable) {
                Log.w(TAG, "onCreate self-purge failed: ${t.message}")
            }
        }

        createNotificationChannels()
        CacheTrimWorker.schedule(this)
        Log.i(TAG, "ZeroCache Guard initialized")
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.INFO)
            .build()

    /** Coil RAM-only loader: diskCache(null) + small memory LRU. */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .diskCache(null) // zero-disk policy
            .memoryCache(
                MemoryCache.Builder(this)
                    .maxSizePercent(0.04) // ~4% of heap
                    .build()
            )
            .respectCacheHeaders(false)
            .crossfade(false)
            .build()

    private fun createNotificationChannels() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_WATCHDOG,
                getString(R.string.notification_channel_watchdog),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_watchdog_desc)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CLEAN,
                getString(R.string.notification_channel_clean),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_clean_desc)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                getString(R.string.notification_channel_alerts),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notification_channel_alerts_desc)
            }
        )
    }

    companion object {
        private const val TAG = "ZeroCacheApp"
        const val CHANNEL_WATCHDOG = "zerocache_watchdog"
        const val CHANNEL_CLEAN = "zerocache_clean_progress"
        const val CHANNEL_ALERTS = "zerocache_alerts"
    }
}
