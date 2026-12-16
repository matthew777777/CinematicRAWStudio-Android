// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.rapidraw

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

private val straighten = ParameterRange(-45.0, 45.0, 0.1)
private val size = ParameterRange(0.2, 1.0, 0.01)

/** Crop, shape, straighten, quarter turns and flips (RapidRAW's geometry keys, applied after grading). */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun RapidCropPanel(grade: RapidRawGrade, sourceWidth: Int, sourceHeight: Int, change: (RapidRawGrade) -> Unit) {
    val g = FrameGeometry.of(grade, sourceWidth, sourceHeight)
    fun centre() = g.frame.let { it.x + it.width / 2 to it.y + it.height / 2 }
    fun apply(next: FrameGeometry, scale: Double = g.scale, centre: Pair<Double, Double> = centre()) {
        val whole = next.aspect == 0.0 && kotlin.math.abs(next.rotation) < 1e-6 && scale >= 0.999
        change(grade.withGeometry(next.copy(crop = if (whole) null else next.framed(scale, centre.first, centre.second))))
    }
    GroupCard("Frame", null, !g.isIdentity || g.aspect != 0.0, null, { change(grade.withGeometry(FrameGeometry(sourceWidth, sourceHeight))) }) {
        Text("Shape", style = MaterialTheme.typography.titleSmall)
        val chosen = FrameGeometry.SHAPES.minByOrNull { kotlin.math.abs(it.second - g.aspect) }!!
        Choices(FrameGeometry.SHAPES, chosen, { it.first }) { apply(g.copy(aspect = it.second), 1.0) }
        GradeSlider("cropSize", g.scale, size, default = 1.0, label = "Size") { apply(g, it) }
        GradeSlider("rotation", g.rotation, straighten, default = 0.0, label = "Straighten") { apply(g.copy(rotation = it)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Quarter turns swap width and height: frame afresh, centred.
            fun turn(by: Int) = g.copy(steps = (g.steps + by) and 3, crop = null).let { apply(it, g.scale, it.turnedWidth / 2.0 to it.turnedHeight / 2.0) }
            OutlinedButton({ turn(3) }) { Icon(Icons.Default.RotateLeft, null); Text(" Left") }
            OutlinedButton({ turn(1) }) { Icon(Icons.Default.RotateRight, null); Text(" Right") }
            FilterChip(g.flipH, { apply(g.copy(flipH = !g.flipH)) }, label = { Text("Flip ↔") })
            FilterChip(g.flipV, { apply(g.copy(flipV = !g.flipV)) }, label = { Text("Flip ↕") })
        }
        Text("Drag the picture to move the frame. Masks, vignette and scopes use the whole picture.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The frame drawn over the whole, unframed picture; dragging moves it. */
@Composable internal fun BoxScope.RapidCropCanvas(grade: RapidRawGrade, width: Int, height: Int, frameWidth: Int, frameHeight: Int, change: (RapidRawGrade) -> Unit) {
    val latest by rememberUpdatedState(grade)
    val onChange by rememberUpdatedState(change)
    val gesture by rememberUpdatedState(LocalRapidEditGesture.current)
    val g = FrameGeometry.of(grade, width, height)
    val source = Size(width.toFloat(), height.toFloat()); val frame = Size(frameWidth.toFloat(), frameHeight.toFloat())
    Canvas(Modifier.matchParentSize().pointerInput(width, height, frameWidth, frameHeight) {
        var start: FrameGeometry? = null; var moved = Offset.Zero
        detectDragGestures(onDragStart = { start = FrameGeometry.of(latest, width, height); moved = Offset.Zero; gesture.begin() },
            onDragEnd = { gesture.end() }, onDragCancel = { gesture.end() }) { _, delta ->
            val s = start ?: return@detectDragGestures
            moved += delta
            val box = fittedPicture(Size(this.size.width.toFloat(), this.size.height.toFloat()), frame, source)
            // Screen shift -> source shift (0..1) -> framed shift through the inverse linear map.
            val ds = moved.x / box.width; val dt = moved.y / box.height
            val m = s.toSource(); val det = m[0] * m[4] - m[1] * m[3]
            if (kotlin.math.abs(det) < 1e-9) return@detectDragGestures
            val du = (m[4] * ds - m[1] * dt) / det; val dv = (-m[3] * ds + m[0] * dt) / det
            val f = s.frame
            val next = s.framed(s.scale, f.x + f.width / 2 + du * f.width, f.y + f.height / 2 + dv * f.height, f.width / f.height)
            onChange(latest.withGeometry(s.copy(crop = next)))
        }
    }) {
        val box = fittedPicture(size, frame, source)
        fun at(u: Double, v: Double) = g.map(u, v).let { Offset(box.left + it[0].toFloat() * box.width, box.top + it[1].toFloat() * box.height) }
        val corners = listOf(at(0.0, 0.0), at(1.0, 0.0), at(1.0, 1.0), at(0.0, 1.0))
        val outline = Path().apply { moveTo(corners[0].x, corners[0].y); corners.drop(1).forEach { lineTo(it.x, it.y) }; close() }
        val outside = Path().apply { addRect(box); addPath(outline); fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd }
        drawPath(outside, Color.Black.copy(alpha = .55f))
        // Thirds.
        for (i in 1..2) { val t = i / 3.0
            drawLine(Color.White.copy(alpha = .5f), at(t, 0.0), at(t, 1.0), 1.dp.toPx())
            drawLine(Color.White.copy(alpha = .5f), at(0.0, t), at(1.0, t), 1.dp.toPx()) }
        drawPath(outline, Color.White, style = Stroke(2.dp.toPx()))
    }
}
