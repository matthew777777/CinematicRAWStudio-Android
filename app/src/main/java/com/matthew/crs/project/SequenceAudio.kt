// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.media.*
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/** Disk-backed PCM. Only the window needed for the current audio block is read. */
class WavPcm(file: File) : AutoCloseable {
    private val input = RandomAccessFile(file, "r")
    val rate: Int
    val channels: Int
    private val bits: Int
    private val floating: Boolean
    private val dataOffset: Long
    val frameCount: Long
    init {
        try {
            val header = ByteArray(12); input.readFully(header)
            require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" && String(header, 8, 4, Charsets.US_ASCII) == "WAVE") { "Not a PCM WAV file" }
            var format: ByteArray? = null; var start = -1L; var size = 0L
            while (input.filePointer + 8 <= input.length()) {
                val tag = ByteArray(4); input.readFully(tag)
                val length = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
                val at = input.filePointer
                when (String(tag, Charsets.US_ASCII)) {
                    "fmt " -> { require(length in 16..4096); format = ByteArray(length.toInt()).also(input::readFully) }
                    "data" -> { start = at; size = minOf(length, input.length() - at) }
                }
                if (format != null && start >= 0) break
                require(at + length + (length and 1) <= input.length()) { "Truncated WAV" }
                input.seek(at + length + (length and 1))
            }
            val fmt = ByteBuffer.wrap(requireNotNull(format) { "Missing WAV format" }).order(ByteOrder.LITTLE_ENDIAN)
            var kind = fmt.getShort(0).toInt() and 0xffff
            if (kind == 0xfffe && fmt.capacity() >= 40) kind = fmt.getShort(24).toInt() and 0xffff
            channels = fmt.getShort(2).toInt(); rate = fmt.getInt(4); bits = fmt.getShort(14).toInt()
            floating = kind == 3
            require(channels in 1..2) { "Use mono or stereo audio" }
            require(rate in 8000..192000 && ((kind == 1 && bits in listOf(8, 16, 24, 32)) || (floating && bits == 32))) { "Unsupported WAV encoding" }
            require(start >= 0 && size > 0) { "WAV has no audio samples" }
            dataOffset = start; frameCount = size / (channels * bits / 8)
        } catch (error: Throwable) { input.close(); throw error }
    }
    fun read(start: Long, frames: Int): FloatArray {
        val out = FloatArray(frames * 2)
        val first = start.coerceAtLeast(0)
        val offset = (first - start).toInt()
        val count = minOf((frameCount - first).coerceAtLeast(0), (frames - offset).coerceAtLeast(0).toLong()).toInt()
        if (count == 0) return out
        val bytes = ByteArray(count * channels * bits / 8)
        input.seek(dataOffset + first * channels * bits / 8); input.readFully(bytes)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun sample(): Float = when {
            floating -> b.float.let { if (it.isFinite()) it else 0f }
            bits == 8 -> ((b.get().toInt() and 255) - 128) / 128f
            bits == 16 -> b.short / 32768f
            bits == 24 -> {
                val value = (b.get().toInt() and 255) or ((b.get().toInt() and 255) shl 8) or (b.get().toInt() shl 16)
                value / 8388608f
            }
            else -> b.int / 2147483648f
        }
        repeat(count) { n ->
            val left = sample(); val right = if (channels == 1) left else sample()
            out[(n + offset) * 2] = left; out[(n + offset) * 2 + 1] = right
        }
        return out
    }
    override fun close() { input.close() }
}

