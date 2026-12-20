// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/** Limits the schema leaves out because upstream computes them in its UI code. */
private val extraRanges = mapOf(
    "saturation" to ParameterRange(-100.0, 100.0, 1.0), "vibrance" to ParameterRange(-100.0, 100.0, 1.0),
    "temperature" to ParameterRange(-100.0, 100.0, 1.0), "tint" to ParameterRange(-100.0, 100.0, 1.0),
    "hue" to ParameterRange(-180.0, 180.0, 1.0), "lumaNoiseReduction" to ParameterRange(0.0, 100.0, 1.0),
    "colorNoiseReduction" to ParameterRange(0.0, 100.0, 1.0), "lutIntensity" to ParameterRange(0.0, 100.0, 1.0),
    "vignetteCenterX" to ParameterRange(0.0, 1.0, .01), "vignetteCenterY" to ParameterRange(0.0, 1.0, .01),
    "centréX" to ParameterRange(0.0, 1.0, .01), "centréY" to ParameterRange(0.0, 1.0, .01),
    "monochromeFilterHue" to ParameterRange(0.0, 360.0, 1.0), "monochromeFilterStrength" to ParameterRange(0.0, 100.0, 1.0))
internal val signed = ParameterRange(-100.0, 100.0, 1.0)
internal val percent = ParameterRange(0.0, 100.0, 1.0)
internal val degrees = ParameterRange(0.0, 360.0, 1.0)
internal fun controlRange(key: String) = RapidDefaults.schema.range(key) ?: extraRanges[key] ?: signed

/** A foldable group; [tool] is the engine's on/off switch for it, [local] marks what masks can change. */
private class Group(val title: String, val tool: String?, val local: Boolean, vararg val keys: String)
private val groups = mapOf(
    RapidSection.Basic to listOf(
        Group("Light", "basic", true, "exposure", "brightness", "contrast", "highlights", "shadows", "whites", "blacks")),
    RapidSection.Color to listOf(
        Group("White Balance", "whiteBalance", true, "whiteBalance", "temperature", "tint"),
        Group("Saturation", "colorPresence", true, "vibrance", "saturation"),
        Group("Hue Shift", "hue", true, "hue"),
        Group("Color Mixer", "colorMixer", true, "hsl"),
        Group("Color Wheels", "colorGrading", true, "colorGrading"),
        Group("Calibration", "colorCalibration", false, "colorCalibration"),
        Group("Black & white", null, false, "monochromeEnabled", "monochromeFilm", "monochromeFilterHue", "monochromeFilterStrength", "monochromeMix", "monochromeToning")),
    RapidSection.Details to listOf(
        Group("Presence", "presence", true, "clarity", "dehaze", "structure"),
        Group("Center Focus", "presence", false, "centré", "centréX", "centréY"),
        Group("Sharpening", "sharpening", true, "sharpness", "sharpnessThreshold"),
        Group("Noise Reduction", "noiseReduction", true, "lumaNoiseReduction", "colorNoiseReduction"),
        Group("Color Fringes", "chromaticAberration", false, "chromaticAberrationRedCyan", "chromaticAberrationBlueYellow")),
    RapidSection.Effects to listOf(
        Group("Glow & halation", "creative", true, "glowAmount", "halationAmount", "flareAmount"),
        Group("Grain", "grain", false, "grainAmount", "grainSize", "grainRoughness"),
        Group("Vignette", "vignette", false, "vignetteAmount", "vignetteMidpoint", "vignetteRoundness", "vignetteFeather", "vignetteCenterX", "vignetteCenterY"),
        Group("Pixelate", "pixelate", true, "pixelateAmount")))

