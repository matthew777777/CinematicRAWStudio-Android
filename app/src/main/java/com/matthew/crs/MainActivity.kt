// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matthew.crs.project.ExportQueue
import com.matthew.crs.rapidraw.RapidComputeSession
import com.matthew.crs.rapidraw.SurfacePreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Top-level places (bottom navigation); the editor and a project open full screen over them. */
enum class Tab(val title: String) { Library("Library"), Photos("Photos"), Projects("Projects"), Exports("Exports") }

class MainActivity : ComponentActivity() {
    companion object {
        /** Intent extra selecting a tab ("exports" from the export notification). */
        const val EXTRA_TAB = "tab"
    }

    /** Files from Open With, Edit or Share (and adb tests), at launch or later. */
    private val viewRequest = mutableStateOf<List<Uri>>(emptyList())
    private val tabRequest = mutableStateOf<String?>(null)

    /** Full-screen look: status and navigation bars hidden; a swipe from the edge shows them briefly. */
    private fun hideSystemBars() {
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    }

    // Pipelines compiled while editing (LUTs, masks, export) join the disk cache.
    override fun onStop() {
        super.onStop()
        Log.i("MainActivity", "in the background")
        Thread { RapidComputeSession.savePipelineCache() }.start()
    }

    // Thumbnails are on disk: in the background, or when memory is short, they need not stay in memory.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) { com.matthew.crs.photo.PhotoThumbs.trim(); Thumbs.cache.evictAll() }
    }

    // Dialogs, the keyboard and other apps can bring the bars back.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        SurfacePreview.enabled = intent.getBooleanExtra("crs_surface", SurfacePreview.enabled)
        IncomingFiles.uris(intent).let { if (it.isNotEmpty()) viewRequest.value = it }
        intent.getStringExtra(EXTRA_TAB)?.let { tabRequest.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) {
            // The editor preview reads its own source; reopening from Recents must not import again.
            if (intent?.getBooleanExtra("rapidraw_editor_preview", false) != true &&
                (intent?.flags ?: 0) and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) viewRequest.value = IncomingFiles.uris(intent)
            tabRequest.value = intent?.getStringExtra(EXTRA_TAB)
        }
        getExternalFilesDir(null)  // app storage for proxies and exports (created on first launch)
        // Opt-in stage diagnostics for adb profiling (--ez crs_timing true).
        PipelineTiming.enabled = intent?.getBooleanExtra("crs_timing", false) == true
        SurfacePreview.enabled = intent?.getBooleanExtra("crs_surface", true) != false
        if (PipelineTiming.enabled) com.matthew.crs.Log.i("PipelineTiming", "enabled=true")
        AppTheme.load(this)
        AppTheme.applyToSystem(this)
        super.onCreate(savedInstanceState)
        val dark = AppTheme.isDark(this)
        val bars = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        // Before Compose draws: no dark flash in the light theme (and the reverse).
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(if (dark) 0xFF070809.toInt() else 0xFFF6F5F1.toInt()))
        // Extend the window into cutout areas in either orientation. Insets are
        // applied to toolbar controls, rather than shrinking the entire window.
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        hideSystemBars()
        ExportQueue.load(this)
        Log.i("MainActivity", "created, action=${intent?.action} type=${intent?.type} surface=${SurfacePreview.enabled} restored=${savedInstanceState != null}")
        setContent {
            StudioTheme {
                var rapidPreview by rememberSaveable { mutableStateOf(intent.getBooleanExtra("rapidraw_editor_preview", false)) }
                var rapidSource by rememberSaveable { mutableStateOf(if (intent.getBooleanExtra("rapidraw_editor_preview", false)) intent.data?.toString() else null) }
                var tab by rememberSaveable { mutableStateOf(Tab.Library) }
                var open by rememberSaveable { mutableStateOf<String?>(null) }
                var projectId by rememberSaveable { mutableStateOf<String?>(null) }
                // GPU pipelines compile at startup in the background (from the
                // disk cache after the first launch). The library is usable
                // meanwhile; only the editors wait for them.
                var warmed by remember { mutableStateOf(false) }
                var warmProgress by remember { mutableFloatStateOf(0f) }
                LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        RapidComputeSession.usePipelineCache(codeCacheDir)
                        RapidComputeSession.warmUp { warmProgress = it }
                    }
                    warmed = true
                }
                val requested = viewRequest.value
                var visiting by rememberSaveable { mutableStateOf<String?>(null) }
                var arrivals by remember { mutableIntStateOf(0) }
                var problem by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(requested) {
                    if (requested.isEmpty()) return@LaunchedEffect
                    val received = withContext(Dispatchers.IO) { IncomingFiles.receive(applicationContext, requested) }
                    problem = received.problem
                    if (received.open != null || received.photos > 0) {
                        open = received.open?.toString(); visiting = open
                        projectId = null; rapidPreview = false; rapidSource = null
                        if (received.photos > 0) { tab = Tab.Photos; arrivals++ }
                    }
                    viewRequest.value = emptyList()
                }
                // Back from a file another app sent leads back to that app.
                val close = { if (open != null && open == visiting && !isTaskRoot) finish() else open = null }
                problem?.let { text ->
                    AlertDialog({ problem = null }, { TextButton({ problem = null }) { Text("OK") } }, title = { Text("Cannot Open") }, text = { Text(text) })
                }
                LaunchedEffect(tabRequest.value) {
                    if (tabRequest.value == "exports") { tab = Tab.Exports; open = null; projectId = null }
                    tabRequest.value = null
                }
                // Export progress is a notification (Android 13+ asks once, when the first export starts).
                val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
                LaunchedEffect(ExportQueue.running) {
                    if (ExportQueue.running && android.os.Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
                // Scroll position and search of each tab survive the other tabs and the editor.
                val places = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                val uri = open
                val editing = rapidPreview || projectId != null || uri != null
                if (requested.isNotEmpty()) Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), Alignment.Center) { CircularProgressIndicator() }
                else if (!warmed && editing) {
                    BackHandler { rapidPreview = false; rapidSource = null; projectId = null; close() }
                    WarmupScreen(warmProgress)
                } else when {
                    rapidPreview -> com.matthew.crs.rapidraw.RapidEditorScreen(onBack = { rapidPreview = false; rapidSource = null }, source = rapidSource?.let(Uri::parse))
                    projectId != null -> {
                        BackHandler { projectId = null }
                        com.matthew.crs.project.SequenceScreen(projectId!!, onBack = { projectId = null })
                    }
                    uri != null -> {
                        BackHandler { close() }
                        com.matthew.crs.rapidraw.RapidEditorScreen(onBack = { close() }, source = Uri.parse(uri),
                            // Back from the photo leads to where it is kept.
                            onEditPhoto = { tab = Tab.Photos; open = it.toString() })
                    }
                    else -> {
                        if (tab != Tab.Library) BackHandler { tab = Tab.Library }
                        // Only the tab bar is consumed: each tab handles the top edge itself.
                        Scaffold(bottomBar = { BottomBar(tab) { tab = it } }, contentWindowInsets = WindowInsets(0)) { pad ->
                            Box(Modifier.padding(bottom = pad.calculateBottomPadding()).consumeWindowInsets(pad).fillMaxSize()) {
                                places.SaveableStateProvider(tab.name) { when (tab) {
                                    Tab.Library -> GalleryScreen(onOpen = { open = it.toString() }, onOpenProject = { projectId = it }, onNewEditor = { rapidSource = null; rapidPreview = true })
                                    Tab.Photos -> androidx.compose.runtime.key(arrivals) { com.matthew.crs.photo.PhotosScreen(onOpen = { open = it.toString() }) }
                                    Tab.Projects -> com.matthew.crs.project.ProjectsScreen(onOpen = { projectId = it })
                                    Tab.Exports -> com.matthew.crs.project.ExportsScreen()
                                } }
                            }
                        }
                    }
                }
                com.matthew.crs.project.CompactOriginalRemovalPrompt()
                CrashLogPrompt()
            }
        }
    }
}