/** Interleaved PCM of any channel count as little-endian 16-bit mono or stereo (the first two channels). */
internal object PcmSamples {
    private fun bytes(encoding: Int) = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> error("Unsupported PCM audio format ($encoding)")
    }
    private fun sample(b: ByteBuffer, at: Int, encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> ((b.get(at).toInt() and 255) - 128) shl 8
        AudioFormat.ENCODING_PCM_16BIT -> b.getShort(at).toInt()
        // The two most significant bytes.
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> b.getShort(if (b.order() == ByteOrder.BIG_ENDIAN) at else at + 1).toInt()
        AudioFormat.ENCODING_PCM_32BIT -> b.getInt(at) shr 16
        else -> b.getFloat(at).let { if (it.isFinite()) (it.coerceIn(-1f, 1f) * 32767).toInt() else 0 }
    }
    fun toStereo16(buffer: ByteBuffer, channels: Int, encoding: Int): ByteArray {
        require(channels >= 1) { "Audio has no channels" }
        val size = bytes(encoding); val kept = minOf(channels, 2); val frames = buffer.remaining() / (size * channels); val start = buffer.position()
        val out = ByteBuffer.allocate(frames * kept * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) for (c in 0 until kept) out.putShort(sample(buffer, start + (n * channels + c) * size, encoding).toShort())
        return out.array()
    }
    /** Sound changes little between samples; in the wrong byte order it is noise. Null for silence. */
    fun looksBigEndian(buffer: ByteBuffer, channels: Int, encoding: Int): Boolean? {
        fun roughness(order: ByteOrder): Long {
            val pcm = ByteBuffer.wrap(toStereo16(buffer.duplicate().order(order), channels, encoding)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val kept = minOf(channels, 2)
            return (kept until pcm.limit()).sumOf { kotlin.math.abs(pcm[it].toLong() - pcm[it - kept]) }
        }
        val big = roughness(ByteOrder.BIG_ENDIAN); val little = roughness(ByteOrder.LITTLE_ENDIAN)
        return if (big == little) null else big < little
    }
}

