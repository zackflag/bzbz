package blbl.cat3399.core.image

import org.junit.Assert.assertEquals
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
}
