package blbl.cat3399.core.cast

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.feature.live.LivePlayerActivity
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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

interface BiliCastPlaybackBridge {
    fun currentState(): BiliCastPlaybackState
    fun onCastPlay()
    fun onCastPause()
    fun onCastStop()
    fun onCastSeekTo(positionMs: Long)
}

object BiliCastUriParser {
    private val BV_REGEX = Regex("\\b(BV[0-9A-Za-z]{10})\\b")
    private val AV_REGEX = Regex("\\bav(\\d+)\\b", RegexOption.IGNORE_CASE)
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
        val combined =
            buildString {
                rawUri?.trim()?.takeIf { it.isNotEmpty() }?.let { append(it) }
                metadataXml?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    if (isNotEmpty()) append('\n')
                    append(unescapeXml(it))
                }
            }
        if (combined.isBlank()) return null

        val params = extractFields(combined)

        val liveRoomId =
            LIVE_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["room_id"]?.toLongOrNull()
                ?: params["roomid"]?.toLongOrNull()
        if (liveRoomId != null && liveRoomId > 0L) {
            return BiliCastTarget.Live(roomId = liveRoomId)
        }

        val bvid =
            BV_REGEX.find(combined)?.groupValues?.getOrNull(1)
                ?: params["bvid"]?.takeIf { BV_REGEX.matches(it) }
        val aid =
            AV_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["aid"]?.toLongOrNull()
                ?: params["avid"]?.toLongOrNull()
        val cid = params["cid"]?.toLongOrNull()?.takeIf { it > 0L }
        val epId =
            EP_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["ep_id"]?.toLongOrNull()
                ?: params["epid"]?.toLongOrNull()
        val seasonId =
            SS_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: params["season_id"]?.toLongOrNull()
                ?: params["seasonid"]?.toLongOrNull()

        val startPosMs =
            params["positionms"]?.toLongOrNull()
                ?: params["position_ms"]?.toLongOrNull()
                ?: params["seekts"]?.toLongOrNull()
                ?: params["t"]?.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
                ?: params["progress"]?.toLongOrNull()?.let { if (it > 10_000L) it else it * 1000L }

        if (bvid == null && aid == null && epId == null) {
            return null
        }

        return BiliCastTarget.Vod(
            bvid = bvid,
            aid = aid?.takeIf { it > 0L },
            cid = cid,
            epId = epId?.takeIf { it > 0L },
            seasonId = seasonId?.takeIf { it > 0L },
            startPositionMs = startPosMs?.takeIf { it > 0L },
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
            if (v.isNotBlank()) out.putIfAbsent(k, v)
        }
        for (m in JSON_STR_REGEX.findAll(text)) {
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = m.groupValues[2].trim()
            if (v.isNotBlank()) out.putIfAbsent(k, v)
        }
        for (m in JSON_NUM_REGEX.findAll(text)) {
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = m.groupValues[2].trim()
            if (v.isNotBlank()) out.putIfAbsent(k, v)
        }
        return out
    }

    internal fun unescapeXml(raw: String): String =
        raw.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
}

/**
 * Lightweight local-network BiliCast / DLNA UPnP MediaRenderer receiver.
 *
 * Advertises over SSDP (239.255.255.250:1900) and handles UPnP AVTransport + RenderingControl
 * SOAP requests as well as Bilibili Nirvana/Cast metadata + JSON `/bzbz/cast` endpoint.
 */
object BiliCastReceiver {
    private const val TAG = "BiliCastReceiver"
    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val DEFAULT_HTTP_PORT = 48181

    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    @Volatile private var friendlyName: String = "bzbz TV"
    @Volatile private var udnUuid: String = UUID.nameUUIDFromBytes("bzbz-bilicast-dmr".toByteArray()).toString()
    @Volatile private var boundPort: Int = 0
    @Volatile private var activeBridge: BiliCastPlaybackBridge? = null
    @Volatile private var lastCastUri: String = ""

