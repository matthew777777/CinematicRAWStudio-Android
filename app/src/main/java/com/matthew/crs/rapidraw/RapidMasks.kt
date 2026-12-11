// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Shapes of `mask_raster.rs`; coordinates are full-size source pixels. */
enum class MaskShape(val key: String, val title: String, val hint: String) {
    Linear("linear", "Gradient", "Drag the ends to place it. The side dot sets the softness."),
    Radial("radial", "Radial", "Drag inside to move, the dots to resize and turn."),
    Rectangle("rectangle", "Rectangle", "Drag inside to move, the dots to resize and turn."),
    Pen("pen", "Pen", "Tap to add points. Tap the first point to close the shape."),
    Brush("brush", "Brush", "Paint on the picture."),
    Color("color", "Colour", "Tap a colour in the picture."),
    Luminance("luminance", "Brightness", "Tap a brightness in the picture."),
    All("all", "Whole frame", "Covers the whole picture. Subtract from it or intersect with it.");
    companion object {
        fun of(component: JSONObject) = entries.firstOrNull { it.key == component.optString("type") }
            ?: if (component.optString("type") == "flow") Brush else All
    }
}

enum class MaskMode(val key: String, val title: String) { Add("additive", "Add"), Subtract("subtractive", "Subtract"), Intersect("intersect", "Intersect") }

/** Edits of a grade's `masks` list. Each returns a new grade; nothing is changed in place. */
object RapidMasks {
    const val MAX = 32
    fun list(grade: RapidRawGrade): List<JSONObject> = (grade.value("masks") as JSONArray).let { a -> List(a.length()) { a.getJSONObject(it) } }
    fun components(mask: JSONObject): List<JSONObject> = mask.getJSONArray("subMasks").let { a -> List(a.length()) { a.getJSONObject(it) } }
    private fun save(grade: RapidRawGrade, masks: List<JSONObject>) = grade.withValue("masks", JSONArray(masks))

    /** Position of a mask among the drawn ones, as the engine counts them; null when it is not drawn. */
    fun layer(grade: RapidRawGrade, id: String): Int? =
        list(grade).filter { it.optBoolean("visible", true) && it.getJSONArray("subMasks").length() > 0 }
            .indexOfFirst { it.optString("id") == id }.takeIf { it >= 0 }

    fun newComponent(shape: MaskShape, width: Int, height: Int, mode: MaskMode = MaskMode.Add): JSONObject {
        val short = minOf(width, height).toDouble()
        val parameters = JSONObject()
        when (shape) {
            MaskShape.Linear -> parameters.put("startX", width * .25).put("startY", height * .4).put("endX", width * .75).put("endY", height * .4).put("range", short * .15)
            MaskShape.Radial -> parameters.put("centerX", width / 2.0).put("centerY", height / 2.0).put("radiusX", short * .35).put("radiusY", short * .35).put("rotation", 0).put("feather", .5)
            MaskShape.Rectangle -> parameters.put("centerX", width / 2.0).put("centerY", height / 2.0).put("width", width * .4).put("height", height * .4).put("rotation", 0).put("feather", .15).put("roundness", 0)
            MaskShape.Pen -> parameters.put("points", JSONArray()).put("closed", false).put("feather", .05)
            MaskShape.Brush -> parameters.put("lines", JSONArray())
            // Nothing is selected until the user picks a reference.
            MaskShape.Color, MaskShape.Luminance -> parameters.put("targetX", -1).put("targetY", -1).put("tolerance", 20).put("grow", 0).put("feather", 10)
            MaskShape.All -> Unit
        }
        return JSONObject().put("id", UUID.randomUUID().toString()).put("type", shape.key).put("visible", true).put("invert", false)
            .put("opacity", 100).put("mode", mode.key).put("parameters", parameters)
    }

    fun add(grade: RapidRawGrade, shape: MaskShape, width: Int, height: Int): Pair<RapidRawGrade, String> {
        val masks = list(grade)
        require(masks.size < MAX) { "A grade can hold $MAX masks" }
        val names = masks.map { it.optString("name") }.toSet()
        val name = (1..MAX + 1).map { "${shape.title} $it" }.first { it !in names }
        val id = UUID.randomUUID().toString()
        val mask = JSONObject().put("id", id).put("name", name).put("visible", true).put("invert", false).put("opacity", 100)
            .put("adjustments", neutral()).put("subMasks", JSONArray().put(newComponent(shape, width, height)))
        return save(grade, masks + mask) to id
    }
    fun neutral(): JSONObject = JSONObject(RapidDefaults.schema.defaults().encode()).getJSONObject("parameters").apply { remove("masks") }

    fun update(grade: RapidRawGrade, id: String, change: JSONObject.() -> Unit) =
        save(grade, list(grade).map { if (it.optString("id") == id) it.apply(change) else it })
    fun remove(grade: RapidRawGrade, id: String) = save(grade, list(grade).filterNot { it.optString("id") == id })
    fun duplicate(grade: RapidRawGrade, id: String): Pair<RapidRawGrade, String> {
        val masks = list(grade); val at = masks.indexOfFirst { it.optString("id") == id }
        require(at >= 0 && masks.size < MAX)
        val copy = JSONObject(masks[at].toString()); val newId = UUID.randomUUID().toString()
        copy.put("id", newId).put("name", "${masks[at].optString("name")} copy")
        components(copy).forEach { it.put("id", UUID.randomUUID().toString()) }
        return save(grade, masks.take(at + 1) + copy + masks.drop(at + 1)) to newId
    }
    fun addComponent(grade: RapidRawGrade, id: String, component: JSONObject) = update(grade, id) { getJSONArray("subMasks").put(component) }
    fun updateComponent(grade: RapidRawGrade, id: String, component: String, change: JSONObject.() -> Unit) =
        update(grade, id) { components(this).filter { it.optString("id") == component }.forEach { it.change() } }
    /** The last component stays: a mask without one selects nothing. */
    fun removeComponent(grade: RapidRawGrade, id: String, component: String) = update(grade, id) {
        val left = components(this).filterNot { it.optString("id") == component }
        if (left.isNotEmpty()) put("subMasks", JSONArray(left))
    }

    /** Clockwise (screen) turn of `(x, y)` around the origin, in degrees. */
    fun turn(x: Double, y: Double, degrees: Double): Pair<Double, Double> {
        val r = Math.toRadians(degrees); val c = Math.cos(r); val s = Math.sin(r)
        return x * c - y * s to x * s + y * c
    }
    /** Rounds a pen outline: handles along the neighbours' direction (Catmull-Rom), or straight corners. */
    fun smooth(points: JSONArray, on: Boolean) {
        val n = points.length()
        repeat(n) { i ->
            val p = points.getJSONObject(i)
            val a = points.getJSONObject((i + n - 1) % n); val b = points.getJSONObject((i + 1) % n)
            val x = if (on && n > 2) (b.getDouble("x") - a.getDouble("x")) / 6 else 0.0
            val y = if (on && n > 2) (b.getDouble("y") - a.getDouble("y")) / 6 else 0.0
            p.put("outX", x).put("outY", y).put("inX", -x).put("inY", -y)
        }
    }
}
