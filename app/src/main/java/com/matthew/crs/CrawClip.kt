// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.json.JSONObject
import java.io.Closeable

/** Metadata of one take, from the native Clip helper. */
data class ClipInfo(
    val width: Int, val height: Int, val frames: Int, val fps: Double, val rgb: Boolean,
    val camera: String, val iso: Int, val exposureSeconds: Double,
    val audioRate: Int, val audioChannels: Int, val audioBits: Int, val wavSize: Long,
    val recovered: Boolean,
    /** Stable frame codec IDs; display names do not change historical metadata. */
    val codec: Int = 0, val bitDepth: Int = 0,
    val make: String = "", val model: String = "",
    /** AsShotNeutral of frame 0 (camera RGB of white), empty if unknown. */
    val neutral: List<Double> = emptyList(),
    /** MP4/MOV files: the video codec's name. Empty for CRAW takes. */
    val video: String = "",
) {
    val isVideo: Boolean get() = video.isNotEmpty()
    val durationSeconds: Double get() = if (fps > 0) frames / fps else 0.0
    val hasAudio: Boolean get() = audioRate > 0 && audioChannels > 0 && audioBits > 0
    val codecName: String get() = codecName(codec)
    val isRawLite: Boolean get() = codec == RAW_LITE_CODEC
}

/** [ClipInfo.codec] of RAW Lite captures: HEVC pictures, converted before they can be edited. */
const val RAW_LITE_CODEC = 100

/** Short names of craw/CodecNames.h; 1, 2 and 4 are deprecated for new recordings. */
fun codecName(codec: Int): String = when (codec) {
    1 -> "Balanced (legacy)"; 2 -> "Live v1 (legacy)"; 3 -> "Live"; 4 -> "Compact (legacy)"; 5 -> "Dense"; 6 -> "Live VL"; RAW_LITE_CODEC -> "RAW Lite"; else -> ""
}

/** Per-frame levels, white balance and lens shading (see nativeDecodeToBlob). */
class FrameParams(
    val width: Int, val height: Int, val cfa: Int,
    val black: FloatArray, val white: Float, val neutral: FloatArray,
    val shadeColumns: Int, val shadeRows: Int, val shadeGains: FloatArray,
) {
    companion object {
        fun from(a: FloatArray) = FrameParams(
            a[0].toInt(), a[1].toInt(), a[2].toInt(), a.copyOfRange(3, 7), a[7], a.copyOfRange(8, 11),
            a[11].toInt(), a[12].toInt(), a.copyOfRange(13, a.size),
        )
    }
}

/**
 * One open .CRAW take. Opened from a content Uri through its file
 * descriptor, which the native reader memory-maps in place (no copy out of
 * shared storage); the descriptor is closed right after.
 */
class CrawClip private constructor(private var handle: Long, private val context: Context) : Closeable {
    val info: ClipInfo = parseInfo(nativeInfo(handle) ?: error("CRAW info unavailable"))

    val previewSize: Pair<Int, Int> = (info.width/4*2).coerceAtLeast(2) to (info.height/4*2).coerceAtLeast(2)
    fun newPreviewBitmap(): Bitmap = Bitmap.createBitmap(previewSize.first, previewSize.second, Bitmap.Config.ARGB_8888)

    /** Preview stored as CRAW RGB (THMB without a JPEG), upright sRGB; null when the take has none. */
    fun embeddedPreview(): Bitmap? {
        val p = if (handle == 0L) null else nativePreview(handle)
        return p?.let { Bitmap.createBitmap(it, 2, it[0], it[0], it[1], Bitmap.Config.ARGB_8888) }
    }

    /** Thumbnails use the same new engine as playback and export. */
    fun render(index: Int, bitmap: Bitmap, exposureEv: Float = 0f): Boolean = runCatching {
        com.matthew.crs.rapidraw.RapidFrameSource.fromClip(this, proxy = true, ownsClip = false).use { source ->
            com.matthew.crs.rapidraw.RapidComputeSession(source.width, source.height).use { compute ->
                val metadata = source.upload(index, compute)
                val grade = com.matthew.crs.rapidraw.RapidDefaults.schema.defaults().withValue("exposure", exposureEv.toDouble())
                val rendered = compute.render(grade, metadata)
                try { android.graphics.Canvas(bitmap).drawBitmap(rendered, null, android.graphics.Rect(0,0,bitmap.width,bitmap.height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)) }
                finally { rendered.recycle() }
            }
        }
        true
    }.getOrElse { com.matthew.crs.Log.w("CrawClip", "RapidRAW thumbnail failed", it); false }

