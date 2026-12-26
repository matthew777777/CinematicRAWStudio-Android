// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import com.matthew.crs.StudioSlider
import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import com.matthew.crs.FpsCounter
import com.matthew.crs.PreviewScopes
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matthew.crs.SettingsClipboard
import com.matthew.crs.photo.PhotoLibrary
import com.matthew.crs.photo.PhotoThumbs
import com.matthew.crs.photo.RawPhoto
import com.matthew.crs.photo.RawPhotoNames
import com.matthew.crs.project.*
import kotlinx.coroutines.*

/** Also edits RAW photos, as one-frame takes without playback. Single-take editor shares the sequence scheduler/audio clock and the export renderer. */
@Composable fun RapidEditorScreen(onBack: () -> Unit,source: Uri?=null,onEditPhoto: ((Uri) -> Unit)?=null) {
    val context=LocalContext.current
    var project by remember(source) { mutableStateOf<SequenceProject?>(null) }
    var player by remember(source) { mutableStateOf<SequencePlayer?>(null) }
    var saved by rememberSaveable(source?.toString()) { mutableStateOf(RapidDefaults.schema.defaults().encode()) }
    var error by remember(source) { mutableStateOf<String?>(null) }
    var export by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val tools=remember(player) { GradeTools(player,scope) }
    LaunchedEffect(Unit) { SettingsClipboard.load(context) }
    val undo=remember(source) { mutableStateListOf<String>() }
    val redo=remember(source) { mutableStateListOf<String>() }
    var continuous by remember { mutableStateOf(false) }
    var recorded by remember { mutableStateOf(false) }
    val gesture=RapidEditGesture(begin={if(!continuous){continuous=true;recorded=false}},end={continuous=false;recorded=false})
    // The grade just made by a control need not be parsed back from its own text.
    val made=remember { arrayOfNulls<RapidRawGrade>(1) }
    val grade=remember(saved) { made[0]?.takeIf { it.encode()==saved } ?: RapidDefaults.schema.decode(saved) }
    var chart by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    fun change(next: RapidRawGrade) {
        val encoded=next.encode()
        if(encoded==saved) return
        if(!continuous || !recorded) {undo.add(saved);if(undo.size>80)undo.removeAt(0);recorded=continuous}
        redo.clear(); made[0]=next; saved=encoded
    }
    val lastTools by rememberUpdatedState(tools)
    DisposableEffect(source) { onDispose {
        val engine=player
        // The grid then shows the photo as edited (the whole picture is on screen only in its final framing).
        if(source!=null && project?.assets?.firstOrNull()?.kind==AssetKind.PHOTO && lastTools.section!=RapidSection.Masks && lastTools.section!=RapidSection.Crop)
            engine?.frame?.let { picture -> Thread { runCatching { PhotoThumbs.update(context,source,picture) } }.start() }
        else if(source!=null && project?.assets?.firstOrNull()?.kind==AssetKind.PHOTO) Thread { PhotoThumbs.forget(context,source) }.start()
        engine?.close(); source?.let(RawPhoto::release)
    } }
    LaunchedEffect(source) {
        if(source==null) return@LaunchedEffect
        try {
            val loaded=withContext(Dispatchers.IO) {
                val asset=when {
                    RawPhotoNames.isRaw(ProjectMedia.name(context,source)) -> ProjectMedia.importPhoto(context,source)
                    else -> ProjectMedia.importFootage(context,source)
                }
                val stored=RapidGradeStore.load(context,source.toString(),RapidDefaults.schema) ?: RapidDefaults.grade(asset.kind==AssetKind.VIDEO)
                val (pw,ph)=framedProjectSize(asset.width,asset.height,stored)
                SequenceProject(name=asset.name.substringBeforeLast('.'),width=pw,height=ph,
                    rate=FrameRate.fromFps(asset.fps)).append(asset,grade=RapidGradeSnapshot(stored.encode()))
            }
            saved=loaded.clips.first().grade.encoded; project=loaded
            loaded.assets.first().let { com.matthew.crs.Log.i("RapidEditor","opened ${it.name}: ${it.kind} ${it.width}x${it.height}, ${it.fps} fps, ${loaded.frameCount} frames, look ${loaded.clips.first().grade.grade().output}") }
            player=SequencePlayer(context,loaded).also { it.seek(0) }
        } catch(cancelled: CancellationException) { RawPhoto.release(source); throw cancelled } // left while it was still being decoded
        catch(failure: Exception) { com.matthew.crs.Log.e("RapidEditor","Cannot open $source",failure); error=failure.message }
    }
    LaunchedEffect(saved,project?.id) {
        val current=project
        if(source!=null && current!=null) {
            // A single take exports at its frame's shape: a 9:16 crop makes a 9:16 file.
            val (pw,ph)=current.assets.first().let { framedProjectSize(it.width,it.height,grade) }
            val updated=current.copy(width=pw,height=ph,clips=current.clips.map { it.copy(grade=RapidGradeSnapshot(saved)) })
            project=updated; player?.update(updated)
            try {
                withContext(Dispatchers.IO) { RapidGradeStore.save(context,source.toString(),grade) }
                if(error?.startsWith("Cannot save grade:")==true) error=null
            }
            // A newer edit cancels this effect; that is normal superseding,
            // not a failed save. Only real failures are shown.
            catch(cancelled: CancellationException) { throw cancelled }
            catch(failure: Exception) { com.matthew.crs.Log.e("RapidEditor","Cannot save the grade of $source",failure); error="Cannot save grade: ${failure.message}" }
        } else if(source==null) {
            try {
                chart=withContext(Dispatchers.IO) { RapidComputeSession(128,72).use { compute ->
                    compute.uploadLinearFrame(RapidComputeSession.chart(128,72),true)
                    compute.render(grade,RapidSourceMetadata(true,6504.0,0.0))
                } }
            } catch(cancelled: CancellationException) { throw cancelled }
            catch(failure: Exception) { com.matthew.crs.Log.e("RapidEditor","Cannot open $source",failure); error=failure.message }
        }
    }
    LaunchedEffect(ExportQueue.running) { if(ExportQueue.running)player?.releaseForExport() else player?.let {it.seek(it.index)} }
    BackHandler(onBack=onBack)
    CompositionLocalProvider(LocalRapidEditGesture provides gesture) {
    val asset=project?.assets?.firstOrNull()
    val photo=asset?.kind==AssetKind.PHOTO
    var extracting by remember { mutableStateOf(false) }
    fun editFrame() {
        val take=source ?: return; val p=project ?: return; val open=onEditPhoto ?: return
        player?.pause(); extracting=true
        val at=player?.index ?: 0L
        scope.launch {
            val made=withContext(Dispatchers.IO) { runCatching {
                val sample=requireNotNull(SequenceSchedule(p).videoAt(p.rate.time(at))) { "No picture at this frame" }
                PhotoLibrary.fromTake(context,take,p.name,sample.sourceFrame,grade)
            } }
            extracting=false
            made.onSuccess(open).onFailure { com.matthew.crs.Log.e("RapidEditor","Cannot open frame $at as a photo",it); android.widget.Toast.makeText(context,"Cannot open this frame as a photo: ${it.message}",android.widget.Toast.LENGTH_LONG).show() }
        }
    }
    tools.Sync(grade)
    var reset by remember { mutableStateOf(false) }
    var presets by remember { mutableStateOf(false) }
    var savePreset by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().height(52.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick=onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back") }
                Text(project?.name ?: "Grade",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                IconButton(enabled=undo.isNotEmpty(),onClick={ redo.add(saved); saved=undo.removeAt(undo.lastIndex) }) { Icon(Icons.AutoMirrored.Filled.Undo,"Undo") }
                IconButton(enabled=redo.isNotEmpty(),onClick={ undo.add(saved); saved=redo.removeAt(redo.lastIndex) }) { Icon(Icons.AutoMirrored.Filled.Redo,"Redo") }
                if(!photo) IconButton(enabled=project!=null,onClick={ player?.pause(); export=true }) { Icon(Icons.Default.FileUpload,"Export") }
                var menu by remember { mutableStateOf(false) }
                val stillScope=rememberCoroutineScope()
                var stillFrame by remember { mutableStateOf(0L) }
                var saving by remember { mutableStateOf(false) }
                var stillOptions by remember { mutableStateOf(StillOptions.load(context)) }
                var choosing by remember { mutableStateOf(false) }
                val stillLaunchers=StillFormat.entries.associateWith { format ->
                    androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument(format.mime)) { uri ->
                        val p=project ?: return@rememberLauncherForActivityResult
                        if(uri==null) { player?.let { it.seek(it.index) }; return@rememberLauncherForActivityResult }
                        saving=true
                        stillScope.launch {
                            val result=withContext(Dispatchers.IO) { runCatching { FrameStills.save(context,p,stillFrame,stillOptions.copy(format=format),uri) }.onFailure { com.matthew.crs.Log.e("RapidEditor","Cannot save the still $format",it) }
                                .onFailure { runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver,uri) } } }
                            saving=false; player?.let { it.seek(it.index) }
                            android.widget.Toast.makeText(context,result.fold({ size -> savedMessage(p,format,size) },{ "Cannot save: ${it.message}" }),android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
                fun saveStill(options: StillOptions) {
                    stillOptions=options; options.save(context); val format=options.format
                    val p=project ?: return
                    // The still renders at full resolution in its own session: free the preview's GPU memory first.
                    player?.pause(); stillFrame=player?.index ?: 0L; player?.releaseForExport()
                    stillLaunchers.getValue(format).launch(if(photo) "${p.name}.${format.extension}" else FrameStills.name(p,stillFrame,format))
                }
                if(saving || extracting) CircularProgressIndicator(Modifier.padding(horizontal=12.dp).size(20.dp),strokeWidth=2.dp)
                else if(photo) IconButton({choosing=true},enabled=project!=null) { Icon(Icons.Default.FileUpload,"Export Photo") }
                if(choosing) StillExportSheet(stillOptions,raw=asset?.kind==AssetKind.CRAW,photo=photo,look=grade.output,onDismiss={choosing=false}) { choosing=false; saveStill(it) }
                Box {
                    IconButton(onClick={menu=true}) { Icon(Icons.Default.MoreVert,"More") }
                    DropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem({Text("Presets")},{ menu=false; presets=true })
                        DropdownMenuItem({Text("Save as Preset")},{ menu=false; savePreset=true })
                        HorizontalDivider()
                        DropdownMenuItem({Text("Copy Grade")},{ menu=false; SettingsClipboard.copy(context,RapidGradeSnapshot(saved)) })
                        DropdownMenuItem({Text("Paste Grade")},{ menu=false; SettingsClipboard.copied?.let { change(it.grade()) } },enabled=SettingsClipboard.copied!=null)
                        DropdownMenuItem({Text("Reset Grade")},{ menu=false; reset=true })
                        if(!photo) {
                            HorizontalDivider()
                            if(onEditPhoto!=null && asset?.kind==AssetKind.CRAW) DropdownMenuItem({Text("Edit Frame as Photo")},{ menu=false; editFrame() },enabled=project!=null && !extracting)
                            DropdownMenuItem({Text("Save Frame…")},{ menu=false; choosing=true },enabled=project!=null && !saving)
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                val wide=maxWidth>=600.dp
                val preview: @Composable () -> Unit = {
                    Column(Modifier.fillMaxSize(),horizontalAlignment=Alignment.CenterHorizontally) {
                        // Pinch or double-tap to look closer; masks and crop need the whole picture.
                        val zoomable=photo && tools.section!=RapidSection.Masks && tools.section!=RapidSection.Crop
                        Box(Modifier.weight(1f).fillMaxWidth().background(androidx.compose.ui.graphics.Color.Black).then(if(zoomable) Modifier.photoZoom(source) else Modifier),contentAlignment=Alignment.Center) {
                            if (SurfacePreview.enabled && asset!=null && !photo) {
                                val updatedPlayer by rememberUpdatedState(player)
                                val holderState = remember { mutableStateOf<SurfaceHolder?>(null) }
                                AndroidView(factory = { ctx -> SurfaceView(ctx).apply {
                                    holder.addCallback(object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(holder: SurfaceHolder) { holderState.value = holder }
                                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { updatedPlayer?.surfaceSize(width, height) }
                                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                                            if (holderState.value === holder) holderState.value = null
                                            updatedPlayer?.detachSurface()
                                        }
                                    })
                                } }, modifier = Modifier.fillMaxSize())
                                LaunchedEffect(player, holderState.value) {
                                    val p = player; val h = holderState.value
                                    if (p != null && h != null) {
                                        p.attachSurface(h.surface)
                                        p.surfaceSize(h.surfaceFrame.width(), h.surfaceFrame.height())
                                    }
                                }
                                DisposableEffect(player) { onDispose { player?.detachSurface() } }
                            }
                            val shown=player?.frame ?: chart
                            if (player?.surfaceActive != true || player?.playing != true) {
                                shown?.let { Image(it.asImageBitmap(),"Graded Frame",Modifier.fillMaxSize(),contentScale=ContentScale.Fit) }
                            }
                            if(shown!=null && asset!=null && tools.section==RapidSection.Masks && player?.playing==false) RapidMaskCanvas(tools,grade,asset.width,asset.height,shown.width,shown.height,::change)
                            if(shown!=null && asset!=null && tools.section==RapidSection.Crop && player?.playing==false) RapidCropCanvas(grade,asset.width,asset.height,shown.width,shown.height,::change)
                            PreviewScopes { player?.frame ?: chart }
                            FpsCounter(player)
                            if(shown==null && error==null) CircularProgressIndicator()
                        }
                        (error ?: player?.error)?.let { Text(it,color=MaterialTheme.colorScheme.error,modifier=Modifier.padding(8.dp)) }
                        val p=project; val engine=player
                        if(photo) Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                            Text("${asset.width} × ${asset.height}",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            if(engine?.busy==true) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                            CompareButton(tools)
                        } else if(p!=null && engine!=null) {
                            var seek by remember { mutableFloatStateOf(engine.index.toFloat()) }
                            var dragging by remember { mutableStateOf(false) }
                            LaunchedEffect(engine.index) { if(!dragging) seek=engine.index.toFloat() }
                            StudioSlider(seek,{ dragging=true; seek=it; engine.seek(it.toLong()) },valueRange=0f..(p.frameCount-1).coerceAtLeast(1).toFloat(),
                                onValueChangeFinished={ dragging=false; engine.seek(seek.toLong()) },enabled=!ExportQueue.running,modifier=Modifier.padding(horizontal=12.dp).height(28.dp),handle=28.dp)
                            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                                Text("${engine.index+1} / ${p.frameCount}",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                IconButton(onClick={ engine.seek(engine.index-1) },enabled=!ExportQueue.running && engine.index>0) { Icon(Icons.Default.SkipPrevious,"Previous Frame") }
                                FilledIconButton(onClick={ if(engine.playing)engine.pause() else engine.play() },enabled=!ExportQueue.running) { Icon(if(engine.playing) Icons.Default.Pause else Icons.Default.PlayArrow,if(engine.playing) "Pause" else "Play") }
                                IconButton(onClick={ engine.seek(engine.index+1) },enabled=!ExportQueue.running && engine.index<p.frameCount-1) { Icon(Icons.Default.SkipNext,"Next Frame") }
                                Row(Modifier.weight(1f),horizontalArrangement=Arrangement.End) {
                                    if(onEditPhoto!=null && asset?.kind==AssetKind.CRAW) IconButton(::editFrame,enabled=!ExportQueue.running && !extracting) { Icon(Icons.Default.PhotoCamera,"Edit Frame as Photo") }
                                    CompareButton(tools)
                                }
                            }
                        }
                    }
                }
                val controls: @Composable () -> Unit = {
                    Column(Modifier.fillMaxSize()) {
                        if(source!=null && asset?.kind==AssetKind.VIDEO) Box(Modifier.padding(horizontal=12.dp)) { SourceColorPicker(asset.log,enabled=!ExportQueue.running) { log ->
                            SourceColor.save(context,source.toString(),log)
                            project=project?.let { p -> p.copy(assets=p.assets.map { it.copy(log=log) }) }?.also { player?.update(it) }
                        } }
                        SectionTabs(tools)
                        key(tools.section) { Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            RapidPanel(tools.section,grade,asset?.width ?: 128,asset?.height ?: 72,tools,::change)
                        } }
                    }
                }
                if(wide) Row { Box(Modifier.weight(1f)) { preview() }; Box(Modifier.width(380.dp)) { controls() } }
                else Column { Box(Modifier.weight(.85f)) { preview() }; Box(Modifier.weight(1f)) { controls() } }
            }
        }
    }
    if(presets) PresetSheet({presets=false},onSave={ presets=false; savePreset=true }) { presets=false; change(it.applyTo(grade)) }
    if(savePreset) SavePresetDialog(grade) { savePreset=false }
    if(reset) AlertDialog({reset=false},title={Text("Reset the Grade?")},text={Text("All settings, masks and the LUT go back to neutral. You can undo this.")},
        confirmButton={TextButton({ reset=false; change(RapidDefaults.schema.defaults(grade.output)) }) {Text("Reset")}},
        dismissButton={TextButton({reset=false}) {Text("Cancel")}})
    }
    if(export)ExportPanel(prepare={requireNotNull(project)},beforeStart={player?.pause()},onDismiss={export=false})
}

