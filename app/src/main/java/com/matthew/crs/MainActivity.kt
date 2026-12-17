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

    /** Take Uri delivered by ACTION_VIEW (file managers, adb tests), at launch or later. */
    private val viewRequest = mutableStateOf<String?>(null)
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
        intent.data?.let { viewRequest.value = it.toString() }
        intent.getStringExtra(EXTRA_TAB)?.let { tabRequest.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) {
            viewRequest.value = intent?.data?.toString()
            tabRequest.value = intent?.getStringExtra(EXTRA_TAB)
        }
        getExternalFilesDir(null)  // app storage for proxies and exports (created on first launch)
        // Opt-in stage diagnostics for adb profiling (--ez crs_timing true).
        PipelineTiming.enabled = intent?.getBooleanExtra("crs_timing", false) == true
        SurfacePreview.enabled = intent?.getBooleanExtra("crs_surface", true) != false
        if (PipelineTiming.enabled) android.util.Log.i("PipelineTiming", "enabled=true")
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
                LaunchedEffect(requested) {
                    if (requested != null) { open = requested; projectId = null; viewRequest.value = null }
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
                if (!warmed && editing) {
                    BackHandler { rapidPreview = false; rapidSource = null; projectId = null; open = null }
                    WarmupScreen(warmProgress)
                } else when {
                    rapidPreview -> com.matthew.crs.rapidraw.RapidEditorScreen(onBack = { rapidPreview = false; rapidSource = null }, source = rapidSource?.let(Uri::parse))
                    projectId != null -> {
                        BackHandler { projectId = null }
                        com.matthew.crs.project.SequenceScreen(projectId!!, onBack = { projectId = null })
                    }
                    uri != null -> {
                        BackHandler { open = null }
                        com.matthew.crs.rapidraw.RapidEditorScreen(onBack = { open = null }, source = Uri.parse(uri),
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
                                    Tab.Photos -> com.matthew.crs.photo.PhotosScreen(onOpen = { open = it.toString() })
                                    Tab.Projects -> com.matthew.crs.project.ProjectsScreen(onOpen = { projectId = it })
                                    Tab.Exports -> com.matthew.crs.project.ExportsScreen()
                                } }
                            }
                        }
                    }
                }
                com.matthew.crs.project.CompactOriginalRemovalPrompt()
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
