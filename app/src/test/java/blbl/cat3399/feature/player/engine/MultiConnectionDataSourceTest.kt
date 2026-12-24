package blbl.cat3399.feature.player.engine

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MultiConnectionDataSourceTest {
    @Before
    fun setUp() {
        MultiConnectionHostLedger.resetForTest()
    }

    @Test
    fun planner_skips_disabled_small_requests_and_unsupported_hosts() {
        val biliUrl = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/01/video.m4s?deadline=1700000000"
        val otherUrl = "https://example.com/video.mp4"

        assertFalse(MultiConnectionPlanner.shouldAccelerate(enabled = false, uriString = biliUrl, requestedLength = C.LENGTH_UNSET.toLong()))
        assertFalse(MultiConnectionPlanner.shouldAccelerate(enabled = true, uriString = otherUrl, requestedLength = C.LENGTH_UNSET.toLong()))
        assertFalse(MultiConnectionPlanner.shouldAccelerate(enabled = true, uriString = biliUrl, requestedLength = 64L * 1024L))
        assertTrue(MultiConnectionPlanner.shouldAccelerate(enabled = true, uriString = biliUrl, requestedLength = C.LENGTH_UNSET.toLong()))
        assertTrue(MultiConnectionPlanner.shouldAccelerate(enabled = true, uriString = biliUrl, requestedLength = 512L * 1024L))
    }

    @Test
    fun planner_respects_rate_limit_cooldown_and_content_range_parsing() {
        val biliUrl = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/01/video.m4s"
        MultiConnectionHostLedger.markRateLimited(nowMs = 1_000L)
        assertTrue(MultiConnectionHostLedger.isRateLimitCoolingDown(nowMs = 60_000L))
        assertFalse(MultiConnectionPlanner.shouldAccelerate(enabled = true, uriString = biliUrl, requestedLength = C.LENGTH_UNSET.toLong(), nowMs = 60_000L))
        assertTrue(MultiConnectionPlanner.shouldAccelerate(enabled = true, uriString = biliUrl, requestedLength = C.LENGTH_UNSET.toLong(), nowMs = 200_000L))

        assertEquals(10_485_760L, MultiConnectionPlanner.parseContentRangeTotalLength("bytes 0-65535/10485760"))
        assertNull(MultiConnectionPlanner.parseContentRangeTotalLength("bytes 0-65535/*"))
        assertNull(MultiConnectionPlanner.parseContentRangeTotalLength(null))
    }

    @Test
    fun planner_adapts_chunk_size_with_fast_first_chunk() {
        assertEquals(MultiConnectionPlanner.FIRST_CHUNK_BYTES, MultiConnectionPlanner.nextChunkSizeBytes(isFirstChunk = true, estimatedBytesPerSec = 5_000_000.0))
        assertEquals(MultiConnectionPlanner.MIN_CHUNK_BYTES, MultiConnectionPlanner.nextChunkSizeBytes(isFirstChunk = false, estimatedBytesPerSec = 0.0))
        assertEquals(MultiConnectionPlanner.MAX_CHUNK_BYTES, MultiConnectionPlanner.nextChunkSizeBytes(isFirstChunk = false, estimatedBytesPerSec = 5_000_000.0))
    }

    @Test
    fun hostLedger_backs_off_failed_hosts_and_prunes_slow_stragglers() {
        val fastUrl = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/1/a.m4s"
        val slowUrl = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/1/a.m4s"
        val brokenUrl = "https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/1/a.m4s"
        val candidates = listOf(brokenUrl, slowUrl, fastUrl)

        val t0 = 10_000L
        MultiConnectionHostLedger.recordFailure("upos-sz-mirrorhw.bilivideo.com", nowMs = t0)
        // Fast host: 8 MB/s; Slow host: 200 KB/s (< 1/6 of fast)
        repeat(2) {
            MultiConnectionHostLedger.recordSuccess("upos-sz-mirrorali.bilivideo.com", bytes = 800_000L, durationMs = 100L, nowMs = t0 + 10)
            MultiConnectionHostLedger.recordSuccess("upos-sz-mirrorcos.bilivideo.com", bytes = 20_000L, durationMs = 100L, nowMs = t0 + 20)
        }

        // Broken host is backed off and slow host is pruned, so fast host (index 2) is picked.
        val picked = MultiConnectionHostLedger.pickCandidateIndex(candidates = candidates, nowMs = t0 + 500L)
        assertEquals(2, picked)
    }
}
