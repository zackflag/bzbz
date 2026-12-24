package blbl.cat3399.core.api

import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

data class VideoAiSummaryPoint(
    val timestampSec: Long,
    val content: String,
)

data class VideoAiSummaryOutline(
    val title: String,
    val timestampSec: Long,
    val points: List<VideoAiSummaryPoint>,
)

data class VideoAiSummary(
    val resultCode: Int,
    val resultType: Int,
    val summary: String,
    val outlines: List<VideoAiSummaryOutline>,
) {
    val hasContent: Boolean
        get() = summary.isNotBlank() || outlines.isNotEmpty()
}

data class AiSummaryDisplayRow(
    val label: String,
    val timestampMs: Long?,
)

object AiSummaryApi {
    private const val TAG = "AiSummaryApi"

    suspend fun fetch(
        bvid: String,
        cid: Long,
        upMid: Long? = null,
    ): VideoAiSummary {
        val safeBvid = bvid.trim()
        require(safeBvid.isNotBlank() && cid > 0L) { "缺少 bvid 或 cid" }
        return withContext(Dispatchers.IO) {
            try {
                val keys = BiliClient.ensureWbiKeys()
                val params =
                    LinkedHashMap<String, String>().apply {
                        put("bvid", safeBvid)
                        put("cid", cid.toString())
                        upMid?.takeIf { it > 0L }?.let { put("up_mid", it.toString()) }
                    }
                val url =
                    BiliClient.signedWbiUrl(
                        path = "/x/web-interface/view/conclusion/get",
                        params = params,
                        keys = keys,
                    )
                val json = BiliClient.getJson(url)
                val apiCode = json.optInt("code", -1)
                if (apiCode != 0) {
                    val msg = json.optString("message", "").trim().ifBlank { "获取 AI 总结失败（code=$apiCode）" }
                    throw BiliApiException(apiCode = apiCode, apiMessage = msg)
                }
                parseDataObject(json.optJSONObject("data"))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "fetch failed bvid=$safeBvid cid=$cid", t)
                throw t
            }
        }
    }

    internal fun parseDataObject(data: JSONObject?): VideoAiSummary {
        if (data == null) {
            return VideoAiSummary(resultCode = 1, resultType = 0, summary = "", outlines = emptyList())
        }
        val resultCode = data.optInt("code", 1)
        val modelResult = data.optJSONObject("model_result")
            ?: return VideoAiSummary(resultCode = resultCode, resultType = 0, summary = "", outlines = emptyList())
        val resultType = modelResult.optInt("result_type", 0)
        val summary = modelResult.optString("summary", "").trim()
        val outlinesArr = modelResult.optJSONArray("outline")
        val outlines = ArrayList<VideoAiSummaryOutline>()
        if (outlinesArr != null) {
            for (i in 0 until outlinesArr.length()) {
                val obj = outlinesArr.optJSONObject(i) ?: continue
                val title = obj.optString("title", "").trim()
                val ts = obj.optLong("timestamp", -1L).coerceAtLeast(0L)
                val partArr = obj.optJSONArray("part_outline")
                val points = ArrayList<VideoAiSummaryPoint>()
                if (partArr != null) {
                    for (j in 0 until partArr.length()) {
                        val pObj = partArr.optJSONObject(j) ?: continue
                        val content = pObj.optString("content", "").trim()
                        if (content.isBlank()) continue
                        val pTs = pObj.optLong("timestamp", ts).coerceAtLeast(0L)
                        points.add(VideoAiSummaryPoint(timestampSec = pTs, content = content))
                    }
                }
                if (title.isNotBlank() || points.isNotEmpty()) {
                    outlines.add(
                        VideoAiSummaryOutline(
                            title = title,
                            timestampSec = ts,
                            points = points,
                        ),
                    )
                }
            }
        }
        return VideoAiSummary(
            resultCode = resultCode,
            resultType = resultType,
            summary = summary,
            outlines = outlines,
        )
    }

    fun buildDisplayRows(summary: VideoAiSummary): List<AiSummaryDisplayRow> {
        val rows = ArrayList<AiSummaryDisplayRow>()
        if (summary.summary.isNotBlank()) {
            rows.add(
                AiSummaryDisplayRow(
                    label = "【摘要】${summary.summary}",
                    timestampMs = null,
                ),
            )
        }
        for (outline in summary.outlines) {
            if (outline.title.isNotBlank()) {
                rows.add(
                    AiSummaryDisplayRow(
                        label = "${formatTimestamp(outline.timestampSec)}  ${outline.title}",
                        timestampMs = outline.timestampSec * 1000L,
                    ),
                )
            }
            for (point in outline.points) {
                rows.add(
                    AiSummaryDisplayRow(
                        label = "  ${formatTimestamp(point.timestampSec)}  ${point.content}",
                        timestampMs = point.timestampSec * 1000L,
                    ),
                )
            }
        }
        return rows
    }

    fun emptyReasonText(summary: VideoAiSummary): String =
        when (summary.resultCode) {
            -1 -> "该视频不支持 AI 视频总结"
            1 -> "该视频暂无 AI 总结（可能未识别到语音或尚未生成）"
            else -> "当前视频暂无可用的 AI 总结内容"
        }

    internal fun formatTimestamp(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val h = safe / 3600L
        val m = (safe % 3600L) / 60L
        val s = safe % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}
