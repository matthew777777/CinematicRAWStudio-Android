// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.rapidraw

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Framing of a graded frame, in RapidRAW's own grade keys so grades stay
 * interchangeable with RapidRAW: `orientationSteps` (quarter turns clockwise),
 * `flipHorizontal` / `flipVertical` (after the turns), `rotation` (degrees
 * clockwise about the centre of the turned picture, for straightening) and
 * `crop` (x, y, width, height in full-resolution pixels of the turned
 * picture; null = all of it). `aspectRatio` remembers the chosen shape
 * (0 = the picture's own).
 *
 * Unlike RapidRAW, framing is applied after grading: masks, vignette and
 * scopes work on the whole frame, and every output (preview, export, stills)
 * samples the graded frame through [toSource].
 */
data class FrameGeometry(
    val sourceWidth: Int, val sourceHeight: Int,
    val steps: Int = 0, val flipH: Boolean = false, val flipV: Boolean = false,
    val rotation: Double = 0.0, val crop: Crop? = null, val aspect: Double = 0.0,
) {
    data class Crop(val x: Double, val y: Double, val width: Double, val height: Double)

    /** Size of the picture after the quarter turns. */
    val turnedWidth: Int get() = if (steps % 2 == 1) sourceHeight else sourceWidth
    val turnedHeight: Int get() = if (steps % 2 == 1) sourceWidth else sourceHeight

    /** The framed rectangle; the whole turned picture when nothing is cropped. */
    val frame: Crop get() = crop ?: Crop(0.0, 0.0, turnedWidth.toDouble(), turnedHeight.toDouble())
    val outputWidth: Double get() = frame.width
    val outputHeight: Double get() = frame.height
    val isIdentity: Boolean get() = steps == 0 && !flipH && !flipV && abs(rotation) < 1e-6 && crop == null

    /**
     * Affine map from the framed picture (u, v in 0..1, y down) to the graded
     * source (s, t in 0..1): s = a*u + b*v + c, t = d*u + e*v + f.
     * Points outside 0..1 lie outside the source and show as black.
     */
    fun toSource(): FloatArray {
        val o = map(0.0, 0.0); val x = map(1.0, 0.0); val y = map(0.0, 1.0)
        return floatArrayOf((x[0] - o[0]).toFloat(), (y[0] - o[0]).toFloat(), o[0].toFloat(),
            (x[1] - o[1]).toFloat(), (y[1] - o[1]).toFloat(), o[1].toFloat())
    }

    /** [toSource] and the framed width / height, as the GPU outputs take it. */
    fun framing(): FloatArray = toSource() + (outputWidth / outputHeight).toFloat()

    /**
     * For drawing a graded [bitmapWidth] x [bitmapHeight] frame framed into the
     * destination rectangle ([left], [top], [width], [height]): the affine map
     * from destination pixels to bitmap pixels, as android.graphics.Matrix
     * values (scaleX, skewX, transX, skewY, scaleY, transY). Invert it to draw.
     */
    fun destinationToBitmap(bitmapWidth: Int, bitmapHeight: Int, left: Float, top: Float, width: Float, height: Float): FloatArray {
        val m = toSource(); val bw = bitmapWidth.toFloat(); val bh = bitmapHeight.toFloat()
        return floatArrayOf(bw * m[0] / width, bw * m[1] / height, bw * (m[2] - m[0] * left / width - m[1] * top / height),
            bh * m[3] / width, bh * m[4] / height, bh * (m[5] - m[3] * left / width - m[4] * top / height))
    }

    /** One framed point (u, v) to normalised source coordinates. */
    fun map(u: Double, v: Double): DoubleArray {
        val f = frame
        val w = turnedWidth.toDouble(); val h = turnedHeight.toDouble()
        // Undo the straightening: the content was turned clockwise about the centre.
        val dx = f.x + u * f.width - w / 2; val dy = f.y + v * f.height - h / 2
        val r = Math.toRadians(-rotation)
        var px = dx * cos(r) - dy * sin(r) + w / 2
        var py = dx * sin(r) + dy * cos(r) + h / 2
        if (flipH) px = w - px
        if (flipV) py = h - py
        val sw = sourceWidth.toDouble(); val sh = sourceHeight.toDouble()
        val (sx, sy) = when (steps and 3) {
            1 -> py to sh - px
            2 -> sw - px to sh - py
            3 -> sw - py to px
            else -> px to py
        }
        return doubleArrayOf(sx / sw, sy / sh)
    }

    /** Shape of the frame for an aspect choice (0 = the turned picture's own). */
    fun shape(choice: Double = aspect): Double = if (choice > 0) choice else turnedWidth.toDouble() / turnedHeight

    /**
     * Largest centred crop of [ratio] (width / height) that the straightened
     * picture covers completely, so no black corners show.
     */
    fun largest(ratio: Double = shape()): Crop {
        val w = turnedWidth.toDouble(); val h = turnedHeight.toDouble()
        val r = Math.toRadians(rotation); val c = abs(cos(r)); val s = abs(sin(r))
        // A centred w0 x h0 box fits inside the turned w x h picture when
        // w0*c + h0*s <= w and w0*s + h0*c <= h.
        val height = min(w / (ratio * c + s), h / (ratio * s + c))
        val width = height * ratio
        return Crop((w - width) / 2, (h - height) / 2, width, height)
    }

    /** True when the picture covers all of [crop]. */
    fun covers(crop: Crop): Boolean {
        val probe = copy(crop = crop)
        return listOf(0.0 to 0.0, 1.0 to 0.0, 0.0 to 1.0, 1.0 to 1.0).all { (u, v) ->
            probe.map(u, v).let { it[0] in -1e-6..1 + 1e-6 && it[1] in -1e-6..1 + 1e-6 }
        }
    }

    /**
     * A crop of the current shape at [scale] (0..1] of the largest, centred on
     * ([centerX], [centerY]) in turned pixels, moved towards the middle just
     * as far as needed for the picture to cover it.
     */
    fun framed(scale: Double, centerX: Double, centerY: Double, ratio: Double = shape()): Crop {
        val big = largest(ratio)
        val width = big.width * scale.coerceIn(0.05, 1.0); val height = big.height * scale.coerceIn(0.05, 1.0)
        val mx = turnedWidth / 2.0; val my = turnedHeight / 2.0
        fun at(t: Double) = Crop(mx + (centerX - mx) * t - width / 2, my + (centerY - my) * t - height / 2, width, height)
        if (covers(at(1.0))) return at(1.0)
        var lo = 0.0; var hi = 1.0
        repeat(30) { val mid = (lo + hi) / 2; if (covers(at(mid))) lo = mid else hi = mid }
        return at(lo)
    }

    /** How large the crop is against the largest one of its shape (the Size slider). */
    val scale: Double get() = crop?.let { min(1.0, it.width / largest(it.width / it.height).width) } ?: 1.0

    fun write(parameters: JSONObject): JSONObject = parameters
        .put("orientationSteps", steps and 3).put("flipHorizontal", flipH).put("flipVertical", flipV)
        .put("rotation", rotation).put("aspectRatio", aspect)
        .put("crop", crop?.let { JSONObject().put("x", it.x).put("y", it.y).put("width", it.width).put("height", it.height) } ?: JSONObject.NULL)

    companion object {
        /** Shapes offered in the editor: (label, width / height; 0 = the picture's own). */
        val SHAPES = listOf("Original" to 0.0, "16:9" to 16.0 / 9, "2.39:1" to 2.39, "1.85:1" to 1.85,
            "4:3" to 4.0 / 3, "1:1" to 1.0, "4:5" to 0.8, "9:16" to 9.0 / 16)

        fun of(grade: RapidRawGrade, sourceWidth: Int, sourceHeight: Int): FrameGeometry {
            fun num(key: String) = (runCatching { grade.value(key) }.getOrNull() as? Number)?.toDouble() ?: 0.0
            fun flag(key: String) = runCatching { grade.value(key) }.getOrNull() == true
            val crop = (runCatching { grade.value("crop") }.getOrNull() as? JSONObject)?.let {
                Crop(it.optDouble("x", 0.0), it.optDouble("y", 0.0), it.optDouble("width", 0.0), it.optDouble("height", 0.0))
            }?.takeIf { it.width >= 1 && it.height >= 1 }
            return FrameGeometry(sourceWidth, sourceHeight, num("orientationSteps").toInt() and 3, flag("flipHorizontal"),
                flag("flipVertical"), num("rotation"), crop, max(0.0, num("aspectRatio")))
        }
    }
}

/** The grade with this framing. */
fun RapidRawGrade.withGeometry(geometry: FrameGeometry): RapidRawGrade {
    var next = this
    geometry.write(JSONObject()).let { values -> values.keys().forEach { key -> next = next.withValue(key, values.get(key)) } }
    return next
}

/** Canvas for a single take framed by [grade]: the framed size, at most 4096 on the long side, even. */
fun framedProjectSize(width: Int, height: Int, grade: RapidRawGrade): Pair<Int, Int> {
    val g = FrameGeometry.of(grade, width, height)
    val scale = minOf(1.0, 4096.0 / maxOf(g.outputWidth, g.outputHeight).coerceAtLeast(1.0))
    return ((g.outputWidth * scale).toInt() and -2).coerceAtLeast(16) to ((g.outputHeight * scale).toInt() and -2).coerceAtLeast(16)
}
