// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import com.matthew.crs.rapidraw.*

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class Take(val uri: Uri, val name: String, val bytes: Long, val modified: Long) {
    val isVideo: Boolean get() = com.matthew.crs.project.ProjectMedia.isVideoName(name)
}
data class TakeCard(val thumb: Bitmap?, val info: ClipInfo?)

private const val PREFS = "gallery"
private const val VIDEO_TYPE = "MP4 / MOV"

internal object Thumbs {
    /** Pictures by size, not by count; what is known about a take stays. */
    val cache = object : LruCache<String, TakeCard>(24 shl 20) { override fun sizeOf(key: String, value: TakeCard) = value.thumb?.allocationByteCount ?: 64 }
    val infos = java.util.concurrent.ConcurrentHashMap<String, ClipInfo>()
    var options: GalleryOptions? = null
    fun put(key: String, card: TakeCard): TakeCard {
        val small = card.thumb?.let { if (it.config == Bitmap.Config.RGB_565) it else it.copy(Bitmap.Config.RGB_565, false) }
        card.info?.let { infos[key] = it }
        return TakeCard(small, card.info).also { cache.put(key, it) }
    }
    fun forget(key: String) { cache.remove(key) }
    /** Last listing per folder: returning to the gallery shows it at once, then refreshes. */
    val listings = HashMap<String, List<Take>>()
    /** Takes without a stored preview are developed: not a whole screen of them at once. */
    val loading = kotlinx.coroutines.sync.Semaphore(2)
}

/** One DocumentsContract query for name, size and date of every child (no per-file IPC). [videos]: MP4/MOV files too. */
internal fun listTakes(context: Context, tree: Uri, videos: Boolean = false): List<Take> {
    val parent = android.provider.DocumentsContract.getTreeDocumentId(tree)
    val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
    val cols = arrayOf(
        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        android.provider.DocumentsContract.Document.COLUMN_SIZE,
        android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )
    val out = ArrayList<Take>()
    context.contentResolver.query(children, cols, null, null, null)?.use { c ->
        while (c.moveToNext()) {
            val name = c.getString(1) ?: continue
            if (!name.endsWith(".craw", ignoreCase = true) && !(videos && com.matthew.crs.project.ProjectMedia.isVideoName(name) && !name.startsWith("."))) continue
            val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            out += Take(uri, name, c.getLong(2), c.getLong(3))
        }
    }
    return out.sortedByDescending { it.modified }
}

/** Disk cache of 480 px thumbnails + metadata, keyed by Uri, size and mtime. */
// v3: DualGreen / RapidRAW 1.7.3 development and CRAW RGB previews.
private fun diskKey(context: Context, take: Take) = Integer.toHexString(("v3|${take.uri}|${take.bytes}|${take.modified}" +
    if (take.isVideo) "|video|" + com.matthew.crs.project.SourceColor.saved(context, take.uri.toString()) else "").hashCode())

private fun readDisk(context: Context, take: Take): TakeCard? = runCatching {
    val dir = java.io.File(context.cacheDir, "thumbs")
    val json = java.io.File(dir, diskKey(context, take) + ".json").takeIf { it.exists() }?.readText() ?: return null
    val o = org.json.JSONObject(json)
    val info = ClipInfo(o.getInt("width"), o.getInt("height"), o.getInt("frames"), o.getDouble("fps"), o.getBoolean("rgb"),
        o.getString("camera"), o.getInt("iso"), o.getDouble("exposure"), o.getInt("audioRate"), o.getInt("audioChannels"),
        o.getInt("audioBits"), o.getLong("wavSize"), o.getBoolean("recovered"), o.optInt("codec"), o.optInt("bitDepth"),
        o.optString("make"), o.optString("model"), o.optJSONArray("neutral")?.let { a -> List(a.length()) { a.getDouble(it) } } ?: emptyList(),
        o.optString("video"))
    val jpg = java.io.File(dir, diskKey(context, take) + ".jpg")
    TakeCard(if (jpg.exists()) android.graphics.BitmapFactory.decodeFile(jpg.path, android.graphics.BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }) else null, info)
}.getOrNull()

