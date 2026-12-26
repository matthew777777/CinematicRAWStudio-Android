// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.matthew.crs.rapidraw.RapidComputeSession
import com.matthew.crs.rapidraw.RapidSourceMetadata
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

/** How a video's samples become the engine's input: levels and YCbCr weights, then a curve table and a gamut matrix. */
class VideoColor(val fullRange: Boolean, val kr: Float, val kb: Float, val matrix: FloatArray, val sourcePeak: Float, val hlg: Boolean = false, decode: (Float) -> Float) {
    /** Linear light for signals [LOW]..[HIGH]: log footage uses codes below black and above white. */
    val lut = FloatArray(6145) { decode(LOW + (HIGH - LOW) * it / 6144) }
    companion object {
        const val LOW = -0.25f
        const val HIGH = 1.25f
        /** [log] replaces the file's own transfer and primaries; its YCbCr matrix and range still apply. */
        fun of(log: CameraLog?, bits: Int, height: Int, standard: Int?, transfer: Int?, range: Int?,
            /** Rec.709 primaries instead of the engine's Rec.2020. */
            display: Boolean = false): VideoColor {
            fun target(matrix: FloatArray) = if (display) Gamut.multiply(Gamut.REC2020_TO_REC709, matrix) else matrix
            val full = range == MediaFormat.COLOR_RANGE_FULL
            val wide = standard == MediaFormat.COLOR_STANDARD_BT2020
            val (kr, kb) = when {
                wide -> 0.2627f to 0.0593f
                standard == MediaFormat.COLOR_STANDARD_BT601_PAL || standard == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                    (standard != MediaFormat.COLOR_STANDARD_BT709 && height < 720) -> 0.299f to 0.114f
                else -> 0.2126f to 0.0722f
            }
            if (log != null) return VideoColor(full, kr, kb, target(log.matrixToWorking), log.sourcePeak) { log.decode(it, bits, full) }
            val matrix = target(Gamut.toRec2020(if (wide) Gamut.REC2020 else Gamut.REC709))
            return when (transfer) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> VideoColor(full, kr, kb, matrix, VideoTransfers.HDR_PEAK, false, VideoTransfers::pq)
                MediaFormat.COLOR_TRANSFER_HLG -> VideoColor(full, kr, kb, matrix, VideoTransfers.HDR_PEAK, true, VideoTransfers::hlg)
                else -> VideoColor(full, kr, kb, matrix, 1f, false, VideoTransfers::sdr)
            }
        }
    }
}

object VideoYuv {
    init { System.loadLibrary("crs") }
    /** Writes [image], turned upright by [rotation], as [width] x [height] extended-sRGB Rec.2020 RGBA half floats. */
    fun convert(image: Image, color: VideoColor, rotation: Int, out: ByteBuffer, width: Int, height: Int) {
        val planes = image.planes; val crop = image.cropRect
        val code = nativeConvert(Array(3) { planes[it].buffer }, IntArray(6) { planes[it / 2].let { p -> if (it % 2 == 0) p.rowStride else p.pixelStride } },
            bits(image), crop.left, crop.top, crop.width(), crop.height(), rotation, color.fullRange, color.kr, color.kb,
            color.lut, VideoColor.LOW, VideoColor.HIGH, color.matrix, if (color.hlg) VideoTransfers.HDR_PEAK else 0f, out, width, height)
        check(code == 0) { "This phone's decoder gives frames in an unsupported layout ($code)" }
    }
    /** Only P010 has two-byte luma samples. */
    fun bits(image: Image) = if (image.planes[0].pixelStride > 1) 10 else 8
    @JvmStatic private external fun nativeConvert(planes: Array<ByteBuffer>, strides: IntArray, bits: Int, cropX: Int, cropY: Int, width: Int, height: Int,
        rotation: Int, fullRange: Boolean, kr: Float, kb: Float, lut: FloatArray, lutLow: Float, lutHigh: Float, matrix: FloatArray, hlgPeak: Float,
        output: ByteBuffer, outWidth: Int, outHeight: Int): Int
}

data class EncodedVideoProbe(
    val width: Int, val height: Int, val durationUs: Long, val fps: Double, val frames: Int,
    val rotation: Int, val hasAudio: Boolean, val codec: String, val bits: Int,
)

/** Decodes the frames of one video in turn or at any position. Used by one thread at a time. */
internal interface VideoDecoder : Closeable {
    /** Leaves the last frame at or before [target] us in the pixel buffer and returns its time. */
    fun decodeTo(target: Long): Long
    /** Known once a frame was decoded. */
    val color: VideoColor?
}