    private var serverSocket: ServerSocket? = null
    private var multicastSocket: MulticastSocket? = null
    private var workerPool: ExecutorService? = null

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
        val ip = detectLanIpv4() ?: "127.0.0.1"
        val port = boundPort.takeIf { it > 0 } ?: DEFAULT_HTTP_PORT
        return "运行中 · $ip:$port"
    }

    @Synchronized
    fun start(
        context: Context,
        deviceName: String = "bzbz TV",
    ) {
        appContext = context.applicationContext
        friendlyName = deviceName.trim().ifBlank { "bzbz TV" }
        if (running.get()) return

        val httpSocket =
            runCatching { ServerSocket(DEFAULT_HTTP_PORT) }.getOrNull()
                ?: runCatching { ServerSocket(0) }.getOrNull()
        if (httpSocket == null) {
            AppLog.w(TAG, "failed to bind HTTP cast port")
            return
        }
        serverSocket = httpSocket
        boundPort = httpSocket.localPort
        running.set(true)

        val pool =
            Executors.newCachedThreadPool { r ->
                Thread(r, "bzbz-cast").apply { isDaemon = true }
            }
        workerPool = pool

        pool.execute { runHttpLoop(httpSocket) }
        pool.execute { runSsdpLoop() }
        AppLog.i(TAG, "started name=$friendlyName port=$boundPort ip=${detectLanIpv4().orEmpty()}")
    }

    @Synchronized
    fun updateDeviceName(deviceName: String) {
        friendlyName = deviceName.trim().ifBlank { "bzbz TV" }
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        boundPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        AppLog.i(TAG, "stopped")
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
            workerPool?.execute { handleHttpClient(client) }
        }
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 6_000
                val input = BufferedInputStream(s.getInputStream())
                val headerBytes = readUntilHeaderEnd(input) ?: return@runCatching
                val headerText = String(headerBytes, Charsets.UTF_8)
                val lines = headerText.split("\r\n")
                val requestLine = lines.firstOrNull()?.trim().orEmpty()
                val parts = requestLine.split(' ')
                if (parts.size < 2) return@runCatching
                val method = parts[0].uppercase(Locale.US)
                val path = parts[1].substringBefore('?')

                val headers = LinkedHashMap<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                            line.substring(colon + 1).trim()
                    }
                }
                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 256 * 1024) ?: 0
                val bodyBytes =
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
                val body = String(bodyBytes, Charsets.UTF_8)
                val soapAction = headers["soapaction"]?.trim('"', ' ').orEmpty()

                val (status, contentType, respBody) =
                    routeHttp(
                        method = method,
                        path = path,
                        soapAction = soapAction,
                        body = body,
                    )
                writeHttpResponse(s, status, contentType, respBody)
            }
        }
    }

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
        val action = soapAction.substringAfter('#').ifBlank { extractSoapActionFromBody(body) }
        val state = activeBridge?.currentState() ?: BiliCastPlaybackState()
        return when (action) {
            "SetAVTransportURI" -> {
                val uri = extractXmlTag(body, "CurrentURI").orEmpty()
                val meta = extractXmlTag(body, "CurrentURIMetaData")
                lastCastUri = uri
                BiliCastUriParser.parse(uri, meta)?.let(::launchTarget)
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "SetAVTransportURI", ""))
            }

            "Play" -> {
                mainHandler.post { activeBridge?.onCastPlay() }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Play", ""))
            }

            "Pause" -> {
                mainHandler.post { activeBridge?.onCastPause() }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Pause", ""))
            }

            "Stop" -> {
                mainHandler.post { activeBridge?.onCastStop() }
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", "Stop", ""))
            }

            "Seek" -> {
                val target = extractXmlTag(body, "Target")
                val targetMs = BiliCastUriParser.parseSoapHmsToMs(target)
                if (targetMs != null) {
                    mainHandler.post { activeBridge?.onCastSeekTo(targetMs) }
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
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("AVTransport", action.ifBlank { "Unknown" }, ""))
        }
    }

    private fun handleRenderingControlSoap(
        soapAction: String,
        body: String,
    ): Triple<String, String, String> {
        val action = soapAction.substringAfter('#').ifBlank { extractSoapActionFromBody(body) }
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

            "GetMute" ->
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", "GetMute", "<CurrentMute>0</CurrentMute>"))

            "SetMute" ->
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", "SetMute", ""))

            else ->
                Triple("200 OK", "text/xml; charset=utf-8", wrapSoapResponse("RenderingControl", action.ifBlank { "Unknown" }, ""))
        }
    }

    private fun launchTarget(target: BiliCastTarget) {
        val ctx = appContext ?: return
        mainHandler.post {
            runCatching {
                when (target) {
                    is BiliCastTarget.Vod -> {
                        val intent =
                            Intent(ctx, PlayerActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                target.bvid?.let { putExtra(PlayerActivity.EXTRA_BVID, it) }
                                target.aid?.let { putExtra(PlayerActivity.EXTRA_AID, it) }
                                target.cid?.let { putExtra(PlayerActivity.EXTRA_CID, it) }
                                target.epId?.let { putExtra(PlayerActivity.EXTRA_EP_ID, it) }
                                target.seasonId?.let { putExtra(PlayerActivity.EXTRA_SEASON_ID, it) }
                                target.startPositionMs?.let { putExtra(PlayerActivity.EXTRA_START_POSITION_MS, it) }
                            }
                        ctx.startActivity(intent)
                    }

                    is BiliCastTarget.Live -> {
                        val intent =
                            Intent(ctx, LivePlayerActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                putExtra(LivePlayerActivity.EXTRA_ROOM_ID, target.roomId)
                            }
                        ctx.startActivity(intent)
                    }
                }
            }.onFailure { t ->
                AppLog.w(TAG, "launch cast target failed: $target", t)
            }
        }
    }

    private fun runSsdpLoop() {
        val sock =
            runCatching {
                MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    joinGroup(InetAddress.getByName(SSDP_ADDR))
                }
            }.onFailure { t ->
                AppLog.w(TAG, "SSDP multicast bind failed (LAN HTTP cast still available)", t)
            }.getOrNull() ?: return

        multicastSocket = sock
        val buf = ByteArray(4096)
        while (running.get() && !sock.isClosed) {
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
                val lanIp = detectLanIpv4() ?: continue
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
                if (!running.get()) break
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

    private fun wrapSoapResponse(service: String, action: String, innerXml: String): String =
        """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:${action}Response xmlns:u="urn:schemas-upnp-org:service:$service:1">$innerXml</u:${action}Response>
  </s:Body>
</s:Envelope>"""

    private fun extractXmlTag(xml: String, tagName: String): String? {
        val regex = Regex("<(?:[a-zA-Z0-9_]+:)?$tagName[^>]*>([\\s\\S]*?)</(?:[a-zA-Z0-9_]+:)?$tagName>", RegexOption.IGNORE_CASE)
        val raw = regex.find(xml)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return BiliCastUriParser.unescapeXml(raw)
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

    private fun writeHttpResponse(
        socket: Socket,
        status: String,
        contentType: String,
        body: String,
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header =
            "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    private fun detectLanIpv4(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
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
