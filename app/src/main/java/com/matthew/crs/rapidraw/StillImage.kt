// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.rapidraw

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.roundToInt

/** Still frames: framing of 16-bit renders and an uncompressed 16-bit TIFF writer. */
object StillImage {
    /** IEEE half to float (no android.util.Half, so this also runs in unit tests). */
    fun half(bits: Short): Float {
        val h = bits.toInt() and 0xffff
        val sign = if (h and 0x8000 != 0) -1f else 1f
        val exponent = (h shr 10) and 0x1f; val mantissa = h and 0x3ff
        return sign * when (exponent) {
            0 -> mantissa / 1024f * (1f / 16384f)
            31 -> if (mantissa == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> (1f + mantissa / 1024f) * Math.scalb(1f, exponent - 15)
        }
    }

    /** Size of the framed picture cut from a graded frame [width] pixels wide. */
    fun framedSize(width: Int, geometry: FrameGeometry): Pair<Int, Int> {
        val scale = width.toDouble() / geometry.sourceWidth
        return (geometry.outputWidth * scale).roundToInt().coerceAtLeast(1) to (geometry.outputHeight * scale).roundToInt().coerceAtLeast(1)
    }

    /**
     * Frames a graded RGBA half-float frame ([width] x [height], display-encoded,
     * 1.0 = white) with [geometry] into 16-bit RGB samples (0..65535) at the
     * graded frame's scale, bilinear. Returns width, height and samples.
     */
    fun frame16(halves: ShortArray, width: Int, height: Int, geometry: FrameGeometry): Triple<Int, Int, ShortArray> {
        require(halves.size >= width * height * 4)
        val (ow, oh) = framedSize(width, geometry)
        val m = geometry.toSource()
        val out = ShortArray(ow * oh * 3)
        fun at(x: Int, y: Int, c: Int) = half(halves[(y * width + x) * 4 + c]).let { if (it.isNaN()) 0f else it.coerceIn(0f, 1f) }
        for (y in 0 until oh) for (x in 0 until ow) {
            val u = (x + 0.5f) / ow; val v = (y + 0.5f) / oh
            val s = m[0] * u + m[1] * v + m[2]; val t = m[3] * u + m[4] * v + m[5]
            val i = (y * ow + x) * 3
            if (s < 0f || s > 1f || t < 0f || t > 1f) continue  // outside the picture: black
            val px = (s * width - 0.5f).coerceIn(0f, width - 1f); val py = (t * height - 0.5f).coerceIn(0f, height - 1f)
            val x0 = floor(px).toInt(); val y0 = floor(py).toInt()
            val x1 = minOf(x0 + 1, width - 1); val y1 = minOf(y0 + 1, height - 1)
            val fx = px - x0; val fy = py - y0
            for (c in 0 until 3) {
                val top = at(x0, y0, c) * (1 - fx) + at(x1, y0, c) * fx
                val bottom = at(x0, y1, c) * (1 - fx) + at(x1, y1, c) * fx
                out[i + c] = ((top * (1 - fy) + bottom * fy) * 65535f + 0.5f).toInt().coerceIn(0, 65535).toShort()
            }
        }
        return Triple(ow, oh, out)
    }

    /**
     * Baseline TIFF 6.0: one strip, uncompressed, 16-bit RGB, little-endian,
     * sRGB-encoded samples (display-referred, as graded).
     */
    fun writeTiff16(output: OutputStream, width: Int, height: Int, rgb: ShortArray, description: String = "") {
        require(rgb.size >= width * height * 3)
        output.write(tiffHeader(width, height, description))
        val row = ByteBuffer.allocate(width * 6).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) {
            row.clear(); for (i in 0 until width * 3) row.putShort(rgb[y * width * 3 + i])
            output.write(row.array())
        }
    }

    /** Everything before the pixels of [writeTiff16]. */
    fun tiffHeader(width: Int, height: Int, description: String = ""): ByteArray {
        require(width > 0 && height > 0)
        val text = (description.ifEmpty { "Cinematic RAW Studio still" } + "\u0000").toByteArray(Charsets.US_ASCII)
        val software = "Cinematic RAW Studio\u0000".toByteArray(Charsets.US_ASCII)
        val pixelBytes = width.toLong() * height * 6
        require(pixelBytes < Int.MAX_VALUE - 4096) { "Still too large for one TIFF strip" }
        // Header, then IFD, then its out-of-line values, then the pixels.
        data class Entry(val tag: Int, val type: Int, val count: Int, val value: Int)
        val entryCount = 13
        val ifdOffset = 8
        val extra = ifdOffset + 2 + entryCount * 12 + 4
        val bitsAt = extra; val xResAt = bitsAt + 6; val yResAt = xResAt + 8
        val textAt = yResAt + 8; val softwareAt = textAt + text.size
        val pixelsAt = (softwareAt + software.size + 1) and -2
        val entries = listOf(
            Entry(256, 4, 1, width), Entry(257, 4, 1, height), Entry(258, 3, 3, bitsAt),
            Entry(259, 3, 1, 1), Entry(262, 3, 1, 2), Entry(270, 2, text.size, textAt),
            Entry(273, 4, 1, pixelsAt), Entry(277, 3, 1, 3), Entry(278, 4, 1, height),
            Entry(279, 4, 1, pixelBytes.toInt()), Entry(282, 5, 1, xResAt), Entry(283, 5, 1, yResAt),
            Entry(305, 2, software.size, softwareAt),
        ).sortedBy { it.tag }
        check(entries.size == entryCount)
        val head = ByteBuffer.allocate(pixelsAt).order(ByteOrder.LITTLE_ENDIAN)
        head.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(ifdOffset)
        head.putShort(entryCount.toShort())
        for (e in entries) {
            head.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
            // Short values that fit sit in the first two bytes of the value field.
            if (e.type == 3 && e.count == 1) head.putShort(e.value.toShort()).putShort(0) else head.putInt(e.value)
        }
        head.putInt(0)  // no next IFD
        head.putShort(16).putShort(16).putShort(16)
        head.putInt(72).putInt(1).putInt(72).putInt(1)
        head.put(text).put(software)
        return head.array()
    }

    fun tiff16(width: Int, height: Int, rgb: ShortArray): ByteArray = ByteArrayOutputStream().also { writeTiff16(it, width, height, rgb) }.toByteArray()
}