/** Startup screen shown while GPU pipelines compile on first launch. */
@Composable
private fun WarmupScreen(progress: Float) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Text("Cinematic RAW Studio", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground)
            Spacer(Modifier.height(24.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(0.6f))
            Spacer(Modifier.height(12.dp))
            Text("Preparing graphics…", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BottomBar(selected: Tab, onSelect: (Tab) -> Unit) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.background, tonalElevation = androidx.compose.ui.unit.Dp(0f)) {
        Tab.entries.forEach { t ->
            NavigationBarItem(selected = selected == t, onClick = { onSelect(t) },
                icon = {
                    val icon = when (t) { Tab.Library -> Icons.Default.Movie; Tab.Photos -> Icons.Default.PhotoCamera; Tab.Projects -> Icons.Default.VideoLibrary; Tab.Exports -> Icons.Default.FileUpload }
                    // Running and queued exports, as a badge.
                    val active = if (t == Tab.Exports) ExportQueue.jobs.count { it.status == "Exporting" || it.status == "Queued" } else 0
                    if (active > 0) BadgedBox(badge = { Badge { Text("$active") } }) { Icon(icon, null) } else Icon(icon, null)
                },
                label = { Text(t.title, fontSize = 11.sp) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                    indicatorColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary))
        }
    }
}