/** "Saved JPEG, 8192 × 6144", and why when a photo had to be made smaller. */
private fun savedMessage(project: SequenceProject,format: StillFormat,size: Pair<Int,Int>?): String {
    val title=format.title.substringBefore(" ("); val asset=project.assets.first()
    if(size==null) return "Saved $title frame"
    val full=project.clips.first().grade.grade().let { FrameGeometry.of(it,asset.width,asset.height) }
    val reduced=size.first.toDouble()<full.outputWidth*.99
    return "Saved $title, ${size.first} × ${size.second}"+if(reduced) ". Full size needs more memory than this phone has free." else ""
}

/** Pinch, drag and double-tap zoom of the picture; [key] resets it. */
private fun Modifier.photoZoom(key: Any?): Modifier = composed {
    var scale by remember(key) { mutableFloatStateOf(1f) }
    var offset by remember(key) { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun move(zoom: Float,centre: Offset,pan: Offset) {
        val next=(scale*zoom).coerceIn(1f,8f); val factor=next/scale
        // The point under the fingers stays under them; the picture never leaves the frame.
        val middle=Offset(size.width/2f,size.height/2f)
        val moved=(offset-(centre-middle))*factor+(centre-middle)+pan
        val limit=Offset(size.width*(next-1)/2,size.height*(next-1)/2)
        scale=next; offset=Offset(moved.x.coerceIn(-limit.x,limit.x),moved.y.coerceIn(-limit.y,limit.y))
    }
    clipToBounds().onSizeChanged { size=it }
        .pointerInput(key) { detectTransformGestures { centre,pan,zoom,_ -> move(zoom,centre,pan) } }
        .pointerInput(key) { detectTapGestures(onDoubleTap={ at -> if(scale>1.05f) { scale=1f; offset=Offset.Zero } else move(3f,at,Offset.Zero) }) }
        .graphicsLayer { scaleX=scale; scaleY=scale; translationX=offset.x; translationY=offset.y }
}
