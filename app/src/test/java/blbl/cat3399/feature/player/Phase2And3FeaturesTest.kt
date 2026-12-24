package blbl.cat3399.feature.player

import blbl.cat3399.core.api.AiSummaryApi
import blbl.cat3399.core.api.VideoAiSummary
import blbl.cat3399.core.api.VideoAiSummaryOutline
import blbl.cat3399.core.api.VideoAiSummaryPoint
import blbl.cat3399.core.cast.BiliCastReceiver
import blbl.cat3399.core.cast.BiliCastTarget
import blbl.cat3399.core.cast.BiliCastUriParser
import blbl.cat3399.core.model.Danmaku
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.prefs.AppPrefs
import blbl.cat3399.core.prefs.ConfigCloudSync
import blbl.cat3399.feature.live.LiveRoomPreferenceStore
import blbl.cat3399.feature.player.danmaku.DanmakuDuplicateMerger
import blbl.cat3399.feature.player.danmaku.DanmakuWebMaskParser
import blbl.cat3399.feature.video.ContentFilterRules
import blbl.cat3399.feature.video.VideoCardVisibilityFilter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.GZIPOutputStream

class Phase2And3FeaturesTest {
    @After
    fun tearDown() {
        VideoCardVisibilityFilter.clearSessionState()
    }

    private fun sampleCard(
        bvid: String,
        title: String,
        durationSec: Int = 300,
        ownerName: String = "测试UP",
        ownerMid: Long = 1001L,
        isChargingArc: Boolean = false,
        business: String? = null,
    ) = VideoCard(
        bvid = bvid,
        cid = 1L,
        title = title,
        coverUrl = "",
        durationSec = durationSec,
        ownerName = ownerName,
        ownerFace = null,
        ownerMid = ownerMid,
        view = null,
        danmaku = null,
        pubDate = null,
        pubDateText = null,
        isChargingArc = isChargingArc,
        business = business,
    )

    @Test
    fun contentFilterRules_and_undoDismiss_work_correctly() {
        val rules =
            ContentFilterRules(
                enabled = true,
                rawKeywords = "抽奖, /营销|标题党/",
                rawBlockedUps = "2002, 某广告号",
                minDurationSec = 60,
                blockVertical = true,
                blockSponsored = true,
            )

        val good = sampleCard("BV1", "深度评测：4K 电视画质对比", durationSec = 420)
        val kwHit = sampleCard("BV2", "转发抽奖送手机")
        val regexHit = sampleCard("BV3", "震惊！这是标题党测试")
        val midHit = sampleCard("BV4", "正常视频", ownerMid = 2002L)
        val upNameHit = sampleCard("BV5", "正常视频", ownerName = "某广告号官方")
        val shortHit = sampleCard("BV6", "超短片段", durationSec = 25)
        val sponsoredHit = sampleCard("BV7", "充电专属内容", isChargingArc = true)
        val verticalHit = sampleCard("BV8", "日常记录 #竖屏")

        val filtered =
            VideoCardVisibilityFilter.filterVisible(
                cards = listOf(good, kwHit, regexHit, midHit, upNameHit, shortHit, sponsoredHit, verticalHit),
                applyContentRules = true,
                rules = rules,
            )
        assertEquals(listOf("BV1"), filtered.map { it.bvid })

        // Test dismiss & undo round-trip
        VideoCardVisibilityFilter.hideCard(good, position = 2)
        assertTrue(VideoCardVisibilityFilter.filterVisible(listOf(good)).isEmpty())
        assertEquals("BV1", VideoCardVisibilityFilter.lastDismissedEntry()?.card?.bvid)

        val restored = VideoCardVisibilityFilter.undoLastHidden()
        assertNotNull(restored)
        assertEquals(2, restored!!.position)
        assertEquals(listOf("BV1"), VideoCardVisibilityFilter.filterVisible(listOf(good)).map { it.bvid })
        assertNull(VideoCardVisibilityFilter.undoLastHidden())
    }

