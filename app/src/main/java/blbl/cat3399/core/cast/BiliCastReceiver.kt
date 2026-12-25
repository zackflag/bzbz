package blbl.cat3399.core.cast

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import blbl.cat3399.BlblApp
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.feature.live.LivePlayerActivity
import blbl.cat3399.feature.my.BangumiDetailActivity
import blbl.cat3399.feature.player.PlayerActivity
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

sealed interface BiliCastTarget {
    data class Vod(
        val bvid: String? = null,
        val aid: Long? = null,
        val cid: Long? = null,
        val epId: Long? = null,
        val seasonId: Long? = null,
        val startPositionMs: Long? = null,
    ) : BiliCastTarget

    data class Live(
        val roomId: Long,
    ) : BiliCastTarget
}

data class BiliCastPlaybackState(
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val title: String = "",
)

/**
 * Bridge exposed by active player activities.
 * [currentState] MUST be thread-safe (e.g. reading a volatile snapshot) because it is queried
 * directly from background `"bzbz-cast"` HTTP worker threads without touching ExoPlayer.
 */
interface BiliCastPlaybackBridge {
    fun currentState(): BiliCastPlaybackState
    fun onCastPlay()
    fun onCastPause()
    fun onCastStop()
    fun onCastSeekTo(positionMs: Long)
}

object BiliCastUriParser {
    private val BV_REGEX = Regex("(?<![0-9A-Za-z])(BV[0-9A-Za-z]{10})(?![0-9A-Za-z])", RegexOption.IGNORE_CASE)
    // Match explicit Bilibili av URLs only (avoid false-positive "AV1" codec strings in titles/metadata).
    private val AV_URL_REGEX = Regex("(?:bilibili\\.com/video/|/video/|^|\\s)av(\\d{2,})(?:[/?#\\s]|$)", RegexOption.IGNORE_CASE)
    private val EP_REGEX = Regex("/bangumi/play/ep(\\d+)", RegexOption.IGNORE_CASE)
    private val SS_REGEX = Regex("/bangumi/play/ss(\\d+)", RegexOption.IGNORE_CASE)
    private val LIVE_REGEX = Regex("live\\.bilibili\\.com/(?:h5/)?(\\d+)", RegexOption.IGNORE_CASE)
    private val QUERY_PARAM_REGEX = Regex("[?&#]([a-zA-Z0-9_]+)=([^&#\\s\"'<]+)")
    private val JSON_STR_REGEX = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"([^\"]+)\"")
    private val JSON_NUM_REGEX = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(\\d+)")

    fun parse(
        rawUri: String?,
        metadataXml: String? = null,
    ): BiliCastTarget? {
        val cleanUri = rawUri?.trim().orEmpty()
        val cleanMeta = metadataXml?.trim()?.takeIf { it.isNotEmpty() }?.let(::unescapeXml).orEmpty()
        // Prioritize primary URI so metadata descriptions mentioning live rooms or "AV1" never hijack VOD casts.
        if (cleanUri.isNotEmpty()) {
            parseSingleSource(cleanUri, allowBareAv = true)?.let { return it }
        }
        if (cleanMeta.isNotEmpty()) {
            parseSingleSource(cleanMeta, allowBareAv = false)?.let { return it }
        }
        return null
    }

    private fun parseSingleSource(
        text: String,
        allowBareAv: Boolean,
    ): BiliCastTarget? {
        val params = extractFields(text)

        val liveRoomId =
            LIVE_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["room_id"]?.toLongOrNull()
                ?: params["roomid"]?.toLongOrNull()
        if (liveRoomId != null && liveRoomId > 0L) {
            return BiliCastTarget.Live(roomId = liveRoomId)
        }

        val bvid =
            BV_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { "BV" + it.substring(2) }
                ?: params["bvid"]?.takeIf { BV_REGEX.matches(it) }?.let { "BV" + it.substring(2) }
        val aid =
            (if (allowBareAv) AV_URL_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() else null)
                ?: params["aid"]?.toLongOrNull()
                ?: params["avid"]?.toLongOrNull()
        val cid = params["cid"]?.toLongOrNull()?.takeIf { it > 0L }
        val epId =
            EP_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["ep_id"]?.toLongOrNull()
                ?: params["epid"]?.toLongOrNull()
        val seasonId =
            SS_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["season_id"]?.toLongOrNull()
                ?: params["seasonid"]?.toLongOrNull()

        val startPosMs =
            params["positionms"]?.toLongOrNull()
                ?: params["position_ms"]?.toLongOrNull()
                ?: params["seekts"]?.toLongOrNull()
                ?: params["t"]?.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
                ?: params["progress"]?.toLongOrNull()?.let { if (it > 10_000L) it else it * 1000L }

        if (bvid == null && aid == null && epId == null && seasonId == null) {
            return null
        }

        return BiliCastTarget.Vod(
            bvid = bvid,
            aid = aid?.takeIf { it > 0L },
            cid = cid,
            epId = epId?.takeIf { it > 0L },
            seasonId = seasonId?.takeIf { it > 0L },
            startPositionMs = startPosMs?.takeIf { it >= 0L },
        )
    }

    fun parseSoapHmsToMs(rawTarget: String?): Long? {
        val cleaned = rawTarget?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        cleaned.toLongOrNull()?.let { return (it * 1000L).coerceAtLeast(0L) }
        val parts = cleaned.split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val s = parts[2].toDoubleOrNull() ?: return null
        return ((h * 3600L + m * 60L) * 1000L + (s * 1000.0).toLong()).coerceAtLeast(0L)
    }

    fun formatMsToSoapHms(ms: Long): String {
        val sec = (ms.coerceAtLeast(0L) / 1000L)
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun extractFields(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in QUERY_PARAM_REGEX.findAll(text)) {
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = runCatching { URLDecoder.decode(m.groupValues[2], "UTF-8") }.getOrDefault(m.groupValues[2])
            if (v.isNotBlank() && !out.containsKey(k)) out[k] = v
        }
        for (m in JSON_STR_REGEX.findAll(text)) {
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = m.groupValues[2].trim()
            if (v.isNotBlank() && !out.containsKey(k)) out[k] = v
        }
        for (m in JSON_NUM_REGEX.findAll(text)) {
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = m.groupValues[2].trim()
            if (v.isNotBlank() && !out.containsKey(k)) out[k] = v
        }
        return out
    }

    internal fun unescapeXml(raw: String): String =
        raw.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
}

