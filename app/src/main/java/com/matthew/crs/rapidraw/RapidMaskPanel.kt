// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

private val MaskShape.icon: ImageVector get() = when (this) {
    MaskShape.Linear -> Icons.Default.Gradient; MaskShape.Radial -> Icons.Default.RadioButtonUnchecked
    MaskShape.Rectangle -> Icons.Default.CropSquare; MaskShape.Pen -> Icons.Default.Polyline
    MaskShape.Brush -> Icons.Default.Brush; MaskShape.Color -> Icons.Default.Colorize
    MaskShape.Luminance -> Icons.Default.Brightness6; MaskShape.All -> Icons.Default.Fullscreen
}
private val MaskMode.icon get() = when (this) { MaskMode.Add -> Icons.Default.Add; MaskMode.Subtract -> Icons.Default.Remove; MaskMode.Intersect -> Icons.Default.JoinInner }

/** Mask list, shape settings and local grade. Shapes are placed on the picture by RapidMaskCanvas. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun RapidMaskPanel(grade: RapidRawGrade, width: Int, height: Int, tools: GradeTools, change: (RapidRawGrade) -> Unit) {
    val masks = remember(grade) { RapidMasks.list(grade) }
    fun add(shape: MaskShape) {
        val (next, id) = RapidMasks.add(grade, shape, width, height)
        tools.maskId = id; tools.componentId = null; tools.tint = true; tools.erase = false
        change(next)
    }
    if (masks.isEmpty()) {
        Text("Grade a part of the picture. Choose how to select it:", style = MaterialTheme.typography.bodyMedium)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MaskShape.entries.forEach { shape -> AssistChip({ add(shape) }, { Text(shape.title) }, leadingIcon = { Icon(shape.icon, null, Modifier.size(18.dp)) }) }
        }
        return
    }
    val (mask, part) = tools.select(grade) ?: run {
        // A mask without a shape (written by another app) can only be removed here.
        TextButton({ change(RapidMasks.remove(grade, masks.last().optString("id"))) }) { Text("Remove empty mask") }
        return
    }
    val id = mask.optString("id")
    var rename by remember { mutableStateOf<String?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Masks", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        FilterChip(tools.tint, { tools.tint = !tools.tint }, label = { Text("Show in red") })
        ShapeMenu(masks.size < RapidMasks.MAX, ::add) { open -> FilledTonalIconButton(open, Modifier.padding(start = 8.dp), enabled = masks.size < RapidMasks.MAX) { Icon(Icons.Default.Add, "Add mask") } }
    }
    masks.asReversed().forEach { item ->
        val itemId = item.optString("id"); val on = itemId == id; val visible = item.optBoolean("visible", true)
        Surface(Modifier.fillMaxWidth().clickable(role = Role.Tab) { tools.maskId = itemId; tools.componentId = null },
            color = if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.small) {
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                RapidMasks.components(item).firstOrNull()?.let { Icon(MaskShape.of(it).icon, null, Modifier.size(18.dp)) }
                Text(item.optString("name", "Mask"), Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (visible) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant)
                IconButton({ change(RapidMasks.update(grade, itemId) { put("visible", !visible) }) }) {
                    Icon(if (visible) Icons.Default.Visibility else Icons.Default.VisibilityOff, if (visible) "Turn mask off" else "Turn mask on", Modifier.size(20.dp))
                }
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Mask options", Modifier.size(20.dp)) }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Rename") }, { menu = false; tools.maskId = itemId; rename = item.optString("name") })
                        DropdownMenuItem({ Text("Duplicate") }, { menu = false; RapidMasks.duplicate(grade, itemId).let { tools.maskId = it.second; tools.componentId = null; change(it.first) } }, enabled = masks.size < RapidMasks.MAX)
                        DropdownMenuItem({ Text("Delete") }, { menu = false; change(RapidMasks.remove(grade, itemId)) })
                    }
                }
            }
        }
    }

    GroupCard("Selection", null, false, null, {}) {
        val parts = RapidMasks.components(mask); val partId = part.optString("id")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            parts.forEachIndexed { index, item ->
                val mode = MaskMode.entries.firstOrNull { it.key == item.optString("mode") } ?: MaskMode.Add
                FilterChip(item.optString("id") == partId, { tools.componentId = item.optString("id") }, label = { Text(MaskShape.of(item).title) },
                    leadingIcon = { Icon(if (index == 0) MaskShape.of(item).icon else mode.icon, if (index == 0) null else mode.title, Modifier.size(18.dp)) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { MaskMode.entries.forEach { mode ->
            ShapeMenu(true, { shape ->
                val item = RapidMasks.newComponent(shape, width, height, mode)
                tools.componentId = item.getString("id"); tools.tint = true; tools.erase = false
                change(RapidMasks.addComponent(grade, id, item))
            }) { open -> TextButton(open, contentPadding = PaddingValues(horizontal = 8.dp)) { Icon(mode.icon, null, Modifier.size(16.dp)); Text(mode.title, Modifier.padding(start = 4.dp)) } }
        } }
        HorizontalDivider()
        fun edit(write: JSONObject.() -> Unit) = change(RapidMasks.updateComponent(grade, id, partId, write))
        ShapeSettings(part, width, height, tools) { write -> edit { getJSONObject("parameters").write() } }
        if (parts.indexOfFirst { it.optString("id") == partId } > 0)
            Choices(MaskMode.entries, MaskMode.entries.firstOrNull { it.key == part.optString("mode") } ?: MaskMode.Add, { it.title }) { mode -> edit { put("mode", mode.key) } }
        SwitchRow("Invert shape", part.optBoolean("invert")) { edit { put("invert", it) } }
        GradeSlider("partOpacity", part.optDouble("opacity", 100.0), percent, default = 100.0, label = "Shape strength") { edit { put("opacity", it) } }
        if (parts.size > 1) {
            SwitchRow("Invert whole mask", mask.optBoolean("invert")) { on -> change(RapidMasks.update(grade, id) { put("invert", on) }) }
            TextButton({ tools.componentId = null; change(RapidMasks.removeComponent(grade, id, partId)) }) { Text("Remove this shape") }
        }
    }

    Text("Grade inside ${mask.optString("name")}", style = MaterialTheme.typography.titleSmall)
    GradeSlider("maskOpacity", mask.optDouble("opacity", 100.0), percent, default = 100.0, label = "Mask strength") { change(RapidMasks.update(grade, id) { put("opacity", it) }) }
    var section by rememberSaveable { mutableStateOf(RapidSection.Basic) }
    Choices(listOf(RapidSection.Basic, RapidSection.Curves, RapidSection.Color, RapidSection.Details, RapidSection.Effects), section, { it.title }) { section = it }
    val local = remember(grade, id) { RapidDefaults.schema.local(mask.optJSONObject("adjustments") ?: JSONObject()) }
    RapidGroups(section, local, true) { next ->
        tools.tint = false // the tint would hide the change being made
        change(RapidMasks.update(grade, id) { put("adjustments", next.parameters().apply { remove("masks") }) })
    }
    rename?.let { current ->
        var name by remember { mutableStateOf(current) }
        AlertDialog({ rename = null }, title = { Text("Mask name") }, text = { OutlinedTextField(name, { name = it }, singleLine = true) },
            confirmButton = { TextButton({ change(RapidMasks.update(grade, id) { put("name", name.trim()) }); rename = null }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ rename = null }) { Text("Cancel") } })
    }
}

@Composable private fun ShapeMenu(enabled: Boolean, pick: (MaskShape) -> Unit, button: @Composable (() -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        button { open = enabled }
        DropdownMenu(open, { open = false }) { MaskShape.entries.forEach { shape ->
            DropdownMenuItem({ Text(shape.title) }, { open = false; pick(shape) }, leadingIcon = { Icon(shape.icon, null) })
        } }
    }
}

@Composable private fun ShapeSettings(part: JSONObject, width: Int, height: Int, tools: GradeTools, edit: (JSONObject.() -> Unit) -> Unit) {
    val p = part.getJSONObject("parameters"); val short = minOf(width, height).toDouble(); val shape = MaskShape.of(part)
    Text(shape.hint, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    @Composable fun fraction(key: String, label: String, default: Double) =
        GradeSlider(key, p.optDouble(key, default) * 100, percent, default = default * 100, label = label) { edit { put(key, it / 100) } }
    when (shape) {
        MaskShape.Linear -> {
            GradeSlider("range", p.getDouble("range") / short * 100, ParameterRange(0.0, 100.0, 1.0), default = 15.0, label = "Softness") { edit { put("range", (it / 100 * short).coerceAtLeast(1.0)) } }
            TextButton({ edit { val x = get("startX"); val y = get("startY"); put("startX", get("endX")).put("startY", get("endY")).put("endX", x).put("endY", y) } }) { Text("Swap sides") }
        }
        MaskShape.Radial -> fraction("feather", "Softness", .5)
        MaskShape.Rectangle -> { fraction("feather", "Softness", .15); fraction("roundness", "Round corners", 0.0) }
        MaskShape.Pen -> {
            val points = p.getJSONArray("points"); val closed = p.optBoolean("closed")
            fraction("feather", "Softness", .05)
            SwitchRow("Smooth outline", p.optBoolean("smooth")) { on -> edit { put("smooth", on); RapidMasks.smooth(getJSONArray("points"), on) } }
            Row {
                if (!closed) TextButton({ edit { put("closed", true) } }, enabled = points.length() > 2) { Text("Close shape") }
                else TextButton({ edit { put("closed", false) } }) { Text("Add points") }
                TextButton({ edit { getJSONArray("points").let { it.remove(it.length() - 1) }; if (getJSONArray("points").length() < 3) put("closed", false) } }, enabled = points.length() > 0) { Text("Remove last point") }
            }
        }
        MaskShape.Brush -> {
            val lines = p.optJSONArray("lines") ?: JSONArray()
            Choices(listOf(false, true), tools.erase, { if (it) "Erase" else "Paint" }) { tools.erase = it }
            GradeSlider("brushSize", tools.brushSize * 100.0, ParameterRange(1.0, 60.0, 1.0), default = 12.0, label = "Brush size") { tools.brushSize = (it / 100).toFloat() }
            GradeSlider("brushFeather", tools.brushFeather * 100.0, percent, default = 50.0, label = "Brush softness") { tools.brushFeather = (it / 100).toFloat() }
            Row {
                TextButton({ edit { getJSONArray("lines").let { it.remove(it.length() - 1) } } }, enabled = lines.length() > 0) { Text("Remove last stroke") }
                TextButton({ edit { put("lines", JSONArray()) } }, enabled = lines.length() > 0) { Text("Clear") }
            }
        }
        MaskShape.Color, MaskShape.Luminance -> {
            p.optJSONArray("reference")?.let { c ->
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(24.dp).background(androidx.compose.ui.graphics.Color(c.getDouble(0).toInt(), c.getDouble(1).toInt(), c.getDouble(2).toInt()), MaterialTheme.shapes.extraSmall))
                    Text("Selected. Tap the picture to choose another.", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            GradeSlider("tolerance", p.optDouble("tolerance", 20.0), percent, default = 20.0, label = "Range") { edit { put("tolerance", it) } }
            GradeSlider("grow", p.optDouble("grow", 0.0), signed, label = "Grow / shrink") { edit { put("grow", it) } }
            GradeSlider("feather", p.optDouble("feather", 10.0), percent, default = 10.0, label = "Softness") { edit { put("feather", it) } }
        }
        MaskShape.All -> Unit
    }
}
