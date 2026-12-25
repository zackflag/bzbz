@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package blbl.cat3399.feature.player.engine

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.CdnUrlRewriter
import blbl.cat3399.core.net.VideoCdnNode
import blbl.cat3399.feature.player.CdnFailoverState
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.roundToLong

internal object MultiConnectionHostLedger {
    private const val ENTRY_TTL_MS = 90_000L
    private const val SLOW_PRUNE_RATIO = 6.0
    private const val SLOW_REPROBE_MS = 60_000L
    private const val BASE_BACKOFF_MS = 3_000L
    private const val MAX_BACKOFF_MS = 60_000L
    private const val RATE_LIMIT_COOLDOWN_MS = 180_000L

    private data class HostStats(
        var ewmaBytesPerSec: Double = 0.0,
        var sampleCount: Int = 0,
        var lastUpdatedMs: Long = 0L,
        var consecutiveFailures: Int = 0,
        var blockedUntilMs: Long = 0L,
        var slowPrunedUntilMs: Long = 0L,
    )

    private val statsByHost = ConcurrentHashMap<String, HostStats>()
    private val rateLimitCooldownUntilMs = AtomicLong(0L)
    private val roundRobinCursor = AtomicInteger(0)

    fun isRateLimitCoolingDown(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < rateLimitCooldownUntilMs.get()

    fun rateLimitRemainingSec(nowMs: Long = System.currentTimeMillis()): Long =
        ((rateLimitCooldownUntilMs.get() - nowMs) / 1000L).coerceAtLeast(0L)

    fun markRateLimited(nowMs: Long = System.currentTimeMillis()) {
        rateLimitCooldownUntilMs.set(nowMs + RATE_LIMIT_COOLDOWN_MS)
    }

    fun recordSuccess(
        host: String,
        bytes: Long,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val key = host.trim().lowercase(Locale.US)
        if (key.isEmpty() || bytes <= 0L) return
        val safeSec = durationMs.coerceAtLeast(1L) / 1000.0
        val sampleBps = bytes / safeSec
        val entry = getOrCreateStats(key)
        synchronized(entry) {
            entry.ewmaBytesPerSec =
                if (entry.sampleCount == 0 || nowMs - entry.lastUpdatedMs > ENTRY_TTL_MS) {
                    sampleBps
                } else {
                    entry.ewmaBytesPerSec * 0.65 + sampleBps * 0.35
                }
            entry.sampleCount++
            entry.lastUpdatedMs = nowMs
            entry.consecutiveFailures = 0
            entry.blockedUntilMs = 0L
            entry.slowPrunedUntilMs = 0L
        }
        pruneSlowHostsLocked(nowMs)
    }

    fun recordFailure(
        host: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val key = host.trim().lowercase(Locale.US)
        if (key.isEmpty()) return
        val entry = getOrCreateStats(key)
        synchronized(entry) {
            entry.consecutiveFailures++
            val shift = (entry.consecutiveFailures - 1).coerceAtMost(5)
            val backoff = (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
            entry.blockedUntilMs = nowMs + backoff
            entry.lastUpdatedMs = nowMs
        }
    }

    fun estimatedAggregateBytesPerSec(
        hosts: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        var best = 0.0
        for (h in hosts) {
            val st = statsByHost[h.trim().lowercase(Locale.US)] ?: continue
            val speed =
                synchronized(st) {
                    if (nowMs - st.lastUpdatedMs <= ENTRY_TTL_MS) st.ewmaBytesPerSec else 0.0
                }
            if (speed > best) best = speed
        }
        return best
    }

    fun pickCandidateIndex(
        candidates: List<String>,
        excludeIndices: Set<Int> = emptySet(),
        preferFirstForHead: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        if (candidates.isEmpty()) return -1
        if (preferFirstForHead && 0 !in excludeIndices) {
            val firstHost = CdnUrlRewriter.extractHost(candidates[0]).orEmpty()
            if (!isBlocked(firstHost, nowMs)) return 0
        }

        val eligible = ArrayList<Int>(candidates.size)
        val nonBlockedFallback = ArrayList<Int>(candidates.size)
        for (i in candidates.indices) {
            if (i in excludeIndices) continue
            val host = CdnUrlRewriter.extractHost(candidates[i]).orEmpty()
            if (isBlocked(host, nowMs)) continue
            nonBlockedFallback.add(i)
            if (!isSlowPruned(host, nowMs)) {
                eligible.add(i)
            }
        }
        val pool =
            when {
                eligible.isNotEmpty() -> eligible
                nonBlockedFallback.isNotEmpty() -> nonBlockedFallback
                else -> candidates.indices.filterNot { it in excludeIndices }
            }
        if (pool.isEmpty()) return -1
        if (pool.size == 1) return pool[0]

        // Prefer unprobed candidates early so ledger learns fast; once sampled, pick weighted by speed.
        val unprobed =
            pool.firstOrNull { idx ->
                val host = CdnUrlRewriter.extractHost(candidates[idx]).orEmpty()
                val st = statsByHost[host]
                st == null || synchronized(st) { st.sampleCount == 0 || nowMs - st.lastUpdatedMs > ENTRY_TTL_MS }
            }
        if (unprobed != null) return unprobed

        var bestIdx = pool[0]
        var bestSpeed = -1.0
        val start = ((roundRobinCursor.getAndIncrement() % pool.size) + pool.size) % pool.size
        for (offset in pool.indices) {
            val idx = pool[(start + offset) % pool.size]
            val host = CdnUrlRewriter.extractHost(candidates[idx]).orEmpty()
            val speed = statsByHost[host]?.let { synchronized(it) { it.ewmaBytesPerSec } } ?: 0.0
            if (speed > bestSpeed * 1.15) {
                bestSpeed = speed
                bestIdx = idx
            }
        }
        return bestIdx
    }

    private fun getOrCreateStats(key: String): HostStats {
        statsByHost[key]?.let { return it }
        val created = HostStats()
        return statsByHost.putIfAbsent(key, created) ?: created
    }

    private fun isBlocked(host: String, nowMs: Long): Boolean {
        val st = statsByHost[host] ?: return false
        return synchronized(st) { nowMs < st.blockedUntilMs }
    }

    private fun isSlowPruned(host: String, nowMs: Long): Boolean {
        val st = statsByHost[host] ?: return false
        return synchronized(st) { nowMs < st.slowPrunedUntilMs }
    }

    private fun pruneSlowHostsLocked(nowMs: Long) {
        var fastest = 0.0
        for (st in statsByHost.values) {
            synchronized(st) {
                if (st.sampleCount >= 2 && nowMs - st.lastUpdatedMs <= ENTRY_TTL_MS && st.ewmaBytesPerSec > fastest) {
                    fastest = st.ewmaBytesPerSec
                }
            }
        }
        if (fastest <= 0.0) return
        val threshold = fastest / SLOW_PRUNE_RATIO
        for (st in statsByHost.values) {
            synchronized(st) {
                if (st.sampleCount >= 2 && nowMs - st.lastUpdatedMs <= ENTRY_TTL_MS && st.ewmaBytesPerSec < threshold) {
                    st.slowPrunedUntilMs = nowMs + SLOW_REPROBE_MS
                }
            }
        }
    }

    internal fun resetForTest() {
        statsByHost.clear()
        rateLimitCooldownUntilMs.set(0L)
        roundRobinCursor.set(0)
    }
}

internal object MultiConnectionPlanner {
    data class ContentRange(
        val start: Long,
        val endInclusive: Long,
        val totalLength: Long?,
    )

    const val MIN_ACCELERATE_LENGTH_BYTES = 192L * 1024L
    const val FIRST_CHUNK_BYTES = 64L * 1024L
    const val MIN_CHUNK_BYTES = 256L * 1024L
    const val MAX_CHUNK_BYTES = 1024L * 1024L
    const val MAX_IN_FLIGHT_CHUNKS = 3
    private const val TARGET_CHUNK_DURATION_SEC = 0.7

    private val CONTENT_RANGE_REGEX =
        Regex("^bytes\\s+(\\d+)-(\\d+)/(\\*|\\d+)$", RegexOption.IGNORE_CASE)

    private val SUPPORTED_HOST_SUFFIXES =
        listOf(
            ".bilivideo.com",
            ".bilivideo.cn",
            ".bilivideo.net",
            ".akamaized.net",
        )

    fun isSupportedMediaHost(url: String): Boolean {
        val host = CdnUrlRewriter.extractHost(url) ?: return false
        return SUPPORTED_HOST_SUFFIXES.any { host.endsWith(it) }
    }

    @Suppress("UNUSED_PARAMETER")
    fun filterCandidatesForMultiConnection(
        candidates: List<String>,
        preferredNode: VideoCdnNode,
        disablePcdnMcdn: Boolean,
    ): List<String> {
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return emptyList()

        // Always exclude PCDN/MCDN from multi-connection fan-out when regular CDN URLs exist,
        // so slow PCDN fallbacks never cause head-of-line stalls in the chunk pipeline.
        val afterPcdn = cleaned.filterNot(CdnUrlRewriter::isPcdnOrMcdn).ifEmpty { cleaned }

        val pinnedHost = preferredNode.host?.trim()?.takeIf { it.isNotEmpty() }
        if (pinnedHost != null) {
            val matchingPinned =
                afterPcdn.filter { url ->
                    CdnUrlRewriter.extractHost(url).equals(pinnedHost, ignoreCase = true)
                }
            if (matchingPinned.isNotEmpty()) return matchingPinned
        }
        return afterPcdn
    }

    fun shouldAccelerate(
        enabled: Boolean,
        uriString: String,
        requestedLength: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!enabled) return false
        if (MultiConnectionHostLedger.isRateLimitCoolingDown(nowMs)) return false
        if (requestedLength != C.LENGTH_UNSET.toLong() && requestedLength < MIN_ACCELERATE_LENGTH_BYTES) return false
        return isSupportedMediaHost(uriString)
    }

    fun nextChunkSizeBytes(
        isFirstChunk: Boolean,
        estimatedBytesPerSec: Double,
    ): Long {
        if (isFirstChunk) return FIRST_CHUNK_BYTES
        if (estimatedBytesPerSec <= 0.0) return MIN_CHUNK_BYTES
        val target = (estimatedBytesPerSec * TARGET_CHUNK_DURATION_SEC).roundToLong()
        return target.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
    }

    fun parseContentRange(header: String?): ContentRange? {
        val trimmed = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val match = CONTENT_RANGE_REGEX.matchEntire(trimmed) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        val totalToken = match.groupValues[3]
        val total =
            if (totalToken == "*") {
                null
            } else {
                val parsed = totalToken.toLongOrNull() ?: return null
                if (parsed <= end) return null
                parsed
            }
        return ContentRange(start = start, endInclusive = end, totalLength = total)
    }

    fun parseContentRangeTotalLength(header: String?): Long? {
        return parseContentRange(header)?.totalLength
    }
}

internal class MultiConnectionDataSourceFactory(
    private val okHttpClient: OkHttpClient,
    private val fallbackFactory: DataSource.Factory,
    private val candidates: List<String>,
    private val enabledProvider: () -> Boolean,
    private val preferredNodeProvider: () -> VideoCdnNode = { VideoCdnNode.AUTO },
    private val disablePcdnProvider: () -> Boolean = { false },
    private val failoverState: CdnFailoverState? = null,
    private val transferListener: TransferListener? = null,
) : DataSource.Factory {
    private val http11Client: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        okHttpClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    override fun createDataSource(): DataSource =
        MultiConnectionDataSource(
            http11Client = http11Client,
            fallbackFactory = fallbackFactory,
            candidates = candidates,
            enabledProvider = enabledProvider,
            preferredNodeProvider = preferredNodeProvider,
            disablePcdnProvider = disablePcdnProvider,
            failoverState = failoverState,
        ).also { ds ->
            transferListener?.let(ds::addTransferListener)
        }
}

internal class MultiConnectionDataSource(
    private val http11Client: OkHttpClient,
    private val fallbackFactory: DataSource.Factory,
    private val candidates: List<String>,
    private val enabledProvider: () -> Boolean,
    private val preferredNodeProvider: () -> VideoCdnNode = { VideoCdnNode.AUTO },
    private val disablePcdnProvider: () -> Boolean = { false },
    private val failoverState: CdnFailoverState? = null,
) : BaseDataSource(/* isNetwork = */ true) {
    private class ChunkTask(
        val startOffset: Long,
        val expectedLength: Long,
        val candidatesSnapshot: List<String>,
        val baseDataSpec: DataSpec,
    ) {
        val headerLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)

        @Volatile
        var httpCode: Int = -1

        @Volatile
        var totalEntityLength: Long? = null

        @Volatile
        var responseHeaders: Map<String, List<String>> = emptyMap()

        @Volatile
        var resolvedUri: Uri? = null

        @Volatile
        var bytes: ByteArray? = null

        @Volatile
        var error: IOException? = null

        @Volatile
        var rateLimited: Boolean = false

        @Volatile
        var rangeIgnored: Boolean = false

        @Volatile
        var activeCall: Call? = null

        @Volatile
        var lastAttemptedHost: String? = null

        @Volatile
        var future: Future<*>? = null

        fun cancel() {
            cancelled.set(true)
            runCatching { activeCall?.cancel() }
            runCatching { future?.cancel(true) }
            headerLatch.countDown()
            doneLatch.countDown()
        }
    }

