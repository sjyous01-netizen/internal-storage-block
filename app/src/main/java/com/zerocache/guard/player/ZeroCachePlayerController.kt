package com.zerocache.guard.player

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PositionInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.zerocache.guard.core.CacheWiper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** UI-facing playback state published by [ZeroCachePlayerController]. */
data class PlaybackUiState(
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val url: String? = null,
    val ramBudgetBytes: Int = RamOnlyDefaults.DEFAULT_BUDGET_BYTES,
    val lastError: String? = null
)

/** Callbacks the controller pushes to its owner (the ViewModel). */
fun interface PlaybackEventListener {
    fun onPlaybackChanged(state: PlaybackUiState)
}

/**
 * Module 1 controller — owns the ExoPlayer instance and the RAM-only pipeline.
 *
 * Disk-persistence kill list (all intentionally ABSENT):
 *  - SimpleCache / CacheDataSource / NoOpCacheEvictor / LeastRecentlyUsedCacheEvictor
 *  - DefaultHttpDataSource (its only temp-file behaviour, cache usage, is therefore absent)
 *  - DatabaseProvider / StandaloneDatabaseProvider
 *  - coil disk cache (see ZeroCacheApp.newImageLoader: diskCache(null))
 *
 * Lifecycle wipe hooks (Module 1 requirement): every onPause / onStop /
 * seek / release path frees ring slabs, clears player queues (stop + clearMediaItems)
 * and deletes any file inside cacheDir / externalCacheDir / codeCacheDir /
 * noBackupFilesDir via [CacheWiper] (keystore/auth files excluded there).
 */
@OptIn(UnstableApi::class)
class ZeroCachePlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    ramBudgetBytes: Int = RamOnlyDefaults.DEFAULT_BUDGET_BYTES,
    private val listener: PlaybackEventListener? = null
) {

    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    private var allocator = RamBudgetAllocator(ramBudgetBytes)
    private var factory = RamOnlyDataSourceFactory(allocator)

    private var player: ExoPlayer? = null
    private var seekFlushJob: Job? = null

    @Volatile
    private var currentBudgetBytes: Int =
        ramBudgetBytes.coerceIn(RamOnlyDefaults.MIN_BUDGET_BYTES, RamOnlyDefaults.MAX_BUDGET_BYTES)

    private val playbackState = MutableStateFlow(
        PlaybackUiState(ramBudgetBytes = currentBudgetBytes)
    )
    val playbackStateFlow: StateFlow<PlaybackUiState> = playbackState.asStateFlow()

    val isPlaying: Boolean
        get() = player?.isPlaying == true

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            publish { it.copy(isPlaying = isPlaying) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            publish { s ->
                s.copy(isLoading = playbackState == Player.STATE_BUFFERING)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "playback error", error)
            val rootCause = generateSequence<Throwable>(error) { it.cause }.lastOrNull()
            publish { it.copy(isPlaying = false, lastError = "${rootCause?.message ?: error.message}") }
        }

        override fun onPositionDiscontinuity(
            oldPosition: PositionInfo,
            newPosition: PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                onUserSeek()
            }
        }
    }

    /** Starts (or switches) playback of [url] through the RAM-only pipeline. */
    fun play(url: String) {
        val trimmed = url.trim()
        require(trimmed.isNotEmpty()) { "play(): empty stream URL" }
        val p = obtainPlayer()
        publish { it.copy(url = trimmed, lastError = null, ramBudgetBytes = currentBudgetBytes) }
        p.setMediaItem(MediaItem.fromUri(trimmed))
        p.prepare()
        p.playWhenReady = true
    }

    /** Stops playback and wipes buffers + all cache directories. */
    fun stopAndWipe(reason: String) {
        player?.run {
            stop()
            clearMediaItems()
        }
        factory.flushAll()
        publish { it.copy(isPlaying = false, isLoading = false) }
        wipeDiskCaches(reason)
    }

    /**
     * Module 1: on seek, drop buffered RAM bytes (slabs stay allocated and are
     * refilled at the new position), clear ExoPlayer's back buffer and wipe any
     * stray files from the cache roots.
     */
    fun onUserSeek() {
        seekFlushJob?.cancel()
        seekFlushJob = scope.launch {
            delay(SEEK_FLUSH_DELAY_MS)
            factory.flushAll()
            wipeDiskCaches("seek")
            Log.i(TAG, "seek: RAM buffers flushed, disk caches wiped")
        }
    }

    /** Activity onPause / background: no playback continues, RAM is flushed. */
    fun onAppPaused() {
        player?.playWhenReady = false
        factory.flushAll()
        wipeDiskCaches("app_pause")
    }

    /** Activity onStop: stop playback, clear queues, wipe everything. */
    fun onAppStopped() {
        stopAndWipe("app_stop")
    }

    /**
     * Applies a new RAM budget (UI slider 16-64 MB). A live player cannot be
     * resized in place, so it is stopped and the pipeline is rebuilt; playback
     * resumes with the next play() call.
     */
    fun applyRamBudget(newBudgetBytes: Int) {
        val clamped = newBudgetBytes.coerceIn(
            RamOnlyDefaults.MIN_BUDGET_BYTES,
            RamOnlyDefaults.MAX_BUDGET_BYTES
        )
        if (clamped == currentBudgetBytes) return
        currentBudgetBytes = clamped
        // The player cannot be re-pointed at a new MediaSourceFactory safely,
        // so tear it down completely; the next play() rebuilds everything.
        seekFlushJob?.cancel()
        try {
            player?.run {
                removeListener(playerListener)
                stop()
                release()
            }
        } catch (_: Exception) {
        }
        player = null
        factory.releaseAll()
        factory.shutdown()
        allocator = RamBudgetAllocator(clamped)
        factory = RamOnlyDataSourceFactory(allocator)
        publish { it.copy(isPlaying = false, ramBudgetBytes = clamped) }
        Log.i(TAG, "RAM budget changed to ${clamped shr 20} MB; pipeline rebuilt")
    }

    /** Full teardown: release player, free all slabs, wipe cache roots. */
    fun release() {
        seekFlushJob?.cancel()
        try {
            player?.run {
                removeListener(playerListener)
                stop()
                release()
            }
        } catch (_: Exception) {
        }
        player = null
        factory.shutdown()
        wipeDiskCaches("release")
        publish { PlaybackUiState(ramBudgetBytes = currentBudgetBytes) }
    }

    /** Exposes the live player instance to the UI layer (PlayerView binding). */
    fun peekPlayer(): ExoPlayer? = player

    private fun obtainPlayer(): ExoPlayer {
        player?.let { return it }
        val built = ExoPlayer.Builder(context)
            .setLoadControl(RamBudgetLoadControl(currentBudgetBytes))
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .setSeekBackIncrementMs(5_000)
            .setSeekForwardIncrementMs(5_000)
            .build()
        built.setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
        built.addListener(playerListener)
        player = built
        return built
    }

    private fun publish(transform: (PlaybackUiState) -> PlaybackUiState) {
        val next = transform(playbackState.value)
        playbackState.value = next
        listener?.onPlaybackChanged(next)
    }

    private fun wipeDiskCaches(reason: String) {
        scope.launch {
            try {
                CacheWiper.wipeAppCaches(context, reason)
            } catch (t: Throwable) {
                Log.w(TAG, "wipeDiskCaches($reason) failed: ${t.message}")
            }
        }
    }

    companion object {
        private const val TAG = "ZeroCachePlayer"
        private const val SEEK_FLUSH_DELAY_MS = 400L
    }
}
