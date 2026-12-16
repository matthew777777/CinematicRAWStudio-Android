// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.matthew.crs.CrawClip
import com.matthew.crs.rapidraw.StillImage

/** The current frame as a still: graded JPEG, graded 16-bit TIFF, or the original RAW frame as DNG. */
enum class StillFormat(val title: String, val mime: String, val extension: String) {
    JPEG("JPEG · graded", "image/jpeg", "jpg"),
    TIFF16("TIFF 16-bit · graded", "image/tiff", "tif"),
    DNG("DNG · original RAW", "image/x-adobe-dng", "dng");
}

object FrameStills {
    fun name(project: SequenceProject, frame: Long, format: StillFormat) =
        "${project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(60)}_%06d.${format.extension}".format(frame)

    /** Writes [frame] of [project] at full resolution, framed by its grade (DNG: untouched). Blocking. */
    fun save(context: Context, project: SequenceProject, frame: Long, format: StillFormat, destination: Uri) {
        val resolver = context.contentResolver
        when (format) {
            StillFormat.DNG -> {
                val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: error("No picture at this frame")
                require(sample.asset.kind == AssetKind.CRAW) { "Only CRAW takes have an original RAW frame" }
                CrawClip.open(context, Uri.parse(sample.asset.uri))?.use { clip ->
                    resolver.openFileDescriptor(destination, "w")?.use { fd ->
                        check(clip.writeOriginalDng(sample.sourceFrame, fd.fd)) { "Cannot write the DNG frame" }
                    } ?: error("Cannot open the destination")
                } ?: error("Cannot open the take")
            }
            StillFormat.JPEG -> ProjectFrameRenderer(context).use { renderer ->
                val still = renderer.still8(project, frame)
                try { resolver.openOutputStream(destination)?.use { check(still.compress(Bitmap.CompressFormat.JPEG, 95, it)) } ?: error("Cannot open the destination") }
                finally { still.recycle() }
            }
            StillFormat.TIFF16 -> ProjectFrameRenderer(context).use { renderer ->
                val (w, h, rgb) = renderer.still16(project, frame)
                resolver.openOutputStream(destination)?.buffered(1 shl 20)?.use { StillImage.writeTiff16(it, w, h, rgb) } ?: error("Cannot open the destination")
            }
        }
    }
}
