// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import com.matthew.crs.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.nio.ByteBuffer

internal object RawLiteNative {
    init { System.loadLibrary("crs") }
    @JvmStatic external fun nativeOpen(source: Int, output: Int): Long
    /** Width, height, frames, largest packet. */
    @JvmStatic external fun nativeInfo(handle: Long): IntArray
    @JvmStatic external fun nativePacket(handle: Long, frame: Int, out: ByteBuffer): Int
    @JvmStatic external fun nativePicture(handle: Long, luma: ByteBuffer, stride: Int)
    @JvmStatic external fun nativeFinish(handle: Long): String
    @JvmStatic external fun nativeClose(handle: Long)
}

/**
 * Turns a RAW Lite capture (RAW inside 10-bit HEVC pictures) into a normal CRAW Dense capture.
 * The phone's video decoder unpacks the pictures; sound, motion and lens data are copied exactly.
 */
internal object RawLiteConverter {
    private const val TAG = "RawLite"
    private const val STALL_MS = 10_000L

    suspend fun run(source: Int, output: Int, progress: (Float, String) -> Unit): JSONObject {
        val handle = RawLiteNative.nativeOpen(source, output)
        check(handle != 0L)
        try {
            val (width, height, frames, packet) = RawLiteNative.nativeInfo(handle)
            val codec = decoder(width, height, packet)
            try { decode(codec, handle, width, height, frames, progress) }
            finally { runCatching { codec.stop() }; codec.release() }
            progress(0.98f, "Checking the converted capture")
            return JSONObject(RawLiteNative.nativeFinish(handle))
        } finally { RawLiteNative.nativeClose(handle) }
    }

    /** The first decoder that takes the picture size in 10 bit: the video chip's, else Android's own. */
    private fun decoder(width: Int, height: Int, packet: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, packet)
        }
        val names = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && !info.isAlias && !info.name.endsWith(".secure") && !info.name.contains("low_latency") &&
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).let {
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010 in it.colorFormats &&
                        it.videoCapabilities?.isSizeSupported(width, height) == true
                }
        }.sortedByDescending { it.isHardwareAccelerated }.map { it.name }
        for (name in names) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createByCodecName(name)
                codec.configure(format, null, null, 0)
                codec.start()
                Log.i(TAG, "decoding ${width}x$height with $name")
                return codec
            } catch (e: Exception) {
                Log.w(TAG, "$name refused ${width}x$height: ${e.message}")
                codec?.release()
            }
        }
        error("This phone cannot decode RAW Lite captures of ${width}x$height. Convert this one on a computer")
    }

    private suspend fun decode(codec: MediaCodec, handle: Long, width: Int, height: Int, frames: Int, progress: (Float, String) -> Unit) {
        val info = MediaCodec.BufferInfo()
        var sent = 0
        var done = 0
        var ended = false
        var last = android.os.SystemClock.elapsedRealtime()
        while (done < frames) {
            currentCoroutineContext().ensureActive()
            if (!ended) codec.dequeueInputBuffer(if (sent == done) 10_000L else 0L).takeIf { it >= 0 }?.let { slot ->
                if (sent == frames) {
                    codec.queueInputBuffer(slot, 0, 0, sent * 1000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                } else {
                    val size = RawLiteNative.nativePacket(handle, sent, codec.getInputBuffer(slot)!!)
                    codec.queueInputBuffer(slot, 0, size, sent * 1000L, 0)
                    sent++
                }
            }
            val slot = codec.dequeueOutputBuffer(info, 10_000L)
            if (slot >= 0) {
                try {
                    if (info.size > 0) {
                        // Pictures build on each other, so a missing one would silently shift every later frame.
                        check(info.presentationTimeUs == done * 1000L) { "The phone's video decoder lost frame ${done + 1}" }
                        codec.getOutputImage(slot).use { image ->
                            check(image != null && image.format == ImageFormat.YCBCR_P010) { "The phone's video decoder does not give 10-bit pictures" }
                            val crop = image.cropRect
                            check(crop.width() == width && crop.height() == height && crop.left == 0 && crop.top == 0) { "The phone's video decoder gave a picture of the wrong size" }
                            RawLiteNative.nativePicture(handle, image.planes[0].buffer.let { if (it.position() == 0) it else it.slice() }, image.planes[0].rowStride)
                        }
                        done++
                        last = android.os.SystemClock.elapsedRealtime()
                        progress(done * 0.97f / frames, "Unpacking RAW Lite frame $done / $frames")
                    }
                } finally { codec.releaseOutputBuffer(slot, false) }
                check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0 || done == frames) { "The phone's video decoder stopped after $done of $frames frames" }
            }
            check(android.os.SystemClock.elapsedRealtime() - last < STALL_MS) { "The phone's video decoder stopped after $done of $frames frames" }
        }
    }
}