object AudioImport {
    fun decode(context: Context, uri: Uri, destination: File) {
        destination.parentFile!!.mkdirs()
        val temp = File(destination.path + ".part")
        try {
            val wav = context.contentResolver.openInputStream(uri)?.use { input ->
                val head = ByteArray(12); val n = input.read(head)
                n == 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WAVE"
            } ?: error("Cannot read the audio file. Choose it again to grant access.")
            if (wav) {
                context.contentResolver.openInputStream(uri)!!.use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
                WavPcm(temp).use { }
            } else decodeCompressed(context, uri, temp)
            check(temp.renameTo(destination)) { "Cannot store imported audio" }
        } finally { temp.delete() }
    }
    /** The first audio track that can be imported: uncompressed, or with a decoder on this phone. */
    fun track(extractor: MediaExtractor): Int? {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return (0 until extractor.trackCount).firstOrNull {
            val format = extractor.getTrackFormat(it); val mime = format.getString(MediaFormat.KEY_MIME)
            mime?.startsWith("audio/") == true && (mime == RAW || codecs.findDecoderForFormat(format) != null)
        }
    }
    private const val RAW = "audio/raw"
    private fun decodeCompressed(context: Context, uri: Uri, file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = track(extractor) ?: error("This file has no supported audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            RandomAccessFile(file, "rw").use { output ->
                output.setLength(0); output.write(ByteArray(44))
                val (rate, channels) = if (format.getString(MediaFormat.KEY_MIME) == RAW) copyRaw(extractor, format, output) else decodeTrack(extractor, format, output)
                require(output.length() > 44) { "Audio file is empty" }
                writeWavHeader(output, rate, minOf(channels, 2), output.length() - 44)
            }
        } finally { extractor.release() }
    }
    private fun MediaFormat.int(key: String, fallback: Int) = if (containsKey(key)) getInteger(key) else fallback
    /** Camera MOV and MP4 files often carry PCM, which needs no decoder. */
    private fun copyRaw(extractor: MediaExtractor, format: MediaFormat, output: RandomAccessFile): Pair<Int, Int> {
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding = format.int(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        val buffer = ByteBuffer.allocateDirect(maxOf(format.int(MediaFormat.KEY_MAX_INPUT_SIZE, 0), 1 shl 20))
        // Some Android versions swap big-endian samples themselves and some do not: look at the sound.
        var swapped: Boolean? = if (format.int("pcm-big-endian", 0) == 1) null else false
        while (true) {
            buffer.clear()
            val count = extractor.readSampleData(buffer, 0)
            if (count < 0) break
            buffer.position(0); buffer.limit(count)
            if (swapped == null) swapped = PcmSamples.looksBigEndian(buffer, channels, encoding)
            output.write(PcmSamples.toStereo16(buffer.order(if (swapped == true) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN), channels, encoding))
            extractor.advance()
        }
        return format.getInteger(MediaFormat.KEY_SAMPLE_RATE) to channels
    }
    private fun decodeTrack(extractor: MediaExtractor, format: MediaFormat, output: RandomAccessFile): Pair<Int, Int> {
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        try {
            decoder.configure(format, null, null, 0); decoder.start()
            var inputDone = false; var outputDone = false
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val info = MediaCodec.BufferInfo()
            var lastProgress = android.os.SystemClock.elapsedRealtime()
            while (!outputDone) {
                check(android.os.SystemClock.elapsedRealtime() - lastProgress < 30000) { "Audio decoder stopped responding" }
                if (!inputDone) {
                    val slot = decoder.dequeueInputBuffer(10000)
                    if (slot >= 0) {
                        val buffer = decoder.getInputBuffer(slot)!!; buffer.clear()
                        val count = extractor.readSampleData(buffer, 0)
                        if (count < 0) { decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { decoder.queueInputBuffer(slot, 0, count, extractor.sampleTime.coerceAtLeast(0), 0); extractor.advance() }
                        lastProgress = android.os.SystemClock.elapsedRealtime()
                    }
                }
                val slot = decoder.dequeueOutputBuffer(info, 10000)
                if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = f.int(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                } else if (slot >= 0) {
                    try {
                        val buffer = decoder.getOutputBuffer(slot)!!.order(ByteOrder.LITTLE_ENDIAN)
                        buffer.position(info.offset); buffer.limit(info.offset + info.size)
                        output.write(PcmSamples.toStereo16(buffer, channels, encoding))
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        lastProgress = android.os.SystemClock.elapsedRealtime()
                    } finally { decoder.releaseOutputBuffer(slot, false) }
                }
            }
            return rate to channels
        } finally { runCatching { decoder.stop() }; decoder.release() }
    }
    fun writeWavHeader(file: RandomAccessFile, rate: Int, channels: Int, size: Long) {
        require(size <= 0xffffffffL - 36) { "Audio is too long for WAV" }
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((size + 36).toInt()); b.put("WAVEfmt ".toByteArray())
        b.putInt(16); b.putShort(1); b.putShort(channels.toShort()); b.putInt(rate)
        b.putInt(rate * channels * 2); b.putShort((channels * 2).toShort()); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(size.toInt()); file.seek(0); file.write(b.array())
    }
}

/** Identical deterministic 48 kHz stereo mix for the preview AudioTrack and AAC export. */
class SequenceAudioMixer(private val context: Context, val project: SequenceProject) : AutoCloseable {
    companion object { const val RATE = 48000; const val CHANNELS = 2 }
    private val schedule = SequenceSchedule(project)
    private val sources = HashMap<String, WavPcm>()
    fun mix(startSample: Long, frames: Int): ShortArray {
        val sum = FloatArray(frames * 2)
        val startUs = startSample * 1_000_000L / RATE
        val endUs = (startSample + frames) * 1_000_000L / RATE + 1
        schedule.audioBetween(startUs, endUs).forEach { span ->
            val source = sources.getOrPut(span.asset.id) { WavPcm(ProjectMedia.ensureAudio(context, span.asset)) }
            val first = maxOf(0, ((span.startUs * RATE + 999999) / 1_000_000 - startSample).toInt())
            val end = minOf(frames, ((span.endUs * RATE + 999999) / 1_000_000 - startSample).toInt())
            if (end <= first) return@forEach
            val sourceFirst = (span.clip.inUs + (startSample + first) * 1_000_000.0 / RATE - span.clip.startUs) * source.rate / 1_000_000.0
            val base = floor(sourceFirst).toLong()
            val needed = ((end - first) * source.rate.toDouble() / RATE).toInt() + 3
            val samples = source.read(base, needed)
            for (n in first until end) {
                val at = sourceFirst - base + (n - first) * source.rate.toDouble() / RATE
                val i = floor(at).toInt(); val fraction = (at - i).toFloat()
                for (channel in 0..1) {
                    val a = samples[i * 2 + channel]; val b = samples[(i + 1) * 2 + channel]
                    sum[n * 2 + channel] += (a + (b - a) * fraction) * span.gain
                }
            }
        }
        return ShortArray(frames * 2) { (sum[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
    }
    override fun close() { sources.values.forEach { it.close() }; sources.clear() }
}
