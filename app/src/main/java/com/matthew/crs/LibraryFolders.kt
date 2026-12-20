// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray

/** The folders a gallery lists, in the order they were added. [gallery] is its preferences file. */
object LibraryFolders {
    private fun prefs(context: Context, gallery: String) = context.getSharedPreferences(gallery, Context.MODE_PRIVATE)
    fun list(context: Context, gallery: String): List<Uri> {
        val p = prefs(context, gallery)
        p.getString("trees", null)?.let { text -> return JSONArray(text).let { a -> List(a.length()) { Uri.parse(a.getString(it)) } } }
        // Versions before several folders kept one.
        return listOfNotNull(p.getString("tree", null)?.let(Uri::parse))
    }
    private fun store(context: Context, gallery: String, folders: List<Uri>) =
        prefs(context, gallery).edit().putString("trees", JSONArray(folders.map { it.toString() }).toString()).remove("tree").apply()
    fun add(context: Context, gallery: String, folder: Uri): List<Uri> =
        (list(context, gallery).filterNot { it == folder } + folder).also { store(context, gallery, it) }
    fun remove(context: Context, gallery: String, folder: Uri): List<Uri> =
        list(context, gallery).filterNot { it == folder }.also { store(context, gallery, it) }
    /** "DCIM/Captures" from a folder's address. */
    fun name(folder: Uri): String = folder.lastPathSegment?.substringAfterLast(':')?.ifBlank { null } ?: "Folder"
}

/** The folders of a gallery: add one, or take one off the list (its files stay). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun FoldersSheet(title: String, folders: List<Uri>, unavailable: Set<Uri>, onAdd: () -> Unit, onRemove: (Uri) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
                TextButton(onAdd) { Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Add Folder") }
            }
            if (folders.isEmpty()) Text("No folders yet.", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            folders.forEach { folder ->
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (folder in unavailable) Icons.Default.FolderOff else Icons.Default.Folder, null,
                        tint = if (folder in unavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(LibraryFolders.name(folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (folder in unavailable) Text("Unavailable. Remove it and add it again.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    IconButton({ onRemove(folder) }) { Icon(Icons.Default.Close, "Remove ${LibraryFolders.name(folder)} from the List") }
                }
            }
            Text("Removing a folder only takes it off this list. Its files are not changed.", Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
