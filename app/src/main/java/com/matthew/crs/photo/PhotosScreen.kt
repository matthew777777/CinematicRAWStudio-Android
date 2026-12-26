// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.photo

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matthew.crs.*
import com.matthew.crs.rapidraw.EditPresets
import com.matthew.crs.rapidraw.PresetSheet
import com.matthew.crs.rapidraw.RapidGradeStore
import kotlinx.coroutines.*

/** Photography: RAW photos of any camera and frames taken out of CRAW takes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun PhotosScreen(onOpen: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photos by remember { mutableStateOf(PhotoLibrary.latest) }
    var folders by remember { mutableStateOf(PhotoLibrary.folders(context)) }
    var foldersSheet by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var actions by remember { mutableStateOf<Photo?>(null) }
    var info by remember { mutableStateOf<Photo?>(null) }
    var remove by remember { mutableStateOf<Photo?>(null) }
    var copying by remember { mutableStateOf<Photo?>(null) }
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var options by remember { mutableStateOf(PhotoLibrary.options ?: GalleryOptions.load(context, "photos")) }
    var optionsSheet by remember { mutableStateOf(false) }
    var noiseRemoval by remember { mutableStateOf(NoiseRemoval.load(context)) }
    var choosingNoise by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var deleteSelected by remember { mutableStateOf(false) }
    var resetSelected by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(selected.isNotEmpty()) { selected = emptySet() }
    var presetFor by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(Unit) { SettingsClipboard.load(context); LibraryMarks.load(context) }
    LaunchedEffect(options) { PhotoLibrary.options = options }
    fun type(photo: Photo) = photo.type
    val edited by produceState(emptySet<String>(), photos, options.edited != null, PhotoThumbs.revision.intValue) {
        if (options.edited != null) value = withContext(Dispatchers.IO) { editedAmong(context, photos.orEmpty().map { it.uri.toString() }) }
    }
    val shown by remember { derivedStateOf {
        options.arrange(photos.orEmpty().filter { it.name.contains(query, ignoreCase = true) }, { LibraryMarks.of(it.uri.toString()) },
            { it.uri.toString() in edited }, { setOf(type(it)) }, { it.name }, { it.modified }, { it.bytes })
    } }
    LaunchedEffect(folders, refresh) {
        val found = withContext(Dispatchers.IO) { PhotoLibrary.list(context) }
        val missing = PhotoLibrary.unavailable.size
        message = if (missing == 0) null else if (missing == 1) "One photo folder is unavailable. Remove it and add it again (Photo Options → Photo Folders)." else "$missing photo folders are unavailable. Remove them and add them again (Photo Options → Photo Folders)."
        photos = found.getOrElse {
            message = "The photo folder is unavailable. Choose it again to see its photos."
            withContext(Dispatchers.IO) { PhotoLibrary.listWithoutFolder(context) }
        }
        PhotoLibrary.latest = photos
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val skipped = withContext(Dispatchers.IO) { PhotoLibrary.import(context, uris) }
            message = if (skipped.isEmpty()) null else "Not RAW photos: ${skipped.joinToString()}"
            refresh++
            if (uris.size == 1 && skipped.isEmpty()) onOpen(uris.single())
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching { PhotoLibrary.addFolder(context, uri) }
            .onSuccess { folders = it; message = null; refresh++ }.onFailure { message = "Cannot access this folder. Please choose it again." }
    }
    val saveCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/x-adobe-dng")) { target ->
        val photo = copying; copying = null
        if (target != null && photo != null) scope.launch {
            message = withContext(Dispatchers.IO) { runCatching {
                context.contentResolver.openInputStream(photo.uri)!!.use { input -> context.contentResolver.openOutputStream(target)!!.use { input.copyTo(it) } }
            } }.fold({ "Saved the DNG" }, { "Cannot save the DNG: ${it.message}" })
        }
    }
    val import = { pickFiles.launch(arrayOf("*/*")) }
    Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal), topBar = {
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Photos", style = MaterialTheme.typography.titleLarge)
                Text(photos?.let { if (it.isEmpty()) "RAW photos of any camera" else "${it.size} RAW ${if (it.size == 1) "photo" else "photos"}" } ?: " ",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FilledTonalButton(import) { Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Import") }
            IconButton({ optionsSheet = true }) {
                BadgedBox({ if (options.filters > 0) Badge { Text("${options.filters}") } }) { Icon(Icons.Default.FilterList, "View Options") }
            }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Photo Options") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(if (folders.isEmpty()) "Choose Photo Folder" else "Photo Folders") }, { menu = false; if (folders.isEmpty()) pickFolder.launch(null) else foldersSheet = true }, leadingIcon = { Icon(Icons.Default.FolderOpen, null) })
                    DropdownMenuItem({ Text("Noise Removal: ${noiseRemoval.title}") }, { menu = false; choosingNoise = true }, leadingIcon = { Icon(Icons.Default.Tune, null) })
                    DropdownMenuItem({ Text("Refresh") }, { menu = false; refresh++ }, leadingIcon = { Icon(Icons.Default.Refresh, null) })
                }
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            message?.let { text ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); TextButton({ message = null }) { Text("Dismiss") }
                }
            }
            if (selected.isNotEmpty()) SelectionBar(selected, shown.size, onAll = { selected = shown.map { it.uri.toString() }.toSet() }, onClose = { selected = emptySet() },
                onPaste = SettingsClipboard.copied?.let { copied -> {
                    val keys = selected; selected = emptySet()
                    scope.launch { withContext(Dispatchers.IO) { keys.forEach { RapidGradeStore.save(context, it, copied.grade()); PhotoThumbs.forget(context, Uri.parse(it)) } } }
                } }, onPreset = { presetFor = selected }, onReset = { resetSelected = true },
                // Photos of the folder belong to the folder.
                onDelete = if (photos.orEmpty().any { it.uri.toString() in selected && it.origin == PhotoOrigin.Folder }) null else ({ deleteSelected = true }))
            else if (!photos.isNullOrEmpty()) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 8.dp), singleLine = true,
                placeholder = { Text("Search Photos") }, leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Default.Close, "Clear Search") } })
            val list = photos
            when {
                list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                list.isEmpty() -> Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                    Icon(Icons.Default.PhotoCamera, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("Edit RAW Photos", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleLarge)
                    Text("Import DNG, CR3, NEF, ARW, RAF and other camera files, or open a capture and choose “Edit Frame as Photo”.",
                        Modifier.padding(top = 8.dp, bottom = 20.dp).widthIn(max = 360.dp), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(import) { Text("Import Photos") }
                    TextButton({ pickFolder.launch(null) }) { Text("Choose Photo Folder") }
                }
                shown.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Text(if (options.filters > 0) "No photos match the filters" else "No photos match “$query”", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                else -> LazyVerticalGrid(GridCells.Adaptive(listOf(80.dp, 112.dp, 180.dp)[options.size]), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(shown, key = { it.uri.toString() }) { photo ->
                        val key = photo.uri.toString()
                        fun toggle() { selected = if (key in selected) selected - key else selected + key }
                        PhotoTile(photo, options, key in selected, { if (selected.isEmpty()) actions = photo else toggle() }) { if (selected.isEmpty()) onOpen(photo.uri) else toggle() }
                    }
                }
            }
        }
    }
    actions?.let { photo ->
        ModalBottomSheet({ actions = null }, containerColor = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(bottom = 24.dp)) {
                Text(photo.name, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
                MarkEditor(listOf(photo.uri.toString()))
                SheetAction(Icons.Default.Tune, "Edit", { actions = null; onOpen(photo.uri) })
                SheetAction(Icons.Default.CheckCircle, "Select", { actions = null; selected = setOf(photo.uri.toString()) })
                SettingsClipboard.copied?.let { copied -> SheetAction(Icons.Default.ContentPaste, "Paste Settings", {
                    actions = null
                    scope.launch { withContext(Dispatchers.IO) { RapidGradeStore.save(context, photo.uri.toString(), copied.grade()); PhotoThumbs.forget(context, photo.uri) } }
                }) }
                SheetAction(Icons.Default.AutoAwesome, "Apply Preset", { actions = null; presetFor = setOf(photo.uri.toString()) })
                if (photo.origin == PhotoOrigin.Frame && photo.name.endsWith(".dng")) SheetAction(Icons.Default.Save, "Save DNG", { actions = null; copying = photo; saveCopy.launch(photo.name) })
                SheetAction(Icons.Default.Info, "Info", { actions = null; info = photo })
                if (photo.origin != PhotoOrigin.Folder) SheetAction(Icons.Default.DeleteOutline,
                    if (photo.origin == PhotoOrigin.Frame) "Delete Photo" else "Remove from Photos", { actions = null; remove = photo }, danger = true)
            }
        }
    }
    if (choosingNoise) AlertDialog({ choosingNoise = false }, title = { Text("Noise Removal") },
        text = { Column {
            Text("For RAW photos opened from now on, when the phone's GPU can run our own demosaic.", style = MaterialTheme.typography.bodyMedium)
            NoiseRemoval.entries.forEach { choice ->
                val pick = { noiseRemoval = choice; choice.save(context); choosingNoise = false }
                Row(Modifier.fillMaxWidth().clickable(onClick = pick).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(choice == noiseRemoval, pick)
                    Column(Modifier.padding(start = 8.dp)) { Text(choice.title); Text(choice.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        } }, confirmButton = { TextButton({ choosingNoise = false }) { Text("Close") } })
    if (optionsSheet) GalleryOptionsSheet(options, GallerySort.entries - GallerySort.Length, photos.orEmpty().map(::type).distinct().sorted(),
        onChange = { options = it; it.save(context, "photos") }, onDismiss = { optionsSheet = false })
    if (resetSelected) ConfirmDialog("Reset Edits?", "The edits of ${selected.size} photos are removed. The files are not changed.", "Reset", { resetSelected = false }) {
        val keys = selected; selected = emptySet()
        scope.launch { withContext(Dispatchers.IO) { keys.forEach { RapidGradeStore.delete(context, it); PhotoThumbs.forget(context, Uri.parse(it)) } } }
    }
    if (deleteSelected) {
        val doomed = photos.orEmpty().filter { it.uri.toString() in selected }; val frames = doomed.count { it.origin == PhotoOrigin.Frame }
        ConfirmDialog("Remove ${doomed.size} Photos?", (if (frames > 0) "$frames stored in the app are deleted with their edits; the captures or files they came from stay. " else "") +
            (if (frames < doomed.size) "Imported files stay where they are." else ""), "Remove", { deleteSelected = false }) {
            selected = emptySet()
            scope.launch {
                withContext(Dispatchers.IO) { runCatching { doomed.forEach { PhotoLibrary.remove(context, it) } } }
                    .onSuccess { LibraryMarks.change(context, doomed.map { it.uri.toString() }) { Mark() } }.onFailure { message = it.message }
                refresh++
            }
        }
    }
    presetFor?.let { keys ->
        PresetSheet({ presetFor = null }) { preset ->
            presetFor = null; selected = emptySet()
            scope.launch {
                val failed = withContext(Dispatchers.IO) { EditPresets.applyTo(context, preset, keys).also { keys.forEach { PhotoThumbs.forget(context, Uri.parse(it)) } } }
                message = if (failed == 0) null else "Cannot apply the preset to $failed of ${keys.size} photos."
            }
        }
    }
    if (foldersSheet) FoldersSheet("Photo Folders", folders, PhotoLibrary.unavailable, onAdd = { foldersSheet = false; pickFolder.launch(null) },
        onRemove = { folders = PhotoLibrary.removeFolder(context, it); if (folders.isEmpty()) foldersSheet = false }, onDismiss = { foldersSheet = false })
    info?.let { PhotoInfoSheet(it) { info = null } }
    remove?.let { photo ->
        val frame = photo.origin == PhotoOrigin.Frame
        AlertDialog({ remove = null }, title = { Text(if (frame) "Delete Photo?" else "Remove from Photos?") },
            text = { Text(if (frame) "This photo and its edits are deleted. The capture or file it came from stays." else "The file itself stays where it is.") },
            confirmButton = { TextButton({
                remove = null
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { PhotoLibrary.remove(context, photo) } }.onFailure { message = it.message }
                    refresh++
                }
            }) { Text(if (frame) "Delete" else "Remove", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ remove = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun PhotoTile(photo: Photo, options: GalleryOptions, selected: Boolean, onLongClick: () -> Unit, onClick: () -> Unit) {
    val context = LocalContext.current
    val revision = PhotoThumbs.revision.intValue
    var failed by remember(photo.uri) { mutableStateOf(false) }
    val thumb by produceState(PhotoThumbs.cached(photo.uri), photo.uri, revision) {
        value = PhotoThumbs.load(context, photo.uri)
        failed = value == null
    }
    Box(Modifier.aspectRatio(1f).then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)) else Modifier).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
        .combinedClickable(onClickLabel = "Edit ${photo.name}", onLongClickLabel = "Photo Actions", onLongClick = onLongClick, onClick = onClick), contentAlignment = Alignment.Center) {
        val picture = thumb
        if (picture != null) Image(picture.asImageBitmap(), photo.name, Modifier.fillMaxSize().padding(if (selected) 3.dp else 0.dp), contentScale = if (options.whole) ContentScale.Fit else ContentScale.Crop)
        else if (failed) Icon(Icons.Default.BrokenImage, photo.name, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        MarkBadge(LibraryMarks.of(photo.uri.toString()), Modifier.align(Alignment.TopEnd).padding(6.dp))
        if (options.details) Text(photo.type.uppercase(),
            Modifier.align(Alignment.BottomStart).padding(6.dp).background(Color(0xB3000000), RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
            color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PhotoInfoSheet(photo: Photo, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val info by produceState<Result<PhotoInfo>?>(null, photo.uri) {
        value = withContext(Dispatchers.IO) { runCatching { synchronized(RawPhoto.decoding) { RawPhoto.open(context, photo.uri).use { it.info } } } }
    }
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp).verticalScroll(rememberScrollState())) {
            Text(photo.name, style = MaterialTheme.typography.titleMedium)
            val found = info
            if (found == null) { Text("Reading photo…", Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant); return@Column }
            found.onFailure { LaunchedEffect(it) { com.matthew.crs.Log.w("Photos", "Cannot read a photo", it) }; Text(it.message ?: "Cannot read this photo", Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error) }
            found.onSuccess { i ->
                SheetGroup("PICTURE")
                SheetRow("Resolution", "${i.width} × ${i.height} (%.1f MP)".format(i.megapixels))
                SheetRow("Sensor", i.sensor)
                if (photo.bytes > 0) SheetRow("File Size", "%.1f MB".format(photo.bytes / 1e6))
                SheetGroup("CAPTURE")
                if (i.camera.isNotBlank()) SheetRow("Camera", i.camera)
                if (i.lens.isNotBlank()) SheetRow("Lens", i.lens)
                i.iso?.let { SheetRow("ISO", "$it") }
                i.exposureSeconds?.let { SheetRow("Shutter", shutter(it)) }
                i.aperture?.let { SheetRow("Aperture", "f/%.1f".format(it)) }
                i.focalLength?.let { SheetRow("Focal Length", "%.0f mm".format(it)) }
                i.taken?.let { SheetRow("Taken", it) }
                SheetRow("As-Shot White", "%.0f K".format(i.temperature))
            }
        }
    }
}