private val labels = mapOf(
    "centré" to "Center Contrast", "centréX" to "Center X", "centréY" to "Center Y", "sharpnessThreshold" to "Edge Threshold",
    "lumaNoiseReduction" to "Brightness Noise", "colorNoiseReduction" to "Color Noise",
    "chromaticAberrationRedCyan" to "Red / Cyan", "chromaticAberrationBlueYellow" to "Blue / Yellow",
    "glowAmount" to "Glow", "halationAmount" to "Halation", "flareAmount" to "Flare",
    "grainAmount" to "Amount", "grainSize" to "Size", "grainRoughness" to "Roughness",
    "vignetteAmount" to "Amount", "vignetteMidpoint" to "Midpoint", "vignetteRoundness" to "Roundness", "vignetteFeather" to "Feather",
    "vignetteCenterX" to "Center X", "vignetteCenterY" to "Center Y", "pixelateAmount" to "Amount",
    "monochromeFilterHue" to "Filter Hue", "monochromeFilterStrength" to "Filter Strength", "lutIntensity" to "Strength",
    "shadowsTint" to "Shadows Tint", "aquas" to "Aqua")
internal fun controlLabel(key: String) = labels[key]
    ?: key.replace(Regex("([a-z])([A-Z])"), "$1 $2").split(' ').joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }

/** Every section of the grade, shared by the take editor and the project inspector. */
@Composable internal fun RapidPanel(section: RapidSection, grade: RapidRawGrade, sourceWidth: Int, sourceHeight: Int,
    tools: GradeTools, change: (RapidRawGrade) -> Unit) {
    when (section) {
        RapidSection.Masks -> RapidMaskPanel(grade, sourceWidth, sourceHeight, tools, change)
        RapidSection.Luts -> RapidLutPanel(grade, tools.player, change)
        RapidSection.Crop -> RapidCropPanel(grade, sourceWidth, sourceHeight, change)
        else -> {
            if (section == RapidSection.Basic) OutputRow(grade, change)
            RapidGroups(section, grade, false, tools.player?.asShot ?: WhiteBalance(6504.0, 0.0), change)
        }
    }
}

@Composable private fun OutputRow(grade: RapidRawGrade, change: (RapidRawGrade) -> Unit) {
    Text("Look", style = MaterialTheme.typography.titleSmall)
    Choices(RapidOutput.entries, grade.output, { it.title }) { change(grade.withOutput(it)) }
    if (grade.output == RapidOutput.Upstream) Choices(listOf("basic", "agx"), grade.value("toneMapper").toString(),
        { if (it == "agx") "AgX" else "Basic" }) { change(grade.withValue("toneMapper", it)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun <T> Choices(items: List<T>, selected: T, title: (T) -> String, pick: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { FilterChip(it == selected, { pick(it) }, label = { Text(title(it)) }) }
    }
}

@Composable internal fun RapidGroups(section: RapidSection, grade: RapidRawGrade, local: Boolean, asShot: WhiteBalance? = null, change: (RapidRawGrade) -> Unit) {
    val schema = RapidDefaults.schema
    if (section == RapidSection.Curves) {
        GroupCard("Curves", grade.active("curves"), listOf("pointCurves", "parametricCurve").any { grade.changed(it) },
            { change(grade.withActive("curves", it)) }, { change(grade.reset(RapidSection.Curves)) }) { RapidCurvePanel(grade, change) }
        return
    }
    groups[section].orEmpty().filter { !local || it.local }.forEach { group ->
        // A mask shifts the picture's white balance, so it keeps relative steps.
        val keys = if (local) group.keys.filter { it != "whiteBalance" } else group.keys.toList()
        GroupCard(group.title, group.tool?.let(grade::active), keys.any { grade.changed(it) },
            group.tool?.let { tool -> { on: Boolean -> change(grade.withActive(tool, on)) } },
            { change(keys.fold(grade) { next, key -> next.withValue(key, schema.defaultValue(key)) }) }) {
            if (group.tool == "noiseReduction") RapidComputeSession.denoiseProblem?.let {
                Text("Noise reduction does not work on this phone's GPU yet, so it is left out of the picture. ($it)",
                    Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (asShot != null && group.tool == "whiteBalance") { KelvinSliders(grade, asShot, change); return@GroupCard }
            keys.forEach { key -> when (key) {
                "hsl" -> ColorMixer(grade, change)
                "colorGrading" -> ColorWheels(grade, change)
                "colorCalibration" -> NestedSliders(key, grade, { signed }, change)
                "monochromeMix" -> if (grade.value("monochromeEnabled") == true) { Text("Brightness of Each Color", style = MaterialTheme.typography.titleSmall); NestedSliders(key, grade, { signed }, change) }
                "monochromeToning" -> if (grade.value("monochromeEnabled") == true) { Text("Toning", style = MaterialTheme.typography.titleSmall); NestedSliders(key, grade, { if (it.endsWith("Hue")) degrees else if (it == "balance") signed else percent }, change) }
                "monochromeFilm" -> if (grade.value("monochromeEnabled") == true)
                    Choices(listOf("neutral", "panchromatic", "balanced", "orthoPanchromatic", "extendedRed", "orthochromatic", "infrared"),
                        grade.value(key).toString(), ::controlLabel) { change(grade.withValue(key, it)) }
                "monochromeEnabled" -> SwitchRow("Black & white", grade.value(key) == true) { change(grade.withValue(key, it)) }
                else -> if (!key.startsWith("monochrome") || grade.value("monochromeEnabled") == true)
                    GradeSlider(key, grade.number(key), controlRange(key), default = (schema.defaultValue(key) as Number).toDouble()) { change(grade.withValue(key, it)) }
            } }
        }
    }
}
private fun RapidRawGrade.changed(key: String) = value(key).toString() != RapidDefaults.schema.defaultValue(key).toString()

@Composable internal fun GroupCard(title: String, active: Boolean?, changed: Boolean, onActive: ((Boolean) -> Unit)?, reset: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(true) }
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.small) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = if (open) 8.dp else 0.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = if (open) "Fold" else "Unfold") { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(title, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleSmall)
                if (changed) Box(Modifier.padding(start = 8.dp).size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape).semantics { contentDescription = "Changed" })
                Spacer(Modifier.weight(1f))
                if (changed) IconButton(reset) { Icon(Icons.Default.RestartAlt, "Reset $title", Modifier.size(20.dp)) }
                if (active != null && onActive != null && (changed || !active)) IconToggleButton(active, onActive) {
                    Icon(if (active) Icons.Default.Visibility else Icons.Default.VisibilityOff, if (active) "Turn $title off" else "Turn $title on", Modifier.size(20.dp))
                }
            }
            if (open) content()
        }
    }
}

