package com.matthew.crs.rapidraw

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EditPresetsTest {
    private val defaults = RapidDefaults.schema.defaults()
    private fun preset(grade: RapidRawGrade, vararg parts: PresetPart) = EditPreset("Test", parts.toSet(), RapidGradeSnapshot(grade.encode()))

    @Test fun onlyIncludedPartsChange() {
        val from = defaults.withValue("exposure", 1.0).withValue("saturation", 30).withValue("tint", 9).withValue("rotation", 5).withOutput(RapidOutput.Aces2)
        val target = defaults.withValue("exposure", -2.0).withValue("contrast", 20).withValue("saturation", -10).withValue("rotation", 2)
        val result = preset(from, PresetPart.Light).applyTo(target)
        assertEquals(1.0, result.number("exposure"), 0.0)
        assertEquals(0.0, result.number("contrast"), 0.0)
        assertEquals(-10.0, result.number("saturation"), 0.0)
        assertEquals(0.0, result.number("tint"), 0.0)
        assertEquals(2.0, result.number("rotation"), 0.0)
        assertEquals(target.output, result.output)
        assertEquals(RapidOutput.Aces2, preset(from, PresetPart.Look).applyTo(target).output)
    }
    @Test fun switchesFollowTheirPart() {
        val from = defaults.withActive("grain", false); val target = defaults.withActive("basic", false).withActive("vignette", false)
        val result = preset(from, PresetPart.Effects).applyTo(target)
        assertFalse(result.active("grain")); assertTrue(result.active("vignette")); assertFalse(result.active("basic"))
    }
    @Test fun allPartsGiveTheWholeGrade() {
        val from = defaults.withValue("exposure", 1.0).withValue("hue", 12).withValue("grainAmount", 40).withValue("lutIntensity", 50)
            .withLutInput(LutInput.LogC3).withOutput(RapidOutput.Aces2).withCurve(CurveChannel.Red, listOf(RapidPoint(0.0, 0.0), RapidPoint(255.0, 200.0)))
        val result = preset(from, *PresetPart.entries.toTypedArray()).applyTo(defaults.withValue("clarity", 10))
        for (key in RapidDefaults.schema.keys) assertEquals(key, settingText(from.value(key)), settingText(result.value(key)))
        assertEquals(LutInput.LogC3, result.lutInput); assertEquals(RapidOutput.Aces2, result.output)
    }
    @Test fun partsDoNotShareSettings() {
        val keys = PresetPart.entries.flatMap { it.keys }
        assertEquals(keys.size, keys.toSet().size)
    }
    @Test fun suggestionLeavesOutWhatFitsOnePicture() {
        val grade = defaults.withValue("exposure", 1.0).withValue("tint", 9).withValue("rotation", 5).withValue("clarity", 0.0)
        assertEquals(setOf(PresetPart.Look, PresetPart.Light), PresetPart.suggested(grade))
    }
    @Test fun presetSurvivesSaving() {
        val preset = preset(defaults.withValue("exposure", 1.0), PresetPart.Light, PresetPart.Lut)
        assertEquals(preset, EditPreset.decode(JSONObject(preset.encode().toString())))
    }
}
