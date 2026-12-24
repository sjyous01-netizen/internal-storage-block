package com.zerocache.guard.cleaner

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.zerocache.guard.R
import com.zerocache.guard.common.Format
import com.zerocache.guard.core.CacheWiper
import com.zerocache.guard.data.SettingsRepository
import com.zerocache.guard.scanner.StorageScanner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

enum class PurgeReason { MANUAL_NUKE, LOW_FREE_SPACE, CACHE_SPIKE, PERIODIC }

/** Outcome of one orchestrated purge run. */
data class PurgeReport(
    val reason: PurgeReason,
    val startedAtMs: Long,
    val durationMs: Long,
    val ownCacheFreedBytes: Long,
    val engine: String,
    val packagesRequested: List<String>,
    val packagesCleared: Int,
    val trimExitCode: Int?,
    val messages: List<String>
) {
    fun summary(): String = buildString {
        append("[").append(reason).append("] ")
        append("engine=").append(engine).append(", ")
        append("own freed=").append(Format.bytes(ownCacheFreedBytes)).append(", ")
        append("packages cleared=").append(packagesCleared)
            .append("/").append(packagesRequested.size)
    }
}

/**
 * Coordinates both cleanup engines (Module 3) on behalf of the watchdog
 * (Module 4), the WorkManager worker and the manual NUKE button (Module 5):
 *
 *   1. own caches are always wiped first (no privileges needed),
 *   2. Shizuku engine: volume trim + per-package `pm clear --cache`,
 *   3. Accessibility engine: enqueued when Shizuku is dead/ungranted,
 *   4. when neither engine is available, an alert notification is posted.
 *
 * Whitelisted packages (DataStore) and this app itself are never handed to the
 * privileged/accessibility engines.
 */
class CachePurgeOrchestrator(
    private val context: Context,
    private val scanner: StorageScanner,
    private val cleaner: ShizukuCacheCleaner,
    private val settingsRepository: SettingsRepository
) {

    private val purgeMutex = Mutex()

    private val _lastReport = MutableStateFlow<PurgeReport?>(null)
    val lastReportFlow: StateFlow<PurgeReport?> = _lastReport.asStateFlow()

    suspend fun purge(reason: PurgeReason): PurgeReport {
        // Overlapping runs (watchdog + manual button) are skipped, not queued.
        if (!purgeMutex.tryLock()) {
            val skipped = PurgeReport(
                reason = reason,
                startedAtMs = System.currentTimeMillis(),
                durationMs = 0,
                ownCacheFreedBytes = 0,
                engine = "skipped",
                packagesRequested = emptyList(),
                packagesCleared = 0,
                trimExitCode = null,
                messages = listOf("Another purge is already running")
            )
            return skipped
        }
        try {
            val startedAtMs = System.currentTimeMillis()
            val wallStart = SystemClock.elapsedRealtime()
            val messages = mutableListOf<String>()

            // 1) own caches — always safe, always first.
            val ownFreed = try {
                CacheWiper.wipeAppCaches(context, reason.name)
            } catch (t: Throwable) {
                messages += "own cache wipe failed: ${t.message}"
                0L
            }

            val settings = settingsRepository.settingsSnapshot()
            if (reason != PurgeReason.MANUAL_NUKE && !settings.autoPurgeEnabled) {
                val report = PurgeReport(
                    reason, startedAtMs, SystemClock.elapsedRealtime() - wallStart,
                    ownFreed, "disabled(auto-purge off)", emptyList(), 0, null,
                    messages + "Auto-purge disabled — only own caches wiped"
                )
                _lastReport.value = report
                return report
            }

            // 2) fresh telemetry to pick targets.
            val snap = try {
                scanner.refresh()
            } catch (t: Throwable) {
                messages += "scanner failed: ${t.message}"
                _lastReport.value = PurgeReport(
                    reason, startedAtMs, SystemClock.elapsedRealtime() - wallStart,
                    ownFreed, "none", emptyList(), 0, null, messages
                )
                return _lastReport.value!!
            }

            val targets = snap.packages
                .asSequence()
                .filter { !it.whitelisted && !it.isSelf }
                .filter { it.cacheBytes >= MIN_TARGET_CACHE_BYTES }
                .take(MAX_TARGETS)
                .map { it.packageName }
                .toList()

            var engine = "none"
            var trimExit: Int? = null
            var cleared = 0

            if (cleaner.isReady()) {
                // 3a) Shizuku engine.
                engine = "shizuku"
                val desiredFree = if (reason == PurgeReason.MANUAL_NUKE) {
                    snap.totalBytes // force the most aggressive trim
                } else {
                    (snap.freeBytes + settings.minFreeBytes).coerceAtMost(snap.totalBytes)
                }
                when (val trim = cleaner.trimCaches(desiredFree)) {
                    is CleanOutcome.Ok -> {
                        trimExit = 0
                        messages += "pm trim-caches OK"
                    }
                    is CleanOutcome.Failed -> {
                        trimExit = trim.code
                        messages += "pm trim-caches failed (${trim.code}): ${trim.detail}"
                    }
                    CleanOutcome.Unavailable -> messages += "Shizuku unavailable"
                }
                for (pkg in targets) {
                    when (val r = cleaner.clearPackageCache(pkg)) {
                        is CleanOutcome.Ok -> cleared++
                        is CleanOutcome.Failed -> messages += "$pkg -> exit ${r.code}"
                        CleanOutcome.Unavailable -> {
                            messages += "privileged service vanished at $pkg"
                            break
                        }
                    }
                }
            } else if (CacheAccessibilityService.isConnected()) {
                // 3b) Accessibility fallback engine.
                engine = "accessibility"
                val accepted = CacheAccessibilityService.requestStart(targets)
                messages += "accessibility engine accepted $accepted/${targets.size} packages"
            } else {
                messages += "No engine available: start Shizuku (ADB) or enable the accessibility cleaner"
                postEngineMissingNotification()
            }

            val report = PurgeReport(
                reason = reason,
                startedAtMs = startedAtMs,
                durationMs = SystemClock.elapsedRealtime() - wallStart,
                ownCacheFreedBytes = ownFreed,
                engine = engine,
                packagesRequested = targets,
                packagesCleared = cleared,
                trimExitCode = trimExit,
                messages = messages
            )
            _lastReport.value = report
            Log.i(TAG, report.summary())
            return report
        } finally {
            purgeMutex.unlock()
        }
    }

    private fun postEngineMissingNotification() {
// disabled popup:         val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context, 2001, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notification = NotificationCompat.Builder(context, ALERTS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("ZeroCache Guard: cleanup skipped")
            .setContentText("No engine available — open the app to start Shizuku or enable the Accessibility cleaner")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("No engine available — open the app to start Shizuku (ADB) or enable the Accessibility cleaner from Settings > Accessibility.")
            )
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED || Build.VERSION.SDK_INT < 33
        ) {
            try {
                NotificationManagerCompat.from(context).notify(ALERT_NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "ZeroCachePurge"
        private const val ALERTS_CHANNEL_ID = "zerocache_alerts"
        private const val ALERT_NOTIFICATION_ID = 77

        /** Packages under this cache size are ignored by the engines. */
        const val MIN_TARGET_CACHE_BYTES: Long = 2L * 1024 * 1024

        /** Cap per run: `pm` calls are fast, accessibility walks are slow. */
        const val MAX_TARGETS = 30
    }
}