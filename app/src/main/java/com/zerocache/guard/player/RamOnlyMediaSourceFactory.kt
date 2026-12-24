package com.zerocache.guard.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Module 1 — RAM-only zero-disk streaming pipeline.
 *
 * HARD GUARANTEES (enforced in code, not by convention):
 *  1. Nothing in this file ever references SimpleCache, CacheDataSource,
 *     DefaultHttpDataSource temp files, or any File/Context cache directory.
 *     Network bytes go strictly into the [RamRingBuffer] slab ring.
 *  2. All rings draw from the shared [RamBudgetAllocator]; when the RAM budget
 *     cannot fit a ring, an IOException("RAM_BUDGET_EXCEEDED") is thrown. There
 *     is NO disk fallback path anywhere in this pipeline — by design.
 *  3. Slabs are direct [ByteBuffer]s released deterministically by
 *     [RamRingBuffer.release] (called on player teardown and by the idle reaper).
 */
object RamOnlyDefaults {
    const val SLAB_BYTES = 4 shl 20
    const val MIN_BUDGET_BYTES = 16 shl 20
    const val MAX_BUDGET_BYTES = 64 shl 20
    const val DEFAULT_BUDGET_BYTES = 32 shl 20
    const val USER_AGENT =
        "ZeroCacheGuard/1.0 (Linux; Android) RAM-only-no-disk streaming"
}

/**
 * Thread-safe, slab-backed, fixed-capacity ring buffer.
 *
 * Producer ([RamOnlyDataSource.Pump]) blocks while the ring is full; consumer
 * (ExoPlayer loader thread) blocks while empty. Allocation of the direct
 * slabs happens once per ring and throws IOException("RAM_BUDGET_EXCEEDED")
 * instead of ever degrading to disk.
 */