private fun writeDisk(context: Context, take: Take, card: TakeCard) {
    runCatching {
        val i = card.info ?: return
        val dir = java.io.File(context.cacheDir, "thumbs").apply { mkdirs() }
        card.thumb?.let { b -> java.io.File(dir, diskKey(context, take) + ".jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
        java.io.File(dir, diskKey(context, take) + ".json").writeText(org.json.JSONObject().apply {
            put("width", i.width); put("height", i.height); put("frames", i.frames); put("fps", i.fps); put("rgb", i.rgb)
            put("camera", i.camera); put("iso", i.iso); put("exposure", i.exposureSeconds); put("audioRate", i.audioRate)
            put("audioChannels", i.audioChannels); put("audioBits", i.audioBits); put("wavSize", i.wavSize); put("recovered", i.recovered)
            put("codec", i.codec); put("bitDepth", i.bitDepth); put("make", i.make); put("model", i.model); put("video", i.video)
            put("neutral", org.json.JSONArray(i.neutral))
        }.toString())
    }
}

/** Preview stored in the take (THMB), as JPEG or CRAW RGB; no RAW decode. Null for takes recorded without one. */
private fun embeddedThumb(context: Context, uri: Uri, clip: CrawClip): Bitmap? = runCatching {
    context.contentResolver.openInputStream(SourceAliases.resolve(context, uri))?.use { CrawPreview.read(it) }
        ?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
        ?: clip.embeddedPreview()
}.getOrNull()

private fun renderThumb(clip: CrawClip): Bitmap? {
    val full = clip.newPreviewBitmap()
    try {
        if (clip.info.frames <= 0 || !clip.render(0, full)) return null
        val w = 480
        return Bitmap.createScaledBitmap(full, w, (w.toLong() * full.height / full.width).toInt().coerceAtLeast(1), true)
    } finally {
        full.recycle()
    }
}

private suspend fun card(context: Context, take: Take): TakeCard = Thumbs.cache.get(take.uri.toString())
    ?: Thumbs.loading.withPermit { withContext(Dispatchers.IO) { loadCard(context, take) } }

/** Embedded preview or developed first frame, plus metadata. */
internal fun loadCard(context: Context, take: Take): TakeCard {
    val uri = take.uri
    Thumbs.cache.get(uri.toString())?.let { return it }
    readDisk(context, take)?.let { return Thumbs.put(uri.toString(), it) }
    val card = if (take.isVideo) videoCard(context, uri) else CrawClip.open(context, uri)?.use { clip ->
        TakeCard(embeddedThumb(context, uri, clip) ?: renderThumb(clip), clip.info)
    } ?: TakeCard(null, null)
    writeDisk(context, take, card)
    return Thumbs.put(uri.toString(), card)
}

/** The first frame with its log taken out, as the editor shows it ungraded. */
private fun videoCard(context: Context, uri: Uri): TakeCard {
    val asset = runCatching { com.matthew.crs.project.ProjectMedia.importVideo(context, uri) }
        .onFailure { android.util.Log.w("Gallery", "Cannot read video $uri", it) }.getOrNull() ?: return TakeCard(null, null)
    val probe = com.matthew.crs.project.EncodedVideoSource.probe(context, uri, asset.name)
    val info = ClipInfo(asset.width, asset.height, asset.frames, asset.fps, false, "", 0, 0.0,
        if (asset.hasAudio) 48000 else 0, 2, 16, 0, false, bitDepth = probe.bits, video = probe.codec)
    val picture = runCatching { com.matthew.crs.project.EncodedVideoSource(context, asset, proxy = true, proxyEdge = 640).use { it.picture(0) } }
        .onFailure { android.util.Log.w("Gallery", "Cannot decode video $uri", it) }.getOrNull()
    return TakeCard(picture, info)
}

fun formatDuration(seconds: Double): String {
    val s = seconds.toInt()
    return "%d:%02d".format(s / 60, s % 60)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(onOpen: (Uri) -> Unit, onOpenProject: (String) -> Unit = {}, onNewEditor: () -> Unit = {}) {
    val context = LocalContext.current
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    // System bars are hidden app-wide (MainActivity): full-screen look.
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var presetFor by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(Unit) { SettingsClipboard.load(context); LibraryMarks.load(context) }
    var folders by remember { mutableStateOf(LibraryFolders.list(context, PREFS)) }
    var unavailable by remember { mutableStateOf(emptySet<Uri>()) }
    var foldersSheet by remember { mutableStateOf(false) }
    val tree = folders.firstOrNull()
    var takes by remember { mutableStateOf<List<Take>?>(tree?.let { Thumbs.listings[it.toString()] }) }
    var exportJobs by remember { mutableStateOf(false) }
    var libraryMenu by remember { mutableStateOf(false) }
    var dngPicker by remember { mutableStateOf(false) }
    var compactUris by remember { mutableStateOf<List<Uri>?>(null) }
    var compactPicker by remember { mutableStateOf(false) }
    var dngUris by remember { mutableStateOf<List<Uri>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf(Thumbs.options ?: GalleryOptions.load(context, "takes")) }
    LaunchedEffect(options) { Thumbs.options = options }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var deleteSelected by remember { mutableStateOf(false) }
    var resetSelected by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(selected.isNotEmpty()) { selected = emptySet() }
    var sortSheet by remember { mutableStateOf(false) }
    // Long-press menu and what it opens.
    var menuFor by remember { mutableStateOf<Take?>(null) }
    var infoFor by remember { mutableStateOf<Take?>(null) }
    var exportFor by remember { mutableStateOf<Take?>(null) }
    var projectFor by remember { mutableStateOf<Take?>(null) }
    var deleteFor by remember { mutableStateOf<Take?>(null) }
    var added by remember { mutableStateOf<String?>(null) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var about by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    /** RAW Lite captures cannot be edited as they are: opening one offers the conversion. */
    fun openTake(uri: Uri) {
        scope.launch {
            val lite = Thumbs.infos[uri.toString()]?.isRawLite ?: withContext(Dispatchers.IO) { CrawClip.open(context, uri)?.use { it.info.isRawLite } == true }
            if (lite) compactUris = listOf(uri) else onOpen(uri)
        }
    }
    val browseCompact = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if(uris.isNotEmpty()) compactUris=uris
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                folders = LibraryFolders.add(context, PREFS, uri)
                refresh++
            }.onFailure { error = "Cannot access this folder. Please choose it again." }
        }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            openTake(uri)
        }
    }
    LaunchedEffect(folders, refresh, SourceAliases.revision) {
        val all = folders
        if (all.isEmpty()) { takes = null; return@LaunchedEffect }
        error = null
        val results = withContext(Dispatchers.IO) { all.associateWith { runCatching { listTakes(context, it, videos = true) } } }
        unavailable = results.filterValues { it.isFailure }.keys
        if (unavailable.size == all.size) { error = "This folder is unavailable. Choose the folder again to restore access."; return@LaunchedEffect }
        val list = results.values.flatMap { it.getOrDefault(emptyList()) }.distinctBy { it.uri }.sortedByDescending { it.modified }
        takes = list; Thumbs.listings[all.first().toString()] = list
    }
    // Duration sort and the RAW/RGB/audio filters need each take's metadata:
    // loaded in the background (disk-cached after the first time) only then.
    val needInfo = options.sort == GallerySort.Length || options.types.isNotEmpty()
    val infos by produceState(emptyMap<String, ClipInfo?>(), takes, needInfo) {
        if (!needInfo) return@produceState
        val list = takes.orEmpty()
        val out = HashMap<String, ClipInfo?>()
        list.forEach { t -> out[t.uri.toString()] = Thumbs.infos[t.uri.toString()] }
        value = out.toMap()
        list.filter { out[it.uri.toString()] == null }.forEach { t ->
            out[t.uri.toString()] = card(context, t).info
            value = out.toMap()
        }
    }
    val edited by produceState(emptySet<String>(), takes, options.edited != null, refresh) {
        if (options.edited != null) value = withContext(Dispatchers.IO) { editedAmong(context, takes.orEmpty().map { it.uri.toString() }) }
    }
    val filtered by remember { derivedStateOf {
        options.arrange(takes.orEmpty().filter { it.name.contains(query, ignoreCase = true) }, { LibraryMarks.of(it.uri.toString()) },
            { it.uri.toString() in edited }, { t -> infos[t.uri.toString()]?.let { i -> setOfNotNull(if (i.isVideo) VIDEO_TYPE else if (i.rgb) "Binned RGB" else "Bayer RAW", "With Audio".takeIf { _ -> i.hasAudio }) } },
            { it.name }, { it.modified }, { it.bytes }, { infos[it.uri.toString()]?.durationSeconds ?: -1.0 })
    } }
    @Composable fun Search(modifier: Modifier) {
        Row(modifier.height(if (landscape) 34.dp else 40.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Search, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            BasicTextField(value = query, onValueChange = { query = it }, singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.weight(1f), decorationBox = { field ->
                    Box {
                        if (query.isEmpty()) Text("Search Captures", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        field()
                    }
                })
            if (query.isNotEmpty()) IconButton(onClick = { query = "" }, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.Close, "Clear Search", Modifier.size(14.dp))
            }
        }
    }
    @Composable fun Sort() {
        if (tree != null) TextButton(onClick = { sortSheet = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Icon(if (options.filters == 0) Icons.AutoMirrored.Filled.Sort else Icons.Default.FilterList, null, Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp)); Text(if (options.filters == 0) "View" else "View · ${options.filters}", fontSize = 12.sp)
        }
    }
    val subtitle = if (tree == null) "Your footage. Ready to develop." else
        "${takes?.size ?: 0} captures · ${if (folders.size == 1) LibraryFolders.name(folders[0]) else "${folders.size} folders"}" +
            (if (unavailable.isNotEmpty()) " · ${unavailable.size} unavailable" else "")
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides if (landscape) 36.dp else 40.dp) {
    Scaffold(topBar = {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .height(if (landscape) 40.dp else 52.dp).padding(start = 16.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Cinematic RAW Studio", fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                // Projects and Exports are bottom-navigation tabs (MainActivity).
                FilledTonalButton(onClick = { pickFile.launch(arrayOf("*/*")) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp), modifier = Modifier.height(32.dp)) {
                    Icon(Icons.Default.Add, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Open", fontSize = 12.sp)
                }
                Box {
                    IconButton(onClick = { libraryMenu = true }, modifier = Modifier.size(36.dp)) { Icon(Icons.Default.MoreVert, "Library Options", Modifier.size(20.dp)) }
                    DropdownMenu(libraryMenu, { libraryMenu = false }) {
                        DropdownMenuItem(text = { Text(if (folders.isEmpty()) "Choose Captures Folder" else "Captures Folders") }, leadingIcon = { Icon(Icons.Default.FolderOpen, null) },
                            onClick = { libraryMenu = false; if (folders.isEmpty()) pickFolder.launch(null) else foldersSheet = true })
                        DropdownMenuItem(text = { Text("Convert Captures to CRAW Dense") }, leadingIcon = { Icon(Icons.Default.Archive, null) },
                            onClick = { libraryMenu = false; compactPicker = true })
                        DropdownMenuItem(text = { Text("New Editor Preview") }, onClick = { libraryMenu = false; onNewEditor() })
                        DropdownMenuItem(text = { Text("Appearance, About & Licenses") }, leadingIcon = { Icon(Icons.Default.Info, null) },
                            onClick = { libraryMenu = false; about = true })
                        DropdownMenuItem(text = { Text("Refresh Library") }, enabled = tree != null,
                            leadingIcon = { Icon(Icons.Default.Refresh, null) }, onClick = { libraryMenu = false; refresh++ })
                    }
                }
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(if (landscape) 48.dp else 62.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Library", fontSize = if (landscape) 14.sp else 20.sp, fontWeight = FontWeight.Medium)
                    Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (landscape && tree != null && !takes.isNullOrEmpty()) {
                    Search(Modifier.width(200.dp))
                    Spacer(Modifier.width(8.dp))
                }
                TextButton(onClick = { dngPicker = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("CinemaDNG", fontSize = 11.sp) }
                Sort()
            }
            if (!landscape && tree != null && !takes.isNullOrEmpty()) {
                Search(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                Spacer(Modifier.height(4.dp))
            }
            if (selected.isNotEmpty()) SelectionBar(selected, filtered.size, onAll = { selected = filtered.map { it.uri.toString() }.toSet() }, onClose = { selected = emptySet() },
                onPaste = SettingsClipboard.copied?.let { copied -> {
                    val keys = selected; selected = emptySet()
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            // RGB takes are not graded.
                            takes.orEmpty().filter { it.uri.toString() in keys }.forEach { t -> if (card(context, t).info?.rgb == false) RapidGradeStore.save(context, t.uri.toString(), copied.grade()) }
                        }
                        refresh++
                    }
                } }, onPreset = { presetFor = selected }, onReset = { resetSelected = true }, onDelete = { deleteSelected = true })
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    error != null -> Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.FolderOff, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
                        Text(error!!, Modifier.padding(vertical = 16.dp))
                        Button(onClick = { pickFolder.launch(null) }) { Text("Choose Folder") }
                    }
                    tree == null -> Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                            Icon(Icons.Default.Movie, null, Modifier.padding(24.dp).size(48.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                        Text("Start with a Capture", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 24.dp))
                        Text("Open a .craw, MP4 or MOV file, or choose the folder with your captures.", fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                        Button(onClick = { pickFolder.launch(null) }, modifier = Modifier.padding(top = 20.dp)) {
                            Icon(Icons.Default.FolderOpen, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Choose Captures Folder")
                        }
                    }
                    takes == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    filtered.isEmpty() -> Text(if (options.filters > 0) "No captures match the filters" else if (query.isBlank()) "No .craw, MP4 or MOV files in this folder" else "No captures match “$query”",
                        Modifier.align(Alignment.Center).padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> LazyVerticalGrid(columns = GridCells.Adaptive(listOf(110.dp, if (landscape) 240.dp else 170.dp, 320.dp)[options.size]),
                        contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(filtered, key = { it.uri.toString() }) { take ->
                            val key = take.uri.toString()
                            fun toggle() { selected = if (key in selected) selected - key else selected + key }
                            TakeTile(take, options, key in selected, onLongClick = { if (selected.isEmpty()) menuFor = take else toggle() }) {
                                if (selected.isEmpty()) openTake(take.uri) else toggle()
                            }
                        }
                    }
                }
            }
        }
    }
    }
    if (exportJobs) com.matthew.crs.project.ExportPanel(onDismiss = { exportJobs = false })
    if (foldersSheet) FoldersSheet("Captures Folders", folders, unavailable, onAdd = { foldersSheet = false; pickFolder.launch(null) },
        onRemove = { folders = LibraryFolders.remove(context, PREFS, it); if (folders.isEmpty()) foldersSheet = false }, onDismiss = { foldersSheet = false })
    if (about) AboutSheet(onDismiss = { about = false })
    if (sortSheet) GalleryOptionsSheet(options, GallerySort.entries, listOf("Bayer RAW", "Binned RGB", VIDEO_TYPE, "With Audio"),
        onChange = { options = it; it.save(context, "takes") }, onDismiss = { sortSheet = false })
    if (resetSelected) ConfirmDialog("Reset Edits?", "The grades of ${selected.size} captures are removed. The recordings are not changed.", "Reset", { resetSelected = false }) {
        val keys = selected; selected = emptySet()
        scope.launch { withContext(Dispatchers.IO) { keys.forEach { RapidGradeStore.delete(context, it) } }; refresh++ }
    }
    if (deleteSelected) {
        val doomed = takes.orEmpty().filter { it.uri.toString() in selected }
        ConfirmDialog("Delete ${doomed.size} Captures?", "%.1f GB will be deleted from the folder. This cannot be undone.".format(doomed.sumOf { it.bytes } / 1e9), "Delete", { deleteSelected = false }) {
            selected = emptySet()
            scope.launch {
                val failed = withContext(Dispatchers.IO) { doomed.filter { t -> runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, t.uri) }.getOrDefault(false).not() } }
                val gone = (doomed - failed.toSet()).map { it.uri.toString() }
                LibraryMarks.change(context, gone) { Mark() }
                gone.forEach { Thumbs.cache.remove(it) }
                if (failed.isNotEmpty()) deleteError = "Cannot delete ${failed.size} of ${doomed.size} captures."
                refresh++
            }
        }
    }
    menuFor?.let { take ->
        TakeActionsSheet(take, onDismiss = { menuFor = null },
            onEdit = { menuFor = null; openTake(take.uri) },
            onSelect = { menuFor = null; selected = setOf(take.uri.toString()) },
            onInfo = { menuFor = null; infoFor = take },
            onExport = { menuFor = null; exportFor = take },
            onExportDng = { menuFor = null; dngUris = listOf(take.uri) },
            onCompact = { menuFor = null; compactUris = listOf(take.uri) },
            onAddToProject = { menuFor = null; projectFor = take },
            onDelete = { menuFor = null; deleteFor = take },
            // Copied settings onto this take (keeps its RAW corrections); RGB takes are not graded.
            onPaste = SettingsClipboard.copied?.takeIf { Thumbs.infos[take.uri.toString()]?.rgb != true }?.let { copied -> {
                menuFor = null
                val key = take.uri.toString()
                RapidGradeStore.save(context, key, copied.grade())
            } },
            onPreset = if (Thumbs.infos[take.uri.toString()]?.rgb == true) null else ({ menuFor = null; presetFor = setOf(take.uri.toString()) }))
    }
    presetFor?.let { keys ->
        com.matthew.crs.rapidraw.PresetSheet({ presetFor = null }) { preset ->
            presetFor = null; selected = emptySet()
            scope.launch {
                val failed = withContext(Dispatchers.IO) {
                    // RGB takes are not graded.
                    val bayer = takes.orEmpty().filter { it.uri.toString() in keys && card(context, it).info?.rgb == false }.map { it.uri.toString() }
                    com.matthew.crs.rapidraw.EditPresets.applyTo(context, preset, bayer) + keys.size - bayer.size
                }
                if (failed > 0) android.widget.Toast.makeText(context, "The preset was not applied to $failed of ${keys.size} captures. Binned RGB captures are not graded.", android.widget.Toast.LENGTH_LONG).show()
                refresh++
            }
        }
    }
    infoFor?.let { take -> TakeInfoSheet(take, Thumbs.infos[take.uri.toString()], onDismiss = { infoFor = null }) }
    exportFor?.let { take ->
        com.matthew.crs.project.ExportPanel(prepare = {
            singleTakeProject(context, take.uri, RapidGradeSnapshot((RapidGradeStore.load(context, take.uri.toString(), RapidDefaults.schema) ?: RapidDefaults.grade(take.isVideo)).encode()))
        }, onDismiss = { exportFor = null })
    }
    projectFor?.let { take ->
        AddToProjectDialog(take, onDismiss = { projectFor = null }, onAdded = { id -> projectFor = null; added = id })
    }
    added?.let { id ->
        AlertDialog(onDismissRequest = { added = null }, title = { Text("Added to Project") },
            confirmButton = { TextButton(onClick = { added = null; onOpenProject(id) }) { Text("Open Project") } },
            dismissButton = { TextButton(onClick = { added = null }) { Text("Stay Here") } })
    }
    deleteFor?.let { take ->
        AlertDialog(onDismissRequest = { deleteFor = null }, title = { Text("Delete Capture?") },
            text = { Text("“${take.name}” (%.1f GB) will be deleted from the folder. This cannot be undone.".format(take.bytes / 1e9)) },
            confirmButton = { TextButton(onClick = {
                deleteFor = null
                runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, take.uri) }
                    .onSuccess { Thumbs.cache.remove(take.uri.toString()); takes = takes?.filterNot { it.uri == take.uri }; refresh++ }
                    .onFailure { deleteError = "Cannot delete this capture. If the folder was chosen in an older version, choose it again (Library Options) to allow changes." }
            }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("Cancel") } })
    }
    deleteError?.let { msg -> AlertDialog(onDismissRequest = { deleteError = null }, text = { Text(msg) },
        confirmButton = { TextButton(onClick = { deleteError = null }) { Text("OK") } }) }
    val browseDng = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri -> runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            dngUris = uris
        }
    }
    if (dngPicker) com.matthew.crs.project.LibraryTakesDialog(onDismiss = { dngPicker = false },
        onPick = { dngPicker = false; dngUris = it }, onBrowse = { dngPicker = false; browseDng.launch(arrayOf("*/*")) }, title = "Select Captures for CinemaDNG", action = "Select")
    if(compactPicker) com.matthew.crs.project.LibraryTakesDialog(onDismiss={compactPicker=false},onPick={compactPicker=false;compactUris=it},onBrowse={compactPicker=false;browseCompact.launch(arrayOf("*/*"))},title="Select Captures to Convert",action="Select")
    compactUris?.let {com.matthew.crs.project.CompactPanel(it,onDismiss={compactUris=null;refresh++})}
    dngUris?.let { com.matthew.crs.project.CinemaDngPanel(it, onDismiss = { dngUris = null }) }

}

