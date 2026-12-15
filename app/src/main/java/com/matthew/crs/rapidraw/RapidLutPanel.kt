// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matthew.crs.project.SequencePlayer
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

private fun RapidRawGrade.withLut(lut: RapidResourceStore.Lut?) =
    withValue("lutPath", lut?.path ?: JSONObject.NULL).withValue("lutName", lut?.name ?: JSONObject.NULL)
        .withValue("lutData", JSONObject.NULL).withValue("lutSize", 0)

/** The imported LUTs, each shown on the current frame. */
@Composable internal fun RapidLutPanel(grade: RapidRawGrade, player: SequencePlayer?, change: (RapidRawGrade) -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(grade)
    var luts by remember { mutableStateOf<List<RapidResourceStore.Lut>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { luts = withContext(Dispatchers.IO) { RapidResourceStore.luts(context) } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) {
        busy = true; error = null
        scope.launch {
            val failed = mutableListOf<String>(); var first: String? = null
            withContext(Dispatchers.IO) { uris.forEach { uri ->
                try { val path = RapidResourceStore.importLut(context, uri); if (first == null) first = path }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { failed += failure.message ?: "Cannot read a file" }
            } }
            luts = withContext(Dispatchers.IO) { RapidResourceStore.luts(context) }
            luts.firstOrNull { it.path == first }?.let { change(latest.withLut(it)) }
            if (failed.isNotEmpty()) error = "${failed.size} of ${uris.size} files not added. ${failed.first()}"
            busy = false
        }
    } }
    val path = grade.value("lutPath").takeIf { it != JSONObject.NULL }?.toString()
    // A grade can use a LUT that is not (or no longer) on the list.
    val shown = if (path == null || luts.any { it.path == path }) luts else listOf(RapidResourceStore.Lut(path, grade.value("lutName").toString().substringBeforeLast('.'))) + luts

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (shown.isEmpty()) "No LUTs yet" else "LUTs", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        FilledTonalButton({ pick.launch(arrayOf("*/*")) }, enabled = !busy) { Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Text(if (busy) "Adding…" else "Add LUTs", Modifier.padding(start = 8.dp)) }
    }
    if (shown.isEmpty()) Text("Add .cube, .3dl or Hald image files. Each one is then shown on the current frame.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

    // Previews use the grade without its LUT and masks, at full strength.
    val base = remember(grade) { grade.withLut(null).withValue("masks", JSONArray()).withValue("lutIntensity", 100) }
    val thumbs = remember { mutableStateMapOf<String, Bitmap>() }
    val frame = player?.index; val playing = player?.playing == true; val key = base.encode()
    LaunchedEffect(key, frame, playing, shown) {
        if (player == null || playing || shown.isEmpty()) return@LaunchedEffect
        delay(400) // wait for the slider or the scrub to rest
        for (lut in listOf(null) + shown) player.preview(base.withLut(lut), 240)?.let { thumbs[lut?.path.orEmpty()] = it }
    }
    if (shown.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { LutCard("None", thumbs[""], path == null, null) { change(grade.withLut(null)) } }
        items(shown, key = { it.path }) { lut ->
            LutCard(lut.name, thumbs[lut.path], lut.path == path, if (luts.none { it.path == lut.path }) null else ({
                scope.launch { luts = withContext(Dispatchers.IO) { RapidResourceStore.list(context, lut.path, null); RapidResourceStore.luts(context) } }
            })) { change(grade.withLut(lut)) }
        }
    }
    if (path == null) return
    GroupCard("LUT settings", grade.active("lut"), true, { change(grade.withActive("lut", it)) },
        { change(grade.withValue("lutIntensity", 100).withValue("lutIsSceneReferred", false).withLutInput(LutInput.VLog)) }) {
        GradeSlider("lutIntensity", grade.number("lutIntensity"), percent, default = 100.0) { change(grade.withValue("lutIntensity", it)) }
        val scene = grade.value("lutIsSceneReferred") == true
        Text("This LUT expects", style = MaterialTheme.typography.bodyMedium)
        Choices(listOf<LutInput?>(null) + LutInput.entries, if (scene) grade.lutInput else null, { it?.title ?: "Normal picture" }) {
            change(if (it == null) grade.withValue("lutIsSceneReferred", false) else grade.withValue("lutIsSceneReferred", true).withLutInput(it))
        }
        Text(if (scene) "The LUT gets the log signal and replaces the look transform." else "The LUT is applied to the finished picture. For a LUT made for log footage, choose its log format.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable private fun LutCard(name: String, thumb: Bitmap?, selected: Boolean, remove: (() -> Unit)?, pick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.width(120.dp).clip(MaterialTheme.shapes.extraSmall)
        .combinedClickable(role = Role.RadioButton, onLongClickLabel = if (remove != null) "Options" else null, onLongClick = { if (remove != null) menu = true }, onClick = pick)
        .border(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.extraSmall)) {
        Box(Modifier.fillMaxWidth().height(68.dp).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            if (thumb != null) Image(thumb.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Default.FilterVintage, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            DropdownMenu(menu, { menu = false }) { DropdownMenuItem({ Text("Remove from list") }, { menu = false; remove?.invoke() }) }
        }
        Text(name, Modifier.padding(horizontal = 8.dp, vertical = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}
