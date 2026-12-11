package com.matthew.crs.rapidraw
import androidx.compose.ui.geometry.Size
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RapidMasksTest {
    private val empty = RapidDefaults.schema.defaults()
    @Test fun everyShapeSurvivesSaving() {
        val grade = MaskShape.entries.fold(empty) { g, shape -> RapidMasks.add(g, shape, 4000, 3000).first }
        val saved = RapidMasks.list(RapidDefaults.schema.decode(grade.encode()))
        assertEquals(MaskShape.entries.map { it.key }, saved.map { RapidMasks.components(it).first().getString("type") })
        assertEquals(MaskShape.entries.size, saved.map { it.getString("id") }.toSet().size)
    }
    @Test fun hiddenMasksDoNotCountAsLayers() {
        val (one, a) = RapidMasks.add(empty, MaskShape.Radial, 100, 100)
        val (two, b) = RapidMasks.add(one, MaskShape.Brush, 100, 100)
        assertEquals(1, RapidMasks.layer(two, b))
        val hidden = RapidMasks.update(two, a) { put("visible", false) }
        assertEquals(0, RapidMasks.layer(hidden, b))
        assertNull(RapidMasks.layer(hidden, a))
    }
    @Test fun duplicateIsIndependentAndLastShapeStays() {
        val (grade, id) = RapidMasks.add(empty, MaskShape.Linear, 100, 100)
        val (both, copy) = RapidMasks.duplicate(grade, id)
        val part = RapidMasks.components(RapidMasks.list(both)[1]).single().getString("id")
        assertNotEquals(RapidMasks.components(RapidMasks.list(both)[0]).single().getString("id"), part)
        assertEquals(1, RapidMasks.components(RapidMasks.list(RapidMasks.removeComponent(both, copy, part))[1]).size)
    }
    @Test fun maskGradeFromAnOlderReleaseOpensAndDropsNothing() {
        val (grade, id) = RapidMasks.add(empty, MaskShape.All, 100, 100)
        val old = RapidMasks.update(grade, id) { getJSONObject("adjustments").put("exposure", .5).remove("pixelateAmount") }
        val local = RapidDefaults.schema.local(RapidMasks.list(old)[0].getJSONObject("adjustments"))
        assertEquals(.5, local.number("exposure"), 0.0); assertEquals(0.0, local.number("pixelateAmount"), 0.0)
    }
    @Test fun smoothHandlesAreRelativeAndSymmetric() {
        val points = JSONArray(listOf(0 to 0, 60 to 0, 60 to 60, 0 to 60).map { JSONObject().put("x", it.first).put("y", it.second) })
        RapidMasks.smooth(points, true)
        val p = points.getJSONObject(1)
        assertEquals(10.0, p.getDouble("outX"), 1e-9); assertEquals(10.0, p.getDouble("outY"), 1e-9); assertEquals(-10.0, p.getDouble("inX"), 1e-9)
        RapidMasks.smooth(points, false); assertEquals(0.0, points.getJSONObject(1).getDouble("outX"), 0.0)
    }
    @Test fun pictureIsFoundInsideALetterboxedProjectFrame() {
        val r = fittedPicture(Size(1000f, 1000f), Size(1920f, 1080f), Size(4000f, 3000f))
        assertEquals(562.5f, r.height, .01f); assertEquals(750f, r.width, .01f); assertEquals(125f, r.left, .01f)
    }
    @Test fun curveDrawingPassesThroughItsPoints() {
        val points = listOf(RapidPoint(0.0, 0.0), RapidPoint(64.0, 40.0), RapidPoint(180.0, 210.0), RapidPoint(255.0, 255.0))
        points.forEach { assertEquals(it.y, curveAt(points, it.x), 1e-9) }
        assertEquals(100.0, curveAt(listOf(RapidPoint(0.0, 0.0), RapidPoint(255.0, 255.0)), 100.0), 1e-9)
    }
}