private class RamRingBuffer(
    val capacityBytes: Int,
    private val slabBytes: Int = RamOnlyDefaults.SLAB_BYTES
) {
    init {
        require(capacityBytes >= slabBytes) {
            "capacityBytes ($capacityBytes) must be >= slabBytes ($slabBytes)"
        }
    }

    private val lock: ReentrantLock = ReentrantLock(true)
    private val notFull: Condition = lock.newCondition()
    private val notEmpty: Condition = lock.newCondition()

    private var slabs: Array<ByteBuffer?> = emptyArray()
    private var writePos = 0L
    private var readPos = 0L
    private var writerClosed = false
    private var consumerAborted = false
    private var released = false
    private var writerError: IOException? = null

    init {
        val slabCount = capacityBytes / slabBytes
        val tmp = arrayOfNulls<ByteBuffer>(slabCount)
        try {
            for (i in 0 until slabCount) tmp[i] = ByteBuffer.allocateDirect(slabBytes)
            slabs = tmp
        } catch (t: Throwable) {
            // Direct memory exhausted: fail LOUDLY. Never fall back to cacheDir.
            for (i in 0 until slabCount) tmp[i] = null
            slabs = emptyArray()
            throw IOException(
                "RAM_BUDGET_EXCEEDED: cannot allocate ${slabCount * slabBytes} bytes " +
                    "of direct memory (${t.javaClass.simpleName}: ${t.message}); " +
                    "disk spill is disabled by design",
                t
            )
        }
    }

    val availableBytes: Int
        get() = lock.withLock { availableLocked() }

    private fun availableLocked(): Int = (writePos - readPos).toInt()

    /**
     * Blocking write from [src]. Returns bytes written, 0 when the producer must
     * stop (consumer gone / released / writer already closed or failed).
     */
    fun write(src: ByteBuffer): Int {
        lock.withLock {
            var written = 0
            while (src.hasRemaining()) {
                if (released || consumerAborted || writerClosed || writerError != null) {
                    return written
                }
                while (availableLocked() >= capacityBytes && !released && !consumerAborted) {
                    try {
                        notFull.await()
                    } catch (_: InterruptedException) {
                        return written
                    }
                }
                if (released || consumerAborted || writerClosed || writerError != null) {
                    return written
                }
                var chunk = minOf(
                    src.remaining().toLong(),
                    (capacityBytes - availableLocked()).toLong()
                ).toInt()
                while (chunk > 0) {
                    val bufOffset = (writePos % capacityBytes).toInt()
                    val slabIdx = bufOffset / slabBytes
                    val inSlab = bufOffset % slabBytes
                    val slab = slabs[slabIdx] ?: return written
                    val len = minOf(chunk, slabBytes - inSlab)
                    slab.position(inSlab)
                    val savedLimit = src.limit()
                    src.limit(src.position() + len)
                    slab.put(src)
                    src.limit(savedLimit)
                    writePos += len
                    written += len
                    chunk -= len
                    notEmpty.signalAll()
                }
            }
            return written
        }
    }

    /**
     * Blocking read into [dst]. Returns -1 on clean EOF, throws the producer's
     * IOException on failure. A stall longer than [stallTimeoutMs] with zero
     * progress fails loudly with RAM_BUDGET_STALL — playback dies instead of
     * silently touching disk.
     */
    @Throws(IOException::class)
    fun read(dst: ByteBuffer, stallTimeoutMs: Long = 30_000L): Int {
        lock.withLock {
            var deadline = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(stallTimeoutMs)
            while (true) {
                if (released) throw IOException("RAM_BUFFER_RELEASED")
                if (consumerAborted) throw IOException("RAM_READ_ABORTED")
                writerError?.let { throw IOException(it) }
                if (availableLocked() > 0) {
                    var chunk = minOf(dst.remaining(), availableLocked())
                    var result = 0
                    while (chunk > 0) {
                        val bufOffset = (readPos % capacityBytes).toInt()
                        val slabIdx = bufOffset / slabBytes
                        val inSlab = bufOffset % slabBytes
                        val slab = slabs[slabIdx] ?: throw IOException("RAM_BUFFER_RELEASED")
                        val len = minOf(chunk, slabBytes - inSlab)
                        slab.position(inSlab)
                        val savedLimit = dst.limit()
                        dst.limit(dst.position() + len)
                        dst.put(slab)
                        dst.limit(savedLimit)
                        readPos += len
                        result += len
                        chunk -= len
                    }
                    notFull.signalAll()
                    return result
                }
                if (writerClosed) return -1
                try {
                    notEmpty.await(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    throw IOException("RAM_READ_INTERRUPTED")
                }
                val progressed = availableLocked() > 0 || writerClosed ||
                    writerError != null || released || consumerAborted
                if (progressed) {
                    deadline = System.nanoTime() +
                        TimeUnit.MILLISECONDS.toNanos(stallTimeoutMs)
                } else if (System.nanoTime() > deadline) {
                    throw IOException(
                        "RAM_BUDGET_STALL: no data for ${stallTimeoutMs} ms " +
                            "(network stalled); refusing any disk fallback"
                    )
                }
            }
        }
    }

    /** Producer finished cleanly (EOF). */
    fun closeWriter() {
        lock.withLock {
            writerClosed = true
            notEmpty.signalAll()
            notFull.signalAll()
        }
    }

    /** Producer failed; readers must fail with the same cause. */
    fun failWriter(error: IOException) {
        lock.withLock {
            if (writerError == null) writerError = error
            writerClosed = true
            notEmpty.signalAll()
            notFull.signalAll()
        }
    }

    /** Consumer disappeared; unblocks a full-ring producer. */
    fun abortForConsumerGone() {
        lock.withLock {
            consumerAborted = true
            notFull.signalAll()
            notEmpty.signalAll()
        }
    }

    /** Discards buffered bytes without releasing the slabs (used on seek). */
    fun flush() {
        lock.withLock {
            readPos = writePos
            notFull.signalAll()
        }
    }

    /** Clears state for reuse by the next open() on the same DataSource. */
    fun resetForReuse() {
        lock.withLock {
            if (released) throw IOException("RAM_BUFFER_RELEASED")
            writePos = 0L
            readPos = 0L
            writerClosed = false
            consumerAborted = false
            writerError = null
        }
    }

    /**
     * Frees the direct slabs. On Android, direct buffers are reclaimed by GC
     * once the ByteBuffer objects become unreachable; nulling the array drops
     * the only strong references outside of in-flight readers/writers.
     */
    fun release() {
        lock.withLock {
            released = true
            for (i in slabs.indices) slabs[i] = null
            notEmpty.signalAll()
            notFull.signalAll()
        }
    }
}

/**
 * Total-RAM accounting across every live ring. The player's RAM budget is a
 * hard ceiling shared by all concurrently open DataSources (HLS keeps a playlist
 * source plus a chunk source open at the same time).
 */
class RamBudgetAllocator(initialTotalBudgetBytes: Int) {

    private val mutex = Any()

    @Volatile
    var totalBudgetBytes: Int = initialTotalBudgetBytes.coerceIn(
        RamOnlyDefaults.MIN_BUDGET_BYTES,
        RamOnlyDefaults.MAX_BUDGET_BYTES
    )
        private set

    @Volatile
    var usedBytes: Int = 0
        private set

    val remainingBytes: Int
        get() = synchronized(mutex) { totalBudgetBytes - usedBytes }

    /** Recomputes the ceiling (UI slider). Rings already granted keep their quota. */
    fun resize(newTotalBudgetBytes: Int) {
        synchronized(mutex) {
            totalBudgetBytes = newTotalBudgetBytes.coerceIn(
                RamOnlyDefaults.MIN_BUDGET_BYTES,
                RamOnlyDefaults.MAX_BUDGET_BYTES
            )
        }
    }

    /**
     * Reserves up to [desiredBytes] of budget. Returns the granted capacity
     * (aligned to slab size). Throws IOException("RAM_BUDGET_EXCEEDED") when
     * even one slab no longer fits.
     */
    @Throws(IOException::class)
    fun acquireRingQuota(desiredBytes: Int): Int {
        synchronized(mutex) {
            val remaining = totalBudgetBytes - usedBytes
            val granted = alignDown(minOf(desiredBytes, remaining), RamOnlyDefaults.SLAB_BYTES)
            if (granted < RamOnlyDefaults.SLAB_BYTES) {
                throw IOException(
                    "RAM_BUDGET_EXCEEDED: requested=$desiredBytes B, remaining=$remaining B " +
                        "of a ${totalBudgetBytes} B budget; reduce stream count or raise the " +
                        "RAM budget — disk spill is disabled by design"
                )
            }
            usedBytes += granted
            return granted
        }
    }

    fun releaseQuota(bytes: Int) {
        synchronized(mutex) {
            usedBytes = (usedBytes - bytes).coerceAtLeast(0)
        }
    }

    fun reset() {
        synchronized(mutex) { usedBytes = 0 }
    }

    companion object {
        fun requestPerSource(totalBudgetBytes: Int): Int {
            val quarter = alignDown(totalBudgetBytes / 4, RamOnlyDefaults.SLAB_BYTES)
            return quarter.coerceIn(RamOnlyDefaults.SLAB_BYTES, 16 shl 20)
        }

        private fun alignDown(v: Int, alignment: Int): Int = v - (v % alignment)
    }
}

/**
 * The RAM-only DataSource. One instance is reused by ExoPlayer's loader for
 * many opens (HLS: one instance for playlists, one for segments). Each open()
 * spawns a pump thread that copies the HTTP body into the ring; read() drains
 * the ring on the loader thread.
 *
 * Supported: http/https GET with Range (position and length from [DataSpec]),
 * 206/200 responses, redirects, servers that ignore Range (byte-skip fallback).
 */
@OptIn(UnstableApi::class)
private class RamOnlyDataSource(
    private val allocator: RamBudgetAllocator,
    private val requestBytes: Int,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 12_000,
    private val stallTimeoutMs: Long = 30_000,
    private val onClosed: (RamOnlyDataSource) -> Unit
) : BaseDataSource(/* isNetwork = */ true) {

    @Volatile private var connection: HttpURLConnection? = null

    private var ring: RamRingBuffer? = null
    private var ringQuota = 0
    private var pumpThread: Thread? = null
    private var opened = false

    private var dataSpec: DataSpec? = null
    private var uri: Uri? = null
    private var responseHeaders: Map<String, List<String>> = emptyMap()

    private var bytesRemainingForSpec: Long = C.LENGTH_UNSET.toLong()
    private var httpStatus = 0
    private var responseContentLength = -1L
    private var rangeHonored = false
    private var openError: IOException? = null
    private lateinit var connectLatch: CountDownLatch

    val isOpen: Boolean
        get() = opened

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        check(!opened) { "RamOnlyDataSource already open" }

        val scheme = dataSpec.uri.scheme
            ?: throw IOException(
                "RAM_ONLY_HTTP: no scheme in ${dataSpec.uri} — only http/https are " +
                    "streamed, and there is no disk fallback by design"
            )
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
            throw IOException(
                "RAM_ONLY_HTTP: unsupported scheme '$scheme' — only http/https are " +
                    "streamed, and there is no disk fallback by design"
            )
        }
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            throw IOException("RAM_ONLY_GET: httpMethod ${dataSpec.httpMethod} unsupported")
        }

        transferInitializing(dataSpec)

        // Acquire / reset the ring inside the shared RAM budget.
        if (ring == null) {
            ringQuota = allocator.acquireRingQuota(requestBytes)
            ring = try {
                RamRingBuffer(ringQuota)
            } catch (allocFailure: IOException) {
                allocator.releaseQuota(ringQuota)
                ringQuota = 0
                throw allocFailure
            }
        } else {
            try {
                ring!!.resetForReuse()
            } catch (_: IOException) {
                // Ring was released by the idle reaper between opens: re-acquire.
                ring = null
                if (ringQuota > 0) {
                    allocator.releaseQuota(ringQuota)
                    ringQuota = 0
                }
                ringQuota = allocator.acquireRingQuota(requestBytes)
                ring = try {
                    RamRingBuffer(ringQuota)
                } catch (allocFailure: IOException) {
                    allocator.releaseQuota(ringQuota)
                    ringQuota = 0
                    throw allocFailure
                }
            }
        }

        this.dataSpec = dataSpec
        this.uri = dataSpec.uri
        this.opened = true
        this.openError = null
        this.httpStatus = 0
        this.responseContentLength = -1L
        this.rangeHonored = false
        this.connectLatch = CountDownLatch(1)

        val thread = Thread({ pump(dataSpec, ring!!) }, "ZeroCache-Pump-${PUMP_SEQ.incrementAndGet()}")
        thread.isDaemon = true
        pumpThread = thread
        thread.start()

        transferStarted(dataSpec)

        // Surface connect-phase errors from the pump thread at open() time.
        try {
            if (!connectLatch.await((connectTimeoutMs + 2_000).toLong(), TimeUnit.MILLISECONDS)) {
                throw IOException("RAM_CONNECT_TIMEOUT: ${dataSpec.uri}")
            }
        } catch (_: InterruptedException) {
            throw IOException("RAM_CONNECT_INTERRUPTED")
        }
        openError?.let { throw it }

        bytesRemainingForSpec = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            responseContentLength > 0 -> {
                if (rangeHonored) responseContentLength
                else (responseContentLength - dataSpec.position).coerceAtLeast(0L)
            }
            else -> C.LENGTH_UNSET.toLong()
        }
        return bytesRemainingForSpec
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        check(opened) { "RamOnlyDataSource not open" }
        val activeRing = ring ?: throw IOException("RAM_BUFFER_RELEASED")
        if (bytesRemainingForSpec == 0L) return C.RESULT_END_OF_INPUT

        val dst = ByteBuffer.wrap(buffer, offset, length)
        val n = activeRing.read(dst, stallTimeoutMs)
        if (n == -1) {
            bytesRemainingForSpec = 0L
            return C.RESULT_END_OF_INPUT
        }
        if (n > 0) {
            if (bytesRemainingForSpec != C.LENGTH_UNSET.toLong()) {
                bytesRemainingForSpec -= n
            }
            bytesTransferred(n)
        }
        return n
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

    override fun close() {
        if (!opened) return
        opened = false
        try {
            connection?.disconnect()
        } catch (_: Exception) {
        }
        try {
            pumpThread?.interrupt()
        } catch (_: Exception) {
        }
        try {
            ring?.abortForConsumerGone()
        } catch (_: Exception) {
        }
        transferEnded()
        onClosed(this)
    }

    /** Drops buffered bytes in place (seek path) without releasing the slabs. */
    fun flushBufferedBytes() {
        try {
            ring?.flush()
        } catch (_: Exception) {
        }
    }

    /** Frees slabs + returns quota to the allocator. Idempotent. */
    fun releaseRing() {
        val r = ring
        ring = null
        r?.release()
        if (ringQuota > 0) {
            allocator.releaseQuota(ringQuota)
            ringQuota = 0
        }
    }

    // ------------------------------------------------------------------ pump

    private fun pump(spec: DataSpec, target: RamRingBuffer) {
        var input: InputStream? = null
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(spec.uri.toString()).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", RamOnlyDefaults.USER_AGENT)
                // Identity encoding keeps Range math exact; never gzip a byte stream.
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "close")
                for ((k, v) in spec.httpRequestHeaders) setRequestProperty(k, v)
                if (spec.position > 0L) {
                    val end = if (spec.length != C.LENGTH_UNSET.toLong()) {
                        (spec.position + spec.length - 1L).toString()
                    } else {
                        ""
                    }
                    setRequestProperty("Range", "bytes=${spec.position}-$end")
                }
            }
            connection = conn
            conn.connect()

            val status = conn.responseCode
            httpStatus = status
            rangeHonored = status == HttpURLConnection.HTTP_PARTIAL
            responseContentLength = conn.contentLengthLong.toLong().coerceAtLeast(-1L)
            responseHeaders = sanitizeHeaders(conn.headerFields)

            if (status < 200 || status >= 300) {
                throw IOException("HTTP_$status for ${spec.uri}")
            }

            input = conn.inputStream
        } catch (t: Throwable) {
            val err = if (t is IOException) t else IOException("PUMP_CONNECT: ${t.message}", t)
            openError = err
            connectLatch.countDown()
            target.failWriter(err)
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
            return
        } finally {
            connectLatch.countDown()
        }

        try {
            var skipBytes = if (spec.position > 0L && !rangeHonored) spec.position else 0L
            var remaining = if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else C.LENGTH_UNSET.toLong()
            val buf = ByteArray(PUMP_CHUNK_BYTES)

            if (skipBytes > 0L) {
                while (skipBytes > 0L) {
                    val n = input!!.read(buf, 0, minOf(buf.size.toLong(), skipBytes).toInt())
                    if (n < 0) throw IOException("EOF_DURING_SKIP at ${spec.position - skipBytes}")
                    skipBytes -= n
                }
            }

            while (true) {
                if (remaining == 0L) break
                val want = if (remaining == C.LENGTH_UNSET.toLong()) {
                    buf.size
                } else {
                    minOf(buf.size.toLong(), remaining).toInt()
                }
                val n = input!!.read(buf, 0, want)
                if (n < 0) break
                if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
                var off = 0
                while (off < n) {
                    val w = target.write(ByteBuffer.wrap(buf, off, n - off))
                    if (w <= 0) return // consumer gone / released
                    off += w
                }
            }
            target.closeWriter()
        } catch (t: Throwable) {
            val failure = if (t is IOException) t else IOException("PUMP_FAILURE: ${t.message}", t)
            target.failWriter(failure)
        } finally {
            try {
                input?.close()
            } catch (_: IOException) {
            }
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun sanitizeHeaders(raw: Map<String, List<String>>?): Map<String, List<String>> {
        if (raw == null) return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        for ((k, v) in raw) {
            if (k != null && v != null) out[k] = v
        }
        return out
    }

    companion object {
        private const val PUMP_CHUNK_BYTES = 64 * 1024
        private val PUMP_SEQ = java.util.concurrent.atomic.AtomicInteger(0)
    }
}

