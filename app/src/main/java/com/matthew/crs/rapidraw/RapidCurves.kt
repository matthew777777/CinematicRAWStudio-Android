// SPDX-License-Identifier: AGPL-3.0-or-later
// Arithmetic and ordering ported from pinned Curves.tsx/buildParametricPoints.
package com.matthew.crs.rapidraw
import org.json.JSONObject
import kotlin.math.*
fun buildParametricPoints(settings: JSONObject): List<RapidPoint> {
    val vH=settings.getDouble("highlights")/100; val vL=settings.getDouble("lights")/100
    val vD=settings.getDouble("darks")/100; val vS=settings.getDouble("shadows")/100
    val s1=settings.getDouble("split1")/100; val s2=settings.getDouble("split2")/100; val s3=settings.getDouble("split3")/100
    val xH=(s3+1)/2; val xS=s1/2
    fun response(v: Double,x: Double): Double { val headroom=if(v>=0) 1-x else x; return tanh(v*1.2)*0.35*sqrt(headroom) }
    val xs=listOf(0.0,xS,s1,s2,s3,xH,1.0)
    val ys=listOf(0.0,xS+response(vS,xS),s1+(response(vS,s1)+response(vD,s1))/2,
        s2+(response(vD,s2)+response(vL,s2))/2,s3+(response(vL,s3)+response(vH,s3))/2,xH+response(vH,xH),1.0)
    return xs.indices.map { i -> RapidPoint(xs[i]*255,(ys[i].coerceIn(0.0,1.0)*255+
        if(i==0) settings.getDouble("blackLevel") else if(i==xs.lastIndex) settings.getDouble("whiteLevel") else 0.0).coerceIn(0.0,255.0)) }
}

/** The engine's curve (shader.wgsl apply_curve): monotone Hermite between points. For drawing only. */
fun curveAt(points: List<RapidPoint>, x: Double): Double {
    if (x <= points.first().x) return points.first().y
    if (x >= points.last().x) return points.last().y
    val i = points.indexOfLast { it.x <= x }.coerceAtMost(points.size - 2)
    val slopes = points.zipWithNext { a, b -> (b.y - a.y) / (b.x - a.x) }
    fun tangent(k: Int): Double {
        if (k == 0) return slopes.first()
        if (k == points.lastIndex) return slopes.last()
        return if (slopes[k - 1] * slopes[k] <= 0) 0.0 else (slopes[k - 1] + slopes[k]) / 2
    }
    var m0 = tangent(i); var m1 = tangent(i + 1); val d = slopes[i]
    if (d == 0.0) { m0 = 0.0; m1 = 0.0 } else {
        val a = m0 / d; val b = m1 / d; val s = a * a + b * b
        if (s > 9) { val tau = 3 / sqrt(s); m0 = tau * a * d; m1 = tau * b * d }
    }
    val h = points[i + 1].x - points[i].x; val t = (x - points[i].x) / h; val t2 = t * t; val t3 = t2 * t
    return ((2 * t3 - 3 * t2 + 1) * points[i].y + (t3 - 2 * t2 + t) * h * m0 + (-2 * t3 + 3 * t2) * points[i + 1].y + (t3 - t2) * h * m1).coerceIn(0.0, 255.0)
}
