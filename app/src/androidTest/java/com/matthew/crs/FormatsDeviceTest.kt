// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.project.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** CineForm video and binned RGB takes from import to graded frames and sound. */
class FormatsDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun <T> sample(name: String, use: (Uri) -> T): T {
        val file = File(context.cacheDir, name)
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        try { return use(Uri.fromFile(file)) } finally { file.delete() }
    }
    private fun project(asset: SourceAsset) = SequenceProject(width = asset.width / 2 * 2, height = asset.height / 2 * 2, rate = FrameRate.fromFps(asset.fps)).append(asset)
    /** Colour at a share of the picture. */
    private fun Bitmap.at(x: Float, y: Float) = getPixel((width * x).toInt(), (height * y).toInt())
    private fun near(what: String, expected: Int, color: Int) {
        for (got in listOf(Color.red(color), Color.green(color), Color.blue(color))) assertTrue("$what: ${Integer.toHexString(color)}, expected $expected", abs(got - expected) <= 3)
    }
    private fun sound(asset: SourceAsset) {
        assertTrue("sound found", asset.hasAudio)
        val file = ProjectMedia.ensureAudio(context, asset)
        try {
            WavPcm(file).use { wav ->
                assertEquals(48000, wav.rate); assertTrue("${wav.frameCount} audio frames", wav.frameCount in 37_000..41_000)
                val loud = wav.read(10_000, 4_800).maxOf { abs(it) }
                assertTrue("sine at $loud", loud in 0.08f..0.2f)
            }
        } finally { file.delete() }
    }

    @Test fun cineFormVideo() = sample("cineform-yuv.mov") { uri ->
        assertTrue(ProjectMedia.isVideo(context, uri))
        val asset = ProjectMedia.importVideo(context, uri)
        assertEquals(640 to 360, asset.width to asset.height); assertEquals(20, asset.frames); assertEquals(25.0, asset.fps, 0.001)
        fun level(frame: Int, bright: Boolean) = (100 + frame * 30 + if (bright) 100 else 0) * 255 / 876
        for (proxy in listOf(true, false)) ProjectFrameRenderer(context, proxy).use { renderer ->
            for (frame in listOf(0, 1, 2, 3, 19, 5, 12, 11, 0)) {
                val picture = renderer.render(project(asset), frame.toLong())
                near("frame $frame, proxy $proxy", level(frame, false), picture.at(.75f, .75f)); near("frame $frame top left", level(frame, true), picture.at(.25f, .25f))
            }
        }
        // Small enough for the reduced decode: a quarter of the size.
        EncodedVideoSource(context, asset, proxy = true, proxyEdge = 160).use { val small = it.picture(7); assertEquals(160, small.width); near("thumbnail", level(7, false), small.at(.75f, .75f)) }
        sound(asset)
    }

    @Test fun cineFormRgbTurned() = sample("cineform-rgb-turned.mov") { uri ->
        val asset = ProjectMedia.importVideo(context, uri)
        assertEquals(360 to 640, asset.width to asset.height); assertEquals(20, asset.frames); assertEquals(24000 / 1001.0, asset.fps, 0.001)
        for (proxy in listOf(true, false)) ProjectFrameRenderer(context, proxy).use { renderer ->
            for (frame in listOf(0, 9, 4)) {
                val picture = renderer.render(project(asset), frame.toLong()); val plain = (400 + frame * 120) * 255 / 4095
                // The top left quarter is at the top right after a quarter turn clockwise.
                near("frame $frame", plain, picture.at(.25f, .25f)); near("frame $frame, bright quarter", plain + 400 * 255 / 4095, picture.at(.75f, .25f))
            }
        }
        sound(asset)
    }

    @Test fun binnedRgbTake() = sample("binned-rgb.craw") { uri ->
        val asset = ProjectMedia.importRaw(context, uri)
        assertTrue(asset.rgb); assertEquals(1030 to 582, asset.width to asset.height)       // no playback size divides this evenly
        for (proxy in listOf(true, false)) ProjectFrameRenderer(context, proxy).use { renderer ->
            var before = 0
            for (frame in listOf(0, 1, 2, 4, 7)) {
                val picture = renderer.render(project(asset), frame.toLong()); val grey = picture.at(.75f, .75f); val sky = picture.at(.25f, .25f)
                Log.i("Formats", "RGB take proxy $proxy frame $frame: grey ${Integer.toHexString(grey)}, blown ${Integer.toHexString(sky)}")
                assertTrue("frame $frame brighter than the one before", Color.green(grey) > before); before = Color.green(grey)
                for (c in listOf(grey, sky)) assertTrue("neutral: ${Integer.toHexString(c)}", abs(Color.red(c) - Color.green(c)) <= 6 && abs(Color.blue(c) - Color.green(c)) <= 6)
                assertTrue("blown part is bright: ${Integer.toHexString(sky)}", Color.green(sky) > 205)
            }
        }
    }

    /** Speed with real footage: Android/data/<app>/files/formats. */
    @Test fun speed() {
        val files = File(context.getExternalFilesDir(null), "formats").listFiles().orEmpty().filter { it.extension in setOf("mov", "craw") }
        assumeTrue("no footage", files.isNotEmpty())
        for (file in files) {
            val asset = ProjectMedia.importFootage(context, Uri.fromFile(file)); val project = project(asset)
            for (proxy in listOf(true, false)) ProjectFrameRenderer(context, proxy).use { renderer ->
                renderer.render(project, 0)
                val count = minOf(asset.frames - 1, if (proxy) 23 else 8); val started = System.nanoTime()
                for (frame in 1..count) renderer.render(project, frame.toLong())
                Log.i("Formats", "%s %dx%d %s: %.1f ms per frame".format(file.name, asset.width, asset.height, if (proxy) "playback" else "full size", (System.nanoTime() - started) / 1e6 / count))
            }
            ProjectFrameRenderer(context, true).use { r -> File(file.path + ".png").outputStream().use { r.render(project, minOf(12, asset.frames - 1).toLong()).compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
    }
}