    /**
     * Decodes Bayer frame [index] into [blob] (RawLens GPU input) and returns
     * [FrameParams]; null for RGB (binned) takes or on error.
     */
    /** [span] 0 = full size, else same-colour binning over span×span blocks
     *  (4 = half size, 8 = quarter size), preserving CFA phase. [denoise]: merges the
     *  frame with its neighbours first, at full size; throws when it cannot. */
    fun decodeToBlob(index: Int, blob: android.hardware.HardwareBuffer, span: Int = 0, threads: Int = 0, denoise: TemporalDenoise? = null): FrameParams? =
        if (handle == 0L) null else nativeDecodeToBlob(handle, index, blob, span, threads, denoise?.handle ?: 0L)?.let { values ->
            if (PipelineTiming.enabled && values.size >= 16) {
                PipelineTiming.record("decode.native", (values[13] * 1e6).toLong())
                PipelineTiming.record("raw_tools.native", (values[14] * 1e6).toLong())
                PipelineTiming.record("decode.shade_copy", (values[15] * 1e6).toLong())
            }
            // Blob decode already applied shading; diagnostic tail is not gain data.
            FrameParams.from(values.copyOf(13))
        }

    /** XYZ-to-camera matrices (daylight, tungsten). */
    fun camMatrices(): Pair<DoubleArray, DoubleArray>? =
        if (handle == 0L) null else nativeCamMatrices(handle)?.let { it.copyOfRange(0, 9) to it.copyOfRange(9, 18) }

    /** Binned RGB frame [index] into [camera] (RGBA half floats), averaged down to its size; returns the camera RGB of white. */
    fun decodeRgb(index: Int, camera: android.hardware.HardwareBuffer, threads: Int = 0): FloatArray? =
        if (handle == 0L) null else nativeDecodeRgb(handle, index, camera, threads)

    /** Original source frame as CinemaDNG, with capture metadata and no development edits. */
    fun writeOriginalDng(index: Int, outputFd: Int): Boolean = handle != 0L && nativeWriteDng(handle, index, outputFd) == 0

    /** Reads take WAV bytes at [offset] into [dst]; returns the count (<= 0 at the end). */
    fun readWav(offset: Long, dst: ByteArray, length: Int = dst.size): Int =
        if (handle == 0L) -1 else nativeReadWav(handle, offset, dst, length)

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            nativeClose(handle)
            handle = 0
        }
    }

    companion object {
        init { System.loadLibrary("crs") }

        /** Weights of the highlight network, read once. Without them blown highlights still come out white, only plainer. */
        @Volatile private var highlightsReady = false
        @Synchronized private fun loadHighlights(context: Context) {
            if (highlightsReady) return
            highlightsReady = true
            val loaded = runCatching { nativeLoadHighlights(context.assets.open("highlight/hlnet.bin").use { it.readBytes() }) }
                .onFailure { com.matthew.crs.Log.e("CrawClip", "highlight network not read", it) }.getOrDefault(false)
            if (loaded) com.matthew.crs.Log.i("CrawClip", "highlight network ready") else com.matthew.crs.Log.e("CrawClip", "highlight network missing: plain white highlights")
        }

        fun open(context: Context, uri: Uri): CrawClip? {
            loadHighlights(context)
            // Unreadable or vanished files show "cannot open" instead of crashing.
            val pfd = try {
                context.contentResolver.openFileDescriptor(SourceAliases.resolve(context, uri), "r")
            } catch (e: Exception) {
                com.matthew.crs.Log.w("CrawClip", "cannot open $uri: $e")
                null
            } ?: return null
            val h = pfd.use { nativeOpenFd(it.fd, uri.lastPathSegment ?: "take") }
            if (h == 0L) return null
            return try { CrawClip(h, context.applicationContext) } catch (e: Exception) { nativeClose(h); null }
        }

        private fun parseInfo(json: String): ClipInfo = JSONObject(json).run {
            ClipInfo(
                getInt("width"), getInt("height"), getInt("frames"), getDouble("fps"), getBoolean("rgb"),
                getString("camera"), getDouble("iso").toInt(), getDouble("exposure"),
                getInt("audioRate"), getInt("audioChannels"), getInt("audioBits"), getLong("wavSize"),
                getBoolean("recovered"),
                optInt("codec"), optInt("bitDepth"), optString("make"), optString("model"),
                optJSONArray("neutral")?.let { a -> List(a.length()) { a.getDouble(it) } } ?: emptyList(),
            )
        }

        @JvmStatic private external fun nativeLoadHighlights(weights: ByteArray): Boolean
        @JvmStatic private external fun nativeOpen(path: String): Long
        @JvmStatic private external fun nativeOpenFd(fd: Int, name: String): Long
        @JvmStatic private external fun nativeClose(handle: Long)
        @JvmStatic private external fun nativeInfo(handle: Long): String?
        @JvmStatic private external fun nativePreview(handle: Long): IntArray?
        @JvmStatic private external fun nativeDecodeToBlob(handle: Long, index: Int, blob: android.hardware.HardwareBuffer, span: Int, threads: Int, denoise: Long): FloatArray?
        @JvmStatic private external fun nativeDecodeRgb(handle: Long, index: Int, camera: android.hardware.HardwareBuffer, threads: Int): FloatArray?
        @JvmStatic private external fun nativeCamMatrices(handle: Long): DoubleArray?
        @JvmStatic private external fun nativeWriteDng(handle: Long, index: Int, fd: Int): Int
        @JvmStatic private external fun nativeReadWav(handle: Long, offset: Long, dst: ByteArray, length: Int): Int
    }
}
