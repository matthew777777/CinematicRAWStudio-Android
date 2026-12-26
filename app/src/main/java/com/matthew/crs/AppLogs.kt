// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The app log's switch and sharing, as in RawLens. */
internal object AppLogs {
    const val FOLDER = "Download/CinematicRAWStudio/logs/"
    private fun prefs(context: Context) = context.getSharedPreferences("logs", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean("save", true)
    fun enable(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("save", on).apply()
        if (on) LogcatFileWriter.start(context) else LogcatFileWriter.stop()
    }
    fun share(context: Context, uri: Uri) = context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share Log"))
}

/** Diagnostics part of the About sheet. */
@Composable
internal fun LogSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(AppLogs.enabled(context)) }
    var busy by remember { mutableStateOf(false) }
    var grant by remember { mutableStateOf(false) }
    fun share(make: () -> Uri?) {
        busy = true
        scope.launch {
            val made = withContext(Dispatchers.IO) { runCatching(make).onFailure { Log.w("AppLogs", "Cannot share a log", it) } }
            busy = false
            made.getOrNull()?.let { AppLogs.share(context, it) }
                ?: Toast.makeText(context, made.exceptionOrNull()?.let { "Cannot share the log: ${it.message}" } ?: "No log yet", Toast.LENGTH_LONG).show()
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Save App Logs", fontSize = 14.sp)
            Text("Kept in ${AppLogs.FOLDER}, also after a crash. They contain file names and stay on this phone until you share them.",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, { on = it; scope.launch(Dispatchers.IO) { AppLogs.enable(context, it) } })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ share { LogcatFileWriter.exportLatestToDownloads(context) } }, enabled = !busy) { Text("Share Latest Log") }
        TextButton({ if (FullSystemLog.access(context) == FullSystemLog.Access.NONE) grant = true else share { FullSystemLog.capture(context) } }, enabled = !busy) { Text("Share System Log") }
    }
    if (grant) {
        val command = FullSystemLog.grantCommand(context)
        AlertDialog({ grant = false }, title = { Text("System Log Needs One adb Command") },
            text = { Text("Android shows an app the logs of drivers and other apps only after this is run once from a computer:\n\n$command") },
            confirmButton = { TextButton({
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("adb", command)); grant = false
            }) { Text("Copy Command") } },
            dismissButton = { TextButton({ grant = false }) { Text("Cancel") } })
    }
}

/** After a crash, the next launch offers that run's log. */
@Composable
internal fun CrashLogPrompt() {
    val context = LocalContext.current
    var crashed by remember { mutableStateOf<Pair<String, Uri?>?>(null) }
    LaunchedEffect(Unit) {
        crashed = withContext(Dispatchers.IO) {
            PreviousExits.report(context)
            LogcatFileWriter.consumeCrashMarker(context)?.let { name ->
                name to runCatching { LogcatFileWriter.exportSessionToDownloads(context, name) }.onFailure { Log.w("AppLogs", "Cannot save the crash log", it) }.getOrNull()
            }
        }
    }
    crashed?.let { (name, uri) ->
        AlertDialog({ crashed = null }, title = { Text("The App Closed Unexpectedly") },
            text = { Text(if (uri != null) "The log of that run is in ${AppLogs.FOLDER}$name." else "The log could not be saved to Downloads. It is kept in the app’s own folder: $name.") },
            confirmButton = { TextButton({ crashed = null; uri?.let { AppLogs.share(context, it) } }) { Text(if (uri != null) "Share Log" else "OK") } },
            dismissButton = { if (uri != null) TextButton({ crashed = null }) { Text("Close") } })
    }
}
