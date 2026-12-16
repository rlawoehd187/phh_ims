package me.phh.sip

import org.junit.Assert.*
import org.junit.Test

class AmrFormatTest {
    private fun frame(ft: Int, bits: Int): ByteArray {
        val f = ByteArray(1 + (bits + 7) / 8) { (it * 37 + 11).toByte() }
        f[0] = ((ft shl 3) or 4).toByte()
        // The bits after the speech are 0
        if (bits % 8 != 0) f[f.size - 1] = (f.last().toInt() and (0xff00 shr (bits % 8))).toByte()
        return f
    }

    private fun roundTrip(format: AmrFormat, ft: Int, bits: Int) {
        val f = frame(ft, bits)
        assertEquals(f.size, format.storageSize(f[0]))
        for (aligned in listOf(false, true)) {
            val p = format.pack(f, 0, aligned)
            assertEquals(if (aligned) 1 + f.size else (bits + 17) / 8, p.size)
            assertArrayEquals(f, format.unpack(ByteArray(12) + p, 12, 12 + p.size, aligned))
            assertNull(format.unpack(p, 0, p.size - 1, aligned))
        }
    }

    @Test
    fun narrowband() = roundTrip(AmrFormat.NARROWBAND, 7, 244)

    @Test
    fun wideband() {
        val bits = listOf(132, 177, 253, 285, 317, 365, 397, 461, 477)
        bits.forEachIndexed { ft, b -> roundTrip(AmrFormat.WIDEBAND, ft, b) }
    }

    @Test
    fun noData() {
        assertArrayEquals(byteArrayOf(0x77, 0xc0.toByte()), AmrFormat.NARROWBAND.noData(false))
        assertArrayEquals(byteArrayOf(0xf0.toByte(), 0x7c), AmrFormat.WIDEBAND.noData(true))
        assertNull(AmrFormat.WIDEBAND.unpack(byteArrayOf(0xf0.toByte(), 0x7c), 0, 2, true))
    }

    @Test
    fun bestMode() {
        assertEquals(8, AmrFormat.WIDEBAND.bestMode("a=fmtp:98 octet-align=1"))
        assertEquals(2, AmrFormat.WIDEBAND.bestMode("a=fmtp:98 mode-set=0,1,2;octet-align=1"))
    }
}
