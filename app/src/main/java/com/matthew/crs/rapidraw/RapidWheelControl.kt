// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import kotlin.math.*

/** The knob moves with the finger instead of jumping to it, at half speed, so small tints are easy to set. */
@Composable internal fun RapidWheelControl(value: JSONObject,change: (JSONObject)->Unit) {
    val latest by rememberUpdatedState(value)
    val onChange by rememberUpdatedState(change)
    val gesture=LocalRapidEditGesture.current
    Canvas(Modifier.size(160.dp).semantics { contentDescription="Colour wheel" }.pointerInput(Unit) {
        var lastTap=0L
        awaitEachGesture {
            val down=awaitFirstDown(); down.consume()
            val radius=minOf(size.width,size.height)/2f
            fun set(x: Float,y: Float) {
                val hue=(atan2(y,x)*180f/PI.toFloat()+360f)%360f
                onChange(JSONObject(latest.toString()).put("hue",hue.toDouble()).put("saturation",(hypot(x,y)/radius*100f).coerceIn(0f,100f).toDouble()))
            }
            val angle=latest.getDouble("hue")*PI/180; val length=latest.getDouble("saturation")/100*radius
            var x=(cos(angle)*length).toFloat(); var y=(sin(angle)*length).toFloat()
            gesture.begin()
            try {
                if(down.uptimeMillis-lastTap<viewConfiguration.doubleTapTimeoutMillis) {
                    lastTap=0L; onChange(JSONObject(latest.toString()).put("hue",0).put("saturation",0)); return@awaitEachGesture
                }
                lastTap=down.uptimeMillis
                var before=down.position
                while(true) {
                    val pointer=awaitPointerEvent().changes.firstOrNull { it.id==down.id } ?: break
                    if(!pointer.pressed) break
                    pointer.consume()
                    val moved=pointer.position-before
                    if(moved==Offset.Zero) continue
                    before=pointer.position; x+=moved.x/2; y+=moved.y/2
                    hypot(x,y).let { if(it>radius) { x*=radius/it; y*=radius/it } }
                    set(x,y)
                }
            } finally { gesture.end() }
        }
    }) {
        val colors=listOf(Color.Red,Color.Yellow,Color.Green,Color.Cyan,Color.Blue,Color.Magenta,Color.Red)
        drawCircle(Brush.sweepGradient(colors),size.minDimension/2,alpha=.8f)
        drawCircle(Brush.radialGradient(listOf(Color(0xFF8A8A8A),Color.Transparent),radius=size.minDimension/2),size.minDimension/2)
        val angle=value.getDouble("hue")*PI/180
        val r=value.getDouble("saturation")/100*size.minDimension/2
        val p=center+Offset((cos(angle)*r).toFloat(),(sin(angle)*r).toFloat())
        drawLine(Color.White.copy(alpha=.6f),center,p,1.dp.toPx())
        drawCircle(Color.Black,9.dp.toPx(),p);drawCircle(Color.White,7.dp.toPx(),p)
    }
}
