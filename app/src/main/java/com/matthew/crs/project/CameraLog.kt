// SPDX-License-Identifier: AGPL-3.0-or-later
// Curves, gamuts and detection follow RapidRAW 1.7.3 src-tauri/src/video/camera_log.rs.
package com.matthew.crs.project

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

private enum class Toe { LINEAR, CUBIC, ROOT }

/** Inverse log curve: 2^((x - offset) * exponent), then black and gain, with a [toe] below [cut].
 *  [codeValues]: x is the full-scale code value; otherwise the range-normalised signal. */
private class LogCurve(val exponent: Double, val offset: Double, val black: Double, val gain: Double, val cut: Double,
    val toeSlope: Double, val toeOffset: Double, val codeValues: Boolean, val toe: Toe = Toe.LINEAR) {
    fun decode(x: Double): Double = if (x >= cut) (2.0.pow((x - offset) * exponent) - black) / gain else when (toe) {
        Toe.LINEAR -> (x - toeOffset) / toeSlope
        Toe.CUBIC -> (x / toeSlope).pow(3) - toeOffset
        Toe.ROOT -> sqrt(max(x, 0.0) / toeSlope) + toeOffset
    }
}

private val LOG2_10 = log2(10.0)

private val S_LOG3 = 171.2102946929.let { cut -> LogCurve(LOG2_10 / (261.5 / 1023), 420.0 / 1023, 0.01 / 0.19, 1 / 0.19, cut / 1023,
    (cut - 95) / (1023 * 0.01125), 95.0 / 1023, true) }
private val S_LOG2 = run {
    val legal = 876.0 / 1023; val black = 64.0 / 1023; val gain = 155 / (219 * 0.9)
    val toeOffset = black + 0.030001222851889303 * legal
    LogCurve(LOG2_10 / (0.432699 * legal), black + 0.646596 * legal, 0.037584, gain, toeOffset, 5 * gain * legal, toeOffset, true)
}
private val LOG_C4 = run {
    val a = (2.0.pow(18) - 16) / 117.45; val b = (1023.0 - 95) / 1023; val c = 95.0 / 1023
    val slope = 7 * ln(2.0) * 2.0.pow(7 - 14 * c / b) / (a * b)
    val intercept = (2.0.pow(6 - 14 * c / b) - 64) / a
    LogCurve(14 / b, c - 6 * b / 14, 64.0, a, 0.0, 1 / slope, -intercept / slope, true)
}
private val D_LOG_M = run {
    val scale = 0.50838; val black = 0.04232; val offset = 0.74598; val cut = 0.1
    val atCut = 10.0.pow((cut - offset) / scale) - black
    val slope = scale / (ln(10.0) * (atCut + black))
    LogCurve(LOG2_10 / scale, offset, black, 1.0, cut, slope, cut - slope * atCut, false)
}
private val S_GAMUT = floatArrayOf(0.730f, 0.280f, 0.140f, 0.855f, 0.100f, -0.050f)