    @Test
    fun danmakuDuplicateMerger_merges_within_window_and_preserves_special_modes() {
        val list =
            listOf(
                Danmaku(timeMs = 1_000, mode = 1, text = "前方高能", color = 0xFFFFFF, fontSize = 25, weight = 3, attr = 0),
                Danmaku(timeMs = 2_500, mode = 1, text = " 前方高能 ", color = 0xFFFFFF, fontSize = 25, weight = 8, attr = 0),
                Danmaku(timeMs = 4_000, mode = 1, text = "前方高能", color = 0xFF0000, fontSize = 25, weight = 5, attr = 0),
                Danmaku(timeMs = 5_000, mode = 7, text = "前方高能", color = 0xFFFFFF, fontSize = 25, weight = 10, attr = 0),
                Danmaku(timeMs = 12_000, mode = 1, text = "前方高能", color = 0xFFFFFF, fontSize = 25, weight = 2, attr = 0),
            )
        val merged = DanmakuDuplicateMerger.merge(list, windowMs = 8_000)
        assertEquals(3, merged.size)
        assertEquals("前方高能 ×3", merged[0].text)
        assertEquals(1_000, merged[0].timeMs)
        assertEquals(8, merged[0].weight)
        assertEquals(7, merged[1].mode)
        assertEquals("前方高能", merged[1].text)
        assertEquals(12_000, merged[2].timeMs)
        assertEquals("前方高能", merged[2].text)
    }

    @Test
    fun danmakuWebMaskParser_parses_binary_container_and_svg_frames() {
        val svg1 = "<svg viewBox=\"0 0 640 360\"><path d=\"M10 10 L100 10 L100 100 Z\"/></svg>"
        val svg2 = "<svg viewBox=\"0 0 640 360\"><path d=\"M20 20 L200 20 L200 200 Z\"/></svg>"
        val b64a = Base64.getEncoder().encodeToString(svg1.toByteArray(Charsets.UTF_8))
        val b64b = Base64.getEncoder().encodeToString(svg2.toByteArray(Charsets.UTF_8))
        val rawSegPayload =
            ByteArray(16) +
                ("data:image/svg+xml;base64,$b64a" + "\n" + "data:image/svg+xml;base64,$b64b").toByteArray(Charsets.UTF_8)
        val gzipBytes =
            ByteArrayOutputStream().use { bos ->
                GZIPOutputStream(bos).use { it.write(rawSegPayload) }
                bos.toByteArray()
            }

        val headerAndIndex = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        headerAndIndex.put("MASK".toByteArray(Charsets.US_ASCII))
        headerAndIndex.putInt(1)
        headerAndIndex.putInt(0)
        headerAndIndex.putInt(1) // 1 segment
        headerAndIndex.putLong(0L) // segment start time 0ms
        headerAndIndex.putLong(32L) // segment offset 32

        val fileBytes = headerAndIndex.array() + gzipBytes
        val mask = DanmakuWebMaskParser.parse(fileBytes, fps = 15)
        assertNotNull(mask)
        assertEquals(1, mask!!.segmentCount)

        val frame0 = mask.frameAtBlocking(100L)
        assertNotNull(frame0)
        assertEquals(640f, frame0!!.viewBoxWidth, 0.01f)
        assertEquals(360f, frame0.viewBoxHeight, 0.01f)
        assertEquals(listOf("M10 10 L100 10 L100 100 Z"), frame0.pathDataList)

        val frame1 = mask.frameAtBlocking(6_000L)
        assertNotNull(frame1)
        assertEquals(listOf("M20 20 L200 20 L200 200 Z"), frame1!!.pathDataList)
    }

