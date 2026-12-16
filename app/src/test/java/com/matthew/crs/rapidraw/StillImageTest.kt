package com.matthew.crs.rapidraw

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class StillImageTest {
    private fun halfOf(value: Float): Short = java.lang.Float.floatToFloat16(value)

    @Test fun halfFloats() {
        for (v in listOf(0f, 1f, 0.5f, 0.18f, 65504f, -2f, 6.1035156E-5f, 5.9604645E-8f))
            assertEquals("$v", java.lang.Float.float16ToFloat(halfOf(v)), StillImage.half(halfOf(v)), 0f)
    }

    private fun frame(width: Int, height: Int) = ShortArray(width * height * 4) { i ->
        val p = i / 4; val c = i % 4
        halfOf(if (c == 3) 1f else ((p % width) * 10 + (p / width) + c * 100) / 1000f)
    }

    @Test fun identityKeepsEverySample() {
        val (w, h, rgb) = StillImage.frame16(frame(8, 6), 8, 6, FrameGeometry(8, 6))
        assertEquals(8, w); assertEquals(6, h)
        val expected = (5 * 10 + 4 + 2 * 100) / 1000f
        assertEquals((java.lang.Float.float16ToFloat(halfOf(expected)) * 65535 + 0.5f).toInt(), rgb[(4 * 8 + 5) * 3 + 2].toInt() and 0xffff)
    }

    @Test fun cropTakesTheRightHalfAndHalvesTheSize() {
        // Graded at half resolution (8x6) of a 16x12 source; crop the right half.
        val g = FrameGeometry(16, 12, crop = FrameGeometry.Crop(8.0, 0.0, 8.0, 12.0))
        val whole = StillImage.frame16(frame(8, 6), 8, 6, FrameGeometry(16, 12)).third
        val (w, h, rgb) = StillImage.frame16(frame(8, 6), 8, 6, g)
        assertEquals(4, w); assertEquals(6, h)
        for (y in 0 until 6) for (x in 0 until 4) for (c in 0 until 3)
            assertEquals(whole[(y * 8 + x + 4) * 3 + c], rgb[(y * 4 + x) * 3 + c])
    }

    @Test fun tiffIsReadable() {
        val rgb = ShortArray(5 * 3 * 3) { (it * 1000).toShort() }
        val bytes = StillImage.tiff16(5, 3, rgb)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals('I'.code.toByte(), bytes[0]); assertEquals(42, b.getShort(2).toInt())
        val ifd = b.getInt(4); val count = b.getShort(ifd).toInt()
        val tags = (0 until count).associate { i -> val at = ifd + 2 + i * 12
            b.getShort(at).toInt() and 0xffff to (b.getShort(at + 2).toInt() to (if (b.getShort(at + 2).toInt() == 3 && b.getInt(at + 4) == 1) b.getShort(at + 8).toInt() else b.getInt(at + 8))) }
        assertEquals((0 until count).map { b.getShort(ifd + 2 + it * 12).toInt() and 0xffff }.sorted(), (0 until count).map { b.getShort(ifd + 2 + it * 12).toInt() and 0xffff })
        assertEquals(5, tags[256]!!.second); assertEquals(3, tags[257]!!.second)
        assertEquals(2, tags[262]!!.second); assertEquals(3, tags[277]!!.second); assertEquals(1, tags[259]!!.second)
        val bits = tags[258]!!.second; assertEquals(16, b.getShort(bits).toInt())
        val start = tags[273]!!.second; assertEquals(90, tags[279]!!.second); assertEquals(bytes.size, start + 90)
        assertEquals(rgb[7], b.getShort(start + 14))
        System.getenv("STILL_TIFF_OUT")?.let { java.io.File(it).writeBytes(StillImage.tiff16(64, 32, ShortArray(64 * 32 * 3) { i -> ((i / 3 % 64) * 1024 + (i % 3) * 20000).toShort() })) }
    }
}
