// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import org.json.JSONArray
import org.json.JSONObject

enum class RapidSection(val title: String, val key: String) { Basic("Basic","basic"), Curves("Curves","curves"), Color("Color","color"), Details("Details","details"), Effects("Effects","effects"), Luts("LUT","luts"), Masks("Masks","masks"), Crop("Crop","crop") }
enum class RapidOutput(val title: String) { Upstream("RapidRAW"), FilamentAgX("AgX · Filament"), Aces2("ACES 2.0") }
/** Encoding a scene-referred LUT expects; order matches set_crs_lut_input. */
enum class LutInput(val title: String) { VLog("V-Log"), SLog3("S-Log3 / S-Gamut3.Cine"), LogC3("LogC3 / AWG3") }
enum class CurveChannel(val key: String) { Luma("luma"), Red("red"), Green("green"), Blue("blue") }
enum class WheelRange(val key: String) { Shadows("shadows"), Midtones("midtones"), Highlights("highlights"), Global("global") }
data class RapidPoint(val x: Double, val y: Double)
data class RapidWheel(val hue: Double = 0.0, val saturation: Double = 0.0, val luminance: Double = 0.0)
data class ParameterRange(val min: Double, val max: Double, val step: Double)
internal fun copyJson(value: Any): Any = when(value) { is JSONObject -> JSONObject(value.toString()); is JSONArray -> JSONArray(value.toString()); else -> value }

/** Shallow copy sharing nested values (Android org.json has no copy constructor). */
internal fun shallowCopyJson(value: JSONObject): JSONObject {
    val copy = JSONObject()
    for (key in value.keys()) copy.put(key, value.get(key))
    return copy
}

