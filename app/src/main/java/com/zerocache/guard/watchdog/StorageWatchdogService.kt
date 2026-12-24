package com.zerocache.guard.watchdog

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.zerocache.guard.cleaner.PurgeReason
import com.zerocache.guard.common.Format
import com.zerocache.guard.core.NotificationActionReceiver
import com.zerocache.guard.ZeroCacheApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Module 4 — real-time storage watchdog.
 *
 * Foreground service (specialUse subtype "storage-watchdog"; dataSync permission
 * also declared so the type can be switched without manifest edits — dataSync is
 * capped at 6 h by Android 15 which is why specialUse is the default here).
 *
 * Poll loop (15-60 s, DataStore-configurable) plus a dynamically registered
 * ACTION_DEVICE_STORAGE_LOW receiver for instant reaction. Triggers:
 *   - free internal storage < Min Free GB (default 4 GB)
 *   - this app's own cache > Cache Spike MB (default 500 MB)
 * Both paths route into CachePurgeOrchestrator (own wipe + Shizuku engine with
 * Accessibility fallback).
 *
 * OEM note (MIUI/HyperOS, ColorOS/OxygenOS): battery "optimization" freezes
 * long-running foreground services regardless of their type — users must add
 * ZeroCache Guard to the OEM's "unrestricted"/"never sleeping" app list.
 */
class StorageWatchdogService : android.app.Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private val storageLowInFlight = AtomicBoolean(false)

    private val storageLowReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_DEVICE_STORAGE_LOW && storageLowInFlight.compareAndSet(false, true)) {
                Log.w(TAG, "ACTION_DEVICE_STORAGE_LOW broadcast received")
                scope.launch {
                    try {
                        val container = (application as ZeroCacheApp).container
                        container.purgeOrchestrator.purge(PurgeReason.LOW_FREE_SPACE)
                    } catch (t: Throwable) {
                        Log.e(TAG, "storage-low purge failed: ${t.message}")
                    } finally {
                        storageLowInFlight.set(false)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        // Protected system broadcast: NOT_EXPORTED registration is safe here.
        ContextCompat.registerReceiver(
            this,
            storageLowReceiver,
            IntentFilter(Intent.ACTION_DEVICE_STORAGE_LOW),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        Log.i(TAG, "watchdog created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "com.zerocache.guard.ACTION_PURGE_NOW_NOTI") {
            scope.launch {
                try {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    for (appInfo in packageManager.getInstalledApplications(0)) {
                        if (appInfo.packageName != packageName &&
                            (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0) {
                            try { am.killBackgroundProcesses(appInfo.packageName) } catch (_: Throwable) {}
                        }
                    }
                    val container = (application as ZeroCacheApp).container
                    container.purgeOrchestrator.purge(PurgeReason.MANUAL_NUKE)
                } catch (_: Throwable) {}
            }
            return START_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startInForeground()
                if (loopJob?.isActive != true) startLoop()
            }
        }
        return START_STICKY
    }

    private fun startInForeground() {
        val notification = buildNotification("starting...", "starting...")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startLoop() {
        loopJob = scope.launch {
            while (true) {
                try {
                    val container = (application as ZeroCacheApp).container
                    val s = container.settingsRepository.settingsSnapshot()
                    val snapshot = container.storageScanner.refresh()

                    val selfCache = snapshot.packages
                        .firstOrNull { it.isSelf }?.cacheBytes ?: 0L
                    val free = snapshot.freeBytes

                    updateNotification(free, snapshot.cacheBytesTotal, selfCache, s.watchdogPollSeconds)

                    if (free < s.minFreeBytes) {
                        Log.w(TAG, "free ${Format.bytes(free)} < threshold ${Format.bytes(s.minFreeBytes)}")
                        container.purgeOrchestrator.purge(PurgeReason.LOW_FREE_SPACE)
                    } else if (selfCache > s.cacheSpikeBytes || snapshot.packages.any { !it.isSelf && it.packageName !in s.whitelist && it.cacheBytes > s.cacheSpikeBytes }) {
                        Log.w(TAG, "cache spike > ${Format.bytes(s.cacheSpikeBytes)} detected")
                        container.purgeOrchestrator.purge(PurgeReason.CACHE_SPIKE)
                    }

                    delay(s.watchdogPollSeconds.coerceIn(15, 300) * 1_000L)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "watchdog iteration failed: ${t.message}")
                    delay(15_000L)
                }
            }
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                this, 3001, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val stopIntent = Intent(this, NotificationActionReceiver::class.java)
            .setAction(NotificationActionReceiver.ACTION_STOP_WATCHDOG)
        val stopPending = PendingIntent.getBroadcast(
            this, 3002, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sdcard)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_delete,
                "Purge Now",
                PendingIntent.getService(
                    this,
                    9091,
                    Intent(this, StorageWatchdogService::class.java).apply {
                        action = "com.zerocache.guard.ACTION_PURGE_NOW_NOTI"
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentIntent)
            .addAction(0, "Stop watchdog", stopPending)
            .build()
    }

    private fun updateNotification(freeBytes: Long, trackedCacheBytes: Long, ownCacheBytes: Long, pollSeconds: Int) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val title = "Watchdog ON (every ${pollSeconds}s)"
        val text = "Free: ${Format.bytes(freeBytes)} • Tracked cache: ${Format.bytes(trackedCacheBytes)} • Own: ${Format.bytes(ownCacheBytes)}"
        manager.notify(NOTIFICATION_ID, buildNotification(title, text))
    }

    override fun onDestroy() {
        _isRunning.value = false
        try {
            unregisterReceiver(storageLowReceiver)
        } catch (_: Exception) {
        }
        loopJob?.cancel()
        scope.cancel()
        Log.i(TAG, "watchdog destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    companion object {
        private const val TAG = "ZeroCacheWatchdog"
        private const val CHANNEL_ID = "zerocache_watchdog"
        private const val NOTIFICATION_ID = 42
        const val ACTION_START = "com.zerocache.guard.action.START_WATCHDOG"
        const val ACTION_STOP = "com.zerocache.guard.action.STOP_WATCHDOG"

        private val _isRunning = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, StorageWatchdogService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            // stopService is safe from any context (no background-start rules).
            context.stopService(Intent(context, StorageWatchdogService::class.java))
        }
    }
}