/**
 * Lightweight local-network BiliCast / DLNA UPnP MediaRenderer receiver.
 *
 * Advertises over SSDP (239.255.255.250:1900) and handles UPnP AVTransport + RenderingControl
 * SOAP requests as well as Bilibili cast URLs and JSON `/bzbz/cast` endpoint.
 */
object BiliCastReceiver {
    private const val TAG = "BiliCastReceiver"
    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val DEFAULT_HTTP_PORT = 48181
    private const val MAX_HTTP_BODY_BYTES = 256 * 1024

    private val running = AtomicBoolean(false)
    private val lifecycleGeneration = AtomicLong(0L)
    private val mainHandler: Handler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { Handler(Looper.getMainLooper()) }
    private var appContext: Context? = null
    @Volatile private var friendlyName: String = "bzbz TV"
    @Volatile private var udnUuid: String = UUID.randomUUID().toString()
    @Volatile private var boundPort: Int = 0
    @Volatile private var cachedLanIp: String? = null
    @Volatile private var activeBridge: BiliCastPlaybackBridge? = null
    @Volatile private var lastCastUri: String = ""

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var multicastSocket: MulticastSocket? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var workerPool: ExecutorService? = null
    @Volatile private var httpAcceptThread: Thread? = null
    @Volatile private var ssdpLoopThread: Thread? = null
    @Volatile internal var testLaunchTargetHook: ((BiliCastTarget) -> Unit)? = null
    @Volatile internal var testMainDispatchHook: ((() -> Unit) -> Unit)? = null

    private val SANITIZE_SOAP_ACTION_REGEX = Regex("[^A-Za-z0-9_]")
    private val VPN_OR_CELLULAR_PREFIXES = listOf("tun", "tap", "ppp", "wg", "rmnet", "ccmni", "pdp", "dummy")

    fun registerPlaybackBridge(bridge: BiliCastPlaybackBridge) {
        activeBridge = bridge
    }

    fun unregisterPlaybackBridge(bridge: BiliCastPlaybackBridge) {
        if (activeBridge === bridge) {
            activeBridge = null
        }
    }

    fun isRunning(): Boolean = running.get()

    fun statusSummary(): String {
        if (!running.get()) return "已关闭"
        val ip = cachedLanIp ?: "127.0.0.1"
        val port = boundPort.takeIf { it > 0 } ?: DEFAULT_HTTP_PORT
        return "运行中 · $ip:$port"
    }

    fun startAsync(
        context: Context,
        deviceName: String = "bzbz TV",
        onResult: ((started: Boolean, summary: String) -> Unit)? = null,
    ) {
        val appCtx = context.applicationContext
        val gen = lifecycleGeneration.incrementAndGet()
        BlblApp.launchIo {
            val ok = startBlocking(appCtx, deviceName, expectedGeneration = gen)
            val summary = statusSummary()
            if (onResult != null) {
                dispatchMain {
                    if (lifecycleGeneration.get() != gen) return@dispatchMain
                    onResult(ok, summary)
                }
            }
        }
    }

