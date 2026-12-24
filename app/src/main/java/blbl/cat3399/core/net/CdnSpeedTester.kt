package blbl.cat3399.core.net

import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.api.video.VideoPlayKind
import blbl.cat3399.core.api.video.VideoPlayRequest
import blbl.cat3399.core.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class CdnSpeedTestStatus {
    PENDING,
    RUNNING,
    SUCCESS,
    FAILED,
}

data class CdnNodeSpeedResult(
    val node: VideoCdnNode,
    val status: CdnSpeedTestStatus = CdnSpeedTestStatus.PENDING,
    val ttfbMs: Long? = null,
    val speedMbps: Double? = null,
    val speedMBps: Double? = null,
    val bytesRead: Long = 0L,
    val error: String? = null,
)

data class CdnSpeedTestProgress(
    val sourceLabel: String?,
    val completedCount: Int,
    val totalCount: Int,
    val running: Boolean,
    val results: List<CdnNodeSpeedResult>,
    val errorMessage: String? = null,
)

object CdnSpeedTester {
    private const val TAG = "CdnSpeedTester"
    private const val RANGE_BYTES = 2L * 1024L * 1024L
    private const val PER_NODE_TIMEOUT_MS = 3_500L
    private val FALLBACK_PUBLIC_BVIDS = listOf("BV1GJ411x7h7", "BV1xx411c7mD")

    internal data class SignedTestStream(
        val label: String,
        val candidates: List<String>,
    )

    internal fun buildTargetUrlForNode(
        candidates: List<String>,
        node: VideoCdnNode,
    ): String? {
        val targetHost = node.host ?: return null
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return null
        if (node == VideoCdnNode.AKAMAI) {
            return cleaned.firstOrNull { CdnUrlRewriter.extractHost(it).equals(targetHost, ignoreCase = true) }
        }
        return CdnUrlRewriter.rewriteCandidates(
            rawCandidates = cleaned,
            preferredNode = node,
            disablePcdnMcdn = true,
        ).firstOrNull { CdnUrlRewriter.extractHost(it).equals(targetHost, ignoreCase = true) }
    }

    internal fun sortCompletedResults(results: List<CdnNodeSpeedResult>): List<CdnNodeSpeedResult> =
        results.sortedWith(
            compareBy<CdnNodeSpeedResult>(
                { it.status != CdnSpeedTestStatus.SUCCESS },
                { -(it.speedMBps ?: -1.0) },
                { it.ttfbMs ?: Long.MAX_VALUE },
            ),
        )

