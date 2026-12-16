package com.matthew.crs.rapidraw

import org.junit.Assert.*
import org.junit.Test

class FrameGeometryTest {
    private val g = FrameGeometry(4000, 3000)
    private fun assertPoint(expected: Pair<Double, Double>, actual: DoubleArray, what: String, tolerance: Double = 1e-9) {
        assertEquals("$what s", expected.first, actual[0], tolerance); assertEquals("$what t", expected.second, actual[1], tolerance)
    }
    private fun affine(geometry: FrameGeometry, u: Double, v: Double) = geometry.toSource().let { m ->
        doubleArrayOf(m[0] * u + m[1] * v + m[2], m[3] * u + m[4] * v + m[5])
    }

    @Test fun identityMapsCornersToCorners() {
        assertTrue(g.isIdentity)
        assertPoint(0.0 to 0.0, g.map(0.0, 0.0), "top left"); assertPoint(1.0 to 1.0, g.map(1.0, 1.0), "bottom right")
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f), g.toSource(), 1e-6f)
    }

    @Test fun quarterTurnsAndFlips() {
        // One turn clockwise: the turned picture's top left was the source's bottom left.
        val turned = g.copy(steps = 1)
        assertEquals(3000, turned.turnedWidth); assertEquals(4000, turned.turnedHeight)
        assertPoint(0.0 to 1.0, turned.map(0.0, 0.0), "turn 1 top left")
        assertPoint(1.0 to 0.0, g.copy(steps = 3).map(0.0, 0.0), "turn 3 top left")
        assertPoint(1.0 to 1.0, g.copy(steps = 2).map(0.0, 0.0), "turn 2 top left")
        assertPoint(1.0 to 0.0, g.copy(flipH = true).map(0.0, 0.0), "mirror")
        assertPoint(0.0 to 1.0, g.copy(flipV = true).map(0.0, 0.0), "flip")
    }

    @Test fun cropSelectsTheRectangle() {
        val c = g.copy(crop = FrameGeometry.Crop(1000.0, 500.0, 2000.0, 1000.0))
        assertPoint(0.25 to 1.0 / 6, c.map(0.0, 0.0), "crop top left")
        assertPoint(0.75 to 0.5, c.map(1.0, 1.0), "crop bottom right")
        assertEquals(2000.0, c.outputWidth, 0.0)
    }

    @Test fun affineAgreesWithThePointMap() {
        val c = g.copy(steps = 1, flipH = true, rotation = 7.5, crop = FrameGeometry.Crop(300.0, 400.0, 1800.0, 2400.0))
        for ((u, v) in listOf(0.3 to 0.9, 1.0 to 0.0, 0.5 to 0.5)) assertPoint(c.map(u, v).let { it[0] to it[1] }, affine(c, u, v), "($u,$v)", 1e-6)  // float matrix
    }

    @Test fun straightenedCropHasNoBlackCorners() {
        for (degrees in listOf(-12.0, 3.0, 30.0)) for ((_, shape) in FrameGeometry.SHAPES) {
            val tilted = g.copy(rotation = degrees)
            val best = tilted.largest(tilted.shape(shape))
            assertTrue("covers at $degrees° / $shape", tilted.covers(best))
            // 1 % bigger would show a corner of black.
            val bigger = FrameGeometry.Crop(best.x - best.width * 0.005, best.y - best.height * 0.005, best.width * 1.01, best.height * 1.01)
            assertFalse("largest at $degrees° / $shape", tilted.covers(bigger))
            assertEquals(tilted.shape(shape), best.width / best.height, 1e-9)
        }
    }

    @Test fun framedCropStaysInsideWhenMovedTooFar() {
        val wide = g.copy(rotation = 5.0)
        val crop = wide.framed(0.5, 0.0, 0.0, 2.39)
        assertTrue(wide.covers(crop))
        assertEquals(2.39, crop.width / crop.height, 1e-9)
        assertTrue("moved towards the corner", crop.x < 1000)
        assertEquals(0.5, wide.copy(crop = crop).scale, 1e-6)
    }

    @Test fun roundTripsThroughTheGrade() {
        val framed = g.copy(steps = 3, flipV = true, rotation = -2.5, aspect = 2.39, crop = FrameGeometry.Crop(10.0, 20.0, 2390.0, 1000.0))
        val grade = RapidDefaults.schema.decode(RapidDefaults.schema.defaults().withGeometry(framed).encode())
        assertEquals(framed, FrameGeometry.of(grade, 4000, 3000))
        assertTrue(FrameGeometry.of(RapidDefaults.schema.defaults(), 4000, 3000).isIdentity)
    }
}