class RapidSchema(defaultsJson: String, schemaJson: String) {
    private val defaults = JSONObject(defaultsJson)
    private val schema = JSONObject(schemaJson)
    init { require(schema.getString("sourceCommit") == SOURCE_COMMIT && schema.getString("engine") == "rapidraw" && schema.getInt("version") == VERSION) }
    val keys: List<String> get() = defaults.keys().asSequence().toList()
    fun defaultValue(key: String): Any = copyJson(defaults.get(key))
    fun range(key: String): ParameterRange? = schema.getJSONObject("ranges").optJSONObject(key)?.let { ParameterRange(it.getDouble("min"),it.getDouble("max"),it.getDouble("step")) }
    fun sectionKeys(section: RapidSection): List<String> = when(section) {
        RapidSection.Masks -> listOf("masks")
        RapidSection.Crop -> listOf("crop", "rotation", "orientationSteps", "flipHorizontal", "flipVertical", "aspectRatio")
        RapidSection.Luts -> keys.filter { it.startsWith("lut") }
        else -> schema.getJSONObject("sections").getJSONArray(section.key).let { a -> (0 until a.length()).map(a::getString) }.filterNot { it.startsWith("lut") }
    }
    fun defaults(output: RapidOutput = RapidOutput.FilamentAgX) = create(JSONObject(defaults.toString()),output,LutInput.VLog)
    internal fun create(values: JSONObject, output: RapidOutput, lutInput: LutInput): RapidRawGrade {
        require(values.keys().asSequence().toSet() == keys.toSet()) { "Parameter set differs from pinned RapidRAW schema" }
        fun finite(value: Any) { when(value) {
            is Number -> require(value.toDouble().isFinite()) { "Non-finite parameter" }
            is JSONObject -> value.keys().forEach { finite(value.get(it)) }
            is JSONArray -> repeat(value.length()) { finite(value.get(it)) }
        } }
        finite(values)
        keys.forEach { key ->
            val default = defaults.get(key); val actual = values.get(key)
            require(default === JSONObject.NULL || when(default) {
                is Number -> actual is Number
                is Boolean -> actual is Boolean
                is String -> actual is String
                is JSONObject -> actual is JSONObject
                is JSONArray -> actual is JSONArray
                else -> true
            }) { "Invalid type for $key" }
            range(key)?.let { require((actual as Number).toDouble() in it.min..it.max) { "$key out of range" } }
        }
        require(values.getString("toneMapper") in listOf("basic","agx"))
        require(values.getString("curveMode") in listOf("point","parametric"))
        require(values.getString("aiDenoiseMethod") in listOf("ai","bm3d"))
        for (field in listOf("curves","pointCurves")) for(channel in CurveChannel.entries) {
            val points = values.getJSONObject(field).getJSONArray(channel.key)
            require(points.length() in 2..16)
            var last = -1.0
            repeat(points.length()) { index ->
                val p = points.getJSONObject(index); val x = p.getDouble("x"); val y = p.getDouble("y")
                require(x in 0.0..255.0 && x > last && y in 0.0..255.0) { "Invalid curve points" }; last = x
            }
        }
        for(channel in CurveChannel.entries) {
            val p=values.getJSONObject("parametricCurve").getJSONObject(channel.key)
            val a=p.getDouble("split1");val b=p.getDouble("split2");val c=p.getDouble("split3")
            require(a>=10 && b-a>=10 && c-b>=10 && c<=90) {"Invalid curve region splits"}
        }
        for (range in WheelRange.entries) {
            val wheel = values.getJSONObject("colorGrading").getJSONObject(range.key)
            require(wheel.getDouble("hue") in 0.0..360.0 && wheel.getDouble("saturation") in 0.0..100.0 && wheel.getDouble("luminance") in -100.0..100.0)
        }
        return RapidRawGrade(this, values,output,lutInput)
    }
    /** A mask's own adjustments as a grade, so masks use the same controls. Missing keys are neutral. */
    fun local(adjustments: JSONObject): RapidRawGrade {
        val values = JSONObject(adjustments.toString())
        keys.forEach { if (!values.has(it)) values.put(it, defaultValue(it)) }
        values.keys().asSequence().toList().forEach { if (!defaults.has(it)) values.remove(it) }
        return create(values.put("masks", JSONArray()), RapidOutput.FilamentAgX, LutInput.VLog)
    }
    fun decode(serialized: String): RapidRawGrade {
        val o = JSONObject(serialized)
        require(o.getString("engine") == "rapidraw") { "Unsupported grade engine" }
        val version = o.getInt("version")
        val commit = o.getString("sourceCommit")
        val parameters = o.getJSONObject("parameters")
        when {
            version == VERSION && commit == SOURCE_COMMIT -> Unit
            // Newer RapidRAW releases only add parameters; a missing one means it was off.
            (version == 1 && commit == COMMIT_1_6) || (version == 2 && commit == COMMIT_1_7_0) ->
                (addedIn17 + addedIn173).forEach { key ->
                    if (!parameters.has(key)) parameters.put(key, defaultValue(key))
                }
            else -> throw IllegalArgumentException("Unsupported grade source version")
        }
        return create(parameters, RapidOutput.valueOf(o.getString("output")),
            LutInput.entries.firstOrNull { it.name == o.optString("lutInput") } ?: LutInput.VLog)
    }
    companion object {
        const val VERSION = 3
        const val SOURCE_COMMIT = "b47d0f1746b083425a65eb2b234e0bdf65356bd5" // 1.7.3
        private const val COMMIT_1_7_0 = "00379017cb14f3fc398e69fa14b33b60af07c588"
        private const val COMMIT_1_6 = "f1d71a69eef813432db214f77969f567c41ff1d7"
        private val addedIn17 = listOf(
            "aiUpscaleDetail", "aiUpscaleEnabled", "motionBlurAmount", "motionBlurAngle",
            "motionBlurDepth", "motionBlurDepthEnabled", "motionBlurDepthMap",
            "motionBlurHighlights", "motionBlurLayer", "motionBlurType",
        )
        private val addedIn173 = listOf("motionBlurFootage", "motionBlurShutter", "pixelateAmount", "shakeReductionEnabled", "video")
    }
}
class RapidRawGrade internal constructor(private val schema: RapidSchema, private val root: JSONObject, val output: RapidOutput, val lutInput: LutInput) {
    // The tree is built once by the schema; edits copy-on-write along the
    // changed path only, instead of re-parsing/re-serializing the whole
    // grade (brush masks included) on every slider tick. Nested objects
    // are never mutated after construction; accessors deep-copy on the
    // way out. Serialized text is likewise produced at most once.
    private val json: String by lazy { root.toString() }
    fun value(key: String): Any = copyJson(root.get(key))
    fun parameters() = JSONObject(json)
    fun number(key: String) = (value(key) as Number).toDouble()
    fun at(path: String): Any { var node: Any = root; for(key in path.split('.')) node = (node as JSONObject).get(key); return copyJson(node) }
    private fun copiedRoot(): JSONObject = shallowCopyJson(root)
    fun withValue(key: String,value: Any) = schema.create(copiedRoot().put(key,copyJson(value)),output,lutInput)
    fun withPath(path: String,value: Any): RapidRawGrade {
        val copy = copiedRoot(); val keys = path.split('.'); var node = copy
        for(key in keys.dropLast(1)) {
            val child = shallowCopyJson(node.getJSONObject(key))
            node.put(key,child); node = child
        }
        node.put(keys.last(),copyJson(value)); return schema.create(copy,output,lutInput)
    }
    fun active(tool: String) = (root.get("activeTools") as JSONObject).optBoolean(tool,true)
    fun withActive(tool: String,enabled: Boolean) = withPath("activeTools.$tool",enabled)
    fun withOutput(output: RapidOutput) = schema.create(shallowCopyJson(root),output,lutInput)
    fun withLutInput(input: LutInput) = schema.create(shallowCopyJson(root),output,input)
    fun withWheel(range: WheelRange,wheel: RapidWheel) = withPath("colorGrading.${range.key}",JSONObject().put("hue",wheel.hue).put("saturation",wheel.saturation).put("luminance",wheel.luminance))
    fun withCurve(channel: CurveChannel, points: List<RapidPoint>): RapidRawGrade {
        val data = JSONArray(points.map { JSONObject().put("x",it.x).put("y",it.y) })
        return withPath("pointCurves.${channel.key}",data).withCurveMode("point")
    }
    fun withCurveMode(mode: String) = withValue("curveMode",mode).resolveCurves()
    fun withParametric(channel: CurveChannel,key: String,value: Double) = withPath("parametricCurve.${channel.key}.$key",value).resolveCurves()
    private fun resolveCurves(): RapidRawGrade {
        val copy = shallowCopyJson(root)
        val curves = if(copy.getString("curveMode") == "point") copy.getJSONObject("pointCurves") else JSONObject().apply {
            CurveChannel.entries.forEach { channel -> put(channel.key,JSONArray(buildParametricPoints(copy.getJSONObject("parametricCurve").getJSONObject(channel.key)).map { JSONObject().put("x",it.x).put("y",it.y) })) }
        }
        copy.put("curves",curves); return schema.create(copy,output,lutInput)
    }
    fun reset(section: RapidSection): RapidRawGrade { var next = this; schema.sectionKeys(section).forEach { next = next.withValue(it,schema.defaultValue(it)) }; return next.resolveCurves() }
    // Serializing the whole parameter JSON (brush masks included) is kept
    // to one result per grade: playback asks for it every frame.
    private val encoded by lazy { JSONObject().put("engine","rapidraw").put("version",RapidSchema.VERSION).put("sourceCommit",RapidSchema.SOURCE_COMMIT).put("output",output.name).put("lutInput",lutInput.name).put("parameters",root).toString() }
    fun encode(): String = encoded
}
data class RapidGradeSnapshot(val encoded: String = RapidDefaults.schema.defaults().encode()) {
    // Decoded once: decoding re-parses and re-validates the full grade.
    private val decoded: RapidRawGrade = RapidDefaults.schema.decode(encoded)
    fun grade(): RapidRawGrade = decoded
}
