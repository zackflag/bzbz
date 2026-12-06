package blbl.cat3399.core.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ImageLoaderTest {
    @Test
    fun computeCacheBytesDoesNotOverflowOnLargeHeap() {
        val twoGb = 2L * 1024L * 1024L * 1024L
        val fourGb = 4L * 1024L * 1024L * 1024L

        assertEquals(64 * 1024 * 1024, ImageLoader.computeCacheBytes(twoGb))
        assertEquals(64 * 1024 * 1024, ImageLoader.computeCacheBytes(fourGb))
        assertEquals(4 * 1024 * 1024, ImageLoader.computeCacheBytes(16L * 1024L * 1024L))
    }

    @Test
    fun normalizeImageUrl_should_upgrade_bili_and_biliimg_http_urls() {
        assertEquals(
            "https://i0.hdslb.com/bfs/new_dyn/demo.png",
            ImageLoader.normalizeImageUrl("http://i0.hdslb.com/bfs/new_dyn/demo.png"),
        )
        assertEquals(
            "https://i0.biliimg.com/bfs/new_dyn/demo.png",
            ImageLoader.normalizeImageUrl("http://i0.biliimg.com/bfs/new_dyn/demo.png"),
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/new_dyn/demo.png",
            ImageLoader.normalizeImageUrl("//i0.hdslb.com/bfs/new_dyn/demo.png"),
        )
    }

    @Test
    fun cacheKeyFor_should_separate_distinct_target_resolutions() {
        val url = "https://example.com/image.png"
        assertNotEquals(
            ImageLoader.cacheKeyFor(url, 120),
            ImageLoader.cacheKeyFor(url, 2048),
        )
    }
}
