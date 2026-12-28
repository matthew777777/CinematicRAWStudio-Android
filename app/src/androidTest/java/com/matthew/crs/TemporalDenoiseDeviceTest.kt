// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.project.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Temporal noise reduction on this phone, with the .craw takes in Android/data/<app>/files/denoise. Opens no activity.
 * -e frames N: length of the timed exports (default 60).
 */
class TemporalDenoiseDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val folder get() = File(context.getExternalFilesDir(null), "denoise")
    private val takes get() = folder.listFiles().orEmpty().filter { it.name.endsWith(".craw") }.sortedBy { it.name }
    private fun say(text: String) { android.util.Log.i("CRSDenoise", text); instrumentation.sendStatus(0, Bundle().apply { putString("denoise", text) }) }
    private fun project(asset: SourceAsset) = SequenceProject(width = asset.width / 2 * 2, height = asset.height / 2 * 2, rate = FrameRate.fromFps(asset.fps)).append(asset)

    /** Mean green, and the noise: the difference of neighbouring pixels in the calmest fifth of the blocks [calm] (chosen when null). */
    private fun look(b: Bitmap, calm: List<Int>?): Triple<Double, Double, List<Int>> {
        val w = b.width; val h = b.height; val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        fun g(x: Int, y: Int) = (px[y * w + x] shr 8 and 255).toDouble()
        val across = w / 32; val scores = DoubleArray(across * (h / 32)); var mean = 0.0
        for (i in scores.indices) {
            val x0 = i % across * 32; val y0 = i / across * 32; var s = 0.0; var m = 0.0
            for (y in y0 until y0 + 30 step 2) for (x in x0 until x0 + 30 step 2) { s += abs(g(x, y) - g(x + 2, y) - g(x, y + 2) + g(x + 2, y + 2)); m += g(x, y) }
            // Black or white blocks hide their noise.
            mean += m / 225; scores[i] = if (m / 225 in 12.0..235.0) s / 225 else Double.NaN
        }
        val blocks = calm ?: scores.indices.filter { !scores[it].isNaN() }.sortedBy { scores[it] }.let { it.take(it.size / 5) }
        return Triple(mean / scores.size, blocks.map { scores[it] }.filter { !it.isNaN() }.average(), blocks)
    }

    @Test fun framesHaveLessNoiseAndTheSameBrightness() {
        assumeTrue(takes.isNotEmpty())
        for (take in takes) {
            val asset = ProjectMedia.importRaw(context, Uri.fromFile(take)); val project = project(asset); val frame = project.frameCount / 2
            var recorded: Triple<Double, Double, List<Int>>? = null
            for (mode in DenoiseMode.entries) ProjectFrameRenderer(context, denoise = mode).use { r ->
                val picture = r.still8(project, frame); val seen = look(picture, recorded?.third)
                File(folder, "${take.nameWithoutExtension}-$mode.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
                picture.recycle()
                val before = recorded ?: seen.also { recorded = it }
                say("${take.name} $mode: brightness %.2f, noise %.3f (x%.2f)".format(seen.first, seen.second, seen.second / before.second))
                if (mode != DenoiseMode.OFF) {
                    assertTrue("$mode moved the brightness", abs(seen.first - before.first) < 3)
                    assertTrue("$mode left the noise", seen.second < before.second * .85)
                }
            }
        }
    }

    @Test fun exportsAndTimes() = runBlocking {
        assumeTrue(takes.isNotEmpty())
        val frames = InstrumentationRegistry.getArguments().getString("frames")?.toInt() ?: 60
        val asset = ProjectMedia.importRaw(context, Uri.fromFile(takes.first())); val whole = project(asset)
        val project = whole.copy(clips = whole.clips.map { it.copy(durationUs = minOf(it.durationUs, whole.rate.time(frames.toLong()))) })
        for (mode in DenoiseMode.entries) for (codec in listOf(ExportVideoCodec.HEVC10, ExportVideoCodec.AVC)) {
            val settings = ExportSettings(codec = codec, bitrateMbps = 60, denoise = mode)
            if (settings.encoder(project) == null) { say("${codec.label}: no encoder"); continue }
            val file = File(folder, "export-$mode-${codec.name}.mp4"); val began = SystemClock.elapsedRealtime()
            SequenceExporter.export(context, project, settings, Uri.fromFile(file)) { _, _ -> }
            val ms = SystemClock.elapsedRealtime() - began
            say("${takes.first().name} $mode ${codec.name}: ${project.frameCount} frames, ${ms / project.frameCount} ms per frame, native heap ${Debug.getNativeHeapAllocatedSize() shr 20} MB")
            MediaMetadataRetriever().use { it.setDataSource(file.path); assertEquals(project.frameCount.toString(), it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)) }
        }
    }
}
