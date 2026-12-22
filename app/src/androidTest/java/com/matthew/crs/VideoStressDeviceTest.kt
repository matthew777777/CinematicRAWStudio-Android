// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.project.*
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * Real files pushed to Android/data/<app>/files/stress. The middle of frame n is grey with video luma 60 + 4 (n mod 40).
 * Files named like [REFUSED] must fail with an error, not a crash. Skipped when the folder is missing.
 */
class VideoStressDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val files get() = File(context.getExternalFilesDir(null), "stress").listFiles().orEmpty().filter { ProjectMedia.isVideoName(it.name) }.sortedBy { it.name }
    private val refused = Regex("prores|422|empty|garbage")
    private fun say(text: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stress", text) })
    private fun expected(frame: Int) = (60 + 4 * (frame % 40) - 16) * 255 / 219
    private fun project(asset: SourceAsset) = SequenceProject(width = asset.width, height = asset.height, rate = FrameRate.fromFps(asset.fps)).append(asset)
    private fun ProjectFrameRenderer.middle(project: SequenceProject, frame: Int) =
        render(project, frame.toLong()).let { Color.green(it.getPixel(it.width / 2, it.height / 2)) }

    @Test fun everyFileSeeksPlaysAndMatches() {
        assumeTrue(files.isNotEmpty())
        val wrong = ArrayList<String>()
        for (file in files.filterNot { refused.containsMatchIn(it.name) || it.name.startsWith("truncated") }) {
            try {
                val asset = ProjectMedia.importVideo(context, Uri.fromFile(file)); val project = project(asset)
                ProjectFrameRenderer(context, true).use { renderer ->
                    renderer.middle(project, 0)
                    val times = ArrayList<Long>(); var bad = 0; var first = ""
                    fun check(frame: Int) {
                        val start = SystemClock.elapsedRealtimeNanos(); val got = renderer.middle(project, frame)
                        times += (SystemClock.elapsedRealtimeNanos() - start) / 1000
                        if (abs(got - expected(frame)) > 3) { if (bad++ == 0) first = "frame $frame shows $got, not ${expected(frame)}" }
                    }
                    for (n in 1..minOf(90, asset.frames - 1)) check(n)
                    val play = times.sorted(); times.clear()
                    val random = Random(7); repeat(25) { check(random.nextInt(asset.frames)) }; check(asset.frames - 1); check(0)
                    val seek = times.sorted()
                    say("${file.name}: ${asset.width}x${asset.height} ${asset.frames}f ${"%.3f".format(asset.fps)}fps rot ${asset.rotation} audio ${asset.hasAudio}; " +
                        "next frame median ${play[play.size / 2] / 1000} ms, p95 ${play[play.size * 95 / 100] / 1000} ms; seek median ${seek[seek.size / 2] / 1000} ms, max ${seek.last() / 1000} ms; wrong $bad")
                    if (bad > 0) wrong += "${file.name}: $bad wrong, $first"
                }
            } catch (e: Throwable) { wrong += "${file.name}: $e" }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun unreadableFilesFailCleanly() {
        assumeTrue(files.isNotEmpty())
        val opened = ArrayList<String>()
        for (file in files.filter { refused.containsMatchIn(it.name) || it.name.startsWith("truncated") }) {
            val result = runCatching {
                val asset = ProjectMedia.importVideo(context, Uri.fromFile(file))
                ProjectFrameRenderer(context, true).use { r -> val p = project(asset); r.middle(p, 0); r.middle(p, asset.frames - 1) }
            }
            say("${file.name}: ${result.exceptionOrNull() ?: "opened"}")
            if (result.isSuccess && (file.name.startsWith("empty") || file.name.startsWith("garbage"))) opened += file.name
        }
        assertTrue("$opened", opened.isEmpty())
    }

    @Test fun openingAgainAndAgainLeaksNothing() {
        assumeTrue(files.isNotEmpty())
        val file = files.first { it.name.startsWith("hevc10_4k30") }
        val asset = ProjectMedia.importVideo(context, Uri.fromFile(file))
        fun handles() = File("/proc/self/fd").list()!!.size
        var memory = 0L; var open = 0
        val history = ArrayList<Int>()
        repeat(60) { round ->
            EncodedVideoSource(context, asset, proxy = true, proxyEdge = 640).use { it.picture(round * 2) }
            if (round % 10 == 9) history += handles()
            if (round == 9) { System.gc(); System.runFinalization(); memory = Debug.getPss(); open = handles() }
        }
        System.gc(); System.runFinalization()
        val growth = (Debug.getPss() - memory) / 1024
        say("50 more openings: memory ${growth} MB, handles $history")
        assertTrue("memory grew $growth MB", growth < 80); assertTrue("handles ${handles() - open}", handles() - open < 12)
    }

    /** Exports whole clips and reads the results back frame by frame. */
    @Test fun gradedVideosExport() {
        assumeTrue(files.isNotEmpty())
        val jobs = listOf("hevc10_4k30" to ExportVideoCodec.HEVC10, "rotated" to ExportVideoCodec.AVC, "h264_4k30" to ExportVideoCodec.AVC)
        for ((name, codec) in jobs) {
            val asset = ProjectMedia.importVideo(context, Uri.fromFile(files.first { it.name.startsWith(name) }))
            val project = project(asset); val out = File(context.cacheDir, "export-$name.mp4")
            try {
                val start = SystemClock.elapsedRealtime()
                kotlinx.coroutines.runBlocking { SequenceExporter.export(context, project, ExportSettings(codec = codec, bitrateMbps = 40), Uri.fromFile(out)) { _, _ -> } }
                val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
                val result = ProjectMedia.importVideo(context, Uri.fromFile(out))
                var bad = 0; var first = ""
                ProjectFrameRenderer(context, true).use { r ->
                    val again = project(result)
                    for (n in (0 until result.frames step 9) + (result.frames - 1)) {
                        val got = r.middle(again, n); if (abs(got - expected(n)) > 5 && bad++ == 0) first = "frame $n shows $got, not ${expected(n)}"
                    }
                }
                say("export $name as $codec: ${result.width}x${result.height} ${result.frames} of ${asset.frames} frames, audio ${result.hasAudio}, ${"%.1f".format(asset.frames / seconds)} fps, ${out.length() / 1000000} MB, wrong $bad $first")
                assertTrue("$name: $bad wrong, $first", bad == 0)
                assertTrue("$name: ${result.frames} of ${asset.frames} frames", result.frames == asset.frames)
                assertTrue("$name: sound", result.hasAudio == asset.hasAudio)
            } finally { out.delete() }
        }
    }

    @Test fun libraryCardsAndAudio() {
        assumeTrue(files.isNotEmpty())
        for (file in files.filterNot { refused.containsMatchIn(it.name) || it.name.startsWith("truncated") }) {
            val start = SystemClock.elapsedRealtime()
            val card = loadCard(context, Take(Uri.fromFile(file), file.name, file.length(), file.lastModified()))
            assertTrue(file.name, card.thumb != null && card.info?.isVideo == true)
            say("${file.name}: card ${SystemClock.elapsedRealtime() - start} ms, ${card.info!!.video} ${card.info!!.bitDepth}-bit")
        }
    }
}