/** Camera log encodings of MP4/MOV footage. Names are upstream's project values. */
enum class CameraLog(val title: String, private val curve: LogCurve, primaries: FloatArray) {
    sLog3Cine("S-Log3 / S-Gamut3.Cine", S_LOG3, floatArrayOf(0.766f, 0.275f, 0.225f, 0.800f, 0.089f, -0.087f)),
    sLog3("S-Log3 / S-Gamut3", S_LOG3, S_GAMUT),
    sLog2("S-Log2 / S-Gamut", S_LOG2, S_GAMUT),
    vLog("V-Log / V-Gamut", LogCurve(LOG2_10 / 0.241514, 0.598206, 0.00873, 1.0, 0.181, 5.6, 0.125, true),
        floatArrayOf(0.730f, 0.280f, 0.165f, 0.840f, 0.100f, -0.030f)),
    cLog3("Canon Log 3 / Cinema Gamut", LogCurve(LOG2_10 / 0.36726845, 0.12240537, 1.0, 14.98325 / 0.9, 1.9754798 * 0.014 + 0.12512219,
        1.9754798 / 0.9, 0.12512219, false), floatArrayOf(0.740f, 0.270f, 0.170f, 1.140f, 0.080f, -0.100f)),
    logC3("LogC3 / AWG3", LogCurve(LOG2_10 / 0.247190, 0.385537, 0.052272, 5.555556, 5.367655 * 0.010591 + 0.092809,
        5.367655, 0.092809, true), floatArrayOf(0.6840f, 0.3130f, 0.2210f, 0.8480f, 0.0861f, -0.1020f)),
    logC4("LogC4 / AWG4", LOG_C4, floatArrayOf(0.7347f, 0.2653f, 0.1424f, 0.8576f, 0.0991f, -0.0308f)),
    fLog2("F-Log2", LogCurve(LOG2_10 / 0.245281, 0.384316, 0.064829, 5.555556, 0.100686, 8.799461, 0.092864, true), Gamut.REC2020),
    nLog("N-Log", LogCurve(log2(Math.E) / (150.0 / 1023), 619.0 / 1023, 0.0, 1.0, 452.0 / 1023, 650.0 / 1023, 0.0075, true, Toe.CUBIC), Gamut.REC2020),
    appleLog("Apple Log", LogCurve(1 / 0.08550479, 0.69336945, 0.00964052, 1.0, 0.08550479 * log2(0.01 + 0.00964052) + 0.69336945,
        47.28711236, -0.05641088, false, Toe.ROOT), Gamut.REC2020),
    dLog("DJI D-Log / D-Gamut", LogCurve(LOG2_10 * 3.89616, 2.27752 / 3.89616, 0.0108, 0.9892, 0.14, 6.025, 0.0929, false),
        floatArrayOf(0.71f, 0.31f, 0.21f, 0.88f, 0.09f, -0.08f)),
    dLogM("DJI D-Log M", D_LOG_M, Gamut.REC709);

    val matrixToWorking: FloatArray = Gamut.toRec2020(primaries)

    /** Scene-linear light of one range-normalised channel [signal] (0 black, 1 white) of a [bits]-bit file. */
    fun decode(signal: Float, bits: Int, fullRange: Boolean): Float {
        val codes = ((1 shl bits) - 1).toDouble(); val step = (1 shl (bits - 8)).toDouble()
        val x = if (curve.codeValues && !fullRange) signal * 219 * step / codes + 16 * step / codes else signal.toDouble()
        return curve.decode(x).toFloat()
    }

    /** The brightest scene value the curve holds, for the highlight roll-off. */
    val sourcePeak: Float get() = curve.decode(1.0).coerceIn(1.0, 16.0).toFloat()

    companion object {
        /** The log a Sony or DJI camera recorded in the file's metadata; null when it says nothing. */
        fun detect(file: FileChannel): CameraLog? = LogMetadata(file).detect()
        internal fun fromSonyXml(xml: String): CameraLog? {
            val items = Regex("<(?:\\w+:)?Item\\b[^>]*>").findAll(xml).mapNotNull { tag ->
                fun attribute(name: String) = Regex("\\b$name\\s*=\\s*[\"']([^\"']*)[\"']").find(tag.value)?.groupValues?.get(1)?.lowercase()
                attribute("name")?.let { it to attribute("value") }
            }.toMap()
            val primaries = items["capturecolorprimaries"]
            return when (items["capturegammaequation"]) {
                "s-log2" -> sLog2.takeIf { primaries == null || primaries == "s-gamut" || primaries == "s-gamut3" }
                "s-log3", "s-log3-cine" -> when (primaries) {
                    "s-gamut3-cine" -> sLog3Cine
                    "s-gamut3" -> sLog3
                    null -> if (items["capturegammaequation"] == "s-log3-cine") sLog3Cine else sLog3
                    else -> null
                }
                "user9" -> sLog3.takeIf { primaries == null }  // Sony picture profile 9
                else -> null
            }
        }
        internal fun fromDjiSample(sample: ByteArray): CameraLog? {
            val camera = Protobuf.message(Protobuf.message(sample, 2) ?: return null, 2) ?: return null
            val mode = when (val first = Protobuf.field(Protobuf.message(camera, 3) ?: return null, 1)) {
                is Long -> first
                is ByteArray -> Protobuf.field(Protobuf.message(camera, 4) ?: return null, 1) as? Long
                else -> null
            }
            return when (mode) { 2L -> dLog; 19L -> dLogM; else -> null }
        }
    }
}

