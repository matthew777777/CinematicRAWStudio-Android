// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The saved presets: tap one to apply it. [onSave] offers to save the present grade as a new one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun PresetSheet(onDismiss: () -> Unit, onSave: (() -> Unit)? = null, onApply: (EditPreset) -> Unit) {
    val context = LocalContext.current
    var rename by remember { mutableStateOf<EditPreset?>(null) }
    var delete by remember { mutableStateOf<EditPreset?>(null) }
    LaunchedEffect(Unit) { attempt(context) { EditPresets.load(context) } }
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Presets", Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
                if (onSave != null) TextButton(onSave) { Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Save Current") }
            }
            if (EditPresets.all.isEmpty()) Text(
                if (onSave != null) "No presets yet. Save the current settings to use them on other photos and captures."
                else "No presets yet. Open an edited photo or capture and choose “Save as Preset” from its menu.",
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            EditPresets.all.forEach { preset -> key(preset.id) {
                Row(Modifier.fillMaxWidth().clickable { onApply(preset) }.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                        Text(preset.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(PresetPart.entries.filter { it in preset.parts }.joinToString(" · ") { it.title }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Options for ${preset.name}") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Rename") }, { menu = false; rename = preset })
                            DropdownMenuItem({ Text("Delete", color = MaterialTheme.colorScheme.error) }, { menu = false; delete = preset })
                        }
                    }
                }
            } }
        }
    }
    rename?.let { preset ->
        var name by remember(preset) { mutableStateOf(preset.name) }
        val taken = EditPresets.named(name)?.let { it.id != preset.id } == true
        AlertDialog({ rename = null }, title = { Text("Rename Preset") }, text = { NameField(name, if (taken) "Another preset has this name." else null) { name = it } },
            confirmButton = { TextButton({ rename = null; attempt(context) { EditPresets.save(context, preset.copy(name = name.trim())) } }, enabled = name.isNotBlank() && !taken) { Text("Save") } },
            dismissButton = { TextButton({ rename = null }) { Text("Cancel") } })
    }
    delete?.let { preset ->
        AlertDialog({ delete = null }, title = { Text("Delete “${preset.name}”?") }, text = { Text("Photos and captures that used it keep their settings.") },
            confirmButton = { TextButton({ delete = null; attempt(context) { EditPresets.delete(context, preset) } }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ delete = null }) { Text("Cancel") } })
    }
}

/** Asks for a name and what to include, then saves [grade] as a preset. */
@Composable fun SavePresetDialog(grade: RapidRawGrade, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var parts by remember { mutableStateOf(PresetPart.suggested(grade)) }
    LaunchedEffect(Unit) { attempt(context) { EditPresets.load(context) } }
    val old = EditPresets.named(name)
    AlertDialog(onDismiss, title = { Text("Save as Preset") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            NameField(name, if (old != null) "Replaces the preset with this name." else null) { name = it }
            Text("Include", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
            PresetPart.entries.forEach { part ->
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).toggleable(part in parts, role = Role.Checkbox) { parts = if (it) parts + part else parts - part },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(part in parts, null); Text(part.title, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text("Whatever is not included stays as it is on the picture you apply the preset to.", Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = { TextButton({
        if (attempt(context) { EditPresets.save(context, EditPreset(name.trim(), parts, RapidGradeSnapshot(grade.encode()))) }) onDismiss()
    }, enabled = name.isNotBlank() && parts.isNotEmpty()) { Text(if (old != null) "Replace" else "Save") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable private fun NameField(name: String, note: String?, change: (String) -> Unit) =
    OutlinedTextField(name, { change(it.take(60)) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Preset Name") }, supportingText = note?.let { { Text(it) } })

private fun attempt(context: android.content.Context, action: () -> Unit): Boolean = runCatching(action)
    .onFailure { Toast.makeText(context, "Cannot change the presets: ${it.message}", Toast.LENGTH_LONG).show() }.isSuccess
