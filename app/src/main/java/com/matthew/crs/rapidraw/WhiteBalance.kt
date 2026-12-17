// SPDX-License-Identifier: AGPL-3.0-or-later
// The arithmetic follows RapidRAW's src/utils/whiteBalance.ts (Kelvin mode).
package com.matthew.crs.rapidraw

import org.json.JSONObject

/** A white balance: colour temperature in kelvin and tint (positive is magenta). */
data class WhiteBalance(val temperature: Double, val tint: Double) {
    companion object {
        const val MIN_KELVIN = 2000.0
        const val MAX_KELVIN = 50000.0
        const val MAX_TINT = 150.0
        private const val PER_UNIT = 1.5
        private fun mired(kelvin: Double) = 1e6 / kelvin

        /** What [grade] renders with for a source whose camera chose [asShot]. */
        fun of(grade: RapidRawGrade, asShot: WhiteBalance): WhiteBalance {
            val base = (grade.value("whiteBalance") as? JSONObject)?.let { WhiteBalance(it.getDouble("temperature"), it.getDouble("tint")) } ?: asShot
            val warmer = grade.number("temperature"); val tint = grade.number("tint")
            if (warmer == 0.0 && tint == 0.0) return base
            return WhiteBalance((1e6 / maxOf(mired(base.temperature) - warmer * PER_UNIT, mired(MAX_KELVIN))).coerceIn(MIN_KELVIN, MAX_KELVIN),
                (base.tint + tint * PER_UNIT).coerceIn(-MAX_TINT, MAX_TINT))
        }
    }
}

/** Fixes the white balance at [wanted]; the camera's own values go back to "as shot", which follows each frame and photo. */
fun RapidRawGrade.withWhiteBalance(wanted: WhiteBalance, asShot: WhiteBalance): RapidRawGrade {
    val own = kotlin.math.abs(wanted.temperature - asShot.temperature) < .5 && kotlin.math.abs(wanted.tint - asShot.tint) < .05
    return withValue("temperature", 0).withValue("tint", 0)
        .withValue("whiteBalance", if (own) JSONObject.NULL else JSONObject().put("temperature", wanted.temperature).put("tint", wanted.tint))
}
