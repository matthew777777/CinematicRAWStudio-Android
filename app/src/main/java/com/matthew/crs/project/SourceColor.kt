// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The log encoding chosen for each video file, remembered like its grade. */
object SourceColor {
    private const val NONE = "none"
    private fun prefs(context: Context) = context.getSharedPreferences("source_color", Context.MODE_PRIVATE)
    fun save(context: Context, uri: String, log: CameraLog?) = prefs(context).edit().putString(uri, log?.name ?: NONE).apply().also { com.matthew.crs.Thumbs.forget(uri) }
    /** The saved choice as text, empty when there is none: part of a thumbnail's identity. */
    fun saved(context: Context, uri: String): String = prefs(context).getString(uri, null).orEmpty()
    /** The saved choice, else what the camera wrote into the file. */
    fun load(context: Context, uri: Uri): CameraLog? {
        prefs(context).getString(uri.toString(), null)?.let { saved -> return CameraLog.entries.firstOrNull { it.name == saved } }
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { file -> java.io.FileInputStream(file.fileDescriptor).channel.use(CameraLog::detect) }
        }.getOrNull()
    }
}

@Composable
fun SourceColorPicker(log: CameraLog?, enabled: Boolean = true, onPick: (CameraLog?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Source Color", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            TextButton({ open = true }, enabled = enabled) { Text(log?.title ?: STANDARD); Spacer(Modifier.size(4.dp)); Icon(Icons.Default.ExpandMore, null, Modifier.size(16.dp)) }
            DropdownMenu(open, { open = false }) {
                (listOf<CameraLog?>(null) + CameraLog.entries).forEach { choice ->
                    DropdownMenuItem({ Text(choice?.title ?: STANDARD) }, { open = false; if (choice != log) onPick(choice) })
                }
            }
        }
    }
}
private const val STANDARD = "Standard (Not Log)"