@Composable internal fun SwitchRow(title: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Switch) { change(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Switch(on, null)
    }
}

@Composable private fun NestedSliders(key: String, grade: RapidRawGrade, range: (String) -> ParameterRange, change: (RapidRawGrade) -> Unit) {
    val values = grade.value(key) as JSONObject; val defaults = RapidDefaults.schema.defaultValue(key) as JSONObject
    values.keys().asSequence().toList().forEach { name ->
        GradeSlider(name, values.getDouble(name), range(name), default = defaults.getDouble(name)) { change(grade.withPath("$key.$name", it)) }
    }
}

private val mixerColors = listOf("reds" to 0f, "oranges" to 30f, "yellows" to 55f, "greens" to 120f, "aquas" to 180f, "blues" to 225f, "purples" to 270f, "magentas" to 315f)
@Composable private fun ColorMixer(grade: RapidRawGrade, change: (RapidRawGrade) -> Unit) {
    var picked by rememberSaveable { mutableStateOf("reds") }
    val values = grade.value("hsl") as JSONObject
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { mixerColors.forEach { (key, hue) ->
        val v = values.getJSONObject(key); val used = listOf("hue", "saturation", "luminance").any { v.getDouble(it) != 0.0 }
        Box(Modifier.weight(1f).height(48.dp).selectable(key == picked, role = Role.RadioButton) { picked = key }.semantics { contentDescription = controlLabel(key) + if (used) ", changed" else "" }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(if (key == picked) 32.dp else 24.dp).clip(CircleShape).background(Color.hsv(hue, .7f, .9f))
                .then(if (key == picked) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier), contentAlignment = Alignment.Center) {
                if (used) Box(Modifier.size(6.dp).background(Color.Black, CircleShape))
            }
        }
    } }
    val v = values.getJSONObject(picked); val accent = Color.hsv(mixerColors.first { it.first == picked }.second, .6f, .95f)
    Text(controlLabel(picked), style = MaterialTheme.typography.labelLarge, color = accent)
    for (name in listOf("hue", "saturation", "luminance")) GradeSlider(name, v.getDouble(name), signed, accent) { change(grade.withPath("hsl.$picked.$name", it)) }
}

