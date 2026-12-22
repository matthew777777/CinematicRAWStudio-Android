// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.project.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** MP4 decoding on the phone's own codec: the right frame at every position, and log taken out before grading. */
class EncodedVideoDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val count = 40
    private fun luma(frame: Int) = 60 + frame * 4

    /** Grey frames, each brighter than the one before. */
    private fun record(file: File) {
        val format = MediaFormat.createVideoFormat("video/avc", 640, 360).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000); setInteger(MediaFormat.KEY_FRAME_RATE, 30); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType("video/avc"); val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
        var next = 0; var track = -1; val info = MediaCodec.BufferInfo()
        while (true) {
            if (next <= count) codec.dequeueInputBuffer(5_000).takeIf { it >= 0 }?.let { slot ->
                val time = next * 1_000_000L / 30
                if (next == count) codec.queueInputBuffer(slot, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM) else {
                    codec.getInputImage(slot)!!.planes.forEachIndexed { i, plane ->
                        val b = plane.buffer; val value = (if (i == 0) luma(next) else 128).toByte()
                        for (y in 0 until if (i == 0) 360 else 180) for (x in 0 until if (i == 0) 640 else 320) b.put(y * plane.rowStride + x * plane.pixelStride, value)
                    }
                    codec.queueInputBuffer(slot, 0, 640 * 360 * 3 / 2, time, 0)
                }
                next++
            }
            val slot = codec.dequeueOutputBuffer(info, 5_000)
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start() }
            if (slot < 0) continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, codec.getOutputBuffer(slot)!!, info)
            codec.releaseOutputBuffer(slot, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        codec.stop(); codec.release(); muxer.stop(); muxer.release()
    }

    @Test fun framesAndLogAreRight() {
        val file = File(context.cacheDir, "encoded-video-test.mp4")
        try {
            record(file)
            val asset = ProjectMedia.importVideo(context, Uri.fromFile(file))
            assertEquals(640 to 360, asset.width to asset.height); assertEquals(count, asset.frames); assertEquals(30.0, asset.fps, 0.05)
            fun middle(project: SequenceProject, renderer: ProjectFrameRenderer, frame: Int) =
                renderer.render(project, frame.toLong()).let { Color.green(it.getPixel(it.width / 2, it.height / 2)) }
            for (proxy in listOf(true, false)) ProjectFrameRenderer(context, proxy).use { renderer ->
                val project = SequenceProject(width = 640, height = 360, rate = FrameRate.fromFps(asset.fps)).append(asset)
                // Forward, the end, back, a jump, and the end again.
                for (frame in listOf(0, 1, 2, 3, count - 1, 5, 31, 30, count - 1, 0)) {
                    val expected = (luma(frame) - 16) * 255 / 219; val got = middle(project, renderer, frame)
                    assertTrue("frame $frame, proxy $proxy: $got, expected $expected", abs(got - expected) <= 2)
                }
            }
            val thumb = EncodedVideoSource(context, asset, proxy = true, proxyEdge = 320).use { it.picture(20) }
            assertEquals(320, thumb.width); assertTrue(abs(Color.green(thumb.getPixel(100, 100)) - (luma(20) - 16) * 255 / 219) <= 2)
            // Luma 104 is S-Log3 code 416 of 1023: just under 18 % grey, which SDR shows as about 117.
            val log = SequenceProject(width = 640, height = 360, rate = FrameRate.fromFps(asset.fps)).append(asset.copy(log = CameraLog.sLog3Cine))
            ProjectFrameRenderer(context, true).use { val got = middle(log, it, 11); assertTrue("S-Log3 grey shows as $got", got in 110..122) }
        } finally { file.delete() }
    }
}
