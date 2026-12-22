package com.matthew.crs.project

import android.media.AudioFormat
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.math.abs

class CameraLogTest {
    /** 10-bit code value to a limited-range signal. */
    private fun code(value: Int) = (value - 64) / 876f

    @Test fun publishedCodeValuesDecodeToTheirReflectance() {
        fun check(log: CameraLog, signal: Float, linear: Float, tolerance: Float = linear * 0.01f + 0.0005f) =
            assertEquals("$log at $signal", linear, log.decode(signal, 10, false), tolerance)
        for (log in listOf(CameraLog.sLog3, CameraLog.sLog3Cine)) { check(log, code(95), 0f); check(log, code(420), 0.18f); check(log, code(598), 0.9f) }
        check(CameraLog.sLog2, code(90), 0f); check(CameraLog.sLog2, code(347), 0.18f); check(CameraLog.sLog2, code(582), 0.9f, 0.01f)
        check(CameraLog.vLog, code(128), 0f); check(CameraLog.vLog, code(433), 0.18f)
        check(CameraLog.cLog3, 0.1251f, 0f); check(CameraLog.cLog3, 0.3434f, 0.18f)
        check(CameraLog.logC3, code(400), 0.18f); check(CameraLog.logC4, code(285), 0.18f, 0.003f)
        check(CameraLog.fLog2, code(95), 0f); check(CameraLog.fLog2, code(400), 0.18f)
        check(CameraLog.nLog, code(372), 0.18f, 0.003f)
        check(CameraLog.appleLog, 0.4883f, 0.18f)
        check(CameraLog.dLog, 0.0929f, 0f); check(CameraLog.dLog, 0.3988f, 0.18f)
        // The curve is on code values: the same signal means another code in a full-range file.
        assertEquals(0.18f, CameraLog.sLog3.decode(420f / 1023, 10, true), 0.001f)
    }

    @Test fun curvesRiseWithoutJumpsAndKeepHighlights() {
        for (log in CameraLog.entries) {
            var last = log.decode(0f, 10, false)
            for (i in 1..4000) {
                val next = log.decode(i / 4000f, 10, false)
                assertTrue("$log at $i: $last then $next", next >= last && next - last < 0.002f + abs(next) * 0.02f)
                last = next
            }
            assertTrue("$log peak ${log.sourcePeak}", log.sourcePeak in 2f..16f)
        }
        assertEquals(16f, CameraLog.sLog3.sourcePeak, 0f)
    }

    @Test fun gamutsKeepNeutralAndRec2020IsIdentity() {
        assertArrayEquals(Gamut.IDENTITY, Gamut.toRec2020(Gamut.REC2020), 0f)
        for (log in CameraLog.entries) for (row in 0..2)
            assertEquals("$log row $row", 1f, log.matrixToWorking.slice(row * 3..row * 3 + 2).sum(), 0.0005f)
        // ITU-R BT.2087.
        assertArrayEquals(floatArrayOf(0.6274f, 0.3293f, 0.0433f, 0.0691f, 0.9195f, 0.0114f, 0.0164f, 0.0880f, 0.8956f), Gamut.toRec2020(Gamut.REC709), 0.0002f)
        assertArrayEquals(Gamut.toRec2020(Gamut.REC709), CameraLog.dLogM.matrixToWorking, 0f)
    }

    @Test fun thumbnailsGoBackToTheScreensPrimaries() =
        assertArrayEquals(Gamut.IDENTITY, Gamut.multiply(Gamut.REC2020_TO_REC709, Gamut.toRec2020(Gamut.REC709)), 0.0001f)

    @Test fun encodedVideoStartsWithoutASecondToneCurve() {
        fun output(kind: AssetKind) = SequenceProject().append(SourceAsset(uri = "u", name = "n", kind = kind, durationUs = 1_000_000, width = 1920, height = 1080, frames = 30, fps = 30.0)).clips.first().grade.grade().output
        assertEquals(com.matthew.crs.rapidraw.RapidOutput.Upstream, output(AssetKind.VIDEO))
        assertEquals(com.matthew.crs.rapidraw.RapidDefaults.schema.defaults().output, output(AssetKind.CRAW))
    }

    @Test fun footageIsToldApartByName() {
        for (name in listOf("a.MP4", "b.mov", "c.d.M4V")) assertTrue(name, ProjectMedia.isVideoName(name))
        for (name in listOf("a.craw", "mov", "b.mp4.part", "c.dng")) assertFalse(name, ProjectMedia.isVideoName(name))
        assertEquals("C0001", ProjectMedia.title("C0001.MOV")); assertEquals("take", ProjectMedia.title("take.craw"))
    }

    @Test fun standardTransfersAreRelativeToSdrWhite() {
        assertEquals(1f, VideoTransfers.sdr(1f), 1e-6f); assertEquals(0.2140f, VideoTransfers.sdr(0.5f), 0.0002f)
        assertEquals(1f, VideoTransfers.pq(0.5807f), 0.003f)            // BT.2408: 203 cd/m2 is 58 % PQ
        assertEquals(1f, VideoTransfers.HDR_PEAK * Math.pow(VideoTransfers.hlg(0.75f).toDouble(), 1.2).toFloat(), 0.01f) // and 75 % HLG
        assertEquals(1f, VideoTransfers.hlg(1f), 0.0001f)
    }

    @Test fun frameRatesComeFromTheFrameCount() {
        fun rate(frames: Int, fps: Double) = EncodedVideoSource.frameRate(frames, (frames * 1e6 / fps).toLong(), 30.0)
        assertEquals(30000 / 1001.0, rate(300, 30000 / 1001.0), 0.0); assertEquals(30.0, rate(300, 30.0), 0.0)
        assertEquals(24000 / 1001.0, rate(5000, 24000 / 1001.0), 0.0); assertEquals(24.37, rate(700, 24.37), 0.001)
        assertEquals(25.0, EncodedVideoSource.frameRate(0, 1_000_000, 25.0), 0.0)
    }

