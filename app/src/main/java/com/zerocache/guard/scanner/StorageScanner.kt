package com.zerocache.guard.scanner

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.UserManager
import android.os.storage.StorageManager
import android.provider.Settings
import android.util.Log
import com.zerocache.guard.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** One installed package and its storage footprint (per-user totals summed). */
data class PackageCacheInfo(
    val packageName: String,
    val label: String,
    val cacheBytes: Long,
    val dataBytes: Long,
    val appBytes: Long,
    val isSystem: Boolean,
    val isSelf: Boolean,
    val whitelisted: Boolean
)

/**
 * Immutable telemetry snapshot published as StateFlow. `packages` is sorted by
 * cacheBytes descending — index 0 is the worst offender.
 */
data class StorageSnapshot(
    val timestamp: Long = 0L,
    val totalBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val allocatableBytes: Long = 0L,
    val appBytesTotal: Long = 0L,
    val dataBytesTotal: Long = 0L,
    val cacheBytesTotal: Long = 0L,
    val packages: List<PackageCacheInfo> = emptyList(),
    val hasUsageStatsPermission: Boolean = false
) {
    companion object {
        fun empty(): StorageSnapshot = StorageSnapshot(timestamp = System.currentTimeMillis())
    }
}

/**
 * Module 2 — storage & cache telemetry.
 *
 * Data sources:
 *  - [StorageStatsManager.queryStatsForPackage] for per-package cacheBytes /
 *    dataBytes / appBytes (requires the PACKAGE_USAGE_STATS appop).
 *  - [StorageManager.getUuidForPath] / [getTotalBytes] / [getFreeBytes] /
 *    [getAllocatableBytes] for volume math; StatFs is the fallback when the
 *    StorageManager calls throw on an OEM build.
 *
 * Whitelisted packages stay in the list (whitelist only blocks cleanup engines).
 */
class StorageScanner(
    private val context: Context,
    private val settingsRepository: SettingsRepository
) {

    private val appOps = context.getSystemService(AppOpsManager::class.java)
    private val storageStatsManager = context.getSystemService(StorageStatsManager::class.java)
    private val storageManager = context.getSystemService(StorageManager::class.java)
    private val userManager = context.getSystemService(UserManager::class.java)
    private val packageManager: PackageManager = context.packageManager

    private val scanMutex = Mutex()

    private val _snapshot = MutableStateFlow(StorageSnapshot.empty())
    val snapshotFlow: StateFlow<StorageSnapshot> = _snapshot.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanningFlow: StateFlow<Boolean> = _isScanning.asStateFlow()

    /** PACKAGE_USAGE_STATS appop check (API 29+: unsafeCheckOpNoThrow). */
    fun hasUsageStatsPermission(): Boolean {
        val ops = appOps ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** Settings fallback intent used by the UI permission card. */
    fun usageAccessSettingsIntent(): Intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

    /**
     * Runs a full scan and publishes the result. Serialised with a mutex so the
     * watchdog loop, the WorkManager worker and pull-to-refresh never race.
     */
    suspend fun refresh(): StorageSnapshot = scanMutex.withLock {
        _isScanning.value = true
        try {
            val snapshot = scan()
            _snapshot.value = snapshot
            snapshot
        } finally {
            _isScanning.value = false
        }
    }

    /** Instantly reflects a whitelist toggle without re-querying StorageStats. */
    fun applyWhitelistDelta(packageName: String, whitelisted: Boolean) {
        _snapshot.value = _snapshot.value.let { snap ->
            snap.copy(
                packages = snap.packages.map { info ->
                    if (info.packageName == packageName) {
                        info.copy(whitelisted = whitelisted)
                    } else {
                        info
                    }
                }
            )
        }
    }

    private suspend fun scan(): StorageSnapshot = withContext(Dispatchers.IO) {
        val statsGranted = hasUsageStatsPermission()
        val whitelist = settingsRepository.settingsSnapshot().whitelist

        // --- volume math -------------------------------------------------
        val dataDir = Environment.getDataDirectory()
        var totalBytes = 0L
        var freeBytes = 0L
        var allocatableBytes = 0L
        try {
            val uuid: UUID = storageManager!!.getUuidForPath(dataDir)
            totalBytes = storageManager.getTotalBytes(uuid)
            freeBytes = storageManager.getFreeBytes(uuid)
            allocatableBytes = try {
                storageManager.getAllocatableBytes(uuid)
            } catch (t: Throwable) {
                freeBytes
            }
        } catch (t: Throwable) {
            Log.w(TAG, "StorageManager volume query failed, StatFs fallback: ${t.message}")
            val stat = StatFs(dataDir.path)
            totalBytes = stat.totalBytes
            freeBytes = stat.availableBytes
            allocatableBytes = freeBytes
        }

        // --- per-package stats -------------------------------------------
        val packages = ArrayList<PackageCacheInfo>(128)
        if (statsGranted && storageStatsManager != null && totalBytes > 0L) {
            val users = try {
                userManager?.userProfiles ?: listOf(Process.myUserHandle())
            } catch (t: Throwable) {
                listOf(Process.myUserHandle())
            }
            val installed = try {
                packageManager.getInstalledPackages(0)
            } catch (t: Throwable) {
                Log.w(TAG, "getInstalledPackages failed: ${t.message}")
                emptyList()
            }

            val dataVolumeUuid: UUID = try {
                storageManager!!.getUuidForPath(dataDir)
            } catch (t: Throwable) {
                UUID(0L, 0L)
            }

            for (pkgInfo in installed) {
                val appInfo: ApplicationInfo = pkgInfo.applicationInfo ?: continue
                var cacheBytes = 0L
                var dataBytes = 0L
                var appBytes = 0L
                for (user in users) {
                    try {
                        val stats = storageStatsManager.queryStatsForPackage(
                            dataVolumeUuid,
                            pkgInfo.packageName,
                            user
                        )
                        // cacheBytes covers internal + external cache dirs of the
                        // package; appBytes is code/so/apk; dataBytes excludes cache.
                        cacheBytes += stats.cacheBytes
                        dataBytes += stats.dataBytes
                        appBytes += stats.appBytes
                    } catch (e: PackageManager.NameNotFoundException) {
                        break // package not installed for this user
                    } catch (e: SecurityException) {
                        break // appop revoked mid-scan
                    } catch (t: Throwable) {
                        // Some OEM ROMs throw on clone profiles; skip that user.
                    }
                }
                val label = try {
                    appInfo.loadLabel(packageManager).toString()
                } catch (t: Throwable) {
                    pkgInfo.packageName
                }
                packages += PackageCacheInfo(
                    packageName = pkgInfo.packageName,
                    label = label,
                    cacheBytes = cacheBytes,
                    dataBytes = dataBytes,
                    appBytes = appBytes,
                    isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    isSelf = pkgInfo.packageName == context.packageName,
                    whitelisted = pkgInfo.packageName in whitelist
                )
            }
        } else {
            Log.w(TAG, "Usage stats not granted — publishing volume stats only")
        }

        packages.sortWith(compareByDescending { it.cacheBytes })

        StorageSnapshot(
            timestamp = System.currentTimeMillis(),
            totalBytes = totalBytes,
            freeBytes = freeBytes,
            allocatableBytes = allocatableBytes,
            appBytesTotal = packages.sumOf { it.appBytes },
            dataBytesTotal = packages.sumOf { it.dataBytes },
            cacheBytesTotal = packages.sumOf { it.cacheBytes },
            packages = packages,
            hasUsageStatsPermission = statsGranted
        )
    }

    companion object {
        private const val TAG = "ZeroCacheScanner"
    }
}