@Composable private fun ColorWheels(grade: RapidRawGrade, change: (RapidRawGrade) -> Unit) {
    var name by rememberSaveable { mutableStateOf(WheelRange.Midtones.name) }
    val range = WheelRange.valueOf(name); val path = "colorGrading.${range.key}"; val wheel = grade.at(path) as JSONObject
    Choices(WheelRange.entries, range, { it.name }) { name = it.name }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        RapidWheelControl(wheel) { change(grade.withPath(path, it)) }
        Column(Modifier.weight(1f)) {
            Text("Hue ${wheel.getDouble("hue").toInt()}°", style = MaterialTheme.typography.bodyMedium)
            Text("Strength ${wheel.getDouble("saturation").toInt()}", style = MaterialTheme.typography.bodyMedium)
            Text("Drag for fine steps. Double-tap to reset.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    GradeSlider("luminance", wheel.getDouble("luminance"), signed) { change(grade.withPath("$path.luminance", it)) }
    GradeSlider("blending", (grade.at("colorGrading.blending") as Number).toDouble(), percent, default = 50.0) { change(grade.withPath("colorGrading.blending", it)) }
    GradeSlider("balance", (grade.at("colorGrading.balance") as Number).toDouble(), signed) { change(grade.withPath("colorGrading.balance", it)) }
}

@Composable private fun RapidCurvePanel(grade: RapidRawGrade, change: (RapidRawGrade) -> Unit) {
    var channel by rememberSaveable { mutableStateOf(CurveChannel.Luma) }
    val color = when (channel) { CurveChannel.Luma -> MaterialTheme.colorScheme.onBackground; CurveChannel.Red -> Color(0xFFFF6B60); CurveChannel.Green -> Color(0xFF6FD07A); CurveChannel.Blue -> Color(0xFF6FA8FF) }
    Choices(CurveChannel.entries, channel, { it.name }) { channel = it }
    val parametric = grade.value("curveMode") == "parametric"
    CurveGraph(grade, channel, color, !parametric, change)
    Choices(listOf("point", "parametric"), grade.value("curveMode").toString(), { if (it == "point") "Points" else "Regions" }) { change(grade.withCurveMode(it)) }
    if (!parametric) return
    val settings = grade.at("parametricCurve.${channel.key}") as JSONObject
    val defaults = RapidDefaults.schema.defaults().at("parametricCurve.${channel.key}") as JSONObject
    for (key in listOf("highlights", "lights", "darks", "shadows", "whiteLevel", "blackLevel", "split1", "split2", "split3")) {
        val range = when (key) {
            "split1" -> ParameterRange(10.0, settings.getDouble("split2") - 10.0, 1.0)
            "split2" -> ParameterRange(settings.getDouble("split1") + 10.0, settings.getDouble("split3") - 10.0, 1.0)
            "split3" -> ParameterRange(settings.getDouble("split2") + 10.0, 90.0, 1.0)
            else -> signed
        }
        if (range.max > range.min) GradeSlider(key, settings.getDouble(key), range, color, defaults.getDouble(key)) { change(grade.withParametric(channel, key, it)) }
    }
}

/** Tap to add a point, drag to move it, double-tap it to remove it. */
@Composable private fun CurveGraph(grade: RapidRawGrade, channel: CurveChannel, color: Color, editable: Boolean, change: (RapidRawGrade) -> Unit) {
    val latest by rememberUpdatedState(grade); val onChange by rememberUpdatedState(change); val gesture = LocalRapidEditGesture.current
    fun points(from: RapidRawGrade) = (from.at("curves.${channel.key}") as JSONArray).let { a -> List(a.length()) { a.getJSONObject(it).let { p -> RapidPoint(p.getDouble("x"), p.getDouble("y")) } } }
    val line = MaterialTheme.colorScheme.outline
    Canvas(Modifier.fillMaxWidth().widthIn(max = 420.dp).aspectRatio(1.35f).padding(vertical = 8.dp).clip(MaterialTheme.shapes.extraSmall).background(MaterialTheme.colorScheme.background)
        .semantics { contentDescription = "${channel.name} curve" }
        .then(if (!editable) Modifier else Modifier.pointerInput(channel) {
            val reach = 28.dp.toPx(); var lastTap = 0L; var lastIndex = -1
            awaitEachGesture {
                val down = awaitFirstDown(); down.consume()
                fun at(o: Offset) = RapidPoint((o.x / size.width * 255.0).coerceIn(0.0, 255.0), ((1 - o.y / size.height) * 255.0).coerceIn(0.0, 255.0))
                fun screen(p: RapidPoint) = Offset((p.x / 255 * size.width).toFloat(), ((1 - p.y / 255) * size.height).toFloat())
                var list = points(latest)
                var index = list.indices.minBy { (screen(list[it]) - down.position).getDistance() }
                gesture.begin()
                try {
                    if ((screen(list[index]) - down.position).getDistance() > reach) {
                        val p = at(down.position)
                        if (list.size >= 16 || list.any { kotlin.math.abs(it.x - p.x) < 2 }) return@awaitEachGesture
                        list = (list + p).sortedBy { it.x }; index = list.indexOf(p); lastIndex = -1
                        onChange(latest.withCurve(channel, list))
                    } else if (index == lastIndex && down.uptimeMillis - lastTap < viewConfiguration.doubleTapTimeoutMillis) {
                        lastIndex = -1
                        // The two ends stay; a double tap returns them to the diagonal.
                        onChange(latest.withCurve(channel, if (index in 1 until list.lastIndex) list.filterIndexed { i, _ -> i != index }
                            else list.mapIndexed { i, p -> if (i == index) p.copy(y = if (i == 0) 0.0 else 255.0) else p }))
                        return@awaitEachGesture
                    } else { lastTap = down.uptimeMillis; lastIndex = index }
                    var moved = false
                    while (true) {
                        val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!pointer.pressed) break
                        pointer.consume()
                        if (!moved && (pointer.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
                        moved = true; lastIndex = -1
                        val low = if (index == 0) 0.0 else list[index - 1].x + 2; val high = if (index == list.lastIndex) 255.0 else list[index + 1].x - 2
                        val p = at(pointer.position); list = list.mapIndexed { i, old -> if (i == index) RapidPoint(p.x.coerceIn(low, maxOf(low, high)), p.y) else old }
                        onChange(latest.withCurve(channel, list))
                    }
                } finally { gesture.end() }
            }
        })) {
        for (i in 1..3) { val x = size.width * i / 4; val y = size.height * i / 4; drawLine(line, Offset(x, 0f), Offset(x, size.height)); drawLine(line, Offset(0f, y), Offset(size.width, y)) }
        drawLine(line, Offset(0f, size.height), Offset(size.width, 0f))
        val list = points(grade)
        fun screen(x: Double, y: Double) = Offset((x / 255 * size.width).toFloat(), ((1 - y / 255) * size.height).toFloat())
        val path = androidx.compose.ui.graphics.Path()
        repeat(129) { i -> val x = i * 255.0 / 128; val o = screen(x, curveAt(list, x)); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
        drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
        if (editable) list.forEach { p -> drawCircle(Color.Black, 8.dp.toPx(), screen(p.x, p.y)); drawCircle(color, 6.dp.toPx(), screen(p.x, p.y)) }
    }
    if (editable) Text("Tap to add a point. Double-tap a point to remove it.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun KelvinSliders(grade: RapidRawGrade, asShot: WhiteBalance, change: (RapidRawGrade) -> Unit) {
    val current = WhiteBalance.of(grade, asShot)
    GradeSlider("kelvin", current.temperature, ParameterRange(WhiteBalance.MIN_KELVIN, WhiteBalance.MAX_KELVIN, 10.0), default = asShot.temperature,
        label = "Temperature", logarithmic = true) { change(grade.withWhiteBalance(current.copy(temperature = it), asShot)) }
    GradeSlider("tint", current.tint, ParameterRange(-WhiteBalance.MAX_TINT, WhiteBalance.MAX_TINT, 1.0), default = asShot.tint) {
        change(grade.withWhiteBalance(current.copy(tint = it), asShot)) }
    Text("As shot: ${asShot.temperature.toInt()} K, tint ${kotlin.math.round(asShot.tint).toInt()}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** One control: drag the track sideways, tap the number to type it, double-tap the name, the number or the track to reset it. */
@Composable
internal fun GradeSlider(key: String, value: Double, bounds: ParameterRange, accent: Color = MaterialTheme.colorScheme.primary, default: Double = 0.0,
    label: String = controlLabel(key), logarithmic: Boolean = false, change: (Double) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val formatted = "%.${if (bounds.step < 1.0) 2 else 0}f".format(java.util.Locale.ROOT, value)
    val display = when { key == "exposure" -> "$formatted EV"; key == "kelvin" -> "$formatted K"; bounds == degrees || bounds.max == 180.0 -> "$formatted°"; else -> formatted }
    val gesture = LocalRapidEditGesture.current
    val reset by rememberUpdatedState { change(default.coerceIn(bounds.min, bounds.max)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).onDoubleTap { reset() }.padding(top = 8.dp, bottom = 4.dp), style = MaterialTheme.typography.bodyMedium)
        Text(display, color = if (value == default) MaterialTheme.colorScheme.onSurfaceVariant else accent, style = MaterialTheme.typography.bodyMedium, modifier = Modifier
            .combinedClickable(role = Role.Button, onClickLabel = "Enter Value", onClick = { editing = true }, onDoubleClick = { reset() })
            .padding(start = 16.dp, top = 8.dp, bottom = 4.dp))
    }
    val gradient = when {
        key == "hue" && bounds.min == -180.0 -> listOf(Color.Cyan, Color.Blue, Color.Magenta, Color.Red, Color.Yellow, Color.Green, Color.Cyan)
        key.endsWith("Hue") && bounds == degrees -> listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)
        key == "temperature" || key == "kelvin" -> listOf(Color(0xFF589DE8), Color(0xFFF1B365))
        key == "tint" -> listOf(Color(0xFF79BA87), Color(0xFFC88AB9))
        else -> null
    }
    // Colour temperature is even to the eye on a logarithmic scale.
    fun place(v: Double): Float = (if (logarithmic) kotlin.math.ln(v / bounds.min) / kotlin.math.ln(bounds.max / bounds.min) else (v - bounds.min) / (bounds.max - bounds.min)).toFloat().coerceIn(0f, 1f)
    fun valueAt(p: Float): Double = (if (logarithmic) bounds.min * Math.pow(bounds.max / bounds.min, p.toDouble()) else bounds.min + p * (bounds.max - bounds.min))
        .let { bounds.min + kotlin.math.round((it - bounds.min) / bounds.step) * bounds.step }.coerceIn(bounds.min, bounds.max)
    GradeTrack(place(value.coerceIn(bounds.min, bounds.max)), place(default.coerceIn(bounds.min, bounds.max)), accent, gradient, label, display,
        begin = gesture.begin, end = gesture.end, reset = { reset() }) { change(valueAt(it)) }
    if (editing) {
        var input by remember { mutableStateOf(formatted) }
        val parsed = input.replace(',', '.').toDoubleOrNull()?.takeIf { it in bounds.min..bounds.max }
        AlertDialog(onDismissRequest = { editing = false }, title = { Text(label) },
            text = { OutlinedTextField(input, { input = it }, singleLine = true, label = { Text("${bounds.min.toInt()} to ${bounds.max.toInt()}") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)) },
            confirmButton = { TextButton(enabled = parsed != null, onClick = { parsed?.let(change); editing = false }) { Text("Apply") } },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } })
    }
}