/** Thumbnail with codec/RGB/audio and duration badges; tap opens, long press shows the take's actions. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TakeTile(take: Take, options: GalleryOptions, selected: Boolean, onLongClick: () -> Unit, onClick: () -> Unit) {
    val context = LocalContext.current
    val card by produceState<TakeCard?>(initialValue = Thumbs.cache.get(take.uri.toString()), take.uri) {
        if (value == null) value = card(context, take)
    }
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    Column(Modifier.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surface)
        .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
        .combinedClickable(onClick = onClick, onLongClickLabel = "Capture Actions", onLongClick = {
            haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); onLongClick()
        })) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), contentAlignment = Alignment.Center) {
            val thumb = card?.thumb
            if (thumb != null) Image(thumb.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = if (options.whole) ContentScale.Fit else ContentScale.Crop)
            else Icon(Icons.Default.Movie, null, tint = Color.DarkGray)
            MarkBadge(LibraryMarks.of(take.uri.toString()), Modifier.align(Alignment.TopEnd).padding(6.dp))
            card?.info?.takeIf { options.size > 0 }?.let { i ->
                Row(Modifier.align(Alignment.TopStart).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (i.isVideo) Badge(i.video, accent = true) else Badge(if (i.rgb) "RGB" else "RAW", accent = !i.rgb)
                    if (i.codecName.isNotEmpty()) Badge(i.codecName.uppercase())
                    if (i.hasAudio) Badge("♪")
                }
                Badge(formatDuration(i.durationSeconds), Modifier.align(Alignment.BottomEnd).padding(6.dp))
                if (i.recovered) Badge("RECOVERED", Modifier.align(Alignment.BottomStart).padding(6.dp))
            }
        }
        if (options.details) Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(com.matthew.crs.project.ProjectMedia.title(take.name), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
            val i = card?.info
            Text(
                if (i == null) "%.1f GB".format(take.bytes / 1e9)
                else "${i.width}×${i.height} · %s fps · %.1f GB".format("%.3f".format(i.fps).trimEnd('0').trimEnd('.'), take.bytes / 1e9),
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
            )
        }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier = Modifier, accent: Boolean = false) {
    Text(text, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.4.sp,
        color = if (accent) MaterialTheme.colorScheme.onPrimary else Color.White,
        modifier = modifier.background(if (accent) MaterialTheme.colorScheme.primary else Color(0xB3000000), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp))
}