/**
 * Decodes one MP4/MOV source frame on demand and uploads it for grading. Playing forward continues the
 * running decoder, a frame ahead of what is asked for; other positions start again at the key frame before them.
 * Used on the renderer's thread only.
 */
class EncodedVideoSource(context: Context, private val asset: SourceAsset, proxy: Boolean, proxyEdge: Int = 1280) : Closeable {
    // Whole-pixel boxes keep the long edge of the preview at [proxyEdge] or less.
    private val span = if (proxy) (maxOf(asset.width, asset.height) + proxyEdge - 1) / proxyEdge else 1
    val width = (asset.width / span and -2).coerceAtLeast(2)
    val height = (asset.height / span and -2).coerceAtLeast(2)
    private val pixels = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(width, height), 8)).order(ByteOrder.nativeOrder())
    private var display = false
    private val decoder: VideoDecoder = CineForm.open(context, Uri.parse(asset.uri))?.let { CineFormDecoder(it, asset, pixels, width, height) { display } }
        ?: PhoneVideoDecoder(context, asset, pixels, width, height) { display }
    /** Time of the frame in [pixels]. */
    private var shown = NONE
    private var uploaded = NONE
    private var uploadedIndex = -1
    /** While playing, the next frame is decoded here as the current one is graded; it owns the decoder and [pixels] until done. */
    private val ahead = Executors.newSingleThreadExecutor { Thread(it, "VideoAhead") }
    private var coming: Future<*>? = null
    /** A failure ahead of time is not the caller's: asking for that frame decodes it again and reports. */
    private fun settle() { coming?.let { runCatching { it.get() } }; coming = null }
    private fun decodeTo(target: Long) { shown = NONE; shown = decoder.decodeTo(target) }

    // The middle of the frame: container times are rounded and may lie just after the exact start.
    private fun time(index: Int) = ((index + 0.5) * 1_000_000 / asset.fps).toLong()

    /** Frame [index] as a neutral grade shows it, without the grading engine: Library thumbnails. */
    fun picture(index: Int): Bitmap {
        display = true
        settle()
        decodeTo(time(index))
        val wide = Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_F16, false, ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
        pixels.clear(); wide.copyPixelsFromBuffer(pixels)
        return wide.copy(Bitmap.Config.ARGB_8888, false).also { wide.recycle() }
    }

    fun upload(index: Int, compute: RapidComputeSession): RapidSourceMetadata {
        if (index != uploadedIndex) {
            val step = if (uploadedIndex >= 0) index - uploadedIndex else 0
            uploadedIndex = -1
            settle()
            decodeTo(time(index))
            if (uploaded != shown) {
                uploaded = NONE
                pixels.clear()
                compute.uploadLinearFrame(pixels, isRaw = false)
                uploaded = shown
            }
            // Playing, perhaps skipping a few frames to keep up.
            if (step in 1..3 && index + step < asset.frames) coming = ahead.submit { decodeTo(time(index + step)) }
            uploadedIndex = index
        }
        return RapidSourceMetadata(false, 6504.0, 0.0, coordinateScale = width.toFloat() / asset.width, sourcePeak = decoder.color!!.sourcePeak)
    }

    override fun close() { settle(); ahead.shutdown(); decoder.close() }

    companion object {
        private const val NONE = Long.MIN_VALUE

        /** Size (upright), duration, frame rate, rotation and audio presence. */
        fun probe(context: Context, uri: Uri, name: String): EncodedVideoProbe =
            CineForm.open(context, uri)?.use { it.probe(context, uri) } ?: PhoneVideoDecoder.probe(context, uri, name)

        /** Exact rate from the frame count: containers' own tag rounds 29.97 to 30. */
        internal fun frameRate(frames: Int, durationUs: Long, tagged: Double): Double {
            if (frames < 2) return tagged.takeIf { it > 0 } ?: 30.0
            val measured = frames * 1_000_000.0 / durationUs
            val standard = listOf(24000 / 1001.0, 24.0, 25.0, 30000 / 1001.0, 30.0, 48000 / 1001.0, 48.0, 50.0, 60000 / 1001.0, 60.0, 100.0, 120000 / 1001.0, 120.0)
            // One frame of doubt about where the last one ends.
            return standard.minBy { kotlin.math.abs(it - measured) }.takeIf { kotlin.math.abs(it - measured) < measured * minOf(0.0004, 1.0 / frames) }
                ?: ((measured * 1000).roundToInt() / 1000.0)
        }
    }
}