    @Synchronized
    internal fun startBlocking(
        context: Context,
        deviceName: String = "bzbz TV",
        expectedGeneration: Long? = null,
    ): Boolean {
        if (expectedGeneration != null && lifecycleGeneration.get() != expectedGeneration) {
            return false
        }
        appContext = context.applicationContext
        friendlyName = deviceName.trim().ifBlank { "bzbz TV" }
        val deviceSeed = runCatching { BiliClient.prefs.deviceUuid }.getOrNull().orEmpty().ifBlank { UUID.randomUUID().toString() }
        udnUuid = UUID.nameUUIDFromBytes("bzbz-bilicast-dmr:$deviceSeed".toByteArray(Charsets.UTF_8)).toString()
        if (running.get()) return true

        val httpSocket =
            runCatching { ServerSocket(DEFAULT_HTTP_PORT) }.getOrNull()
                ?: runCatching { ServerSocket(0) }.getOrNull()
        if (httpSocket == null) {
            runCatching { AppLog.w(TAG, "failed to bind HTTP cast port") }
            return false
        }
        serverSocket = httpSocket
        boundPort = httpSocket.localPort
        cachedLanIp = detectPreferredLanInterface()?.second?.hostAddress
        running.set(true)

        acquireMulticastLock(context.applicationContext)

        val activeGen = expectedGeneration ?: lifecycleGeneration.get()
        workerPool = createWorkerPool()
        httpAcceptThread = startHttpAcceptThread(httpSocket)
        ssdpLoopThread =
            Thread({ runSsdpLoop(activeGen) }, "bzbz-cast-ssdp").apply {
                isDaemon = true
                start()
            }
        runCatching { AppLog.i(TAG, "started name=$friendlyName port=$boundPort ip=${cachedLanIp.orEmpty()} udn=$udnUuid") }
        return true
    }

    @Synchronized
    internal fun startHttpServerForTest(
        port: Int = 0,
        deviceName: String = "bzbz TV",
    ): Int {
        stop()
        lifecycleGeneration.incrementAndGet()
        friendlyName = deviceName.trim().ifBlank { "bzbz TV" }
        udnUuid = UUID.nameUUIDFromBytes("bzbz-bilicast-test:$friendlyName".toByteArray(Charsets.UTF_8)).toString()
        val httpSocket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = httpSocket
        boundPort = httpSocket.localPort
        cachedLanIp = "127.0.0.1"
        running.set(true)
        workerPool = createWorkerPool()
        httpAcceptThread = startHttpAcceptThread(httpSocket)
        return boundPort
    }

    private fun createWorkerPool(): ExecutorService =
        ThreadPoolExecutor(
            2,
            8,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(32),
            { r -> Thread(r, "bzbz-cast-http-worker").apply { isDaemon = true } },
        ).apply {
            allowCoreThreadTimeOut(true)
        }

    private sealed interface ChunkedReadResult {
        data class Ok(val bytes: ByteArray) : ChunkedReadResult
        data object BadRequest : ChunkedReadResult
        data object PayloadTooLarge : ChunkedReadResult
    }

    private fun startHttpAcceptThread(httpSocket: ServerSocket): Thread =
        Thread({ runHttpLoop(httpSocket) }, "bzbz-cast-http-accept").apply {
            isDaemon = true
            start()
        }

    private fun dispatchMain(block: () -> Unit) {
        val hook = testMainDispatchHook
        if (hook != null) {
            hook(block)
        } else {
            mainHandler.post(block)
        }
    }

    @Synchronized
    fun updateDeviceName(deviceName: String) {
        friendlyName = deviceName.trim().ifBlank { "bzbz TV" }
    }

    @Synchronized
    fun stop() {
        lifecycleGeneration.incrementAndGet()
        if (!running.getAndSet(false)) return
        boundPort = 0
        cachedLanIp = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        runCatching { httpAcceptThread?.interrupt() }
        httpAcceptThread = null
        runCatching { ssdpLoopThread?.interrupt() }
        ssdpLoopThread = null
        releaseMulticastLock()
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        runCatching { AppLog.i(TAG, "stopped") }
    }

    private fun acquireMulticastLock(context: Context) {
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wm.createMulticastLock("bzbz-ssdp-lock").apply { setReferenceCounted(false) }
            lock.acquire()
            multicastLock = lock
        }.onFailure { t ->
            AppLog.w(TAG, "MulticastLock acquire skipped", t)
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        multicastLock = null
        runCatching {
            if (lock.isHeld) lock.release()
        }
    }

