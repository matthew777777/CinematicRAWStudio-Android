// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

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
import com.matthew.crs.PreviewScopes
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matthew.crs.SettingsClipboard
import com.matthew.crs.project.*
import kotlinx.coroutines.*

/** Single-take editor shares the sequence scheduler/audio clock and the export renderer. */
@Composable fun RapidEditorScreen(onBack: () -> Unit,source: Uri?=null) {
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
    val grade=remember(saved) { RapidDefaults.schema.decode(saved) }
    var chart by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    fun change(next: RapidRawGrade) {
        val encoded=next.encode()
        if(encoded==saved) return
        if(!continuous || !recorded) {undo.add(saved);if(undo.size>80)undo.removeAt(0);recorded=continuous}
        redo.clear(); saved=encoded
    }
    DisposableEffect(source) { onDispose { player?.close() } }
    LaunchedEffect(source) {
        if(source==null) return@LaunchedEffect
        try {
            val loaded=withContext(Dispatchers.IO) {
                val asset=ProjectMedia.importRaw(context,source)
                val stored=RapidGradeStore.load(context,source.toString(),RapidDefaults.schema) ?: RapidDefaults.schema.defaults()
                val (pw,ph)=framedProjectSize(asset.width,asset.height,stored)
                SequenceProject(name=asset.name.substringBeforeLast('.'),width=pw,height=ph,
                    rate=FrameRate.fromFps(asset.fps)).append(asset,grade=RapidGradeSnapshot(stored.encode()))
            }
            saved=loaded.clips.first().grade.encoded; project=loaded
            player=SequencePlayer(context,loaded).also { it.seek(0) }
        } catch(cancelled: CancellationException) { throw cancelled }
        catch(failure: Exception) { error=failure.message }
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
            catch(failure: Exception) { error="Cannot save grade: ${failure.message}" }
        } else if(source==null) {
            try {
                chart=withContext(Dispatchers.IO) { RapidComputeSession(128,72).use { compute ->
                    compute.uploadLinearFrame(RapidComputeSession.chart(128,72),true)
                    compute.render(grade,RapidSourceMetadata(true,6504.0,0.0))
                } }
            } catch(cancelled: CancellationException) { throw cancelled }
            catch(failure: Exception) { error=failure.message }
        }
    }
    LaunchedEffect(ExportQueue.running) { if(ExportQueue.running)player?.releaseForExport() else player?.let {it.seek(it.index)} }
    BackHandler(onBack=onBack)
    CompositionLocalProvider(LocalRapidEditGesture provides gesture) {
    val asset=project?.assets?.firstOrNull()
    tools.Sync(grade)
    var reset by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().height(52.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick=onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back") }
                Text(project?.name ?: "Grade",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                IconButton(enabled=undo.isNotEmpty(),onClick={ redo.add(saved); saved=undo.removeAt(undo.lastIndex) }) { Icon(Icons.AutoMirrored.Filled.Undo,"Undo") }
                IconButton(enabled=redo.isNotEmpty(),onClick={ undo.add(saved); saved=redo.removeAt(redo.lastIndex) }) { Icon(Icons.AutoMirrored.Filled.Redo,"Redo") }
                IconButton(enabled=project!=null,onClick={ player?.pause(); export=true }) { Icon(Icons.Default.FileUpload,"Export") }
                var menu by remember { mutableStateOf(false) }
                val stillScope=rememberCoroutineScope()
                var stillFrame by remember { mutableStateOf(0L) }
                var saving by remember { mutableStateOf(false) }
                val stillLaunchers=StillFormat.entries.associateWith { format ->
                    androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument(format.mime)) { uri ->
                        val p=project ?: return@rememberLauncherForActivityResult
                        if(uri==null) { player?.let { it.seek(it.index) }; return@rememberLauncherForActivityResult }
                        saving=true
                        stillScope.launch {
                            val failure=withContext(Dispatchers.IO) { runCatching { FrameStills.save(context,p,stillFrame,format,uri) }.exceptionOrNull() }
                            saving=false; player?.let { it.seek(it.index) }
                            android.widget.Toast.makeText(context,failure?.let { "Cannot save the frame: ${it.message}" } ?: "Saved ${format.title.substringBefore(" ·")} frame",android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                if(saving) LinearProgressIndicator(Modifier.width(32.dp))
                Box {
                    IconButton(onClick={menu=true}) { Icon(Icons.Default.MoreVert,"More") }
                    DropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem({Text("Copy grade")},{ menu=false; SettingsClipboard.copy(context,RapidGradeSnapshot(saved)) })
                        DropdownMenuItem({Text("Paste grade")},{ menu=false; SettingsClipboard.copied?.let { change(it.grade()) } },enabled=SettingsClipboard.copied!=null)
                        DropdownMenuItem({Text("Reset grade")},{ menu=false; reset=true })
                        HorizontalDivider()
                        StillFormat.entries.forEach { format ->
                            DropdownMenuItem({Text("Save frame · ${format.title}")},{
                                menu=false; val p=project ?: return@DropdownMenuItem
                                // The still renders at full resolution in its own session: free the preview's GPU memory first.
                                player?.pause(); stillFrame=player?.index ?: 0L; player?.releaseForExport()
                                stillLaunchers.getValue(format).launch(FrameStills.name(p,stillFrame,format))
                            },enabled=project!=null && !saving)
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                val wide=maxWidth>=600.dp
                val preview: @Composable () -> Unit = {
                    Column(Modifier.fillMaxSize(),horizontalAlignment=Alignment.CenterHorizontally) {
                        Box(Modifier.weight(1f).fillMaxWidth().background(androidx.compose.ui.graphics.Color.Black),contentAlignment=Alignment.Center) {
                            if (SurfacePreview.enabled) {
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
                                shown?.let { Image(it.asImageBitmap(),"Graded frame",Modifier.fillMaxSize(),contentScale=ContentScale.Fit) }
                            }
                            if(shown!=null && asset!=null && tools.section==RapidSection.Masks && player?.playing==false) RapidMaskCanvas(tools,grade,asset.width,asset.height,shown.width,shown.height,::change)
                            if(shown!=null && asset!=null && tools.section==RapidSection.Crop && player?.playing==false) RapidCropCanvas(grade,asset.width,asset.height,shown.width,shown.height,::change)
                            PreviewScopes { player?.frame ?: chart }
                            if(shown==null && error==null) CircularProgressIndicator()
                        }
                        (error ?: player?.error)?.let { Text(it,color=MaterialTheme.colorScheme.error,modifier=Modifier.padding(8.dp)) }
                        val p=project; val engine=player
                        if(p!=null && engine!=null) {
                            var seek by remember { mutableFloatStateOf(engine.index.toFloat()) }
                            var dragging by remember { mutableStateOf(false) }
                            LaunchedEffect(engine.index) { if(!dragging) seek=engine.index.toFloat() }
                            Slider(seek,{ dragging=true; seek=it; engine.seek(it.toLong()) },valueRange=0f..(p.frameCount-1).coerceAtLeast(1).toFloat(),
                                onValueChangeFinished={ dragging=false; engine.seek(seek.toLong()) },enabled=!ExportQueue.running,modifier=Modifier.padding(horizontal=12.dp).height(28.dp))
                            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                                Text("${engine.index+1} / ${p.frameCount}",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                IconButton(onClick={ engine.seek(engine.index-1) },enabled=!ExportQueue.running && engine.index>0) { Icon(Icons.Default.SkipPrevious,"Previous frame") }
                                FilledIconButton(onClick={ if(engine.playing)engine.pause() else engine.play() },enabled=!ExportQueue.running) { Icon(if(engine.playing) Icons.Default.Pause else Icons.Default.PlayArrow,if(engine.playing) "Pause" else "Play") }
                                IconButton(onClick={ engine.seek(engine.index+1) },enabled=!ExportQueue.running && engine.index<p.frameCount-1) { Icon(Icons.Default.SkipNext,"Next frame") }
                                Box(Modifier.weight(1f),contentAlignment=Alignment.CenterEnd) { CompareButton(tools) }
                            }
                        }
                    }
                }
                val controls: @Composable () -> Unit = {
                    Column(Modifier.fillMaxSize()) {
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
    if(reset) AlertDialog({reset=false},title={Text("Reset the grade?")},text={Text("All settings, masks and the LUT go back to neutral. You can undo this.")},
        confirmButton={TextButton({ reset=false; change(RapidDefaults.schema.defaults(grade.output)) }) {Text("Reset")}},
        dismissButton={TextButton({reset=false}) {Text("Cancel")}})
    }
    if(export)ExportPanel(prepare={requireNotNull(project)},beforeStart={player?.pause()},onDismiss={export=false})
}
