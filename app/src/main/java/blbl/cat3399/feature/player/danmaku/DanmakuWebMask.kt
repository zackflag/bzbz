package blbl.cat3399.feature.player.danmaku

import android.graphics.Path
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Bilibili official `.webmask` parser & non-blocking background-decoding frame provider.
 */
class DanmakuWebMask internal constructor(
    private val rawBytes: ByteArray,
    private val segmentTimesMs: LongArray,
    private val segmentOffsets: IntArray,
    private val fps: Int,
) {
    data class MaskFrame(
        val timeMs: Long,
        val viewBoxMinX: Float,
        val viewBoxMinY: Float,
        val viewBoxWidth: Float,
        val viewBoxHeight: Float,
        val pathDataList: List<String>,
        val useEvenOdd: Boolean,
        val keepInside: Boolean,
    ) {
        @Volatile
        var compiledPath: Path? = null
            internal set

        internal fun compilePathInBackground() {
            if (compiledPath != null || pathDataList.isEmpty()) return
            runCatching {
                val p = Path()
                p.fillType = if (useEvenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
                for (d in pathDataList) {
                    SvgPathToAndroidPath.appendToPath(
                        pathData = d,
                        scaleX = 1f,
                        scaleY = 1f,
                        offsetX = 0f,
                        offsetY = 0f,
                        out = p,
                    )
                }
                compiledPath = p
            }
        }
    }

    private val segmentCache =
        object : LinkedHashMap<Int, List<MaskFrame>>(5, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<MaskFrame>>?): Boolean = size > 4
        }
    private val decodingSegments: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    @Volatile private var onSegmentDecodedListener: (() -> Unit)? = null

    val segmentCount: Int get() = segmentTimesMs.size

    fun setOnSegmentDecodedListener(listener: (() -> Unit)?) {
        onSegmentDecodedListener = listener
    }

    /**
     * Non-blocking O(1) frame lookup safe for `View.onDraw()`.
     * Triggers async background decoding for cache misses and next-segment prefetch.
     */
    fun frameAt(positionMs: Long): MaskFrame? {
        if (segmentTimesMs.isEmpty() || positionMs < 0L) return null
        val segIdx = findSegmentIndex(positionMs)
        if (segIdx < 0) return null

        // Prefetch next segment ahead of boundary to avoid mid-playback misses.
        if (segIdx + 1 < segmentTimesMs.size) {
            scheduleDecodeAsync(segIdx + 1)
        }

        val cached = synchronized(segmentCache) { segmentCache[segIdx] }
        if (cached == null) {
            scheduleDecodeAsync(segIdx)
            return null
        }
        return pickFrame(cached, positionMs)
    }

    /** Synchronous decode helper intended for unit tests. */
    internal fun frameAtBlocking(positionMs: Long): MaskFrame? {
        if (segmentTimesMs.isEmpty() || positionMs < 0L) return null
        val segIdx = findSegmentIndex(positionMs)
        if (segIdx < 0) return null
        val frames = decodeSegmentSync(segIdx)
        return pickFrame(frames, positionMs)
    }

    private fun pickFrame(frames: List<MaskFrame>, positionMs: Long): MaskFrame? {
        if (frames.isEmpty()) return null
        var lo = 0
        var hi = frames.lastIndex
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (frames[mid].timeMs <= positionMs) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return if (best >= 0) frames[best] else null
    }

    private fun findSegmentIndex(positionMs: Long): Int {
        var lo = 0
        var hi = segmentTimesMs.lastIndex
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (segmentTimesMs[mid] <= positionMs) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private fun scheduleDecodeAsync(segIdx: Int) {
        val alreadyCached = synchronized(segmentCache) { segmentCache.containsKey(segIdx) }
        if (alreadyCached) return
        if (!decodingSegments.add(segIdx)) return
        decodeExecutor.execute {
            try {
                decodeSegmentSync(segIdx)
                onSegmentDecodedListener?.invoke()
            } finally {
                decodingSegments.remove(segIdx)
            }
        }
    }

    private fun decodeSegmentSync(segIdx: Int): List<MaskFrame> {
        synchronized(segmentCache) {
            segmentCache[segIdx]?.let { return it }
        }
        val start = segmentOffsets[segIdx]
        val end = if (segIdx + 1 < segmentOffsets.size) segmentOffsets[segIdx + 1] else rawBytes.size
        if (start < 0 || end <= start || end > rawBytes.size) return emptyList()
        val segStartMs = segmentTimesMs[segIdx]
        val segEndMs =
            when {
                segIdx + 1 < segmentTimesMs.size -> segmentTimesMs[segIdx + 1]
                segIdx > 0 -> segStartMs + max(1_000L, segmentTimesMs[segIdx] - segmentTimesMs[segIdx - 1])
                else -> segStartMs + 10_000L
            }
        val decoded =
            runCatching {
                val decompressed = DanmakuWebMaskParser.gunzip(rawBytes, start, end - start)
                DanmakuWebMaskParser.parseSegmentPayload(
                    decompressed = decompressed,
                    segmentStartMs = segStartMs,
                    segmentEndMs = segEndMs,
                    fps = fps,
                ).also { frames ->
                    // Pre-compile SVG path data into viewBox-space Android Paths on the background
                    // decode thread so View.onDraw() only performs a fast native Matrix transform.
                    for (frame in frames) {
                        frame.compilePathInBackground()
                    }
                }
            }.getOrDefault(emptyList())
        synchronized(segmentCache) {
            segmentCache[segIdx] = decoded
        }
        return decoded
    }

    companion object {
        private val decodeExecutor =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "bzbz-webmask-dec").apply { isDaemon = true }
            }
    }
}