    private fun runHttpLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            val client =
                try {
                    socket.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
            val accepted =
                runCatching {
                    workerPool?.execute { handleHttpClient(client) } != null
                }.getOrDefault(false)
            if (!accepted) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                val remoteAddr = s.inetAddress
                if (remoteAddr != null && !isAllowedLanAddress(remoteAddr)) {
                    writeHttpResponse(s, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden")
                    return@runCatching
                }
                s.soTimeout = 6_000
                val input = BufferedInputStream(s.getInputStream())
                val headerBytes = readUntilHeaderEnd(input) ?: return@runCatching
                val headerText = String(headerBytes, Charsets.UTF_8)
                val lines = headerText.split("\r\n")
                val requestLine = lines.firstOrNull()?.trim().orEmpty()
                val parts = requestLine.split(' ')
                if (parts.size < 2) return@runCatching
                val method = parts[0].uppercase(Locale.US)
                val path = normalizeHttpTargetPath(parts[1])

                val headers = LinkedHashMap<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                            line.substring(colon + 1).trim()
                    }
                }

                val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
                val bodyBytes =
                    if (isChunked) {
                        when (val chunked = readChunkedBody(input)) {
                            is ChunkedReadResult.Ok -> chunked.bytes
                            ChunkedReadResult.BadRequest -> {
                                writeHttpResponse(s, "400 Bad Request", "text/plain; charset=utf-8", "Invalid Chunked Encoding")
                                return@runCatching
                            }
                            ChunkedReadResult.PayloadTooLarge -> {
                                writeHttpResponse(s, "413 Payload Too Large", "text/plain; charset=utf-8", "Payload Too Large")
                                return@runCatching
                            }
                        }
                    } else {
                        val contentLengthHeader = headers["content-length"]?.trim()
                        val contentLengthLong =
                            if (contentLengthHeader.isNullOrEmpty()) {
                                0L
                            } else {
                                contentLengthHeader.toLongOrNull() ?: run {
                                    writeHttpResponse(s, "400 Bad Request", "text/plain; charset=utf-8", "Invalid Content-Length")
                                    return@runCatching
                                }
                            }
                        if (contentLengthLong < 0L) {
                            writeHttpResponse(s, "400 Bad Request", "text/plain; charset=utf-8", "Invalid Content-Length")
                            return@runCatching
                        }
                        if (contentLengthLong > MAX_HTTP_BODY_BYTES) {
                            writeHttpResponse(s, "413 Payload Too Large", "text/plain; charset=utf-8", "Payload Too Large")
                            return@runCatching
                        }
                        val contentLength = contentLengthLong.toInt()
                        if (contentLength > 0) {
                            val buf = ByteArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = input.read(buf, read, contentLength - read)
                                if (n <= 0) break
                                read += n
                            }
                            buf.copyOf(read)
                        } else {
                            ByteArray(0)
                        }
                    }
                val body = String(bodyBytes, Charsets.UTF_8)
                val soapAction = headers["soapaction"]?.trim('"', ' ').orEmpty()

                if (method == "SUBSCRIBE") {
                    val sid = "uuid:${UUID.randomUUID()}"
                    writeHttpResponse(
                        socket = s,
                        status = "200 OK",
                        contentType = "text/plain; charset=utf-8",
                        body = "",
                        extraHeaders = mapOf("SID" to sid, "TIMEOUT" to "Second-1800"),
                    )
                    return@runCatching
                }
                if (method == "UNSUBSCRIBE") {
                    writeHttpResponse(s, "200 OK", "text/plain; charset=utf-8", "")
                    return@runCatching
                }

                val (status, contentType, respBody) =
                    routeHttp(
                        method = method,
                        path = path,
                        soapAction = soapAction,
                        body = body,
                    )
                writeHttpResponse(s, status, contentType, respBody)
            }.onFailure { t ->
                runCatching { AppLog.w(TAG, "HTTP cast handler failed", t) }
            }
        }
    }

    internal fun normalizeHttpTargetPath(rawTarget: String): String {
        val noQuery = rawTarget.trim().substringBefore('?')
        if (noQuery.startsWith("http://", ignoreCase = true) || noQuery.startsWith("https://", ignoreCase = true)) {
            val schemeEnd = noQuery.indexOf("://")
            val slash = noQuery.indexOf('/', startIndex = schemeEnd + 3)
            return if (slash >= 0) noQuery.substring(slash) else "/"
        }
        return noQuery.ifEmpty { "/" }
    }

    private fun isAllowedLanAddress(addr: InetAddress): Boolean =
        addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress

    private fun routeHttp(
        method: String,
        path: String,
        soapAction: String,
        body: String,
    ): Triple<String, String, String> {
        return when {
            method == "GET" && (path == "/" || path == "/description.xml") ->
                Triple("200 OK", "text/xml; charset=utf-8", buildDescriptionXml())

            method == "GET" && path == "/avtransport.xml" ->
                Triple("200 OK", "text/xml; charset=utf-8", AV_TRANSPORT_SCPD_XML)

            method == "GET" && path == "/rendering.xml" ->
                Triple("200 OK", "text/xml; charset=utf-8", RENDERING_CONTROL_SCPD_XML)

            method == "POST" && path == "/avtransport/control" ->
                handleAvTransportSoap(soapAction, body)

            method == "POST" && path == "/rendering/control" ->
                handleRenderingControlSoap(soapAction, body)

            method == "POST" && path == "/bzbz/cast" -> {
                val target = BiliCastUriParser.parse(body)
                if (target != null) {
                    launchTarget(target)
                    Triple("200 OK", "application/json; charset=utf-8", "{\"ok\":true}")
                } else {
                    Triple("400 Bad Request", "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"unrecognized bilibili target\"}")
                }
            }

            else ->
                Triple("404 Not Found", "text/plain; charset=utf-8", "Not Found")
        }
    }

    private fun handleAvTransportSoap(
        soapAction: String,
        body: String,
    ): Triple<String, String, String> {
        val action = sanitizeSoapAction(soapAction.substringAfter('#', "").ifBlank { extractSoapActionFromBody(body) })
        val state = runCatching { activeBridge?.currentState() }.getOrNull() ?: BiliCastPlaybackState()
        return when (action) {
            "SetAVTransportURI" -> {
                val uri = extractXmlTag(body, "CurrentURI").orEmpty()
                val meta = extractXmlTag(body, "CurrentURIMetaData")
                lastCastUri = uri
                BiliCastUriParser.parse(uri, meta)?.let(::launchTarget)
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "SetAVTransportURI", ""))
            }

            "Play" -> {
                dispatchMain { activeBridge?.onCastPlay() }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Play", ""))
            }

            "Pause" -> {
                dispatchMain { activeBridge?.onCastPause() }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Pause", ""))
            }

            "Stop" -> {
                dispatchMain { activeBridge?.onCastStop() }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Stop", ""))
            }

            "Seek" -> {
                val unit = extractXmlTag(body, "Unit")?.trim()?.uppercase(Locale.US).orEmpty()
                if (unit.isEmpty() || unit == "REL_TIME" || unit == "ABS_TIME") {
                    val target = extractXmlTag(body, "Target")
                    val targetMs = BiliCastUriParser.parseSoapHmsToMs(target)
                    if (targetMs != null) {
                        dispatchMain { activeBridge?.onCastSeekTo(targetMs) }
                    }
                }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Seek", ""))
            }

            "GetTransportInfo" -> {
                val transportState =
                    when {
                        activeBridge == null -> "STOPPED"
                        state.isPlaying -> "PLAYING"
                        else -> "PAUSED_PLAYBACK"
                    }
                val inner =
                    "<CurrentTransportState>$transportState</CurrentTransportState>" +
                        "<CurrentTransportStatus>OK</CurrentTransportStatus>" +
                        "<CurrentSpeed>1</CurrentSpeed>"
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "GetTransportInfo", inner))
            }

            "GetPositionInfo" -> {
                val dur = BiliCastUriParser.formatMsToSoapHms(state.durationMs)
                val pos = BiliCastUriParser.formatMsToSoapHms(state.positionMs)
                val inner =
                    "<Track>1</Track>" +
                        "<TrackDuration>$dur</TrackDuration>" +
                        "<TrackMetaData></TrackMetaData>" +
                        "<TrackURI>${escapeXml(lastCastUri)}</TrackURI>" +
                        "<RelTime>$pos</RelTime>" +
                        "<AbsTime>$pos</AbsTime>" +
                        "<RelCount>2147483647</RelCount>" +
                        "<AbsCount>2147483647</AbsCount>"
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "GetPositionInfo", inner))
            }

            "GetMediaInfo" -> {
                val dur = BiliCastUriParser.formatMsToSoapHms(state.durationMs)
                val inner =
                    "<NrTracks>1</NrTracks>" +
                        "<MediaDuration>$dur</MediaDuration>" +
                        "<CurrentURI>${escapeXml(lastCastUri)}</CurrentURI>" +
                        "<CurrentURIMetaData></CurrentURIMetaData>" +
                        "<NextURI></NextURI>" +
                        "<NextURIMetaData></NextURIMetaData>" +
                        "<PlayMedium>NETWORK</PlayMedium>" +
                        "<RecordMedium>NOT_IMPLEMENTED</RecordMedium>" +
                        "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>"
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "GetMediaInfo", inner))
            }

            else ->
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", action, ""))
        }
    }

    private fun handleRenderingControlSoap(
        soapAction: String,
        body: String,
    ): Triple<String, String, String> {
        val action = sanitizeSoapAction(soapAction.substringAfter('#', "").ifBlank { extractSoapActionFromBody(body) })
        val ctx = appContext
        val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return when (action) {
            "GetVolume" -> {
                val pct =
                    if (am != null) {
                        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        ((curVol * 100f) / maxVol).roundToInt().coerceIn(0, 100)
                    } else {
                        50
                    }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", "GetVolume", "<CurrentVolume>$pct</CurrentVolume>"))
            }

            "SetVolume" -> {
                val desired = extractXmlTag(body, "DesiredVolume")?.toIntOrNull()?.coerceIn(0, 100)
                if (desired != null && am != null) {
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val targetVol = ((desired / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
                    runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
                }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", "SetVolume", ""))
            }

            "GetMute" -> {
                val isMuted =
                    if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        runCatching { am.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
                    } else {
                        am?.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
                    }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", "GetMute", "<CurrentMute>${if (isMuted) 1 else 0}</CurrentMute>"))
            }

            "SetMute" -> {
                val desired = extractXmlTag(body, "DesiredMute")?.trim()
                val mute = desired == "1" || desired.equals("true", ignoreCase = true)
                if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    runCatching {
                        am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                            0,
                        )
                    }
                }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", "SetMute", ""))
            }

            else ->
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", action, ""))
        }
    }

    private fun launchTarget(target: BiliCastTarget) {
        val hook = testLaunchTargetHook
        if (hook != null) {
            hook(target)
            return
        }
        val ctx = appContext ?: return
        when (target) {
            is BiliCastTarget.Vod -> {
                if (target.bvid.isNullOrBlank() && target.aid == null) {
                    // Resolve Bangumi epId / seasonId on IO so PlayerActivity receives valid bvid/cid/aid.
                    BlblApp.launchIo {
                        val resolved =
                            target.epId?.let { epId ->
                                runCatching { BiliApi.bangumiSeasonDetailByEpId(epId) }.getOrNull()?.let { detail ->
                                    val ep =
                                        detail.episodes.firstOrNull { it.epId == epId }
                                            ?: detail.extraSections.asSequence().flatMap { it.episodes.asSequence() }.firstOrNull { it.epId == epId }
                                    if (ep != null && (!ep.bvid.isNullOrBlank() || (ep.aid ?: 0L) > 0L)) {
                                        target.copy(
                                            bvid = ep.bvid,
                                            aid = ep.aid,
                                            cid = ep.cid ?: target.cid,
                                            seasonId = detail.seasonId.takeIf { it > 0L } ?: target.seasonId,
                                        )
                                    } else {
                                        null
                                    }
                                }
                            }
                        mainHandler.post {
                            if (resolved != null) {
                                startVodActivity(ctx, resolved)
                            } else {
                                startBangumiFallbackActivity(ctx, target)
                            }
                        }
                    }
                } else {
                    mainHandler.post { startVodActivity(ctx, target) }
                }
            }

            is BiliCastTarget.Live -> {
                mainHandler.post {
                    runCatching {
                        val intent =
                            Intent(ctx, LivePlayerActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                putExtra(LivePlayerActivity.EXTRA_ROOM_ID, target.roomId)
                            }
                        ctx.startActivity(intent)
                    }.onFailure { t ->
                        AppLog.w(TAG, "launch live cast target failed: $target", t)
                    }
                }
            }
        }
    }

    private fun startVodActivity(ctx: Context, target: BiliCastTarget.Vod) {
        runCatching {
            val intent =
                Intent(ctx, PlayerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    target.bvid?.let { putExtra(PlayerActivity.EXTRA_BVID, it) }
                    target.aid?.let { putExtra(PlayerActivity.EXTRA_AID, it) }
                    target.cid?.let { putExtra(PlayerActivity.EXTRA_CID, it) }
                    target.epId?.let { putExtra(PlayerActivity.EXTRA_EP_ID, it) }
                    target.seasonId?.let { putExtra(PlayerActivity.EXTRA_SEASON_ID, it) }
                    target.startPositionMs?.let {
                        putExtra(PlayerActivity.EXTRA_START_POSITION_MS, it)
                        putExtra(PlayerActivity.EXTRA_EXPLICIT_START_POSITION, true)
                    }
                }
            ctx.startActivity(intent)
        }.onFailure { t ->
            AppLog.w(TAG, "launch vod cast target failed: $target", t)
        }
    }

    private fun startBangumiFallbackActivity(ctx: Context, target: BiliCastTarget.Vod) {
        runCatching {
            val intent =
                Intent(ctx, BangumiDetailActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    target.epId?.let { putExtra(BangumiDetailActivity.EXTRA_EP_ID, it) }
                    target.seasonId?.let { putExtra(BangumiDetailActivity.EXTRA_SEASON_ID, it) }
                }
            ctx.startActivity(intent)
        }.onFailure { t ->
            AppLog.w(TAG, "launch bangumi cast fallback failed: $target", t)
        }
    }

    private fun runSsdpLoop(generation: Long) {
        if (!running.get() || lifecycleGeneration.get() != generation) return
        val groupAddr = runCatching { InetAddress.getByName(SSDP_ADDR) }.getOrNull() ?: return
        val sock =
            runCatching {
                MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    val lanIface = detectPreferredLanInterface()?.first
                    if (lanIface != null) {
                        joinGroup(InetSocketAddress(groupAddr, SSDP_PORT), lanIface)
                    } else {
                        @Suppress("DEPRECATION")
                        joinGroup(groupAddr)
                    }
                }
            }.onFailure { t ->
                runCatching { AppLog.w(TAG, "SSDP multicast bind failed (LAN HTTP cast still available)", t) }
            }.getOrNull() ?: return

        if (!running.get() || lifecycleGeneration.get() != generation) {
            runCatching {
                @Suppress("DEPRECATION")
                sock.leaveGroup(groupAddr)
            }
            runCatching { sock.close() }
            return
        }
        multicastSocket = sock
        try {
            val buf = ByteArray(4096)
            while (running.get() && lifecycleGeneration.get() == generation && !sock.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (!msg.startsWith("M-SEARCH", ignoreCase = true)) continue
                    val st =
                        msg.lineSequence()
                            .firstOrNull { it.startsWith("ST:", ignoreCase = true) }
                            ?.substringAfter(':')
                            ?.trim()
                            .orEmpty()
                    if (!shouldRespondToSsdpSt(st)) continue
                    val lanIp = detectPreferredLanInterface()?.second?.hostAddress ?: cachedLanIp ?: continue
                    cachedLanIp = lanIp
                    val responseSt =
                        if (st.equals("ssdp:all", ignoreCase = true) || st.isBlank()) {
                            "urn:schemas-upnp-org:device:MediaRenderer:1"
                        } else {
                            st
                        }
                    val resp =
                        "HTTP/1.1 200 OK\r\n" +
                            "CACHE-CONTROL: max-age=1800\r\n" +
                            "EXT:\r\n" +
                            "LOCATION: http://$lanIp:$boundPort/description.xml\r\n" +
                            "SERVER: Android/12 UPnP/1.1 bzbz/1.3\r\n" +
                            "ST: $responseSt\r\n" +
                            "USN: uuid:$udnUuid::$responseSt\r\n\r\n"
                    val respBytes = resp.toByteArray(Charsets.UTF_8)
                    sock.send(DatagramPacket(respBytes, respBytes.size, packet.address, packet.port))
                } catch (_: Throwable) {
                    if (!running.get() || lifecycleGeneration.get() != generation) break
                }
            }
        } finally {
            runCatching {
                @Suppress("DEPRECATION")
                sock.leaveGroup(groupAddr)
            }
            runCatching { sock.close() }
            if (multicastSocket === sock) {
                multicastSocket = null
            }
        }
    }

    private fun shouldRespondToSsdpSt(st: String): Boolean {
        if (st.isBlank()) return true
        val lower = st.lowercase(Locale.US)
        return lower == "ssdp:all" ||
            lower == "upnp:rootdevice" ||
            lower.contains("mediarenderer") ||
            lower.contains("avtransport") ||
            lower.contains("renderingcontrol") ||
            lower.contains("bilibili") ||
            lower.contains("nirvanacontrol")
    }

    private fun buildDescriptionXml(): String {
        val safeName = escapeXml(friendlyName)
        return """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>$safeName</friendlyName>
    <manufacturer>bzbz</manufacturer>
    <modelName>bzbz TV MediaRenderer</modelName>
    <modelNumber>1.3</modelNumber>
    <UDN>uuid:$udnUuid</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/avtransport.xml</SCPDURL>
        <controlURL>/avtransport/control</controlURL>
        <eventSubURL>/avtransport/event</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/rendering.xml</SCPDURL>
        <controlURL>/rendering/control</controlURL>
        <eventSubURL>/rendering/event</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""
    }

    private fun sanitizeSoapAction(raw: String): String =
        SANITIZE_SOAP_ACTION_REGEX.replace(raw, "").ifBlank { "Unknown" }

    private fun wrapSoapResponse(service: String, action: String, innerXml: String): String {
        val safeAction = sanitizeSoapAction(action)
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:${safeAction}Response xmlns:u="urn:schemas-upnp-org:service:$service:1">$innerXml</u:${safeAction}Response>
  </s:Body>
</s:Envelope>"""
    }

    internal fun extractXmlTag(xml: String, tagName: String): String? {
        val escapedTag = Regex.escape(tagName)
        val selfClosing = Regex("<(?:[a-zA-Z0-9_]+:)?$escapedTag(?:\\s[^>]*)?/>", RegexOption.IGNORE_CASE)
        val paired = Regex("<(?:[a-zA-Z0-9_]+:)?$escapedTag(?:\\s[^>]*)?>([\\s\\S]*?)</(?:[a-zA-Z0-9_]+:)?$escapedTag\\s*>", RegexOption.IGNORE_CASE)
        val pairedMatch = paired.find(xml)
        if (pairedMatch != null) {
            return BiliCastUriParser.unescapeXml(pairedMatch.groupValues[1].trim())
        }
        if (selfClosing.containsMatchIn(xml)) return ""
        return null
    }

    private fun extractSoapActionFromBody(body: String): String {
        val regex = Regex("<(?:[a-zA-Z0-9_]+:)?(SetAVTransportURI|Play|Pause|Stop|Seek|GetTransportInfo|GetPositionInfo|GetMediaInfo|GetVolume|SetVolume|GetMute|SetMute)\\b")
        return regex.find(body)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            state =
                when (state) {
                    0 -> if (b == '\r'.code) 1 else 0
                    1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                    2 -> if (b == '\r'.code) 3 else 0
                    3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                    else -> 0
                }
            if (state == 4) return out.toByteArray()
        }
        return null
    }

    private fun readChunkedBody(input: BufferedInputStream): ChunkedReadResult {
        val out = ByteArrayOutputStream(2048)
        val scratch = ByteArray(8192)
        while (true) {
            val sizeLine = readLineCrlf(input) ?: return ChunkedReadResult.BadRequest
            val sizeHex = sizeLine.substringBefore(';').trim()
            if (sizeHex.isEmpty()) return ChunkedReadResult.BadRequest
            val chunkSizeLong = sizeHex.toLongOrNull(16) ?: return ChunkedReadResult.BadRequest
            if (chunkSizeLong < 0L) return ChunkedReadResult.BadRequest
            if (chunkSizeLong == 0L) {
                readLineCrlf(input)
                break
            }
            val remainingAllowance = (MAX_HTTP_BODY_BYTES - out.size()).toLong()
            if (chunkSizeLong > MAX_HTTP_BODY_BYTES.toLong() || chunkSizeLong > remainingAllowance) {
                return ChunkedReadResult.PayloadTooLarge
            }
            var remaining = chunkSizeLong.toInt()
            while (remaining > 0) {
                val n = input.read(scratch, 0, minOf(scratch.size, remaining))
                if (n <= 0) return ChunkedReadResult.BadRequest
                out.write(scratch, 0, n)
                remaining -= n
            }
            readLineCrlf(input) ?: return ChunkedReadResult.BadRequest // trailing CRLF
        }
        return ChunkedReadResult.Ok(out.toByteArray())
    }

    private fun readLineCrlf(input: BufferedInputStream): String? {
        val sb = StringBuilder(32)
        while (sb.length < 256) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\r'.code) continue
            if (b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun writeHttpResponse(
        socket: Socket,
        status: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header =
            buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                for ((k, v) in extraHeaders) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    private fun detectPreferredLanInterface(): Pair<NetworkInterface, Inet4Address>? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            var fallback: Pair<NetworkInterface, Inet4Address>? = null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isPointToPoint) continue
                val nameLower = iface.name.orEmpty().lowercase(Locale.US)
                if (VPN_OR_CELLULAR_PREFIXES.any { nameLower.startsWith(it) }) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        if (nameLower.startsWith("wlan") || nameLower.startsWith("eth") || nameLower.startsWith("en")) {
                            return@runCatching iface to addr
                        }
                        if (fallback == null) fallback = iface to addr
                    }
                }
            }
            fallback
        }.getOrNull()
    }

    private const val AV_TRANSPORT_SCPD_XML =
        """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>SetAVTransportURI</name></action>
    <action><name>Play</name></action>
    <action><name>Pause</name></action>
    <action><name>Stop</name></action>
    <action><name>Seek</name></action>
    <action><name>GetTransportInfo</name></action>
    <action><name>GetPositionInfo</name></action>
    <action><name>GetMediaInfo</name></action>
  </actionList>
</scpd>"""

    private const val RENDERING_CONTROL_SCPD_XML =
        """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetVolume</name></action>
    <action><name>SetVolume</name></action>
    <action><name>GetMute</name></action>
    <action><name>SetMute</name></action>
  </actionList>
</scpd>"""
}
