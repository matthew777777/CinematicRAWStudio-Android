// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlin.math.abs

private const val GRADE_STEP_MS = 32L

/** What a moving finger means for a slider inside a scrolling panel. */
internal enum class DragIntent { Undecided, Slide, Scroll }

/**
 * A finger slides only after a clearly sideways move of [slop]; anything steeper
 * belongs to the page. Undecided movement changes nothing.
 */
internal fun dragIntent(dx: Float, dy: Float, slop: Float): DragIntent = when {
    abs(dy) > slop * .6f && abs(dy) > abs(dx) * .5f -> DragIntent.Scroll
    abs(dx) >= slop && abs(dx) >= abs(dy) * 2f -> DragIntent.Slide
    else -> DragIntent.Undecided
}

/**
 * The track of a grading control, 0..1. Touching it never moves the value: the
 * value follows the finger's sideways movement from where it was, so a scroll
 * or a stray tap leaves the grade alone. Double tap calls [reset].
 */
@Composable internal fun GradeTrack(position: Float, rest: Float, accent: Color, gradient: List<Color>?, label: String, display: String,
    begin: () -> Unit, end: () -> Unit, reset: () -> Unit, change: (Float) -> Unit) {
    val now by rememberUpdatedState(position); val onChange by rememberUpdatedState(change); val onReset by rememberUpdatedState(reset)
    val onBegin by rememberUpdatedState(begin); val onEnd by rememberUpdatedState(end)
    val haptics = LocalHapticFeedback.current
    var sliding by remember { mutableStateOf(false) }
    // While sliding, the handle is drawn at the finger itself, on every screen frame.
    // The grade follows at a steady pace: each step costs far more than moving a handle.
    val held = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(sliding) {
        if (sliding) snapshotFlow { held.floatValue }.conflate().collect { if (sliding) onChange(it); delay(GRADE_STEP_MS) }
    }
    val empty = MaterialTheme.colorScheme.outline.copy(alpha = .5f); val mark = MaterialTheme.colorScheme.onSecondaryContainer
    Canvas(Modifier.fillMaxWidth().height(36.dp)
        .pointerInput(Unit) {
            val slop = 14.dp.toPx(); val inset = 10.dp.toPx(); val reach = 24.dp.toPx()
            var tapTime = 0L; var tapAt = Offset.Zero
            awaitEachGesture {
                val down = awaitFirstDown()
                var intent = DragIntent.Undecided; var start = 0f; var from = 0f; var moved = false; var up = 0L
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val finger = event.changes.firstOrNull { it.id == down.id } ?: break
                        // The page took the gesture, or a second finger joined.
                        if (intent != DragIntent.Slide && (finger.isConsumed || event.changes.size > 1)) { moved = true; break }
                        if (!finger.pressed) { up = finger.uptimeMillis; break }
                        val travel = finger.position - down.position
                        if (travel.getDistance() > viewConfiguration.touchSlop) moved = true
                        if (intent == DragIntent.Undecided) {
                            intent = dragIntent(travel.x, travel.y, slop)
                            if (intent == DragIntent.Scroll) break
                            if (intent == DragIntent.Slide) { start = now; from = finger.position.x; held.floatValue = now; sliding = true; onBegin() }
                        }
                        if (intent == DragIntent.Slide) {
                            finger.consume()
                            held.floatValue = (start + (finger.position.x - from) / (size.width - 2 * inset)).coerceIn(0f, 1f)
                        }
                    }
                } finally { if (sliding) { onChange(held.floatValue); sliding = false; onEnd() } }
                if (moved || up == 0L || up - down.uptimeMillis > viewConfiguration.longPressTimeoutMillis) { tapTime = 0L; return@awaitEachGesture }
                if (tapTime != 0L && down.uptimeMillis - tapTime < viewConfiguration.doubleTapTimeoutMillis && (down.position - tapAt).getDistance() < reach) {
                    tapTime = 0L; haptics.performHapticFeedback(HapticFeedbackType.LongPress); onReset()
                } else { tapTime = up; tapAt = down.position }
            }
        }
        .semantics {
            contentDescription = label; stateDescription = display
            progressBarRangeInfo = ProgressBarRangeInfo(position, 0f..1f)
            setProgress { onChange(it.coerceIn(0f, 1f)); true }
            customActions = listOf(CustomAccessibilityAction("Reset") { onReset(); true })
        }) {
        // Material 3's slider in PhotonCamera's compact size: a 10 dp track, a gap, and a 36 dp handle.
        val inset = 10.dp.toPx(); val width = size.width - 2 * inset; val middle = size.height / 2
        val thick = 10.dp.toPx(); val gap = 6.dp.toPx(); val outer = 5.dp.toPx(); val inner = 2.dp.toPx()
        val left = 0f; val right = size.width
        val at = inset + (if (sliding) held.floatValue else position) * width; 
        // A control that rests at an end fills from the very end of the track.
        val home = if (rest <= 0f) left else if (rest >= 1f) right else inset + rest * width
        val colours = gradient?.let { Brush.horizontalGradient(it, inset, inset + width) }
        fun part(from: Float, to: Float, brush: Brush) {
            if (to - from < 1f) return
            val a = CornerRadius(minOf(if (from <= left) outer else inner, (to - from) / 2)); val b = CornerRadius(minOf(if (to >= right) outer else inner, (to - from) / 2))
            drawPath(Path().apply { addRoundRect(RoundRect(from, middle - thick / 2, to, middle + thick / 2, a, b, b, a)) }, brush)
        }
        val before = at - gap; val after = at + gap; val plain = colours ?: SolidColor(empty)
        part(left, before, plain); part(after, right, plain)
        // Filled from the default value, so the direction of a change shows.
        if (colours == null) { if (home < before) part(home, before, SolidColor(accent)) else if (home > after) part(after, home, SolidColor(accent)) }
        // A gradient has no fill, so a dot marks its default.
        if (colours != null && abs(home - at) > gap) drawCircle(mark, 2.dp.toPx(), Offset(home, middle))
        val handle = (if (sliding) 2.dp else 4.dp).toPx()
        drawRoundRect(accent, Offset(at - handle / 2, 0f), Size(handle, size.height), CornerRadius(handle / 2))
    }
}

/** Double tap with the timing of the slider itself, for its name. */
@Composable internal fun Modifier.onDoubleTap(action: () -> Unit): Modifier {
    val latest by rememberUpdatedState(action)
    return pointerInput(Unit) {
        var last = 0L
        awaitEachGesture {
            val down = awaitFirstDown(); val up = waitForUpOrCancellation()
            if (up == null) { last = 0L; return@awaitEachGesture }
            if (last != 0L && down.uptimeMillis - last < viewConfiguration.doubleTapTimeoutMillis) { last = 0L; latest() } else last = up.uptimeMillis
        }
    }
}
