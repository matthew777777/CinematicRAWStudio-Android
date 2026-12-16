// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.dp
import com.matthew.crs.project.ProjectFrameRenderer
import com.matthew.crs.project.SequencePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

/** What the mask panel and the picture share. [player] is null in the engine preview without a take. */
@Stable class GradeTools(val player: SequencePlayer?, private val scope: CoroutineScope) {
    var section by mutableStateOf(RapidSection.Basic)
    /** True while the before/after button is held. */
    var comparing by mutableStateOf(false)
    var maskId by mutableStateOf<String?>(null)
    var componentId by mutableStateOf<String?>(null)
    var tint by mutableStateOf(true)
    var brushSize by mutableFloatStateOf(.12f)   // of the short side
    var brushFeather by mutableFloatStateOf(.5f)
    var erase by mutableStateOf(false)
    /** True while a finger changes the picture's mask: the tint then shows even when it is off. */
    var touching by mutableStateOf(false)

    /** Keeps the picture in step with the panel; masks only show while their section is open. */
    @Composable fun Sync(grade: RapidRawGrade?, open: Boolean = true) {
        val mask = if (open && section == RapidSection.Masks && (tint || touching)) grade?.let(::select)?.first?.optString("id") else null
        val view = ProjectFrameRenderer.View(mask, comparing, framing = !(open && section in setOf(RapidSection.Masks, RapidSection.Crop)))
        LaunchedEffect(player, view) { player?.show(view) }
    }
    fun select(grade: RapidRawGrade): Pair<JSONObject, JSONObject>? {
        val mask = RapidMasks.list(grade).let { all -> all.firstOrNull { it.optString("id") == maskId } ?: all.lastOrNull() } ?: return null
        val parts = RapidMasks.components(mask)
        return mask to (parts.firstOrNull { it.optString("id") == componentId } ?: parts.firstOrNull() ?: return null)
    }
    /** Reads the reference colour at a source pixel, then stores it in the mask. */
    fun pick(grade: () -> RapidRawGrade, mask: String, component: String, at: Offset, change: (RapidRawGrade) -> Unit) {
        scope.launch {
            val rgb = player?.pick(at.x, at.y) ?: return@launch
            change(RapidMasks.updateComponent(grade(), mask, component) {
                getJSONObject("parameters").put("targetX", at.x.toDouble()).put("targetY", at.y.toDouble())
                    .put("reference", JSONArray(rgb.map { it.toDouble() }))
            })
        }
    }
}

private enum class Grip { Move, Start, End, Range, X, Y, Turn, Point, Paint, Pick }

/** Where a [source]-sized picture sits in a [frame]-sized bitmap that is itself fitted into [box]. */
internal fun fittedPicture(box: Size, frame: Size, source: Size): Rect {
    if (box.minDimension <= 0f || frame.minDimension <= 0f || source.minDimension <= 0f) return Rect.Zero
    val outer = min(box.width / frame.width, box.height / frame.height)
    val shown = Size(frame.width * outer, frame.height * outer)
    val inner = min(shown.width / source.width, shown.height / source.height)
    val size = Size(source.width * inner, source.height * inner)
    return Rect(Offset((box.width - size.width) / 2, (box.height - size.height) / 2), size)
}