    @Test
    fun cloudSync_urls_and_normalization_work_correctly() {
        assertEquals(AppPrefs.CLOUD_SYNC_MODE_SELF_HOSTED, AppPrefs.normalizeCloudSyncMode("unknown"))
        assertEquals(AppPrefs.CLOUD_SYNC_MODE_WEBDAV, AppPrefs.normalizeCloudSyncMode("WEBDAV"))
        assertEquals("living_room", AppPrefs.normalizeCloudSyncProfile(" living room! "))
        assertEquals("default", AppPrefs.normalizeCloudSyncProfile("   "))

        assertEquals(
            "http://47.100.78.241:8181/api/v1/sync/config?profile=tv_main",
            ConfigCloudSync.buildSelfHostedUrl("http://47.100.78.241:8181/", "tv_main"),
        )
        assertEquals(
            "https://dav.example.com/bzbz/bzbz-config-default.json",
            ConfigCloudSync.buildWebDavFileUrl("https://dav.example.com/bzbz/", "default"),
        )
        assertEquals(
            "https://dav.example.com/custom.json",
            ConfigCloudSync.buildWebDavFileUrl("https://dav.example.com/custom.json", "default"),
        )
    }

    @Test
    fun biliCastUriParser_parses_vod_bangumi_live_and_soap_timestamps() {
        val vod = BiliCastUriParser.parse("https://www.bilibili.com/video/BV1GJ411x7h7?cid=12345&t=95")
        assertTrue(vod is BiliCastTarget.Vod)
        vod as BiliCastTarget.Vod
        assertEquals("BV1GJ411x7h7", vod.bvid)
        assertEquals(12345L, vod.cid)
        assertEquals(95_000L, vod.startPositionMs)

        val ep = BiliCastUriParser.parse("https://www.bilibili.com/bangumi/play/ep765432")
        assertTrue(ep is BiliCastTarget.Vod)
        assertEquals(765432L, (ep as BiliCastTarget.Vod).epId)

        val live = BiliCastUriParser.parse("https://live.bilibili.com/21452505")
        assertTrue(live is BiliCastTarget.Live)
        assertEquals(21452505L, (live as BiliCastTarget.Live).roomId)

        val jsonCast = BiliCastUriParser.parse("{\"aid\":170001,\"cid\":279786,\"positionMs\":30000}")
        assertTrue(jsonCast is BiliCastTarget.Vod)
        assertEquals(170001L, (jsonCast as BiliCastTarget.Vod).aid)
        assertEquals(279786L, jsonCast.cid)
        assertEquals(30_000L, jsonCast.startPositionMs)

        assertEquals(3_665_000L, BiliCastUriParser.parseSoapHmsToMs("01:01:05"))
        assertEquals("01:01:05", BiliCastUriParser.formatMsToSoapHms(3_665_000L))
    }

    @Test
    fun aiSummary_display_rows_and_live_room_lru_memory_work() {
        val summary =
            VideoAiSummary(
                resultCode = 0,
                resultType = 2,
                summary = "本视频全面对比了三款 4K 电视的控光与刷新率表现。",
                outlines =
                    listOf(
                        VideoAiSummaryOutline(
                            title = "亮度与 HDR 对比",
                            timestampSec = 75L,
                            points = listOf(VideoAiSummaryPoint(timestampSec = 92L, content = "峰值亮度实测")),
                        ),
                    ),
            )
        val rows = AiSummaryApi.buildDisplayRows(summary)
        assertEquals(3, rows.size)
        assertNull(rows[0].timestampMs)
        assertEquals(75_000L, rows[1].timestampMs)
        assertTrue(rows[1].label.startsWith("01:15"))
        assertEquals(92_000L, rows[2].timestampMs)

        var raw = ""
        raw = LiveRoomPreferenceStore.upsert(raw, roomId = 100L, targetQn = 10000, lineOrder = 2, maxRooms = 2)
        raw = LiveRoomPreferenceStore.upsert(raw, roomId = 200L, targetQn = 400, lineOrder = 1, maxRooms = 2)
        raw = LiveRoomPreferenceStore.upsert(raw, roomId = 300L, targetQn = 10000, lineOrder = 3, maxRooms = 2)
        val parsed = LiveRoomPreferenceStore.parseAll(raw)
        assertFalse(parsed.containsKey(100L))
        assertEquals(400, parsed[200L]?.targetQn)
        assertEquals(3, parsed[300L]?.lineOrder)
    }

