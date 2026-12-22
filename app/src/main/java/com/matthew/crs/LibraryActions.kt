// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matthew.crs.project.*
import com.matthew.crs.rapidraw.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A one-take project at the take's own size and rate, graded with [grade] (Library and editor export). */
fun singleTakeProject(context: Context, uri: Uri, grade: RapidGradeSnapshot): SequenceProject {
    val asset = ProjectMedia.importFootage(context, uri)
    val (pw, ph) = projectSizeFor(asset.width, asset.height)
    val project = SequenceProject(name = ProjectMedia.title(asset.name), rate = FrameRate.fromFps(asset.fps),
        width = pw, height = ph).append(asset)
    return project.copy(clips = project.clips.map { c ->
        if (project.track(c.trackId).kind == TrackKind.VIDEO) c.copy(grade = grade) else c
    }).validated()
}

/** Everything known about one take: file, picture, capture, audio. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TakeInfoSheet(take: Take, info: ClipInfo?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp).verticalScroll(rememberScrollState())) {
            Text(ProjectMedia.title(take.name), style = MaterialTheme.typography.titleMedium)
            Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(take.modified)), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            if (info == null) { Text("Reading capture…", color = MaterialTheme.colorScheme.onSurfaceVariant); return@Column }
            SheetGroup("PICTURE")
            SheetRow("Resolution", "${info.width} × ${info.height}${if (info.rgb) " (binned RGB)" else ""}")
            if (info.bitDepth > 0) SheetRow("Bit Depth", "${info.bitDepth}-bit${if (info.rgb || info.isVideo) "" else " Bayer"}")
            if (info.isVideo) SheetRow("Codec", info.video)
            if (info.codecName.isNotEmpty()) SheetRow("Codec", "CRAW ${info.codecName}")
            SheetRow("Frame Rate", "%.3f".format(info.fps).trimEnd('0').trimEnd('.') + " fps")
            SheetRow("Duration", "${formatDuration(info.durationSeconds)} · ${info.frames} frames")
            if (info.isVideo) SheetRow("Source Color", produceState("", take) { value = withContext(Dispatchers.IO) { SourceColor.load(context, take.uri) }?.title ?: "Standard (Not Log)" }.value)
            else SheetGroup("CAPTURE")
            val camera = listOf(info.make, info.model).filter { it.isNotBlank() && it != "Unknown" }.joinToString(" ")
            if (!info.isVideo) SheetRow("Camera", camera.ifEmpty { info.camera })
            if (info.iso > 0) SheetRow("ISO", "${info.iso}")
            if (info.exposureSeconds > 0) SheetRow("Shutter", shutter(info.exposureSeconds))
            if (info.neutral.size == 3) SheetRow("As-Shot Neutral", info.neutral.joinToString { "%.4f".format(it) })
            SheetGroup("AUDIO")
            SheetRow("Audio", if (info.isVideo) (if (info.hasAudio) "Yes" else "None") else if (info.hasAudio) "${info.audioRate / 1000.0} kHz · ${info.audioBits}-bit · ${if (info.audioChannels == 1) "mono" else "${info.audioChannels} ch"}" else "None")
            SheetGroup("FILE")
            SheetRow("Size", "%.2f GB".format(take.bytes / 1e9))
            if (info.recovered) SheetRow("State", "Recovered (recording was interrupted)")
        }
    }
}

internal fun shutter(seconds: Double): String =
    if (seconds >= 0.5) "%.1f s".format(seconds) else "1/%d s".format(Math.round(1 / seconds))

@Composable
internal fun SheetGroup(title: String) {
    Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
}

@Composable
internal fun SheetRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(120.dp))
        Text(value, fontSize = 13.sp, fontFamily = if (value.firstOrNull()?.isDigit() == true) FontFamily.Monospace else null)
    }
}

/** Long-press actions on a take. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TakeActionsSheet(take: Take, onDismiss: () -> Unit, onEdit: () -> Unit, onInfo: () -> Unit, onExport: () -> Unit,
    onExportDng: () -> Unit, onCompact: () -> Unit, onAddToProject: () -> Unit, onDelete: () -> Unit, onSelect: () -> Unit, onPaste: (() -> Unit)? = null, onPreset: (() -> Unit)? = null) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text(ProjectMedia.title(take.name), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            MarkEditor(listOf(take.uri.toString()))
            SheetAction(Icons.Default.Tune, "Edit", onEdit)
            SheetAction(Icons.Default.CheckCircle, "Select", onSelect)
            if (onPaste != null) SheetAction(Icons.Default.ContentPaste, "Paste Settings", onPaste)
            if (onPreset != null) SheetAction(Icons.Default.AutoAwesome, "Apply Preset", onPreset)
            SheetAction(Icons.Default.VideoLibrary, "Add to Project", onAddToProject)
            SheetAction(Icons.Default.FileUpload, "Export Video", onExport)
            if (!take.isVideo) {
                SheetAction(Icons.Default.Folder, "Export CinemaDNG", onExportDng)
                SheetAction(Icons.Default.Archive, "Convert to CRAW Dense", onCompact)
            }
            SheetAction(Icons.Default.Info, "Info", onInfo)
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            SheetAction(Icons.Default.DeleteOutline, "Delete Capture", onDelete, danger = true)
        }
    }
}

@Composable
internal fun SheetAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit, danger: Boolean = false) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (danger) color else MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp)); Text(label, color = color)
    }
}

/** Adds [take] (with its saved grade) to an existing project or a new one. */
@Composable
fun AddToProjectDialog(take: Take, onDismiss: () -> Unit, onAdded: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val projects by produceState<List<SequenceProject>?>(null) { value = withContext(Dispatchers.IO) { ProjectStore.list(context) } }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun add(target: SequenceProject?) {
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val grade = RapidGradeSnapshot((RapidGradeStore.load(context, take.uri.toString(), RapidDefaults.schema) ?: RapidDefaults.grade(take.isVideo)).encode())
                    val asset = ProjectMedia.importFootage(context, take.uri)
                    val project = (target ?: SequenceProject(name = ProjectMedia.title(take.name), rate = FrameRate.fromFps(asset.fps)))
                        .append(asset, grade = grade)
                    ProjectStore.save(context, project)
                    project.id
                }
            }.onSuccess(onAdded).onFailure { error = it.message ?: "Cannot add the capture"; busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Add to Project") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            when {
                busy -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp)); Spacer(Modifier.width(12.dp)); Text("Adding…") }
                projects == null -> CircularProgressIndicator(Modifier.size(20.dp))
                else -> {
                    TextButton(onClick = { add(null) }) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("New Project") }
                    projects!!.forEach { p -> TextButton(onClick = { add(p) }) { Text(p.name) } }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        }
    }, confirmButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } })
}