/** Just enough protobuf to follow DJI's per-frame camera metadata. */
private object Protobuf {
    fun message(data: ByteArray, number: Long) = field(data, number) as? ByteArray
    /** Long for a varint, ByteArray for bytes, Unit for a fixed-size value; null when absent or malformed. */
    fun field(data: ByteArray, number: Long): Any? {
        var at = 0
        fun varint(): Long? {
            var value = 0L; var shift = 0
            while (shift < 64) {
                val byte = data.getOrNull(at++)?.toInt() ?: return null
                value = value or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return value
                shift += 7
            }
            return null
        }
        while (at < data.size) {
            val key = varint() ?: return null
            val value: Any = when ((key and 7).toInt()) {
                0 -> varint() ?: return null
                1 -> { at += 8; Unit }
                5 -> { at += 4; Unit }
                2 -> {
                    val length = varint() ?: return null
                    if (length < 0 || length > data.size - at) return null
                    data.copyOfRange(at, at + length.toInt()).also { at += length.toInt() }
                }
                else -> return null
            }
            if (key ushr 3 == number) return value
        }
        return null
    }
}

private class LogMetadata(private val file: FileChannel) {
    private class Atom(val kind: String, val body: Long, val end: Long)

    fun detect(): CameraLog? = children(0, file.size()).firstNotNullOfOrNull { atom -> when (atom.kind) {
        "meta" -> children(atom.body + 4, atom.end).firstOrNull { it.kind == "xml " }
            ?.let { read(it.body + 4, it.end, 1 shl 16) }?.let { CameraLog.fromSonyXml(String(it, Charsets.UTF_8)) }
        "moov" -> children(atom.body, atom.end).filter { it.kind == "trak" }.firstNotNullOfOrNull(::dji)
        else -> null
    } }

    private fun dji(track: Atom): CameraLog? {
        val table = child(child(child(track, "mdia"), "minf"), "stbl")
        // stsd: version and count, then the first entry's size and format.
        if (body(table, "stsd", 16)?.takeIf { it.size == 16 }?.let { String(it, 12, 4, Charsets.ISO_8859_1) } != "djmd") return null
        val sizes = body(table, "stsz", 16)?.takeIf { it.size >= 12 }?.let(ByteBuffer::wrap) ?: return null
        val size = sizes.getInt(4).takeIf { it != 0 } ?: if (sizes.capacity() >= 16) sizes.getInt(12) else return null
        val offset = body(table, "stco", 12)?.takeIf { it.size == 12 }?.let { ByteBuffer.wrap(it).getInt(8).toLong() and 0xffffffffL }
            ?: body(table, "co64", 16)?.takeIf { it.size == 16 }?.let { ByteBuffer.wrap(it).getLong(8) } ?: return null
        val length = (size.toLong() and 0xffffffffL).coerceAtMost(1L shl 20)
        return read(offset, offset + length, length.toInt())?.let(CameraLog::fromDjiSample)
    }

    private fun child(parent: Atom?, kind: String) = parent?.let { p -> children(p.body, p.end).firstOrNull { it.kind == kind } }
    private fun body(parent: Atom?, kind: String, limit: Int) = child(parent, kind)?.let { read(it.body, it.end, limit) }

    private fun read(start: Long, end: Long, limit: Int): ByteArray? {
        if (start < 0 || end <= start || end > file.size()) return null
        val bytes = ByteBuffer.allocate(minOf(end - start, limit.toLong()).toInt())
        while (bytes.hasRemaining()) if (file.read(bytes, start + bytes.position()) <= 0) return null
        return bytes.array()
    }