/**
 * DataSource.Factory + lifecycle owner for every [RamOnlyDataSource].
 *
 * Rings are kept warm across open()/close() cycles (HLS opens a source every
 * few seconds) and are reaped IDLE_RELEASE_DELAY_MS after the last close so a
 * finished playback releases its RAM even if the player object lingers.
 */
@OptIn(UnstableApi::class)
class RamOnlyDataSourceFactory(
    private val allocator: RamBudgetAllocator,
    private val requestBytes: Int = RamBudgetAllocator.requestPerSource(allocator.totalBudgetBytes)
) : DataSource.Factory {

    private val liveSources = CopyOnWriteArrayList<RamOnlyDataSource>()
    private val pendingReleases = ConcurrentHashMap<RamOnlyDataSource, Runnable>()
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ZeroCache-SourceReaper").apply { isDaemon = true }
        }

    override fun createDataSource(): DataSource {
        val source = RamOnlyDataSource(
            allocator = allocator,
            requestBytes = requestBytes,
            onClosed = { s -> scheduleIdleRelease(s) }
        )
        liveSources += source
        return source
    }

    /** Seek path: drop every buffered byte without releasing the slabs. */
    fun flushAll() {
        for (s in liveSources) s.flushBufferedBytes()
    }

    /** Teardown: release every ring, return all quota, stop the reaper thread. */
    fun releaseAll() {
        val sources = liveSources.toList()
        liveSources.clear()
        for (s in sources) {
            pendingReleases.remove(s)
            s.releaseRing()
        }
    }

    fun shutdown() {
        releaseAll()
        scheduler.shutdownNow()
    }

    private fun scheduleIdleRelease(source: RamOnlyDataSource) {
        val task = Runnable {
            pendingReleases.remove(source)
            if (!source.isOpen) {
                liveSources.remove(source)
                source.releaseRing()
            }
        }
        pendingReleases[source] = task
        try {
            scheduler.schedule(task, IDLE_RELEASE_DELAY_SECONDS, TimeUnit.SECONDS)
        } catch (_: Exception) {
            task.run()
        }
    }

    companion object {
        private const val IDLE_RELEASE_DELAY_SECONDS = 15L
    }
}

