package com.zerocache.guard.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.zerocacheDataStore by preferencesDataStore(name = "zerocache_settings")

/**
 * Immutable application settings (Module 2/4/5 knobs) persisted in Preferences
 * DataStore. Every threshold is stored in human units (GB/MB) and surfaced in
 * bytes so call sites never repeat the conversion.
 */
data class GuardSettings(
    val minFreeBytes: Long = DEFAULT_MIN_FREE_BYTES,
    val cacheSpikeBytes: Long = DEFAULT_CACHE_SPIKE_BYTES,
    val ramBudgetBytes: Int = DEFAULT_RAM_BUDGET_BYTES,
    val autoPurgeEnabled: Boolean = true,
    val watchdogPollSeconds: Int = DEFAULT_POLL_SECONDS,
    val testStreamUrl: String = DEFAULT_TEST_STREAM,
    val thumbnailUrl: String = "",
    val whitelist: Set<String> = emptySet()
) {
    val minFreeGb: Int get() = (minFreeBytes / GB).toInt()
    val cacheSpikeMb: Int get() = (cacheSpikeBytes / MB).toInt()
    val ramBudgetMb: Int get() = ramBudgetBytes / MB

    companion object {
        const val MB = 1024L * 1024L
        const val GB = 1024L * 1024L * 1024L

        const val DEFAULT_MIN_FREE_BYTES = 4L * GB          // Module 4: 4 GB
        const val DEFAULT_CACHE_SPIKE_BYTES = 500L * MB     // Module 4: 500 MB
        const val DEFAULT_RAM_BUDGET_BYTES = 32 * (1024 * 1024) // Module 1: 32 MB
        const val MIN_RAM_BUDGET_BYTES = 16 * (1024 * 1024) // Module 1: 16 MB floor
        const val MAX_RAM_BUDGET_BYTES = 64 * (1024 * 1024) // Module 1: 64 MB ceiling
        const val DEFAULT_POLL_SECONDS = 30                 // Module 4: 15-60 s window

        // Public Mux HLS test stream (Big Buck Bunny, multi-bitrate).
        const val DEFAULT_TEST_STREAM = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        // DASH alternative for manual testing:
        // "https://storage.googleapis.com/wvmedia/clear/h264/tears/tears.mpd"
    }
}

/** DataStore-backed repository for [GuardSettings]. */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val WHITELIST = stringSetPreferencesKey("whitelist")
        val MIN_FREE_GB = intPreferencesKey("min_free_gb")
        val CACHE_SPIKE_MB = intPreferencesKey("cache_spike_mb")
        val RAM_BUDGET_MB = intPreferencesKey("ram_budget_mb")
        val AUTO_PURGE = booleanPreferencesKey("auto_purge_enabled")
        val POLL_SECONDS = intPreferencesKey("watchdog_poll_seconds")
        val TEST_STREAM_URL = stringPreferencesKey("test_stream_url")
        val THUMBNAIL_URL = stringPreferencesKey("thumbnail_url")
    }

    val settingsFlow: Flow<GuardSettings> = context.zerocacheDataStore.data
        .catch { e ->
            // Corrupted store must never crash the app: fall back to defaults.
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { p ->
            GuardSettings(
                minFreeBytes = (p[Keys.MIN_FREE_GB] ?: 4).coerceIn(1, 512) * GuardSettings.GB,
                cacheSpikeBytes = (p[Keys.CACHE_SPIKE_MB] ?: 500).coerceIn(50, 100_000) * GuardSettings.MB,
                ramBudgetBytes = (p[Keys.RAM_BUDGET_MB] ?: 32)
                    .coerceIn(16, 64) * 1024 * 1024,
                autoPurgeEnabled = p[Keys.AUTO_PURGE] ?: true,
                watchdogPollSeconds = (p[Keys.POLL_SECONDS] ?: 30).coerceIn(15, 60),
                testStreamUrl = p[Keys.TEST_STREAM_URL] ?: GuardSettings.DEFAULT_TEST_STREAM,
                thumbnailUrl = p[Keys.THUMBNAIL_URL] ?: "",
                whitelist = p[Keys.WHITELIST] ?: emptySet()
            )
        }

    suspend fun settingsSnapshot(): GuardSettings = settingsFlow.first()

    suspend fun setMinFreeGb(gb: Int) {
        context.zerocacheDataStore.edit {
            it[Keys.MIN_FREE_GB] = gb.coerceIn(1, 512)
        }
    }

    suspend fun setCacheSpikeMb(mb: Int) {
        context.zerocacheDataStore.edit {
            it[Keys.CACHE_SPIKE_MB] = mb.coerceIn(50, 100_000)
        }
    }

    suspend fun setRamBudgetMb(mb: Int) {
        context.zerocacheDataStore.edit {
            it[Keys.RAM_BUDGET_MB] = mb.coerceIn(16, 64)
        }
    }

    suspend fun setAutoPurge(enabled: Boolean) {
        context.zerocacheDataStore.edit { it[Keys.AUTO_PURGE] = enabled }
    }

    suspend fun setWatchdogPollSeconds(seconds: Int) {
        context.zerocacheDataStore.edit {
            it[Keys.WATCHDOG_POLL_SECONDS] = seconds.coerceIn(15, 60)
        }
    }

    suspend fun setTestStreamUrl(url: String) {
        context.zerocacheDataStore.edit {
            it[Keys.TEST_STREAM_URL] = url.trim().take(2048)
        }
    }

    suspend fun setThumbnailUrl(url: String) {
        context.zerocacheDataStore.edit {
            it[Keys.THUMBNAIL_URL] = url.trim().take(2048)
        }
    }

    suspend fun addWhitelisted(packageName: String) {
        context.zerocacheDataStore.edit { prefs ->
            prefs[Keys.WHITELIST] = (prefs[Keys.WHITELIST] ?: emptySet()) + packageName
        }
    }

    suspend fun removeWhitelisted(packageName: String) {
        context.zerocacheDataStore.edit { prefs ->
            prefs[Keys.WHITELIST] = (prefs[Keys.WHITELIST] ?: emptySet()) - packageName
        }
    }
}