object DanmakuWebMaskParser {
    private const val TAG = "DanmakuWebMask"
    private const val MAX_MASK_FILE_BYTES = 12 * 1024 * 1024
    private const val MAX_SEGMENTS = 4_000
    private const val MAX_SEGMENT_UNCOMPRESSED_BYTES = 4 * 1024 * 1024
    private const val SVG_DATA_URI_PREFIX = "data:image/svg+xml;base64,"

    private val VIEWBOX_REGEX = Regex("viewBox\\s*=\\s*[\"']\\s*([0-9.+-]+)[\\s,]+([0-9.+-]+)[\\s,]+([0-9.+-]+)[\\s,]+([0-9.+-]+)\\s*[\"']")
    private val WIDTH_REGEX = Regex("\\bwidth\\s*=\\s*[\"']\\s*([0-9.]+)")
    private val HEIGHT_REGEX = Regex("\\bheight\\s*=\\s*[\"']\\s*([0-9.]+)")
    private val PATH_D_REGEX = Regex("<path[^>]*\\bd\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)

    suspend fun downloadAndParse(
        rawUrl: String?,
        fps: Int = 15,
    ): DanmakuWebMask? {
        val normalizedUrl = normalizeMaskUrl(rawUrl) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val request =
                    Request.Builder()
                        .url(normalizedUrl)
                        .get()
                        .header("Referer", "https://www.bilibili.com/")
                        .build()
                BiliClient.cdnOkHttp.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val body = resp.body ?: return@withContext null
                    val contentLen = body.contentLength()
                    if (contentLen > MAX_MASK_FILE_BYTES) {
                        AppLog.w(TAG, "webmask skipped: too large ($contentLen bytes)")
                        return@withContext null
                    }
                    val out = ByteArrayOutputStream(contentLen.coerceIn(4096L, 256 * 1024L).toInt())
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_MASK_FILE_BYTES) {
                                AppLog.w(TAG, "webmask aborted: exceeded size cap")
                                return@withContext null
                            }
                            out.write(buf, 0, read)
                        }
                    }
                    parse(out.toByteArray(), fps = fps)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.d(TAG, "webmask fetch skipped: ${t.message}")
                null
            }
        }
    }

    fun normalizeMaskUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            else -> null
        }
    }

    fun parse(
        bytes: ByteArray,
        fps: Int = 15,
    ): DanmakuWebMask? {
        if (bytes.size < 32) return null
        if (bytes[0] != 'M'.code.toByte() ||
            bytes[1] != 'A'.code.toByte() ||
            bytes[2] != 'S'.code.toByte() ||
            bytes[3] != 'K'.code.toByte()
        ) {
            return null
        }
        val header = ByteBuffer.wrap(bytes, 0, 16).order(ByteOrder.BIG_ENDIAN)
        header.position(12)
        val count = header.int
        if (count <= 0 || count > MAX_SEGMENTS) return null
        val tableBytes = count * 16
        if (16 + tableBytes > bytes.size) return null

        val times = LongArray(count)
        val offsets = IntArray(count)
        val table = ByteBuffer.wrap(bytes, 16, tableBytes).order(ByteOrder.BIG_ENDIAN)
        for (i in 0 until count) {
            times[i] = table.long
            val off = table.long
            if (off < 0L || off > bytes.size.toLong()) return null
            offsets[i] = off.toInt()
        }
        return DanmakuWebMask(
            rawBytes = bytes,
            segmentTimesMs = times,
            segmentOffsets = offsets,
            fps = fps.coerceIn(1, 60),
        )
    }

    internal fun gunzip(
        src: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(length * 4, 65536).coerceAtLeast(1024))
        val buf = ByteArray(8192)
        var total = 0
        GZIPInputStream(ByteArrayInputStream(src, offset, length)).use { gzip ->
            while (true) {
                val read = gzip.read(buf)
                if (read <= 0) break
                total += read
                if (total > MAX_SEGMENT_UNCOMPRESSED_BYTES) break
                out.write(buf, 0, read)
            }
        }
        return out.toByteArray()
    }

    @Suppress("UNUSED_PARAMETER")
    internal fun parseSegmentPayload(
        decompressed: ByteArray,
        segmentStartMs: Long,
        segmentEndMs: Long,
        fps: Int = 15,
    ): List<DanmakuWebMask.MaskFrame> {
        if (decompressed.size <= 16) return emptyList()
        val text = String(decompressed, 16, decompressed.size - 16, Charsets.UTF_8)
        val chunks = text.split(SVG_DATA_URI_PREFIX)
        if (chunks.size <= 1) return emptyList()

        val rawSvgs = ArrayList<String>(chunks.size - 1)
        for (i in 1 until chunks.size) {
            val b64 = extractBase64Token(chunks[i])
            if (b64.isEmpty()) continue
            val svgBytes = decodeBase64(b64) ?: continue
            val svg = String(svgBytes, Charsets.UTF_8)
            if (svg.contains("<path", ignoreCase = true)) {
                rawSvgs.add(svg)
            }
        }
        if (rawSvgs.isEmpty()) return emptyList()

        val durationMs = max(1_000L, segmentEndMs - segmentStartMs)
        val stepDouble = durationMs.toDouble() / rawSvgs.size.toDouble()

        val frames = ArrayList<DanmakuWebMask.MaskFrame>(rawSvgs.size)
        for (idx in rawSvgs.indices) {
            val ts = segmentStartMs + (idx * stepDouble).roundToLong()
            val frame = parseSvgFrame(rawSvgs[idx], timeMs = ts) ?: continue
            frames.add(frame)
        }
        return frames
    }

    internal fun parseSvgFrame(
        svg: String,
        timeMs: Long,
    ): DanmakuWebMask.MaskFrame? {
        val paths =
            PATH_D_REGEX.findAll(svg)
                .mapNotNull { m -> m.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } }
                .toList()
        if (paths.isEmpty()) return null

        var minX = 0f
        var minY = 0f
        var vbW = 1920f
        var vbH = 1080f
        val vb = VIEWBOX_REGEX.find(svg)
        if (vb != null) {
            minX = vb.groupValues[1].toFloatOrNull() ?: 0f
            minY = vb.groupValues[2].toFloatOrNull() ?: 0f
            vbW = vb.groupValues[3].toFloatOrNull()?.takeIf { it > 0f } ?: vbW
            vbH = vb.groupValues[4].toFloatOrNull()?.takeIf { it > 0f } ?: vbH
        } else {
            WIDTH_REGEX.find(svg)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.takeIf { it > 0f }?.let { vbW = it }
            HEIGHT_REGEX.find(svg)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.takeIf { it > 0f }?.let { vbH = it }
        }
        val useEvenOdd = svg.contains("evenodd", ignoreCase = true)
        // Official Bilibili CSS mask-image SVGs fill the visible (non-person) region in white/evenodd (DST_IN);
        // simple subject-cutout SVGs without evenodd or white fill erase the subject directly (DST_OUT).
        val keepInside =
            useEvenOdd ||
                svg.contains("fill=\"#fff", ignoreCase = true) ||
                svg.contains("fill='#fff", ignoreCase = true) ||
                svg.contains("fill=\"white\"", ignoreCase = true)
        return DanmakuWebMask.MaskFrame(
            timeMs = timeMs,
            viewBoxMinX = minX,
            viewBoxMinY = minY,
            viewBoxWidth = vbW,
            viewBoxHeight = vbH,
            pathDataList = paths,
            useEvenOdd = useEvenOdd,
            keepInside = keepInside,
        )
    }

    private fun extractBase64Token(chunk: String): String {
        val sb = StringBuilder(chunk.length)
        for (ch in chunk) {
            if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/' || ch == '=') {
                sb.append(ch)
            } else if (ch == '\r' || ch == '\n' || ch == ' ') {
                continue
            } else {
                break
            }
        }
        return sb.toString()
    }

    private val B64_TABLE =
        IntArray(128) { -1 }.apply {
            for (i in 0..25) this['A'.code + i] = i
            for (i in 0..25) this['a'.code + i] = 26 + i
            for (i in 0..9) this['0'.code + i] = 52 + i
            this['+'.code] = 62
            this['/'.code] = 63
        }

    internal fun decodeBase64(input: String): ByteArray? {
        if (input.isEmpty()) return null
        val out = ByteArrayOutputStream((input.length * 3) / 4 + 4)
        var acc = 0
        var bits = 0
        for (ch in input) {
            if (ch == '=') break
            val code = ch.code
            if (code >= 128) continue
            val v = B64_TABLE[code]
            if (v < 0) continue
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

internal object SvgPathToAndroidPath {
    private val POW10 =
        doubleArrayOf(
            1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9,
            1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18,
        )

    internal fun parseFloatNoAlloc(
        s: String,
        start: Int,
        end: Int,
    ): Float {
        var idx = start
        if (idx >= end) return 0f
        var neg = false
        when (s[idx]) {
            '-' -> {
                neg = true
                idx++
            }
            '+' -> idx++
        }
        var mantissa = 0.0
        var digits = 0
        while (idx < end) {
            val d = s[idx] - '0'
            if (d in 0..9) {
                mantissa = mantissa * 10.0 + d
                digits++
                idx++
            } else {
                break
            }
        }
        var fracDigits = 0
        if (idx < end && s[idx] == '.') {
            idx++
            while (idx < end) {
                val d = s[idx] - '0'
                if (d in 0..9) {
                    if (fracDigits < 18) {
                        mantissa = mantissa * 10.0 + d
                        fracDigits++
                    }
                    digits++
                    idx++
                } else {
                    break
                }
            }
        }
        if (digits == 0) return 0f
        var exp = -fracDigits
        if (idx < end && (s[idx] == 'e' || s[idx] == 'E')) {
            idx++
            var expNeg = false
            if (idx < end) {
                when (s[idx]) {
                    '-' -> {
                        expNeg = true
                        idx++
                    }
                    '+' -> idx++
                }
            }
            var expVal = 0
            while (idx < end) {
                val d = s[idx] - '0'
                if (d in 0..9) {
                    if (expVal < 1000) expVal = expVal * 10 + d
                    idx++
                } else {
                    break
                }
            }
            exp += if (expNeg) -expVal else expVal
        }
        var value =
            when {
                exp == 0 -> mantissa
                exp in 1 until POW10.size -> mantissa * POW10[exp]
                -exp in 1 until POW10.size -> mantissa / POW10[-exp]
                else -> mantissa * Math.pow(10.0, exp.toDouble())
            }
        if (neg) value = -value
        val result = value.toFloat()
        return if (result.isFinite()) result else 0f
    }

    fun appendToPath(
        pathData: String,
        scaleX: Float,
        scaleY: Float,
        offsetX: Float,
        offsetY: Float,
        out: Path,
    ) {
        val len = pathData.length
        var i = 0
        var cmd = 0.toChar()
        var curX = 0f
        var curY = 0f
        var startX = 0f
        var startY = 0f
        var lastCtrlX = 0f
        var lastCtrlY = 0f
        var lastCmd = 0.toChar()

        fun skipSep() {
            while (i < len) {
                val c = pathData[i]
                if (c == ' ' || c == ',' || c == '\n' || c == '\r' || c == '\t') i++ else break
            }
        }

        fun hasNumber(): Boolean {
            skipSep()
            if (i >= len) return false
            val c = pathData[i]
            return c in '0'..'9' || c == '-' || c == '+' || c == '.'
        }

        fun nextFloat(): Float {
            skipSep()
            val start = i
            if (i < len && (pathData[i] == '-' || pathData[i] == '+')) i++
            var sawDot = false
            var sawExp = false
            while (i < len) {
                val c = pathData[i]
                if (c in '0'..'9') {
                    i++
                } else if (c == '.' && !sawDot && !sawExp) {
                    sawDot = true
                    i++
                } else if ((c == 'e' || c == 'E') && !sawExp && i > start) {
                    sawExp = true
                    sawDot = true
                    i++
                    if (i < len && (pathData[i] == '-' || pathData[i] == '+')) i++
                } else {
                    break
                }
            }
            if (i == start) return 0f
            return parseFloatNoAlloc(pathData, start, i)
        }

        fun sx(x: Float): Float = offsetX + x * scaleX
        fun sy(y: Float): Float = offsetY + y * scaleY

        while (i < len) {
            skipSep()
            if (i >= len) break
            val iterStart = i
            val ch = pathData[i]
            if (ch.isLetter()) {
                cmd = ch
                i++
            } else if (cmd == 0.toChar()) {
                i++
                continue
            }

            when (cmd) {
                'M', 'm' -> {
                    var first = true
                    while (hasNumber()) {
                        val x = nextFloat()
                        val y = nextFloat()
                        if (cmd == 'm') {
                            curX += x
                            curY += y
                        } else {
                            curX = x
                            curY = y
                        }
                        if (first) {
                            out.moveTo(sx(curX), sy(curY))
                            startX = curX
                            startY = curY
                            first = false
                        } else {
                            out.lineTo(sx(curX), sy(curY))
                        }
                    }
                    lastCmd = cmd
                }

                'L', 'l' -> {
                    while (hasNumber()) {
                        val x = nextFloat()
                        val y = nextFloat()
                        if (cmd == 'l') {
                            curX += x
                            curY += y
                        } else {
                            curX = x
                            curY = y
                        }
                        out.lineTo(sx(curX), sy(curY))
                    }
                    lastCmd = cmd
                }

                'H', 'h' -> {
                    while (hasNumber()) {
                        val x = nextFloat()
                        curX = if (cmd == 'h') curX + x else x
                        out.lineTo(sx(curX), sy(curY))
                    }
                    lastCmd = cmd
                }

                'V', 'v' -> {
                    while (hasNumber()) {
                        val y = nextFloat()
                        curY = if (cmd == 'v') curY + y else y
                        out.lineTo(sx(curX), sy(curY))
                    }
                    lastCmd = cmd
                }

                'C', 'c' -> {
                    while (hasNumber()) {
                        var x1 = nextFloat()
                        var y1 = nextFloat()
                        var x2 = nextFloat()
                        var y2 = nextFloat()
                        var x = nextFloat()
                        var y = nextFloat()
                        if (cmd == 'c') {
                            x1 += curX; y1 += curY
                            x2 += curX; y2 += curY
                            x += curX; y += curY
                        }
                        out.cubicTo(sx(x1), sy(y1), sx(x2), sy(y2), sx(x), sy(y))
                        lastCtrlX = x2
                        lastCtrlY = y2
                        curX = x
                        curY = y
                    }
                    lastCmd = cmd
                }

                'S', 's' -> {
                    while (hasNumber()) {
                        val x1 =
                            if (lastCmd == 'C' || lastCmd == 'c' || lastCmd == 'S' || lastCmd == 's') {
                                2f * curX - lastCtrlX
                            } else {
                                curX
                            }
                        val y1 =
                            if (lastCmd == 'C' || lastCmd == 'c' || lastCmd == 'S' || lastCmd == 's') {
                                2f * curY - lastCtrlY
                            } else {
                                curY
                            }
                        var x2 = nextFloat()
                        var y2 = nextFloat()
                        var x = nextFloat()
                        var y = nextFloat()
                        if (cmd == 's') {
                            x2 += curX; y2 += curY
                            x += curX; y += curY
                        }
                        out.cubicTo(sx(x1), sy(y1), sx(x2), sy(y2), sx(x), sy(y))
                        lastCtrlX = x2
                        lastCtrlY = y2
                        curX = x
                        curY = y
                        lastCmd = cmd
                    }
                }

                'Q', 'q' -> {
                    while (hasNumber()) {
                        var x1 = nextFloat()
                        var y1 = nextFloat()
                        var x = nextFloat()
                        var y = nextFloat()
                        if (cmd == 'q') {
                            x1 += curX; y1 += curY
                            x += curX; y += curY
                        }
                        out.quadTo(sx(x1), sy(y1), sx(x), sy(y))
                        lastCtrlX = x1
                        lastCtrlY = y1
                        curX = x
                        curY = y
                    }
                    lastCmd = cmd
                }

                'T', 't' -> {
                    while (hasNumber()) {
                        val x1 =
                            if (lastCmd == 'Q' || lastCmd == 'q' || lastCmd == 'T' || lastCmd == 't') {
                                2f * curX - lastCtrlX
                            } else {
                                curX
                            }
                        val y1 =
                            if (lastCmd == 'Q' || lastCmd == 'q' || lastCmd == 'T' || lastCmd == 't') {
                                2f * curY - lastCtrlY
                            } else {
                                curY
                            }
                        var x = nextFloat()
                        var y = nextFloat()
                        if (cmd == 't') {
                            x += curX; y += curY
                        }
                        out.quadTo(sx(x1), sy(y1), sx(x), sy(y))
                        lastCtrlX = x1
                        lastCtrlY = y1
                        curX = x
                        curY = y
                        lastCmd = cmd
                    }
                }

                'A', 'a' -> {
                    while (hasNumber()) {
                        nextFloat() // rx
                        nextFloat() // ry
                        nextFloat() // xAxisRotation
                        nextFloat() // largeArcFlag
                        nextFloat() // sweepFlag
                        val x = nextFloat()
                        val y = nextFloat()
                        if (cmd == 'a') {
                            curX += x
                            curY += y
                        } else {
                            curX = x
                            curY = y
                        }
                        out.lineTo(sx(curX), sy(curY))
                    }
                    lastCmd = cmd
                }

                'Z', 'z' -> {
                    out.close()
                    curX = startX
                    curY = startY
                    lastCmd = cmd
                    cmd = 0.toChar()
                }

                else -> {
                    while (hasNumber()) nextFloat()
                    cmd = 0.toChar()
                }
            }

            // Absolute progress guarantee: never spin infinitely on malformed characters or stray tokens.
            if (i == iterStart) {
                i++
            }
        }
    }
}