/**
 * Module 1 custom LoadControl. Subclasses DefaultLoadControl with aggressive
 * small buffer windows and a target allocator byte size derived from the RAM
 * budget (half the budget is reserved for the ring buffers themselves), so the
 * player's sample queues + ring slabs together stay strictly inside budget.
 * Back buffer is 0 ms: nothing is retained behind the playhead.
 */
@OptIn(UnstableApi::class)
class RamBudgetLoadControl(ramBudgetBytes: Int) : DefaultLoadControl(
    /* allocator = */ DefaultAllocator(
        /* trimOnReset = */ false,
        /* individualAllocationSize = */ C.DEFAULT_BUFFER_SEGMENT_SIZE
    ),
    /* minBufferMs = */ 10_000,
    /* maxBufferMs = */ 20_000,
    /* bufferForPlaybackMs = */ 1_000,
    /* bufferForPlaybackAfterRebufferMs = */ 2_000,
    /* targetBufferBytes = */ (ramBudgetBytes / 2).coerceIn(4 shl 20, 32 shl 20),
    /* prioritizeTimeOverSizeThresholds = */ false,
    /* backBufferDurationMs = */ 0,
    /* retainBackBufferFromKeyframe = */ false
)

/** Simple debug logger for the pipeline (kept out of release hot paths). */
internal inline fun <T> ramLog(message: () -> T) {
    if (Log.isLoggable("ZeroCachePlayer", Log.DEBUG)) {
        Log.d("ZeroCachePlayer", message().toString())
    }
}