    @Test
    fun audit_regressions_cast_parser_content_filter_danmaku_and_webdav() {
        // 1. ContentFilter: "History"/"Toy Story" not blocked by blockVertical; regex quantifier comma preserved
        val rules =
            ContentFilterRules(
                enabled = true,
                rawKeywords = "/广告{1,3}/, 抽奖",
                blockVertical = true,
            )
        assertFalse(rules.matches(sampleCard("BV1", "World History Documentary")))
        assertFalse(rules.matches(sampleCard("BV2", "Toy Story 4K Review")))
        assertTrue(rules.matches(sampleCard("BV3", "全程广告广告无尿点")))
        assertTrue(rules.matches(sampleCard("BV4", "街头随拍 #shorts")))

        // 2. DanmakuDuplicateMerger: keeps modes distinct, trims text, preserves high-like attr
        val merged =
            DanmakuDuplicateMerger.merge(
                listOf(
                    Danmaku(timeMs = 1_000, mode = 1, text = " 666 ", color = 0xFFFFFF, fontSize = 25, weight = 1, attr = 0),
                    Danmaku(timeMs = 1_500, mode = 1, text = "666", color = 0xFFFFFF, fontSize = 25, weight = 2, attr = 4),
                    Danmaku(timeMs = 2_000, mode = 5, text = "666", color = 0xFFFFFF, fontSize = 25, weight = 3, attr = 0),
                ),
            )
        assertEquals(2, merged.size)
        assertEquals("666 ×2", merged[0].text)
        assertEquals(4, merged[0].attr)
        assertEquals(5, merged[1].mode)

        // 3. WebMask: evenodd & white CSS mask selects DST_IN (keepInside=true) + viewBox minX/minY
        val evenOddFrame =
            DanmakuWebMaskParser.parseSvgFrame(
                "<svg viewBox=\"10 20 640 360\"><path fill=\"#ffffff\" fill-rule=\"evenodd\" d=\"M0 0 H640 V360 H0 Z\"/></svg>",
                timeMs = 500L,
            )
        assertNotNull(evenOddFrame)
        assertTrue(evenOddFrame!!.useEvenOdd)
        assertTrue(evenOddFrame.keepInside)
        assertEquals(10f, evenOddFrame.viewBoxMinX, 0.01f)
        assertEquals(20f, evenOddFrame.viewBoxMinY, 0.01f)

        // 4. BiliCastUriParser: "AV1" never triggers av1; primary VOD beats live mention in metadata; &amp;lt; not double-unescaped
        assertNull(BiliCastUriParser.parse("https://example.com/demo", metadataXml = "<title>4K AV1 演示</title>"))
        val vodOverLiveMeta =
            BiliCastUriParser.parse(
                rawUri = "https://www.bilibili.com/video/bv1GJ411x7h7",
                metadataXml = "<desc>关注直播 live.bilibili.com/99999</desc>",
            )
        assertTrue(vodOverLiveMeta is BiliCastTarget.Vod)
        assertEquals("BV1GJ411x7h7", (vodOverLiveMeta as BiliCastTarget.Vod).bvid)
        assertEquals("&lt;tag&gt;", BiliCastUriParser.unescapeXml("&amp;lt;tag&amp;gt;"))

        // 5. SOAP XML tag extraction & HTTP absolute-URI normalization
        assertEquals("00:01:30", BiliCastReceiver.extractXmlTag("<TargetPosition>99</TargetPosition><Target>00:01:30</Target>", "Target"))
        assertEquals("", BiliCastReceiver.extractXmlTag("<CurrentURIMetaData/>", "CurrentURIMetaData"))
        assertEquals("/avtransport/control", BiliCastReceiver.normalizeHttpTargetPath("http://192.168.1.5:48181/avtransport/control?x=1"))

        // 6. WebDAV URL preserves query params cleanly
        assertEquals(
            "https://dav.example.com/bzbz/bzbz-config-tv.json?token=1",
            ConfigCloudSync.buildWebDavFileUrl("https://dav.example.com/bzbz/?token=1", "tv"),
        )

        // 7. AiSummaryApi non-zero resultCode treated as empty
        val failedSummary = VideoAiSummary(resultCode = 1, resultType = 0, summary = "ignored", outlines = emptyList())
        assertFalse(failedSummary.hasContent)
    }
}