    fun runSpeedTest(
        nodes: List<VideoCdnNode> = VideoCdnNode.speedTestNodes,
        okHttpClient: OkHttpClient = BiliClient.cdnOkHttp,
        userAgent: String = BiliClient.prefs.userAgent,
    ): Flow<CdnSpeedTestProgress> =
        flow {
            val initialResults = nodes.map { CdnNodeSpeedResult(node = it) }
            emit(
                CdnSpeedTestProgress(
                    sourceLabel = null,
                    completedCount = 0,
                    totalCount = nodes.size,
                    running = true,
                    results = initialResults,
                ),
            )

            val stream =
                runCatching { resolveSignedTestStream() }
                    .onFailure { t ->
                        if (t is CancellationException) throw t
                        AppLog.w(TAG, "resolveSignedTestStream failed", t)
                    }
                    .getOrElse { err ->
                        emit(
                            CdnSpeedTestProgress(
                                sourceLabel = null,
                                completedCount = 0,
                                totalCount = nodes.size,
                                running = false,
                                results = initialResults,
                                errorMessage = err.message?.takeIf { it.isNotBlank() } ?: "获取测试视频流失败",
                            ),
                        )
                        return@flow
                    }

            val states = initialResults.toMutableList()
            val nodeClient =
                okHttpClient.newBuilder()
                    .connectTimeout(PER_NODE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .readTimeout(PER_NODE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .callTimeout(PER_NODE_TIMEOUT_MS * 2L + 1_000L, TimeUnit.MILLISECONDS)
                    .build()

            for (index in nodes.indices) {
                currentCoroutineContext().ensureActive()
                val node = nodes[index]
                states[index] = states[index].copy(status = CdnSpeedTestStatus.RUNNING, error = null)
                emit(
                    CdnSpeedTestProgress(
                        sourceLabel = stream.label,
                        completedCount = index,
                        totalCount = nodes.size,
                        running = true,
                        results = states.toList(),
                    ),
                )

                val targetUrl = buildTargetUrlForNode(stream.candidates, node)
                val finishedResult =
                    if (targetUrl == null) {
                        CdnNodeSpeedResult(
                            node = node,
                            status = CdnSpeedTestStatus.FAILED,
                            error = if (node == VideoCdnNode.AKAMAI) "无海外节点签名" else "无可用测试链接",
                        )
                    } else {
                        measureSingleNode(
                            node = node,
                            targetUrl = targetUrl,
                            client = nodeClient,
                            userAgent = userAgent,
                        )
                    }
                states[index] = finishedResult
                emit(
                    CdnSpeedTestProgress(
                        sourceLabel = stream.label,
                        completedCount = index + 1,
                        totalCount = nodes.size,
                        running = true,
                        results = states.toList(),
                    ),
                )
            }

            emit(
                CdnSpeedTestProgress(
                    sourceLabel = stream.label,
                    completedCount = nodes.size,
                    totalCount = nodes.size,
                    running = false,
                    results = sortCompletedResults(states),
                ),
            )
        }.flowOn(Dispatchers.IO)

    private suspend fun resolveSignedTestStream(): SignedTestStream {
        val candidateBvids = LinkedHashSet<String>()
        runCatching {
            val popular = BiliApi.popularPage(pn = 1, ps = 5)
            popular.items.mapNotNull { it.bvid.trim().takeIf(String::isNotBlank) }.forEach(candidateBvids::add)
        }.onFailure { t ->
            if (t is CancellationException) throw t
        }
        candidateBvids.addAll(FALLBACK_PUBLIC_BVIDS)

        var lastError: Throwable? = null
        val preferTryLook = !BiliClient.cookies.hasSessData()
        for (bvid in candidateBvids) {
            currentCoroutineContext().ensureActive()
            val detail =
                try {
                    BiliApi.videoDetail(bvid)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    lastError = t
                    continue
                }
            val cid = detail.cid ?: detail.pages.firstOrNull()?.cid ?: continue
            val playStream =
                try {
                    val primary =
                        BiliApi.playUrl(
                            VideoPlayRequest(
                                kind = VideoPlayKind.UGC,
                                bvid = detail.bvid,
                                aid = detail.aid,
                                cid = cid,
                                qn = 80,
                                fnval = 4048,
                                tryLook = preferTryLook,
                            ),
                        )
                    if (!primary.hasPlayableStream() && !preferTryLook) {
                        BiliApi.playUrl(
                            VideoPlayRequest(
                                kind = VideoPlayKind.UGC,
                                bvid = detail.bvid,
                                aid = detail.aid,
                                cid = cid,
                                qn = 80,
                                fnval = 4048,
                                tryLook = true,
                            ),
                        )
                    } else {
                        primary
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    lastError = t
                    continue
                }

            val urls =
                buildList {
                    playStream.dash?.videos?.forEach { addAll(it.urls) }
                    if (isEmpty()) {
                        playStream.progressive.forEach { addAll(it.urls) }
                    }
                }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

            val nonPcdn = urls.filterNot { CdnUrlRewriter.isPcdnOrMcdn(it) }
            val chosen = if (nonPcdn.isNotEmpty()) nonPcdn + (urls - nonPcdn.toSet()) else urls
            if (chosen.isNotEmpty()) {
                return SignedTestStream(
                    label = "${detail.bvid.orEmpty().ifBlank { bvid }}（${detail.title.orEmpty().take(18)}）",
                    candidates = chosen,
                )
            }
        }
        throw IllegalStateException(
            lastError?.message?.takeIf { it.isNotBlank() } ?: "未能获取到带签名的 DASH 测试流，请检查网络或登录后重试",
        )
    }

    private suspend fun measureSingleNode(
        node: VideoCdnNode,
        targetUrl: String,
        client: OkHttpClient,
        userAgent: String,
    ): CdnNodeSpeedResult {
        val request =
            Request.Builder()
                .url(targetUrl)
                .get()
                .header("Referer", "https://www.bilibili.com/")
                .header("User-Agent", userAgent)
                .header("Range", "bytes=0-${RANGE_BYTES - 1}")
                .build()
        val call = client.newCall(request)
        val jobHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
        val startedNs = System.nanoTime()
        return withContext(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    val headersNs = System.nanoTime()
                    val ttfbMs = ((headersNs - startedNs) / 1_000_000L).coerceAtLeast(1L)
                    if (!response.isSuccessful && response.code != 206) {
                        return@use CdnNodeSpeedResult(
                            node = node,
                            status = CdnSpeedTestStatus.FAILED,
                            ttfbMs = ttfbMs,
                            error = "HTTP ${response.code}",
                        )
                    }
                    val body = response.body
                        ?: return@use CdnNodeSpeedResult(
                            node = node,
                            status = CdnSpeedTestStatus.FAILED,
                            ttfbMs = ttfbMs,
                            error = "空响应",
                        )

                    var totalBytes = 0L
                    val buf = ByteArray(16 * 1024)
                    val readStartNs = System.nanoTime()
                    val deadlineNs = readStartNs + PER_NODE_TIMEOUT_MS * 1_000_000L
                    body.byteStream().use { input ->
                        try {
                            while (totalBytes < RANGE_BYTES) {
                                currentCoroutineContext().ensureActive()
                                if (System.nanoTime() >= deadlineNs) break
                                val read = input.read(buf)
                                if (read <= 0) break
                                totalBytes += read
                            }
                        } catch (e: java.io.InterruptedIOException) {
                            currentCoroutineContext().ensureActive()
                            if (totalBytes <= 0L) throw e
                        }
                    }
                    val totalElapsedNs = (System.nanoTime() - startedNs).coerceAtLeast(1_000_000L)
                    val downloadElapsedNs = (System.nanoTime() - readStartNs).coerceAtLeast(1_000_000L)
                    // Use download phase when meaningful, avoiding inflated speed on tiny fast bursts.
                    val effectiveNs = maxOf(downloadElapsedNs, totalElapsedNs / 2L)
                    val sec = effectiveNs / 1_000_000_000.0
                    val bytesPerSec = if (totalBytes > 0L) totalBytes / sec else 0.0
                    val speedMBps = bytesPerSec / (1024.0 * 1024.0)
                    val speedMbps = (bytesPerSec * 8.0) / 1_000_000.0
                    if (totalBytes <= 0L) {
                        CdnNodeSpeedResult(
                            node = node,
                            status = CdnSpeedTestStatus.FAILED,
                            ttfbMs = ttfbMs,
                            error = "无数据",
                        )
                    } else {
                        CdnNodeSpeedResult(
                            node = node,
                            status = CdnSpeedTestStatus.SUCCESS,
                            ttfbMs = ttfbMs,
                            speedMbps = speedMbps,
                            speedMBps = speedMBps,
                            bytesRead = totalBytes,
                        )
                    }
                }
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                if (t is CancellationException) throw t
                CdnNodeSpeedResult(
                    node = node,
                    status = CdnSpeedTestStatus.FAILED,
                    error = formatMeasureError(t),
                )
            } finally {
                runCatching { call.cancel() }
                jobHandle?.dispose()
            }
        }
    }

    private fun formatMeasureError(t: Throwable): String {
        val msg = t.message?.trim().orEmpty()
        return when {
            t is java.net.SocketTimeoutException -> "超时"
            msg.contains("timeout", ignoreCase = true) -> "超时"
            msg.isNotBlank() -> msg.take(24)
            else -> String.format(Locale.US, "%s", t.javaClass.simpleName)
        }
    }
}