    private var delegatedFallback: DataSource? = null
    private var activeCandidates: List<String> = emptyList()
    private var activeDataSpec: DataSpec? = null
    private var openedUri: Uri? = null
    private var openedHeaders: Map<String, List<String>> = emptyMap()

    private val closed = AtomicBoolean(false)
    private val inFlightChunks = ArrayDeque<ChunkTask>()
    private var currentChunk: ChunkTask? = null
    private var currentChunkPos: Int = 0
    private var nextScheduleOffset: Long = 0L
    private var requestEndOffsetExclusive: Long = Long.MAX_VALUE
    private var totalRemainingBytes: Long = C.LENGTH_UNSET.toLong()
    private var openedAccelerated: Boolean = false
    private var deferPrefetchUntilFirstChunkConsumed: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        closeQuietly()
        closed.set(false)
        activeDataSpec = dataSpec

        val rawUrlList =
            buildList {
                addAll(candidates)
                val specUrl = dataSpec.uri.toString()
                if (specUrl.isNotBlank() && specUrl !in this) add(0, specUrl)
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val urlList =
            MultiConnectionPlanner.filterCandidatesForMultiConnection(
                candidates = rawUrlList,
                preferredNode = preferredNodeProvider(),
                disablePcdnMcdn = disablePcdnProvider(),
            )
        activeCandidates = urlList

        val primaryUrl = urlList.firstOrNull() ?: dataSpec.uri.toString()
        if (!MultiConnectionPlanner.shouldAccelerate(enabledProvider(), primaryUrl, dataSpec.length)) {
            return openDelegatedFallback(dataSpec, alreadyInitialized = false)
        }

        val startPos = dataSpec.position.coerceAtLeast(0L)
        val requestedLen = dataSpec.length
        val initialChunkSize =
            if (requestedLen != C.LENGTH_UNSET.toLong()) {
                min(MultiConnectionPlanner.FIRST_CHUNK_BYTES, requestedLen)
            } else {
                MultiConnectionPlanner.FIRST_CHUNK_BYTES
            }

        transferInitializing(dataSpec)
        val firstChunk = scheduleChunk(startOffset = startPos, chunkSize = initialChunkSize, preferFirst = true)
        val headerReady =
            try {
                firstChunk.headerLatch.await(HEAD_CHUNK_HEADER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                firstChunk.cancel()
                inFlightChunks.clear()
                throw InterruptedIOException("Interrupted while opening multi-connection DataSource")
            }

        if (!headerReady) {
            val failedHost = firstChunk.lastAttemptedHost ?: CdnUrlRewriter.extractHost(primaryUrl).orEmpty()
            if (failedHost.isNotEmpty()) {
                MultiConnectionHostLedger.recordFailure(failedHost)
                rotateFailoverAwayFrom(failedHost)
            }
            firstChunk.cancel()
            inFlightChunks.clear()
            AppLog.w(TAG, "multi-connection head chunk timed out; falling back to single connection")
            return openDelegatedFallback(dataSpec, alreadyInitialized = true)
        }

        if (firstChunk.rateLimited || firstChunk.rangeIgnored) {
            firstChunk.cancel()
            inFlightChunks.clear()
            if (firstChunk.rateLimited) {
                MultiConnectionHostLedger.markRateLimited()
                AppLog.w(TAG, "multi-connection hit 412/429; cooling down 180s and falling back to single connection")
            }
            return openDelegatedFallback(dataSpec, alreadyInitialized = true)
        }

        val err = firstChunk.error
        if (err != null) {
            val failedHost = firstChunk.lastAttemptedHost ?: CdnUrlRewriter.extractHost(primaryUrl).orEmpty()
            if (failedHost.isNotEmpty()) {
                rotateFailoverAwayFrom(failedHost)
            }
            firstChunk.cancel()
            inFlightChunks.clear()
            return openDelegatedFallback(dataSpec, alreadyInitialized = true)
        }

        val totalLen = firstChunk.totalEntityLength
        if (totalLen == null || totalLen <= startPos) {
            firstChunk.cancel()
            inFlightChunks.clear()
            return openDelegatedFallback(dataSpec, alreadyInitialized = true)
        }

        val availableFromPos = (totalLen - startPos).coerceAtLeast(0L)
        val resolvedLength =
            if (requestedLen != C.LENGTH_UNSET.toLong()) {
                min(requestedLen, availableFromPos)
            } else {
                availableFromPos
            }

        requestEndOffsetExclusive = startPos + resolvedLength
        totalRemainingBytes = resolvedLength
        nextScheduleOffset = startPos + initialChunkSize
        openedUri = firstChunk.resolvedUri ?: dataSpec.uri
        openedHeaders = firstChunk.responseHeaders
        openedAccelerated = true

        val startedSpec = dataSpec.buildUpon().setUri(openedUri ?: dataSpec.uri).build()
        transferStarted(startedSpec)
        // Defer prefetch for LENGTH_UNSET header probes (e.g. Mp4Extractor moov/sidx sniff)
        // until the initial 64KB chunk finishes being consumed, avoiding wasted HTTP/1.1 disconnects.
        deferPrefetchUntilFirstChunkConsumed = (requestedLen == C.LENGTH_UNSET.toLong())
        if (!deferPrefetchUntilFirstChunkConsumed) {
            refillWindow()
        }
        return resolvedLength
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        delegatedFallback?.let { ds ->
            val read = ds.read(buffer, offset, length)
            if (read > 0) bytesTransferred(read)
            return read
        }

        if (closed.get()) throw InterruptedIOException("MultiConnectionDataSource closed")
        if (totalRemainingBytes == 0L) return C.RESULT_END_OF_INPUT

        while (true) {
            val active = currentChunk
            if (active != null) {
                val data = active.bytes
                if (data != null && currentChunkPos < data.size) {
                    val toCopy = min(length, data.size - currentChunkPos)
                    System.arraycopy(data, currentChunkPos, buffer, offset, toCopy)
                    currentChunkPos += toCopy
                    if (totalRemainingBytes > 0L) {
                        totalRemainingBytes = (totalRemainingBytes - toCopy).coerceAtLeast(0L)
                    }
                    bytesTransferred(toCopy)
                    if (currentChunkPos >= data.size) {
                        currentChunk = null
                        currentChunkPos = 0
                        deferPrefetchUntilFirstChunkConsumed = false
                        refillWindow()
                    }
                    return toCopy
                }
                currentChunk = null
                currentChunkPos = 0
            }

            if (totalRemainingBytes == 0L) return C.RESULT_END_OF_INPUT
            if (!deferPrefetchUntilFirstChunkConsumed || inFlightChunks.isEmpty()) {
                refillWindow()
            }

            val next = inFlightChunks.pollFirst()
            if (next == null) {
                if (totalRemainingBytes > 0L && nextScheduleOffset < requestEndOffsetExclusive) {
                    throw IOException("Multi-connection interrupted by rate-limit cooldown")
                }
                return C.RESULT_END_OF_INPUT
            }
            // Track as currentChunk before awaiting so closeQuietly() / seek interrupt always cancels it.
            currentChunk = next
            currentChunkPos = 0
            try {
                next.doneLatch.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                next.cancel()
                closeQuietly()
                throw InterruptedIOException("Interrupted while reading multi-connection chunk")
            }

            if (closed.get()) throw InterruptedIOException("MultiConnectionDataSource closed")
            if (next.rateLimited) {
                currentChunk = null
                MultiConnectionHostLedger.markRateLimited()
                AppLog.w(TAG, "multi-connection chunk hit 412/429; cooling down 180s")
                throw next.error ?: IOException("Rate limited during multi-connection read (HTTP ${next.httpCode})")
            }
            next.error?.let {
                currentChunk = null
                throw it
            }

            val chunkBytes = next.bytes
            if (chunkBytes == null || chunkBytes.isEmpty()) {
                currentChunk = null
                if (totalRemainingBytes > 0L) {
                    throw IOException("Unexpected empty chunk in multi-connection read")
                }
                return C.RESULT_END_OF_INPUT
            }
            if (!deferPrefetchUntilFirstChunkConsumed) {
                refillWindow()
            }
        }
    }

    override fun getUri(): Uri? = delegatedFallback?.uri ?: openedUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegatedFallback?.responseHeaders ?: openedHeaders

    override fun close() {
        closeQuietly()
    }

    private fun openDelegatedFallback(
        dataSpec: DataSpec,
        alreadyInitialized: Boolean,
    ): Long {
        val ds = fallbackFactory.createDataSource()
        delegatedFallback = ds
        if (!alreadyInitialized) {
            transferInitializing(dataSpec)
        }
        return try {
            val length = ds.open(dataSpec)
            val resolvedSpec = ds.uri?.let { dataSpec.buildUpon().setUri(it).build() } ?: dataSpec
            transferStarted(resolvedSpec)
            length
        } catch (t: Throwable) {
            runCatching { ds.close() }
            delegatedFallback = null
            throw t
        }
    }

    private fun refillWindow() {
        if (closed.get() || MultiConnectionHostLedger.isRateLimitCoolingDown()) return
        val hosts = activeCandidates.mapNotNull { CdnUrlRewriter.extractHost(it) }
        val estSpeed = MultiConnectionHostLedger.estimatedAggregateBytesPerSec(hosts)
        while (inFlightChunks.size < MultiConnectionPlanner.MAX_IN_FLIGHT_CHUNKS && nextScheduleOffset < requestEndOffsetExclusive) {
            val remaining = requestEndOffsetExclusive - nextScheduleOffset
            val size = min(remaining, MultiConnectionPlanner.nextChunkSizeBytes(isFirstChunk = false, estimatedBytesPerSec = estSpeed))
            if (size <= 0L) break
            scheduleChunk(startOffset = nextScheduleOffset, chunkSize = size, preferFirst = false)
            nextScheduleOffset += size
        }
    }

    private fun scheduleChunk(
        startOffset: Long,
        chunkSize: Long,
        preferFirst: Boolean,
    ): ChunkTask {
        val baseSpec = activeDataSpec ?: DataSpec(Uri.EMPTY)
        val task =
            ChunkTask(
                startOffset = startOffset,
                expectedLength = chunkSize,
                candidatesSnapshot = activeCandidates,
                baseDataSpec = baseSpec,
            )
        inFlightChunks.addLast(task)
        task.future =
            sharedExecutor.submit {
                executeChunkWithRetries(task = task, preferFirst = preferFirst)
            }
        return task
    }

    private fun executeChunkWithRetries(
        task: ChunkTask,
        preferFirst: Boolean,
    ) {
        val candidatesSnapshot = task.candidatesSnapshot
        if (candidatesSnapshot.isEmpty()) {
            task.error = IOException("No candidates available for multi-connection chunk")
            task.headerLatch.countDown()
            task.doneLatch.countDown()
            return
        }
        val triedIndices = HashSet<Int>()
        var lastError: IOException? = null
        val maxAttempts = min(MAX_CHUNK_RETRIES, candidatesSnapshot.size.coerceAtLeast(1) + 1)

        try {
            for (attempt in 0 until maxAttempts) {
                if (task.cancelled.get() || Thread.currentThread().isInterrupted) {
                    task.error = InterruptedIOException("Chunk cancelled")
                    return
                }
                val idx =
                    MultiConnectionHostLedger.pickCandidateIndex(
                        candidates = candidatesSnapshot,
                        excludeIndices = triedIndices,
                        preferFirstForHead = preferFirst && attempt == 0,
                    ).takeIf { it >= 0 } ?: 0
                triedIndices.add(idx)

                val url = candidatesSnapshot[idx]
                val host = CdnUrlRewriter.extractHost(url).orEmpty()
                if (host.isNotEmpty()) {
                    task.lastAttemptedHost = host
                }
                val endInclusive = task.startOffset + task.expectedLength - 1L
                val reqBuilder =
                    Request.Builder()
                        .url(url)
                        .get()
                for ((headerKey, headerValue) in task.baseDataSpec.httpRequestHeaders) {
                    if (headerKey.equals("Range", ignoreCase = true) ||
                        headerKey.equals("Accept-Encoding", ignoreCase = true)
                    ) {
                        continue
                    }
                    reqBuilder.header(headerKey, headerValue)
                }
                val request =
                    reqBuilder
                        .header("Accept-Encoding", "identity")
                        .header("Range", "bytes=${task.startOffset}-$endInclusive")
                        .build()

                val chunkSpec =
                    task.baseDataSpec.buildUpon()
                        .setUri(Uri.parse(url))
                        .setPosition(task.startOffset)
                        .setLength(task.expectedLength)
                        .build()

                val call = http11Client.newCall(request)
                task.activeCall = call
                if (task.cancelled.get()) {
                    call.cancel()
                    task.error = InterruptedIOException("Chunk cancelled")
                    return
                }
                val startedNs = System.nanoTime()
                try {
                    call.execute().use { response ->
                        task.httpCode = response.code
                        val headersMap = response.headers.toMultimap()
                        if (response.code == 412 || response.code == 429) {
                            task.rateLimited = true
                            task.error =
                                HttpDataSource.InvalidResponseCodeException(
                                    response.code,
                                    response.message,
                                    null,
                                    headersMap,
                                    chunkSpec,
                                    Util.EMPTY_BYTE_ARRAY,
                                )
                            return
                        }
                        if (response.code == 200) {
                            task.rangeIgnored = true
                            task.error = IOException("Server ignored Range header (HTTP 200)")
                            return
                        }
                        if (response.code != 206) {
                            if (!task.cancelled.get()) {
                                MultiConnectionHostLedger.recordFailure(host)
                            }
                            lastError =
                                HttpDataSource.InvalidResponseCodeException(
                                    response.code,
                                    response.message,
                                    null,
                                    headersMap,
                                    chunkSpec,
                                    Util.EMPTY_BYTE_ARRAY,
                                )
                            return@use
                        }

                        val contentRange = MultiConnectionPlanner.parseContentRange(response.header("Content-Range"))
                        if (contentRange == null || contentRange.start != task.startOffset) {
                            if (!task.cancelled.get()) {
                                MultiConnectionHostLedger.recordFailure(host)
                            }
                            lastError =
                                IOException(
                                    "Invalid Content-Range from $host: ${response.header("Content-Range")} expectedStart=${task.startOffset}",
                                )
                            return@use
                        }

                        val totalLen = contentRange.totalLength
                        task.totalEntityLength = totalLen
                        task.responseHeaders = headersMap
                        task.resolvedUri = Uri.parse(url)
                        task.headerLatch.countDown()

                        val body = response.body ?: throw IOException("Empty response body from $host")
                        val maxAllowedBytes = task.expectedLength.coerceIn(1L, MultiConnectionPlanner.MAX_CHUNK_BYTES)
                        val target = ByteArray(maxAllowedBytes.toInt())
                        var received = 0
                        var slowAborted = false
                        val canFailoverSlow = task.candidatesSnapshot.size > 1 && triedIndices.size < task.candidatesSnapshot.size
                        body.byteStream().use { input ->
                            while (true) {
                                if (task.cancelled.get() || Thread.currentThread().isInterrupted) {
                                    throw InterruptedIOException("Chunk download aborted")
                                }
                                if (received >= target.size) {
                                    val extra = input.read()
                                    if (extra >= 0) {
                                        throw IOException("Chunk response from $host exceeded expected length (> ${target.size})")
                                    }
                                    break
                                }
                                val toRead = minOf(16 * 1024, target.size - received)
                                val read = input.read(target, received, toRead)
                                if (read <= 0) break
                                received += read
                                if (canFailoverSlow && received < target.size) {
                                    val elapsedMsNow = (System.nanoTime() - startedNs) / 1_000_000L
                                    if (elapsedMsNow >= SLOW_CHUNK_STALL_CHECK_MS) {
                                        val bps = received * 1_000.0 / elapsedMsNow.coerceAtLeast(1L)
                                        if (bps < SLOW_CHUNK_MIN_BYTES_PER_SEC) {
                                            slowAborted = true
                                            // Cancel before closing input stream so OkHttp does not spend
                                            // up to 100ms trying to drain the stalled HTTP/1.1 body.
                                            runCatching { call.cancel() }
                                            break
                                        }
                                    }
                                }
                            }
                        }

                        if (slowAborted) {
                            if (!task.cancelled.get()) {
                                MultiConnectionHostLedger.recordFailure(host)
                            }
                            lastError = IOException("Slow chunk aborted from $host (received=$received)")
                            return@use
                        }

                        val isLegitEof = totalLen != null && (task.startOffset + received.toLong() >= totalLen)
                        if (received.toLong() < task.expectedLength && !isLegitEof) {
                            if (!task.cancelled.get()) {
                                MultiConnectionHostLedger.recordFailure(host)
                            }
                            lastError = IOException("Truncated chunk from $host: got=$received expected=${task.expectedLength}")
                            return@use
                        }

                        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                        if (!task.cancelled.get()) {
                            MultiConnectionHostLedger.recordSuccess(host = host, bytes = received.toLong(), durationMs = elapsedMs)
                        }
                        task.bytes = if (received == target.size) target else target.copyOf(received)
                        task.error = null
                        return
                    }
                } catch (t: Throwable) {
                    if (task.cancelled.get() || call.isCanceled()) {
                        task.error = (t as? IOException) ?: InterruptedIOException("Chunk cancelled")
                        return
                    }
                    val ioErr = (t as? IOException) ?: IOException("Unexpected chunk error from $host", t)
                    if (t is IOException && t !is InterruptedIOException) {
                        MultiConnectionHostLedger.recordFailure(host)
                    }
                    lastError = ioErr
                    if (t is Error) {
                        task.error = ioErr
                        throw t
                    }
                } finally {
                    task.activeCall = null
                }
            }
            task.error = lastError ?: IOException("All multi-connection chunk retries failed")
        } finally {
            task.headerLatch.countDown()
            task.doneLatch.countDown()
        }
    }

    private fun rotateFailoverAwayFrom(failedHost: String) {
        val state = failoverState ?: return
        val list = state.candidates
        if (list.size <= 1) return
        val cur = state.getPreferredIndex()
        val curHost = CdnUrlRewriter.extractHost(list.getOrNull(cur)?.toString().orEmpty()).orEmpty()
        if (!curHost.equals(failedHost, ignoreCase = true)) return
        val nextIdx =
            list.indices.firstOrNull { idx ->
                val h = CdnUrlRewriter.extractHost(list[idx].toString()).orEmpty()
                !h.equals(failedHost, ignoreCase = true)
            } ?: ((cur + 1) % list.size)
        state.prefer(nextIdx)
    }

    private fun closeQuietly() {
        val wasOpen = openedAccelerated || delegatedFallback != null
        closed.set(true)
        currentChunk?.cancel()
        currentChunk = null
        currentChunkPos = 0
        while (inFlightChunks.isNotEmpty()) {
            inFlightChunks.pollFirst()?.cancel()
        }
        delegatedFallback?.let { ds ->
            runCatching { ds.close() }
        }
        delegatedFallback = null
        openedAccelerated = false
        openedUri = null
        openedHeaders = emptyMap()
        totalRemainingBytes = C.LENGTH_UNSET.toLong()
        if (wasOpen) {
            transferEnded()
        }
    }

    companion object {
        private const val TAG = "MultiConnDataSource"
        private const val MAX_CHUNK_RETRIES = 3
        private const val HEAD_CHUNK_HEADER_TIMEOUT_SECONDS = 5L
        private const val SLOW_CHUNK_STALL_CHECK_MS = 5_000L
        private const val SLOW_CHUNK_MIN_BYTES_PER_SEC = 64.0 * 1024.0

        private val threadSeq = AtomicInteger(1)
        private val sharedExecutor: ExecutorService =
            ThreadPoolExecutor(
                12,
                16,
                30L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                ThreadFactory { runnable ->
                    Thread(runnable, "bzbz-mc-${threadSeq.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
            ).apply {
                allowCoreThreadTimeOut(true)
            }
    }
}
