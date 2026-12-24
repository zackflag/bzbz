package blbl.cat3399.feature.player

import blbl.cat3399.core.api.HighEnergyCurveApi
import blbl.cat3399.core.api.video.AudioTrack
import blbl.cat3399.core.api.video.VideoAudioKind
import blbl.cat3399.core.api.video.VideoChapter
import blbl.cat3399.core.api.video.VideoMediaRequestProfile
import blbl.cat3399.core.api.video.VideoTrack
import blbl.cat3399.core.api.video.VideoTrackInfo
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.prefs.AppPrefs
import blbl.cat3399.feature.my.ToViewFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase1EnhancementsTest {
    @Test
    fun highEnergyCurve_normalizes_and_downsamples_cleanly() {
        assertNull(HighEnergyCurveApi.normalizeCurvePoints(listOf(1.0, 2.0, 3.0)))
        assertNull(HighEnergyCurveApi.normalizeCurvePoints(List(20) { 5.0 }))

        val raw = (0 until 200).map { idx -> if (idx in 90..110) 100.0 else 10.0 + (idx % 5) }
        val normalized = HighEnergyCurveApi.normalizeCurvePoints(raw, maxSamples = 64)
        assertNotNull(normalized)
        assertEquals(64, normalized!!.size)
        assertTrue(normalized.all { it in 0.08f..1.0f })
        assertTrue(normalized[32] > normalized[5])
    }

    @Test
    fun trackBadgeFormatter_enriches_quality_and_audio_labels() {
        val track =
            VideoTrack(
                qn = 120,
                codecid = 12,
                isDolbyVision = false,
                urls = listOf("https://example.com/v.m4s"),
                mediaRequestProfile = VideoMediaRequestProfile.WEB,
                info =
                    VideoTrackInfo(
                        mimeType = "video/mp4",
                        codecs = "hev1",
                        bandwidth = 12_500_000L,
                        width = 3840,
                        height = 2160,
                        frameRate = "60000/1001",
                        segmentBase = null,
                    ),
            )
        val qLabel =
            PlayerTrackBadgeFormatter.formatVideoQualityLabel(
                qn = 120,
                baseLabel = "4K 超清",
                tracks = listOf(track),
                availableQns = setOf(120),
                preferCodec = "HEVC",
            )
        assertEquals("4K 超清 · 60fps / HEVC / 12.5Mbps", qLabel)

        val audio =
            AudioTrack(
                id = 30251,
                kind = VideoAudioKind.FLAC,
                urls = listOf("https://example.com/a.m4s"),
                mediaRequestProfile = VideoMediaRequestProfile.WEB,
                info =
                    VideoTrackInfo(
                        mimeType = "audio/mp4",
                        codecs = "fLaC",
                        bandwidth = 1_450_000L,
                        width = null,
                        height = null,
                        frameRate = null,
                        segmentBase = null,
                    ),
            )
        val aLabel =
            PlayerTrackBadgeFormatter.formatAudioTrackLabel(
                audioId = 30251,
                baseLabel = "Hi-Res 无损",
                tracks = listOf(audio),
                availableIds = setOf(30251),
            )
        assertEquals("Hi-Res 无损 · 1.45Mbps", aLabel)
    }

    @Test
    fun displayFrameRateMatcher_picks_exact_or_integer_multiple_mode() {
        val modes =
            listOf(
                DisplayFrameRateMatcher.ModeCandidate(modeId = 1, width = 3840, height = 2160, refreshRate = 60f),
                DisplayFrameRateMatcher.ModeCandidate(modeId = 2, width = 3840, height = 2160, refreshRate = 24f),
                DisplayFrameRateMatcher.ModeCandidate(modeId = 3, width = 3840, height = 2160, refreshRate = 50f),
                DisplayFrameRateMatcher.ModeCandidate(modeId = 4, width = 1920, height = 1080, refreshRate = 24f),
            )
        assertEquals(2, DisplayFrameRateMatcher.pickBestModeId(modes, 3840, 2160, 23.976f))
        assertEquals(3, DisplayFrameRateMatcher.pickBestModeId(modes, 3840, 2160, 25f))
        assertEquals(1, DisplayFrameRateMatcher.pickBestModeId(modes, 3840, 2160, 59.94f))
    }

    @Test
    fun chapters_and_bangumi_oped_independent_skip_behave_correctly() {
        val chapters =
            listOf(
                VideoChapter("开场", 0L, 60_000L),
                VideoChapter("核心拆解", 60_000L, 180_000L),
                VideoChapter("总结", 180_000L, 240_000L),
            )
        assertEquals("开场", findActiveChapterTitle(chapters, 12_000L))
        assertEquals("核心拆解", findActiveChapterTitle(chapters, 90_000L))
        assertEquals("总结", findActiveChapterTitle(chapters, 239_999L))

        val pgcOp = SkipSegment(id = "pgc:intro:0-90000", startMs = 0L, endMs = 90_000L, category = "intro", source = "pgc_clip", actionType = "skip")
        val sbSponsor = SkipSegment(id = "sb:1", startMs = 100_000L, endMs = 130_000L, category = "sponsor", source = "sponsorblock", actionType = "skip")

        val onlyBangumi =
            filterAutoSkipSegments(
                segments = listOf(pgcOp, sbSponsor),
                selectedCategories = listOf("sponsor"),
                skipBangumiOpEdEnabled = true,
                sponsorBlockEnabled = false,
            )
        assertEquals(listOf(pgcOp), onlyBangumi)
    }

    @Test
    fun toViewFilter_and_autoFrameRate_normalization_work_correctly() {
        fun sampleCard(bvid: String, progressSec: Long?, finished: Boolean) =
            VideoCard(
                bvid = bvid,
                cid = 1L,
                title = bvid,
                coverUrl = "",
                durationSec = 300,
                ownerName = "up",
                ownerFace = null,
                view = null,
                danmaku = null,
                pubDate = null,
                pubDateText = null,
                progressSec = progressSec,
                progressFinished = finished,
            )

        val cards =
            listOf(
                sampleCard("BV1", null, false),
                sampleCard("BV2", 45L, false),
                sampleCard("BV3", 300L, true),
            )
        assertEquals(listOf("BV1", "BV2", "BV3"), ToViewFilter.ALL.apply(cards).map { it.bvid })
        assertEquals(listOf("BV1"), ToViewFilter.UNWATCHED.apply(cards).map { it.bvid })
        assertEquals(listOf("BV1", "BV2"), ToViewFilter.UNFINISHED.apply(cards).map { it.bvid })
        assertEquals(1, ToViewFilter.watchedCount(cards))

        assertEquals(AppPrefs.PLAYER_AUTO_FRAME_RATE_OFF, AppPrefs.normalizePlayerAutoFrameRateMode("bad"))
        assertEquals(AppPrefs.PLAYER_AUTO_FRAME_RATE_SEAMLESS, AppPrefs.normalizePlayerAutoFrameRateMode("SEAMLESS"))
        assertEquals(AppPrefs.PLAYER_AUTO_FRAME_RATE_ALWAYS, AppPrefs.normalizePlayerAutoFrameRateMode("always"))
    }

    @Test
    fun pgc_non_oped_clip_not_skipped_by_oped_toggle_and_afr_prefers_exact_multiple_and_pbp_aligns() {
        val pgcOp = SkipSegment(id = "pgc:intro", startMs = 0L, endMs = 90_000L, category = "intro", source = "pgc_clip", actionType = "skip")
        val pgcEd = SkipSegment(id = "pgc:outro", startMs = 1200_000L, endMs = 1290_000L, category = "outro", source = "pgc_clip", actionType = "skip")
        val pgcOther = SkipSegment(id = "pgc:preview", startMs = 1290_000L, endMs = 1320_000L, category = "preview", source = "pgc_clip", actionType = "skip")

        val onlyOpEd =
            filterAutoSkipSegments(
                segments = listOf(pgcOp, pgcEd, pgcOther),
                selectedCategories = listOf("sponsor"),
                skipBangumiOpEdEnabled = true,
                sponsorBlockEnabled = false,
            )
        assertEquals(listOf(pgcOp, pgcEd), onlyOpEd)

        // Exact integer multiples (119.88Hz for 23.976fps, 59.94Hz for 29.97fps) should beat inexact 24.0Hz/30.0Hz.
        val ntscModes =
            listOf(
                DisplayFrameRateMatcher.ModeCandidate(modeId = 10, width = 3840, height = 2160, refreshRate = 24.0f),
                DisplayFrameRateMatcher.ModeCandidate(modeId = 11, width = 3840, height = 2160, refreshRate = 119.88f),
                DisplayFrameRateMatcher.ModeCandidate(modeId = 12, width = 3840, height = 2160, refreshRate = 30.0f),
                DisplayFrameRateMatcher.ModeCandidate(modeId = 13, width = 3840, height = 2160, refreshRate = 59.94f),
            )
        assertEquals(11, DisplayFrameRateMatcher.pickBestModeId(ntscModes, 3840, 2160, 23.976f))
        assertEquals(13, DisplayFrameRateMatcher.pickBestModeId(ntscModes, 3840, 2160, 29.97f))
        assertEquals(13, DisplayFrameRateMatcher.pickBestModeId(ntscModes, 3840, 2160, 29.97f, currentModeId = 13))

        // HighEnergyCurveApi preserves index alignment when invalid/negative values appear in the first half.
        val alignedRaw = listOf(Double.NaN, -1.0, Double.NaN, -5.0, 10.0, 10.0, 10.0, 100.0)
        val aligned = HighEnergyCurveApi.normalizeCurvePoints(alignedRaw, maxSamples = 8)
        assertNotNull(aligned)
        assertEquals(8, aligned!!.size)
        assertTrue(aligned[7] > aligned[0])
    }
}
