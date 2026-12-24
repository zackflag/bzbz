package blbl.cat3399.core.api

import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.ceil

object HighEnergyCurveApi {
    private const val TAG = "HighEnergyCurve"
    private const val MAX_RENDER_POINTS = 96

    suspend fun fetchNormalizedCurve(cid: Long): FloatArray? {
        if (cid <= 0L) return null
        return withContext(Dispatchers.IO) {
            try {
                val url = "https://bvc.bilivideo.com/pbp/data?cid=$cid"
                val res =
                    BiliClient.requestStringResponse(
                        url = url,
                        headers = mapOf("Referer" to "https://www.bilibili.com/"),
                        noCookies = true,
                    )
                if (!res.isSuccessful || res.body.isBlank()) return@withContext null
                val json = JSONObject(res.body)
                val events = json.optJSONObject("events")?.optJSONArray("default") ?: return@withContext null
                if (events.length() < 4) return@withContext null
                val raw = ArrayList<Double>(events.length())
                for (i in 0 until events.length()) {
                    val v = events.optDouble(i, Double.NaN)
                    if (v.isFinite() && v >= 0.0) raw.add(v)
                }
                normalizeCurvePoints(raw, maxSamples = MAX_RENDER_POINTS)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.d(TAG, "fetch pbp skipped cid=$cid: ${t.message}")
                null
            }
        }
    }

    internal fun normalizeCurvePoints(
        rawValues: List<Double>,
        maxSamples: Int = MAX_RENDER_POINTS,
    ): FloatArray? {
        val valid = rawValues.filter { it.isFinite() && it >= 0.0 }
        if (valid.size < 4) return null

        val targetCount = maxSamples.coerceAtLeast(4).coerceAtMost(valid.size)
        val sampled = FloatArray(targetCount)
        if (valid.size == targetCount) {
            for (i in valid.indices) sampled[i] = valid[i].toFloat()
        } else {
            val bucketSize = valid.size.toDouble() / targetCount.toDouble()
            for (i in 0 until targetCount) {
                val start = (i * bucketSize).toInt().coerceIn(0, valid.lastIndex)
                val end = ceil((i + 1) * bucketSize).toInt().coerceIn(start + 1, valid.size)
                var sum = 0.0
                for (j in start until end) sum += valid[j]
                sampled[i] = (sum / (end - start)).toFloat()
            }
        }

        // Smooth with a lightweight 3-tap kernel so the curve looks crisp on TV displays.
        val smoothed = FloatArray(targetCount)
        for (i in 0 until targetCount) {
            val prev = sampled[(i - 1).coerceAtLeast(0)]
            val cur = sampled[i]
            val next = sampled[(i + 1).coerceAtMost(targetCount - 1)]
            smoothed[i] = prev * 0.25f + cur * 0.50f + next * 0.25f
        }

        var minVal = Float.MAX_VALUE
        var maxVal = Float.MIN_VALUE
        for (v in smoothed) {
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        val span = maxVal - minVal
        if (span <= 1e-4f) return null

        val out = FloatArray(targetCount)
        for (i in 0 until targetCount) {
            val norm = ((smoothed[i] - minVal) / span).coerceIn(0f, 1f)
            out[i] = 0.08f + norm * 0.92f
        }
        return out
    }
}
