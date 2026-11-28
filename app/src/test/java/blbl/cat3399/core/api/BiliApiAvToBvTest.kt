package blbl.cat3399.core.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliApiAvToBvTest {
    @Test
    fun avToBv_convertsKnownClassicAndModernAids() {
        assertEquals("BV1xx411c7mD", BiliApi.avToBv(2L))
        assertEquals("BV17x411w7KC", BiliApi.avToBv(170001L))
        assertEquals("BV1Q541167Qg", BiliApi.avToBv(455017605L))

        val modern = BiliApi.avToBv(110000000000L)
        assertNotNull(modern)
        assertFalse(modern!!.contains(' '))
        assertTrue(modern.matches(Regex("^BV1[0-9A-Za-z]{9}$")))

        val maxSupported = BiliApi.avToBv((1L shl 51) - 1L)
        assertNotNull(maxSupported)
        assertFalse(maxSupported!!.contains(' '))
        assertTrue(maxSupported.matches(Regex("^BV1[0-9A-Za-z]{9}$")))
    }

    @Test
    fun avToBv_rejectsOutOfRangeAids() {
        assertNull(BiliApi.avToBv(0L))
        assertNull(BiliApi.avToBv(-5L))
        assertNull(BiliApi.avToBv(1L shl 51))
    }
}