    private fun children(start: Long, end: Long): List<Atom> {
        val atoms = ArrayList<Atom>(); var at = start
        while (at + 8 <= end) {
            val head = read(at, at + 8, 8)?.let(ByteBuffer::wrap) ?: break
            val kind = String(head.array(), 4, 4, Charsets.ISO_8859_1)
            if (kind == "moof") break
            var body = at + 8
            val size = when (val short = head.getInt(0).toLong() and 0xffffffffL) {
                0L -> end - at
                1L -> { body = at + 16; read(at + 8, at + 16, 8)?.let { ByteBuffer.wrap(it).long } ?: break }
                else -> short
            }
            if (size < body - at || size > end - at) break
            atoms += Atom(kind, body, at + size); at += size
        }
        return atoms
    }
}

/** Gamut conversion into RapidRAW's working space (linear Rec.2020, D65). */
object Gamut {
    val REC709 = floatArrayOf(0.64f, 0.33f, 0.30f, 0.60f, 0.15f, 0.06f)
    val REC2020 = floatArrayOf(0.708f, 0.292f, 0.170f, 0.797f, 0.131f, 0.046f)
    val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    val REC2020_TO_REC709 by lazy { invert3(DoubleArray(9) { toRec2020(REC709)[it].toDouble() }).map { it.toFloat() }.toFloatArray() }
    fun multiply(a: FloatArray, b: FloatArray) = FloatArray(9) { i -> (0..2).sumOf { a[i / 3 * 3 + it].toDouble() * b[it * 3 + i % 3] }.toFloat() }

    /** [primaries] (xr,yr,xg,yg,xb,yb at D65) to Rec.2020, row-major 3x3. */
    fun toRec2020(primaries: FloatArray): FloatArray {
        if (primaries.contentEquals(REC2020)) return IDENTITY.copyOf()
        val m = invert3(toXyz(REC2020)); val source = toXyz(primaries)
        return FloatArray(9) { i -> (0..2).sumOf { m[i / 3 * 3 + it] * source[it * 3 + i % 3] }.toFloat() }
    }

    private fun toXyz(p: FloatArray): DoubleArray {
        // Columns are the primaries as XYZ with Y=1, scaled so D65 white is reproduced.
        val cols = DoubleArray(9)
        for (c in 0..2) {
            val x = p[c * 2].toDouble(); val y = p[c * 2 + 1].toDouble()
            cols[c] = x / y; cols[3 + c] = 1.0; cols[6 + c] = (1.0 - x - y) / y
        }
        val white = doubleArrayOf(0.3127 / 0.3290, 1.0, (1.0 - 0.3127 - 0.3290) / 0.3290)
        val inv = invert3(cols)
        val scale = DoubleArray(3) { r -> (0..2).sumOf { inv[r * 3 + it] * white[it] } }
        return DoubleArray(9) { i -> cols[i] * scale[i % 3] }
    }

    private fun invert3(m: DoubleArray): DoubleArray {
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(det != 0.0 && det.isFinite()) { "Singular gamut matrix" }
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }
}

/** Ordinary video signals (0 black, 1 white) to linear light with 1 = SDR white (203 cd/m2 in HDR files). */
object VideoTransfers {
    const val HDR_PEAK = 1000f / 203f
    /** As upstream, SDR video is read with the sRGB curve it is shown with, so an ungraded clip looks unchanged. */
    fun sdr(signal: Float): Float = signal.coerceIn(0f, 1f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) }

    /** HLG scene light, 0..1. The converter applies the peak and the system gamma, which need all three channels. */
    fun hlg(signal: Float): Float {
        val v = signal.coerceIn(0f, 1f)
        return if (v <= 0.5f) v * v / 3f else (exp((v - 0.5599107f) / 0.17883277f) + 0.28466892f) / 12f
    }

    fun pq(signal: Float): Float {
        val s = signal.coerceIn(0f, 1f).toDouble().pow(1.0 / 78.84375)
        return ((max(s - 0.8359375, 0.0) / (18.8515625 - 18.6875 * s)).pow(1.0 / 0.1593017578125) * (10000.0 / 203.0)).toFloat()
    }
}