    private fun atom(kind: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        return ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(kind.toByteArray()).put(body).array()
    }
    private fun ints(vararg values: Int) = ByteBuffer.allocate(values.size * 4).apply { values.forEach { putInt(it) } }.array()
    private fun detect(bytes: ByteArray): CameraLog? {
        val file = File.createTempFile("log", ".mp4")
        try { file.writeBytes(bytes); return FileChannel.open(file.toPath(), StandardOpenOption.READ).use(CameraLog::detect) } finally { file.delete() }
    }

    @Test fun sonyMetadataNamesTheLog() {
        fun file(gamma: String, primaries: String?) = atom("ftyp", ints(0, 0)) + atom("mdat", ByteArray(40)) + atom("meta", ints(0), atom("hdlr", ByteArray(16)),
            atom("xml ", ints(0), ("<?xml version=\"1.0\"?><NonRealTimeMeta><Item name=\"CaptureGammaEquation\" value=\"$gamma\"/>" +
                (primaries?.let { "<Item name=\"CaptureColorPrimaries\" value=\"$it\"/>" } ?: "") + "</NonRealTimeMeta>").toByteArray()))
        assertEquals(CameraLog.sLog3Cine, detect(file("s-log3", "s-gamut3-cine")))
        assertEquals(CameraLog.sLog3Cine, detect(file("s-log3-cine", "s-gamut3-cine")))
        assertEquals(CameraLog.sLog3, detect(file("s-log3", "s-gamut3")))
        assertEquals(CameraLog.sLog2, detect(file("s-log2", "s-gamut")))
        assertNull(detect(file("rec709", "rec709")))
        assertNull(detect(file("s-log3", "s-gamut3").let { it.copyOf(it.size - 9) })) // cut short
        assertNull(detect(ByteArray(0)))
    }

    @Test fun djiMetadataNamesTheLog() {
        fun message(number: Int, body: ByteArray) = byteArrayOf((number shl 3 or 2).toByte(), body.size.toByte()) + body
        fun sample(mode: Int) = message(2, message(2, message(3, byteArrayOf(8, mode.toByte()))))
        assertEquals(CameraLog.dLog, CameraLog.fromDjiSample(sample(2))); assertEquals(CameraLog.dLogM, CameraLog.fromDjiSample(sample(19)))
        assertNull(CameraLog.fromDjiSample(sample(1))); assertNull(CameraLog.fromDjiSample(byteArrayOf(18, 100, 1)))
        fun file(offset: Int): ByteArray = atom("moov", atom("mvhd", ByteArray(8)), atom("trak", atom("mdia", atom("minf", atom("stbl",
            atom("stsd", ints(0, 1), atom("djmd", ByteArray(8))), atom("stsz", ints(0, 0, 1, sample(19).size)), atom("stco", ints(0, 1, offset))))))) + atom("mdat", sample(19))
        assertEquals(CameraLog.dLogM, detect(file(file(0).size - sample(19).size)))
    }

    @Test fun pcmOfAnyLayoutBecomesStereo16() {
        fun shorts(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { b -> List(b.limit()) { b[it].toInt() } }
        val four = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply { listOf(1, 2, 3, 4, 5, 6, 7, 8).forEach { putShort(it.toShort()) } }.flip() as ByteBuffer
        assertEquals(listOf(1, 2, 5, 6), shorts(PcmSamples.toStereo16(four.order(ByteOrder.LITTLE_ENDIAN), 4, AudioFormat.ENCODING_PCM_16BIT)))
        val packed = byteArrayOf(0x11, 0x34, 0x12, 0x11, 0x00, 0x80.toByte())
        assertEquals(listOf(0x1234, -32768), shorts(PcmSamples.toStereo16(ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN), 1, AudioFormat.ENCODING_PCM_24BIT_PACKED)))
        assertEquals(listOf(0x1234), shorts(PcmSamples.toStereo16(ByteBuffer.wrap(byteArrayOf(0x12, 0x34, 0x11)), 1, AudioFormat.ENCODING_PCM_24BIT_PACKED)))
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            val sine = ByteBuffer.allocate(4000).order(order).apply { repeat(2000) { putShort((Math.sin(it * 0.05) * 9000).toInt().toShort()) } }.flip() as ByteBuffer
            assertEquals(order == ByteOrder.BIG_ENDIAN, PcmSamples.looksBigEndian(sine, 1, AudioFormat.ENCODING_PCM_16BIT))
        }
        assertNull(PcmSamples.looksBigEndian(ByteBuffer.allocate(64), 2, AudioFormat.ENCODING_PCM_16BIT))
    }

    @Test fun videoAssetRoundTripsThroughTheProjectStore() {
        val asset = SourceAsset(uri = "content://test/log.MOV", name = "log.MOV", kind = AssetKind.VIDEO,
            durationUs = 10_000_000, width = 3840, height = 2160, frames = 300, fps = 30.0,
            hasAudio = true, log = CameraLog.sLog3Cine, rotation = 90)
        val project = SequenceProject().append(asset)
        assertEquals(project, ProjectStore.decode(ProjectStore.encode(project)))
        // Projects saved before video support have no log/rotation keys.
        val encoded = JSONObject(ProjectStore.encode(project))
        val assets = encoded.getJSONArray("assets")
        assets.getJSONObject(0).remove("log"); assets.getJSONObject(0).remove("rotation")
        val restored = ProjectStore.decode(encoded.toString())
        assertNull(restored.assets.single().log)
        assertEquals(0, restored.assets.single().rotation)
    }
}
