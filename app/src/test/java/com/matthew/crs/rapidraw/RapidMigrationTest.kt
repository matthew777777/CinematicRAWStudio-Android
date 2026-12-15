package com.matthew.crs.rapidraw
import com.matthew.crs.project.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RapidMigrationTest {
    @Test fun rapidRaw1GradeKeepsSavedValuesWhenUpgradedTo17() {
        val grade = RapidDefaults.schema.defaults(RapidOutput.Aces2)
            .withValue("exposure", 1.2)
            .withValue("lensBlurMaxDepth", 100)
        val legacy = JSONObject(grade.encode())
            .put("version", 1)
            .put("sourceCommit", "f1d71a69eef813432db214f77969f567c41ff1d7")
        val parameters = legacy.getJSONObject("parameters")
        parameters.keys().asSequence().filter {
            it.startsWith("aiUpscale") || it.startsWith("motionBlur")
        }.toList().forEach { parameters.remove(it) }

        val migrated = RapidDefaults.schema.decode(legacy.toString())
        assertEquals(RapidOutput.Aces2, migrated.output)
        assertEquals(1.2, migrated.number("exposure"), 0.0)
        assertEquals(100.0, migrated.number("lensBlurMaxDepth"), 0.0)
        assertEquals(0.0, migrated.number("motionBlurAmount"), 0.0)
        assertEquals(RapidSchema.VERSION, JSONObject(migrated.encode()).getInt("version"))
    }
    @Test fun version2GradeGetsNeutralValuesForNewSettings() {
        val old = JSONObject(RapidDefaults.schema.defaults().withValue("contrast", 12).encode())
            .put("version", 2).put("sourceCommit", "00379017cb14f3fc398e69fa14b33b60af07c588")
        old.remove("lutInput")
        for (key in listOf("motionBlurFootage", "motionBlurShutter", "pixelateAmount", "shakeReductionEnabled", "video")) old.getJSONObject("parameters").remove(key)
        val grade = RapidDefaults.schema.decode(old.toString())
        assertEquals(12.0, grade.number("contrast"), 0.0)
        assertEquals(0.0, grade.number("pixelateAmount"), 0.0)
        assertEquals(LutInput.VLog, grade.lutInput)
    }
    @Test fun lutInputSurvivesSavingAndEdits() {
        val grade = RapidDefaults.schema.defaults().withLutInput(LutInput.LogC3).withValue("exposure", 1.0).withOutput(RapidOutput.Aces2)
        assertEquals(LutInput.LogC3, RapidDefaults.schema.decode(grade.encode()).lutInput)
    }
    @Test fun editsNeverMutateTheOriginalGrade() {
        val base = RapidDefaults.schema.defaults().withValue("exposure", 1.0)
        val encodedBefore = base.encode()
        val edited = base.withValue("exposure", 2.0)
            .withPath("colorGrading.shadows.hue", 123)
            .withWheel(WheelRange.Shadows, RapidWheel(210.0, 35.0, -10.0))
            .withCurve(CurveChannel.Red, listOf(RapidPoint(0.0, 0.0), RapidPoint(128.0, 200.0), RapidPoint(255.0, 255.0)))
        assertEquals(2.0, edited.number("exposure"), 0.0)
        assertEquals(210.0, (edited.at("colorGrading.shadows") as JSONObject).getDouble("hue"), 0.0)
        // The source grade is unchanged, including nested objects on edited paths.
        assertEquals(encodedBefore, base.encode())
        assertEquals(1.0, base.number("exposure"), 0.0)
        assertEquals(0.0, (base.at("colorGrading.shadows") as JSONObject).getDouble("hue"), 0.0)
        assertEquals(0.0, (base.at("colorGrading.shadows") as JSONObject).getDouble("saturation"), 0.0)
        // Mutating a returned parameters tree must not leak into the grade.
        base.parameters().put("exposure", 9.0)
        assertEquals(1.0, base.number("exposure"), 0.0)
    }
    private fun source() = SourceAsset(uri="content://fixture/take",name="take.craw",kind=AssetKind.CRAW,
        durationUs=10_000_000,width=1920,height=1080,frames=300,fps=30.0,hasAudio=true)
    @Test fun everyOutputAndAllParametersSurviveProjectPersistence() {
        for(output in RapidOutput.entries) {
            val grade=RapidGradeSnapshot(RapidDefaults.schema.defaults(output).withValue("exposure",1.2)
                .withWheel(WheelRange.Shadows,RapidWheel(210.0,35.0,-10.0)).encode())
            val project=SequenceProject().append(source(),grade=grade)
            val reopened=ProjectStore.decode(ProjectStore.encode(project))
            assertEquals(project,reopened)
            assertEquals(grade,reopened.clips.first().grade)
        }
    }
    @Test fun timelineCutMoveAndTrimPreserveRapidGradeAndLinkedAudio() {
        val grade=RapidGradeSnapshot(RapidDefaults.schema.defaults().withValue("contrast",30).encode())
        val initial=SequenceProject().append(source(),grade=grade)
        val picture=initial.clips.first()
        val split=initial.split(picture.id,5_000_000)
        val right=split.clips.first { it.startUs==5_000_000L && split.track(it.trackId).kind==TrackKind.VIDEO }
        val moved=split.move(right.id,6_000_000)
        val trimmed=moved.trim(right.id,5_000_000,9_000_000)
        val restored=ProjectStore.decode(ProjectStore.encode(trimmed))
        assertEquals(grade,restored.clip(right.id).grade)
        assertEquals(2,restored.linked(right.id).size)
        val scheduled=SequenceSchedule(restored).videoAt(6_000_000)!!
        assertEquals(150,scheduled.sourceFrame)
        assertEquals(grade,scheduled.clip.grade)
    }
    @Test fun legacyGradesArePreservedAsDataUntilExplicitReset() {
        val old=JSONObject(ProjectStore.encode(SequenceProject().append(source()))).put("version",1)
        val clips=old.getJSONArray("clips")
        repeat(clips.length()) { i -> clips.getJSONObject(i).remove("grade"); clips.getJSONObject(i).put("receipt",JSONObject().put("exposure",70)) }
        val migrated=ProjectStore.decode(old.toString())
        assertEquals(2,migrated.version)
        assertEquals(70,JSONObject(migrated.clips.first().legacyGrade!!).getInt("exposure"))
        assertEquals(migrated,ProjectStore.decode(ProjectStore.encode(migrated)))
        val reset=migrated.copy(clips=migrated.clips.map { it.copy(grade=RapidGradeSnapshot(),legacyGrade=null) })
        assertTrue(ProjectStore.decode(ProjectStore.encode(reset)).clips.all { it.legacyGrade==null })
    }
    @Test fun parametricCurvesMatchExecutedUpstreamFloatBits() {
        val fixtures=JSONObject(javaClass.getResourceAsStream("/rapidraw-parametric-curves.json")!!.bufferedReader().readText()).getJSONArray("cases")
        repeat(fixtures.length()) { index ->
            val fixture=fixtures.getJSONObject(index)
            val actual=buildParametricPoints(fixture.getJSONObject("settings"))
            val expected=fixture.getJSONArray("float32_bits")
            actual.forEachIndexed { i,p ->
                assertEquals(expected.getJSONArray(i).getLong(0),p.x.toFloat().toRawBits().toLong() and 0xffffffffL)
                assertEquals(expected.getJSONArray(i).getLong(1),p.y.toFloat().toRawBits().toLong() and 0xffffffffL)
            }
        }
    }
}
