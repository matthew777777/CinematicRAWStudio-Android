// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.net.Uri
import com.matthew.crs.CrawClip
import com.matthew.crs.rapidraw.StillImage

/** The current frame as a still: graded JPEG, graded 16-bit TIFF, or the original RAW frame as DNG. */
enum class StillFormat(val title: String, val mime: String, val extension: String) {
    JPEG("JPEG", "image/jpeg", "jpg"),
    JXL("JPEG XL", "image/jxl", "jxl"),
    TIFF16("TIFF 16-bit", "image/tiff", "tif"),
    DNG("DNG (original RAW)", "image/x-adobe-dng", "dng");
}

object FrameStills {
    fun name(project: SequenceProject, frame: Long, format: StillFormat) =
        "${project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(60)}_%06d.${format.extension}".format(frame)

    /**
     * Writes [frame] of [project], framed by its grade (DNG: untouched), at full
     * resolution or, for a photo too large for this phone's memory, as large as
     * fits. Returns the picture's width and height (DNG: null). Blocking.
     */
    fun save(context: Context, project: SequenceProject, frame: Long, options: StillOptions, destination: Uri): Pair<Int, Int>? {
        val format = options.format
        val resolver = context.contentResolver
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: error("No picture at this frame")
        val edge = if (sample.asset.kind == AssetKind.PHOTO) photoEdge(context, sample.asset) else 0
        return when (format) {
            StillFormat.DNG -> {
                require(sample.asset.kind == AssetKind.CRAW) { "Only CRAW captures have an original RAW frame" }
                CrawClip.open(context, Uri.parse(sample.asset.uri))?.use { clip ->
                    resolver.openFileDescriptor(destination, "w")?.use { fd ->
                        check(clip.writeOriginalDng(sample.sourceFrame, fd.fd)) { "Cannot write the DNG frame" }
                    } ?: error("Cannot open the destination")
                } ?: error("Cannot open the capture")
                null
            }
            StillFormat.JPEG, StillFormat.JXL -> {
                // The GPU session is closed before the encoder needs its own memory.
                val (still, captured) = ProjectFrameRenderer(context, photoEdge = edge).use { it.still(project, frame, options) }
                still.use {
                    val about = captured ?: takeMetadata(context, sample.asset)
                    val jxl = options.jxl
                    val exif = about.exif(still.width, still.height, srgb = if (format == StillFormat.JXL) !jxl.pq && !jxl.displayP3 else !options.jpeg.displayP3)
                    resolver.openFileDescriptor(destination, "w")?.use { fd ->
                        if (format == StillFormat.JXL) still.writeJxl(fd.fd, jxl.depth.bits, jxl.exponentBits, jxl.quality, jxl.effort, jxl.decodingSpeed, exif)
                        else still.writeJpeg(fd.fd, options.jpeg.quality, options.jpeg.subsampling.value, exif)
                    } ?: error("Cannot open the destination")
                    still.width to still.height
                }
            }
            StillFormat.TIFF16 -> ProjectFrameRenderer(context, photoEdge = edge).use { renderer ->
                resolver.openFileDescriptor(destination, "w")?.use { renderer.writeTiff16(project, frame, it.fd) } ?: error("Cannot open the destination")
            }
        }
    }

    private fun takeMetadata(context: Context, asset: SourceAsset): StillMetadata = CrawClip.open(context, Uri.parse(asset.uri))?.use { clip ->
        clip.info.run { StillMetadata(make, model.ifEmpty { camera }, iso = iso.takeIf { it > 0 }, exposureSeconds = exposureSeconds.takeIf { it > 0 }) }
    } ?: StillMetadata()

    // Measured peaks: the decoded file and its highlight model per photo pixel, then the
    // GPU pictures and the copy that is written per exported pixel.
    private const val SOURCE_BYTES = 6L
    private const val OUTPUT_BYTES = 36L

    /** Longest edge this phone can export [asset] at now without pushing out other apps; 0 = full size. */
    fun photoEdge(context: Context, asset: SourceAsset): Int =
        photoEdge(asset.width, asset.height, com.matthew.crs.photo.PhotoMemory.available(context) * 3 / 4)
    fun photoEdge(width: Int, height: Int, bytes: Long): Int {
        val pixels = width.toLong() * height
        val room = bytes - pixels * SOURCE_BYTES
        if (pixels * OUTPUT_BYTES <= room) return 0
        val edge = maxOf(width, height)
        return (edge * Math.sqrt(maxOf(room, 0L).toDouble() / (pixels * OUTPUT_BYTES))).toInt().coerceAtLeast(1600).takeIf { it < edge } ?: 0
    }
}
