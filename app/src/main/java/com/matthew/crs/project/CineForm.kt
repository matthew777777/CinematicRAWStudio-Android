// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.matthew.crs.Log
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer

/** A QuickTime file with GoPro CineForm video, which Android cannot decode: cpp/cineform. */
internal class CineForm private constructor(private var handle: Long) : Closeable {
    private val info = nativeInfo(handle)
    val width = info[0].toInt()
    val height = info[1].toInt()
    val rotation = info[2].toInt()
    val frames = info[3].toInt()
    val durationUs = info[4]
    /** ITU-T H.273 codes as [VideoColor] wants them; null when the file does not say. */
    val standard = when { info[7] == 9L || info[5] == 9L -> MediaFormat.COLOR_STANDARD_BT2020; info[7] == 1L || info[5] == 1L -> MediaFormat.COLOR_STANDARD_BT709
        info[7] == 5L -> MediaFormat.COLOR_STANDARD_BT601_PAL; info[7] == 6L -> MediaFormat.COLOR_STANDARD_BT601_NTSC; else -> null }
    val transfer = when (info[6]) { 16L -> MediaFormat.COLOR_TRANSFER_ST2084; 18L -> MediaFormat.COLOR_TRANSFER_HLG; else -> null }

    fun frameAt(timeUs: Long) = nativeFrameAt(open(), timeUs)
    /** Bits of the picture, negative for RGB. A smaller output needs less decoding. */
    fun decode(index: Int, width: Int, height: Int) = nativeDecode(open(), index, width, height)
    fun convert(color: VideoColor, out: ByteBuffer, width: Int, height: Int) = nativeConvert(open(), color.fullRange, color.kr, color.kb, color.lut,
        VideoColor.LOW, VideoColor.HIGH, color.matrix, if (color.hlg) VideoTransfers.HDR_PEAK else 0f, out, width, height)
    private fun open() = handle.also { check(it != 0L) { "The video is closed" } }

    fun probe(context: Context, uri: Uri): EncodedVideoProbe {
        val fps = EncodedVideoSource.frameRate(frames, durationUs, frames * 1_000_000.0 / durationUs)
        val extractor = MediaExtractor()
        val hasAudio = try { extractor.setDataSource(context, uri, null); AudioImport.track(extractor) != null }
            catch (failure: IOException) { Log.w("CineForm", "Android finds no sound in $uri", failure); false } finally { extractor.release() }
        val turned = rotation == 90 || rotation == 270
        return EncodedVideoProbe(if (turned) height else width, if (turned) width else height, (frames * 1_000_000.0 / fps).toLong(), fps, frames,
            rotation, hasAudio, "CineForm", 10)
    }
    override fun close() { if (handle != 0L) nativeClose(handle); handle = 0 }

    companion object {
        init { System.loadLibrary("crs") }
        /** Null when [uri] has no CineForm video. */
        fun open(context: Context, uri: Uri): CineForm? {
            val file = try { context.contentResolver.openFileDescriptor(uri, "r") } catch (failure: IOException) { Log.w("CineForm", "Cannot open $uri", failure); null } ?: return null
            return file.use { nativeOpen(it.fd) }.takeIf { it != 0L }?.let(::CineForm)
        }
        @JvmStatic private external fun nativeOpen(fd: Int): Long
        @JvmStatic private external fun nativeClose(handle: Long)
        @JvmStatic private external fun nativeInfo(handle: Long): LongArray
        @JvmStatic private external fun nativeFrameAt(handle: Long, timeUs: Long): Int
        @JvmStatic private external fun nativeDecode(handle: Long, index: Int, outWidth: Int, outHeight: Int): Int
        @JvmStatic private external fun nativeConvert(handle: Long, fullRange: Boolean, kr: Float, kb: Float, lut: FloatArray, lutLow: Float, lutHigh: Float,
            matrix: FloatArray, hlgPeak: Float, output: ByteBuffer, outWidth: Int, outHeight: Int)
    }
}

/** Every frame stands alone, so any position costs the same. */
internal class CineFormDecoder(private val video: CineForm, private val asset: SourceAsset, private val pixels: ByteBuffer,
    private val width: Int, private val height: Int, private val display: () -> Boolean) : VideoDecoder {
    override var color: VideoColor? = null
        private set
    private var shown = -1
    override fun decodeTo(target: Long): Long {
        val index = video.frameAt(target)
        if (index != shown) {
            shown = -1
            val bits = video.decode(index, width, height)
            // Y'CbCr is video range and R'G'B' full range, as the CineForm SDK and ffmpeg have it.
            val color = color ?: VideoColor.of(asset.log, kotlin.math.abs(bits), minOf(asset.width, asset.height), video.standard, video.transfer,
                if (bits < 0) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED, display()).also { color = it }
            video.convert(color, pixels, width, height)
            shown = index
        }
        return index.toLong()
    }
    override fun close() = video.close()
}