/** The phone's own codecs. [display]: Rec.709 primaries instead of the engine's Rec.2020. */
private class PhoneVideoDecoder(context: Context, private val asset: SourceAsset, private val pixels: ByteBuffer,
    private val width: Int, private val height: Int, private val display: () -> Boolean) : VideoDecoder {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val trackFormat: MediaFormat
    override var color: VideoColor? = null
        private set
    /** Time of the frame in [pixels]; [NONE] when there is none. */
    private var shown = NONE
    /** The decoded frame after [shown], kept in the codec until its time comes. */
    private var heldSlot = -1
    private var heldTime = NONE
    private var inputDone = false
    private var outputDone = false

    init {
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, Uri.parse(asset.uri), null)
            val (track, name) = videoTrack(extractor, asset.name)
            extractor.selectTrack(track)
            trackFormat = extractor.getTrackFormat(track)
            decoder = MediaCodec.createByCodecName(name)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            val formats = decoder.codecInfo.getCapabilitiesForType(mime).colorFormats
            // Without this a 10-bit file may come back rounded to 8 bits, or in a layout only the GPU can read.
            trackFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, if (isTenBit(trackFormat) && CodecCapabilities.COLOR_FormatYUVP010 in formats)
                CodecCapabilities.COLOR_FormatYUVP010 else CodecCapabilities.COLOR_FormatYUV420Flexible)
            trackFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
            trackFormat.removeKey(MediaFormat.KEY_LEVEL)  // see videoTrack
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()
            codec = decoder
        } catch (failure: Throwable) { decoder?.release(); extractor.release(); throw failure }
    }


    override fun decodeTo(target: Long): Long { advanceTo(target); return shown }

    /** Leaves the last frame at or before [target] in [pixels]. */
    private fun advanceTo(target: Long) {
        val head = if (heldSlot >= 0) heldTime else shown
        if (shown != NONE && (target < shown || target - head > SEEK_AHEAD_US && !outputDone)) restart(target)
        else if (shown == NONE) restart(target)
        var best = -1; var bestTime = NONE
        try {
            if (heldSlot >= 0) {
                if (heldTime > target) return
                best = heldSlot; bestTime = heldTime; heldSlot = -1
            }
            val info = MediaCodec.BufferInfo()
            var deadline = android.os.SystemClock.elapsedRealtime() + STALL_MS
            while (!outputDone) {
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "Video decoder stopped responding" }
                while (!inputDone) {
                    val slot = codec.dequeueInputBuffer(0)
                    if (slot < 0) break
                    val count = extractor.readSampleData(codec.getInputBuffer(slot)!!, 0)
                    if (count < 0) { codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                    else { codec.queueInputBuffer(slot, 0, count, extractor.sampleTime, 0); extractor.advance() }
                }
                val slot = codec.dequeueOutputBuffer(info, 5_000)
                if (slot < 0) continue
                deadline = android.os.SystemClock.elapsedRealtime() + STALL_MS
                // The end is often marked on a buffer of its own, without a picture.
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                val time = info.presentationTimeUs
                if (outputDone && info.size == 0) codec.releaseOutputBuffer(slot, false)
                else if (time <= target || (best < 0 && shown == NONE)) {
                    if (best >= 0) codec.releaseOutputBuffer(best, false)
                    best = slot; bestTime = time
                    if (time > target) break // the file starts later than asked
                } else { heldSlot = slot; heldTime = time; break }
            }
            if (best >= 0) { show(best); shown = bestTime }
            check(shown != NONE) { "No frames decoded from ${asset.name}" }
        } finally { if (best >= 0) runCatching { codec.releaseOutputBuffer(best, false) } }
    }

    private fun restart(target: Long) {
        if (heldSlot >= 0) codec.releaseOutputBuffer(heldSlot, false)
        heldSlot = -1; shown = NONE
        extractor.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        inputDone = false; outputDone = false
    }

    private fun show(slot: Int) {
        val image = checkNotNull(codec.getOutputImage(slot)) { "This phone's decoder does not give readable frames for ${asset.name}" }
        image.use {
            val color = color ?: codec.getOutputFormat(slot).let { decoded ->
                // The container's tags first: codecs fill missing ones with guesses.
                fun tag(key: String) = listOf(trackFormat, decoded).firstOrNull { f -> f.containsKey(key) && f.getInteger(key) > 0 }?.getInteger(key)
                VideoColor.of(asset.log, VideoYuv.bits(it), minOf(asset.width, asset.height),
                    tag(MediaFormat.KEY_COLOR_STANDARD), tag(MediaFormat.KEY_COLOR_TRANSFER), tag(MediaFormat.KEY_COLOR_RANGE), display())
            }.also { made -> color = made }
            // Set again below only when the conversion succeeded.
            shown = NONE
            VideoYuv.convert(it, color, asset.rotation, pixels, width, height)
        }
    }


    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        extractor.release()
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        private const val SEEK_AHEAD_US = 1_500_000L
        private const val STALL_MS = 15_000L

        private fun isTenBit(format: MediaFormat): Boolean {
            val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else return false
            return when (format.getString(MediaFormat.KEY_MIME)) {
                MediaFormat.MIMETYPE_VIDEO_HEVC -> profile in setOf(CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCProfileMain10HDR10, CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                MediaFormat.MIMETYPE_VIDEO_AVC -> profile == CodecProfileLevel.AVCProfileHigh10
                MediaFormat.MIMETYPE_VIDEO_AV1 -> profile in setOf(CodecProfileLevel.AV1ProfileMain10, CodecProfileLevel.AV1ProfileMain10HDR10, CodecProfileLevel.AV1ProfileMain10HDR10Plus)
                MediaFormat.MIMETYPE_VIDEO_VP9 -> profile != CodecProfileLevel.VP9Profile0 && profile != CodecProfileLevel.VP9Profile1
                else -> false
            }
        }

        /** The first video track this phone can decode, and its decoder. */
        private fun videoTrack(extractor: MediaExtractor, name: String): Pair<Int, String> {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val tracks = (0 until extractor.trackCount).filter { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            require(tracks.isNotEmpty()) { "This phone finds no video it can read in $name. ProRes files need converting to 4:2:0 HEVC first." }
            return tracks.firstNotNullOfOrNull { track ->
                // Frames are not decoded in real time here: neither the rate nor the level, which follows from rate and
                // bitrate, may rule a decoder out. The profile and size still do.
                val format = extractor.getTrackFormat(track).apply { removeKey(MediaFormat.KEY_FRAME_RATE); removeKey(MediaFormat.KEY_LEVEL) }
                codecs.findDecoderForFormat(format)?.let { track to it }
            } ?: throw IllegalArgumentException("This phone cannot decode $name (${extractor.getTrackFormat(tracks.first()).getString(MediaFormat.KEY_MIME)}). " +
                "ProRes and 4:2:2 files usually need converting to 4:2:0 HEVC first.")
        }

        fun probe(context: Context, uri: Uri, name: String): EncodedVideoProbe {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                val format = extractor.getTrackFormat(videoTrack(extractor, name).first)
                fun crop(from: String, to: String, full: String) = if (format.containsKey(from) && format.containsKey(to))
                    format.getInteger(to) - format.getInteger(from) + 1 else format.getInteger(full)
                val width = crop("crop-left", "crop-right", MediaFormat.KEY_WIDTH); val height = crop("crop-top", "crop-bottom", MediaFormat.KEY_HEIGHT)
                val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) Math.floorMod(format.getInteger(MediaFormat.KEY_ROTATION), 360) else 0
                val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
                require(durationUs > 0L) { "$name has no readable duration" }
                val counted = MediaMetadataRetriever().use { reader -> runCatching {
                    reader.setDataSource(context, uri)
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt()
                }.getOrNull() } ?: 0
                val tagged = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() else 30.0
                val fps = EncodedVideoSource.frameRate(counted, durationUs, tagged)
                val hasAudio = AudioImport.track(extractor) != null
                val turned = rotation == 90 || rotation == 270
                val frames = (durationUs * fps / 1_000_000).roundToInt().coerceAtLeast(1)
                // Containers may round a few microseconds off, which would cost the timeline the last frame.
                return EncodedVideoProbe(if (turned) height else width, if (turned) width else height, (frames * 1_000_000.0 / fps).toLong(), fps,
                    frames, rotation, hasAudio,
                    when (val mime = format.getString(MediaFormat.KEY_MIME)) {
                        MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"; MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
                        else -> mime.orEmpty().removePrefix("video/").uppercase()
                    }, if (isTenBit(format)) 10 else 8)
            } finally { extractor.release() }
        }
    }
}
