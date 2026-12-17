// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.rapidraw

import android.graphics.Bitmap
import android.graphics.ColorSpace
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer

/** A graded, framed picture in native memory, ready to be written. It no longer needs the session it came from. */
class StillFrame private constructor(private var handle: Long, val width: Int, val height: Int, private val p3: Boolean) : Closeable {
    private fun open(): Long { check(handle != 0L) { "Picture is closed" }; return handle }
    fun writeJpeg(fd: Int, quality: Int, subsampling: Int, exif: ByteArray) = nativeJpeg(open(), fd, quality, subsampling, icc(p3), exif)
    fun writeJxl(fd: Int, bits: Int, exponentBits: Int, quality: Int, effort: Int, decodingSpeed: Int, exif: ByteArray) =
        nativeJxl(open(), fd, bits, exponentBits, quality, effort, decodingSpeed, exif)
    override fun close() { if (handle != 0L) { nativeFree(handle); handle = 0 } }

    enum class Samples { Rgba8, Rgb16, RgbHalf }
    companion object {
        init { System.loadLibrary("rapidrawhost") }
        internal fun render(renderer: Long, parameters: ByteBuffer, gainMap: ByteBuffer?, toSource: FloatArray, width: Int, height: Int,
            samples: Samples, pq: Boolean, p3: Boolean) =
            StillFrame(nativeRender(renderer, parameters, gainMap, toSource, width, height, samples.ordinal, pq, p3), width, height, p3)

        /** The platform's own ICC profile, taken from a JPEG it writes. */
        private fun icc(p3: Boolean): ByteArray {
            val probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888, false, ColorSpace.get(if (p3) ColorSpace.Named.DISPLAY_P3 else ColorSpace.Named.SRGB))
            val jpeg = ByteArrayOutputStream().also { probe.compress(Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray(); probe.recycle()
            return profileIn(jpeg)
        }
        /** The one-part ICC profile of [jpeg], or nothing. */
        internal fun profileIn(jpeg: ByteArray): ByteArray {
            fun u(i: Int) = jpeg[i].toInt() and 255
            var at = 2
            while (at + 4 <= jpeg.size && u(at) == 0xff && u(at + 1) != 0xda) {
                val length = u(at + 2) * 256 + u(at + 3)
                if (length < 2 || at + 2 + length > jpeg.size) break
                if (u(at + 1) == 0xe2 && length > 16 && String(jpeg, at + 4, 11, Charsets.US_ASCII) == "ICC_PROFILE" && u(at + 17) == 1)
                    return jpeg.copyOfRange(at + 18, at + 2 + length)
                at += 2 + length
            }
            return ByteArray(0)
        }
        @JvmStatic private external fun nativeRender(renderer: Long, parameters: ByteBuffer, gainMap: ByteBuffer?, toSource: FloatArray,
            width: Int, height: Int, samples: Int, pq: Boolean, p3: Boolean): Long
        @JvmStatic private external fun nativeFree(still: Long)
        @JvmStatic private external fun nativeJpeg(still: Long, fd: Int, quality: Int, subsampling: Int, icc: ByteArray, exif: ByteArray)
        @JvmStatic private external fun nativeJxl(still: Long, fd: Int, bits: Int, exponentBits: Int, quality: Int, effort: Int, decodingSpeed: Int, exif: ByteArray)
    }
}