/** Handles and strokes of the selected mask, drawn over the preview picture. */
@Composable internal fun BoxScope.RapidMaskCanvas(tools: GradeTools, grade: RapidRawGrade, width: Int, height: Int,
    frameWidth: Int, frameHeight: Int, change: (RapidRawGrade) -> Unit) {
    val selected = tools.select(grade) ?: return
    val latest by rememberUpdatedState(grade)
    val onChange by rememberUpdatedState(change)
    val gesture by rememberUpdatedState(LocalRapidEditGesture.current)
    val maskId = selected.first.optString("id"); val partId = selected.second.optString("id")
    val shape = MaskShape.of(selected.second)
    if (shape == MaskShape.All) return
    var stroke by remember(partId) { mutableStateOf<List<Offset>>(emptyList()) }
    val source = Size(width.toFloat(), height.toFloat()); val frame = Size(frameWidth.toFloat(), frameHeight.toFloat())

    Canvas(Modifier.matchParentSize().pointerInput(maskId, partId, width, height, frameWidth, frameHeight) {
        val reach = 28.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown()
            val area = fittedPicture(Size(size.width.toFloat(), size.height.toFloat()), frame, source)
            if (!area.inflate(reach).contains(down.position)) return@awaitEachGesture
            val scale = area.width / width
            fun toSource(p: Offset) = Offset(((p.x - area.left) / scale).coerceIn(0f, width - 1f), ((p.y - area.top) / scale).coerceIn(0f, height - 1f))
            fun params() = tools.select(latest)?.second?.getJSONObject("parameters") ?: JSONObject()
            fun edit(write: JSONObject.() -> Unit) = onChange(RapidMasks.updateComponent(latest, maskId, partId) { getJSONObject("parameters").write() })
            val start = params(); val from = toSource(down.position)
            val grips = grips(shape, start)
            val near = grips.withIndex().minByOrNull { (it.value.second * scale + area.topLeft - down.position).getDistance() }
                ?.takeIf { (it.value.second * scale + area.topLeft - down.position).getDistance() < reach }
            val grip = near?.value?.first ?: when (shape) {
                MaskShape.Brush -> Grip.Paint
                MaskShape.Color, MaskShape.Luminance -> Grip.Pick
                MaskShape.Pen -> null
                else -> Grip.Move
            }
            down.consume()
            gesture.begin(); tools.touching = true
            var last = from; var moved = false
            try {
                if (grip == Grip.Paint) stroke = listOf(from)
                while (true) {
                    val event = awaitPointerEvent()
                    val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!pointer.pressed) break
                    if (!pointer.positionChanged()) continue
                    pointer.consume()
                    if (!moved && (pointer.position - down.position).getDistance() < viewConfiguration.touchSlop && grip != Grip.Paint) continue
                    moved = true; last = toSource(pointer.position)
                    when (grip) {
                        Grip.Paint -> if ((last - stroke.last()).getDistance() * scale > 2.dp.toPx()) stroke = stroke + last
                        Grip.Pick, null -> Unit
                        else -> edit { drag(shape, grip, start, from, last, near?.index ?: 0) }
                    }
                }
                when {
                    grip == Grip.Paint -> {
                        val line = JSONObject().put("tool", if (tools.erase) "eraser" else "brush")
                            .put("brushSize", (tools.brushSize * min(width, height)).toDouble()).put("feather", tools.brushFeather.toDouble())
                            .put("points", JSONArray(stroke.map { JSONObject().put("x", it.x.toDouble()).put("y", it.y.toDouble()) }))
                        edit { getJSONArray("lines").put(line) }
                    }
                    grip == Grip.Pick -> tools.pick({ latest }, maskId, partId, last, onChange)
                    shape == MaskShape.Pen && !moved && !start.optBoolean("closed") -> edit {
                        val points = getJSONArray("points")
                        if (near?.index == 0 && points.length() > 2) put("closed", true)
                        else if (near == null) points.put(JSONObject().put("x", from.x.toDouble()).put("y", from.y.toDouble()))
                        if (optBoolean("smooth")) RapidMasks.smooth(points, true)
                    }
                }
            } finally { stroke = emptyList(); gesture.end(); tools.touching = false }
        }
    }) {
        val area = fittedPicture(size, frame, source)
        if (area.isEmpty) return@Canvas
        val scale = area.width / width
        fun at(x: Double, y: Double) = Offset(x.toFloat(), y.toFloat()) * scale + area.topLeft
        val p = selected.second.getJSONObject("parameters")
        when (shape) {
            MaskShape.Linear -> {
                val a = at(p.getDouble("startX"), p.getDouble("startY")); val b = at(p.getDouble("endX"), p.getDouble("endY"))
                val d = b - a; val length = d.getDistance().coerceAtLeast(1f)
                val side = Offset(-d.y, d.x) / length * (p.getDouble("range").toFloat() * scale)
                val along = d / length * size.maxDimension
                line(a - along, b + along, 1.5f)
                line(a - along + side, b + along + side, 1f, .5f); line(a - along - side, b + along - side, 1f, .5f)
            }
            MaskShape.Radial, MaskShape.Rectangle -> {
                val center = at(p.getDouble("centerX"), p.getDouble("centerY")); val (w, h) = half(shape, p)
                rotate(p.getDouble("rotation").toFloat(), center) {
                    val box = Size((w * 2 * scale).toFloat(), (h * 2 * scale).toFloat()); val corner = center - Offset(box.width / 2, box.height / 2)
                    for ((color, stroke) in listOf(Color.Black.copy(alpha = .5f) to 3.5f, Color.White to 1.5f)) {
                        if (shape == MaskShape.Radial) drawOval(color, corner, box, style = Stroke(stroke.dp.toPx()))
                        else drawRoundRect(color, corner, box, androidx.compose.ui.geometry.CornerRadius((p.getDouble("roundness") * min(w, h) * scale).toFloat()), Stroke(stroke.dp.toPx()))
                    }
                    if (shape == MaskShape.Radial) { // where the feather starts
                        val inner = (1 - p.getDouble("feather")).toFloat()
                        drawOval(Color.White.copy(alpha = .5f), center - Offset(box.width, box.height) * (inner / 2), box * inner, style = Stroke(1.dp.toPx()))
                    }
                }
            }
            MaskShape.Pen -> {
                val points = p.getJSONArray("points"); val n = points.length()
                if (n > 1) {
                    val path = Path()
                    repeat(if (p.optBoolean("closed")) n + 1 else n) { i ->
                        val q = points.getJSONObject(i % n); val o = at(q.getDouble("x"), q.getDouble("y"))
                        if (i == 0) path.moveTo(o.x, o.y) else {
                            val b = points.getJSONObject(i - 1)
                            val c1 = at(b.getDouble("x") + b.optDouble("outX", 0.0), b.getDouble("y") + b.optDouble("outY", 0.0))
                            val c2 = at(q.getDouble("x") + q.optDouble("inX", 0.0), q.getDouble("y") + q.optDouble("inY", 0.0))
                            path.cubicTo(c1.x, c1.y, c2.x, c2.y, o.x, o.y)
                        }
                    }
                    drawPath(path, Color.Black.copy(alpha = .5f), style = Stroke(3.5.dp.toPx())); drawPath(path, Color.White, style = Stroke(1.5.dp.toPx()))
                }
            }
            MaskShape.Color, MaskShape.Luminance -> if (p.getDouble("targetX") >= 0) {
                val o = at(p.getDouble("targetX"), p.getDouble("targetY"))
                drawCircle(Color.Black, 9.dp.toPx(), o, style = Stroke(3.dp.toPx())); drawCircle(Color.White, 9.dp.toPx(), o, style = Stroke(1.5.dp.toPx()))
            }
            else -> Unit
        }
        if (stroke.isNotEmpty()) {
            val path = Path().apply { stroke.forEachIndexed { i, o -> val q = at(o.x.toDouble(), o.y.toDouble()); if (i == 0) moveTo(q.x, q.y) else lineTo(q.x, q.y) } }
            val diameter = tools.brushSize * min(width, height) * scale
            val color = (if (tools.erase) Color.Black else Color(0xFFFF4A40)).copy(alpha = .45f)
            if (stroke.size == 1) drawCircle(color, diameter / 2, at(stroke[0].x.toDouble(), stroke[0].y.toDouble()))
            else drawPath(path, color, style = Stroke(diameter, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        grips(shape, p).forEachIndexed { index, (grip, point) ->
            val o = point * scale + area.topLeft
            val first = shape == MaskShape.Pen && index == 0 && !p.optBoolean("closed")
            drawCircle(Color.Black.copy(alpha = .6f), 8.dp.toPx(), o)
            drawCircle(if (grip == Grip.Turn || first) Color(0xFFDDC08D) else Color.White, 6.dp.toPx(), o)
        }
    }
}

private fun DrawScope.line(a: Offset, b: Offset, width: Float, alpha: Float = 1f) {
    drawLine(Color.Black.copy(alpha = alpha / 2), a, b, (width + 2).dp.toPx()); drawLine(Color.White.copy(alpha = alpha), a, b, width.dp.toPx())
}

private fun half(shape: MaskShape, p: JSONObject) =
    if (shape == MaskShape.Radial) p.getDouble("radiusX") to p.getDouble("radiusY") else p.getDouble("width") / 2 to p.getDouble("height") / 2

/** Handle positions in source pixels. */
private fun grips(shape: MaskShape, p: JSONObject): List<Pair<Grip, Offset>> = when (shape) {
    MaskShape.Linear -> {
        val a = Offset(p.getDouble("startX").toFloat(), p.getDouble("startY").toFloat()); val b = Offset(p.getDouble("endX").toFloat(), p.getDouble("endY").toFloat())
        val d = b - a; val n = Offset(-d.y, d.x) / d.getDistance().coerceAtLeast(1f)
        listOf(Grip.Start to a, Grip.End to b, Grip.Range to (a + b) / 2f + n * p.getDouble("range").toFloat())
    }
    MaskShape.Radial, MaskShape.Rectangle -> {
        val (w, h) = half(shape, p); val angle = p.getDouble("rotation")
        fun on(x: Double, y: Double) = RapidMasks.turn(x, y, angle).let { Offset((p.getDouble("centerX") + it.first).toFloat(), (p.getDouble("centerY") + it.second).toFloat()) }
        listOf(Grip.X to on(w, 0.0), Grip.Y to on(0.0, h), Grip.Turn to on(w * if (shape == MaskShape.Radial) .71 else 1.0, -h * if (shape == MaskShape.Radial) .71 else 1.0))
    }
    MaskShape.Pen -> p.getJSONArray("points").let { a -> List(a.length()) { i -> Grip.Point to a.getJSONObject(i).let { Offset(it.getDouble("x").toFloat(), it.getDouble("y").toFloat()) } } }
    else -> emptyList()
}

/** Writes the parameters for a drag that began with [start] at [from] and is now at [to]. */
private fun JSONObject.drag(shape: MaskShape, grip: Grip, start: JSONObject, from: Offset, to: Offset, index: Int) {
    val dx = (to.x - from.x).toDouble(); val dy = (to.y - from.y).toDouble()
    fun shift(x: String, y: String) { put(x, start.getDouble(x) + dx); put(y, start.getDouble(y) + dy) }
    when (grip) {
        Grip.Move -> if (shape == MaskShape.Linear) { shift("startX", "startY"); shift("endX", "endY") } else shift("centerX", "centerY")
        Grip.Start -> shift("startX", "startY")
        Grip.End -> shift("endX", "endY")
        Grip.Range -> {
            val ax = start.getDouble("startX"); val ay = start.getDouble("startY"); val bx = start.getDouble("endX") - ax; val by = start.getDouble("endY") - ay
            put("range", (abs((to.y - ay) * bx - (to.x - ax) * by) / hypot(bx, by).coerceAtLeast(1.0)).coerceAtLeast(1.0))
        }
        Grip.X, Grip.Y -> {
            val (x, y) = RapidMasks.turn(to.x - start.getDouble("centerX"), to.y - start.getDouble("centerY"), -start.getDouble("rotation"))
            val radial = shape == MaskShape.Radial; val length = abs(if (grip == Grip.X) x else y).coerceAtLeast(4.0)
            if (grip == Grip.X) put(if (radial) "radiusX" else "width", if (radial) length else length * 2)
            else put(if (radial) "radiusY" else "height", if (radial) length else length * 2)
        }
        Grip.Turn -> {
            val cx = start.getDouble("centerX"); val cy = start.getDouble("centerY")
            val turned = Math.toDegrees(atan2(to.y - cy, to.x - cx) - atan2(from.y - cy, from.x - cx)) + start.getDouble("rotation")
            put("rotation", ((turned + 540) % 360 - 180))
        }
        Grip.Point -> {
            val points = getJSONArray("points"); val p = start.getJSONArray("points").getJSONObject(index)
            points.getJSONObject(index).put("x", p.getDouble("x") + dx).put("y", p.getDouble("y") + dy)
            if (optBoolean("smooth")) RapidMasks.smooth(points, true)
        }
        Grip.Paint, Grip.Pick -> Unit
    }
}

/** Shows the ungraded picture while it is held. */
@Composable internal fun CompareButton(tools: GradeTools, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp).pointerInput(tools) {
        awaitEachGesture {
            awaitFirstDown().consume(); tools.comparing = true
            try { do { val event = awaitPointerEvent(); event.changes.forEach { it.consume() } } while (event.changes.any { it.pressed }) }
            finally { tools.comparing = false }
        }
    }.semantics { contentDescription = "Hold to see the picture before grading"; role = Role.Button }, contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Compare, null, tint = if (tools.comparing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable internal fun SectionTabs(tools: GradeTools) {
    ScrollableTabRow(tools.section.ordinal, edgePadding = 4.dp, containerColor = MaterialTheme.colorScheme.surface, divider = {}) {
        RapidSection.entries.forEach { item ->
            Tab(tools.section == item, { tools.section = item }, Modifier.height(44.dp), text = { Text(item.title) })
        }
    }
}
