// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.AtomicFile
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persisted snapshots: later edits to a source/project cannot change an already queued job. */
data class ExportJob(val id: String = newId(), val project: SequenceProject, val settings: ExportSettings,
    val destination: String, val status: String = "Queued", val progress: Float = 0f, val message: String = "", val compact: CompactResult? = null, val sourceDecision: String = "Pending", val partialUri: String? = null)
object ExportQueue {
    val jobs = mutableStateListOf<ExportJob>()
    private var loaded = false
    @Volatile var activeTask: Job? = null
    val running: Boolean get() = jobs.any { it.status == "Exporting" || it.status == "Queued" }
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "export-jobs.json"))
    @Synchronized fun load(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val array = JSONArray(file(context).readFully().toString(Charsets.UTF_8))
            repeat(array.length()) { i ->
                val o = array.getJSONObject(i); val s = o.getJSONObject("settings")
                val old = o.getString("status")
                jobs += ExportJob(id = o.getString("id"), project = ProjectStore.decode(o.getJSONObject("project").toString()),
                    settings = ExportSettings(ExportVideoCodec.valueOf(s.getString("codec")), s.getInt("height"), s.getInt("bitrate"), s.getBoolean("audio"), ExportOutput.valueOf(s.optString("output", "MP4")),
                        runCatching { com.matthew.crs.DenoiseMode.valueOf(s.optString("denoise", "OFF")) }.getOrDefault(com.matthew.crs.DenoiseMode.OFF)),
                    destination = o.getString("destination"), status = if (old == "Exporting") "Interrupted" else old,
                    message = if (old == "Exporting") "Export was interrupted. Retry to render the saved snapshot." else o.optString("message"),
                    progress = o.optDouble("progress", 0.0).toFloat(), compact = o.optJSONObject("compact")?.let(CompactResult::decode),
                    sourceDecision = o.optString("sourceDecision", "Pending"), partialUri = if(o.isNull("partialUri")) null else o.getString("partialUri"))
            }
        }
    }
    @Synchronized fun persist(context: Context) {
        val array = JSONArray(jobs.map { j -> JSONObject().apply {
            put("id", j.id); put("project", JSONObject(ProjectStore.encode(j.project)))
            put("settings", JSONObject().put("codec", j.settings.codec.name).put("height", j.settings.height)
                .put("bitrate", j.settings.bitrateMbps).put("audio", j.settings.audio).put("output", j.settings.output.name).put("denoise", j.settings.denoise.name))
            put("destination", j.destination); put("status", j.status); put("progress", j.progress.toDouble()); put("message", j.message)
            put("compact", j.compact?.encode() ?: JSONObject.NULL); put("sourceDecision", j.sourceDecision); put("partialUri", j.partialUri ?: JSONObject.NULL)
        } })
        val f = file(context); val stream = f.startWrite()
        try { stream.write(array.toString().toByteArray()); f.finishWrite(stream) }
        catch (error: Throwable) { f.failWrite(stream); throw error }
    }
    fun enqueue(context: Context, project: SequenceProject, settings: ExportSettings, destination: String) {
        load(context)
        require(settings.output != ExportOutput.MP4 || settings.encoder(project) != null) { "Selected export settings are unsupported" }
        jobs += ExportJob(project = project.validated(), settings = settings, destination = destination)
        persist(context)
        context.startForegroundService(Intent(context, ExportService::class.java))
    }
    fun update(context: Context, id: String, persist: Boolean = true, change: (ExportJob) -> ExportJob) {
        val i = jobs.indexOfFirst { it.id == id }
        if (i >= 0) jobs[i] = change(jobs[i])
        if (persist) persist(context)
    }
    fun cancel(context: Context, id: String) {
        val job = jobs.firstOrNull { it.id == id } ?: return
        if (job.status == "Exporting") activeTask?.cancel()
        else {
            deletePartialOutput(context, job)
            update(context, id) { it.copy(status = "Cancelled", message = "Canceled before export") }
        }
    }
    /** Requeues [id]; [destination] replaces an output file that was removed. */
    fun retry(context: Context, id: String, destination: String? = null) {
        update(context, id) { it.copy(status = "Queued", progress = 0f, message = "", destination = destination ?: it.destination) }
        context.startForegroundService(Intent(context, ExportService::class.java))
    }
    fun remove(context: Context, id: String) {
        jobs.firstOrNull {it.id==id && it.status !in listOf("Exporting","Queued") && it.settings.output==ExportOutput.CRAW_COMPACT && it.compact==null}?.let {deletePartialOutput(context,it)}
        jobs.removeAll { it.id == id && it.status != "Exporting" && it.status != "Queued" }
        persist(context)
    }
    fun clearFinished(context: Context) {
        jobs.filter {it.settings.output==ExportOutput.CRAW_COMPACT && it.status !in listOf("Exporting","Queued") && it.compact==null}.forEach {deletePartialOutput(context,it)}
        jobs.removeAll { it.status != "Exporting" && it.status != "Queued" }
        persist(context)
    }
    /** Whether a retry can write to the job's original MP4 (false once its partial file was removed). */
    fun outputExists(context: Context, job: ExportJob): Boolean =
        job.settings.output != ExportOutput.MP4 ||
            runCatching { androidx.documentfile.provider.DocumentFile.fromSingleUri(context, android.net.Uri.parse(job.destination))?.exists() == true }.getOrDefault(false)
    /**
     * A cancelled or failed MP4 export leaves the (empty or unplayable) file the
     * user created for it; remove it. CinemaDNG writes into a folder the user
     * chose, so nothing is deleted there.
     */
    fun deletePartialOutput(context: Context, job: ExportJob) {
        if (job.settings.output == ExportOutput.ORIGINAL_CINEMA_DNG) return
        if (job.settings.output == ExportOutput.CRAW_COMPACT) {
            if(job.compact!=null) return
            job.partialUri?.let { partial ->
                val uri=android.net.Uri.parse(partial)
                if(job.project.assets.none {CrawSiblingFiles.sameDocument(uri,android.net.Uri.parse(it.uri))})runCatching {CrawSiblingFiles.delete(context,uri)}
            }
            return
        }
        val uri = android.net.Uri.parse(job.destination)
        runCatching {
            if (uri.scheme == "file") java.io.File(requireNotNull(uri.path)).delete()
            else android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri)
        }
    }
}

class ExportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("exports", "Video exports", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "$packageName:export").apply {
            setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L)
        }
        ExportQueue.load(this)
        // Android 15 has a service type for media transcoding; dataSync is capped at 6 h/day there.
        if (android.os.Build.VERSION.SDK_INT >= 35)
            startForeground(410, notification("Preparing export", 0), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        else startForeground(410, notification("Preparing export", 0))
    }
    private fun notification(text: String, progress: Int): Notification = Notification.Builder(this, "exports")
        .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Cinematic RAW Studio")
        .setContentText(text).setOnlyAlertOnce(true).setOngoing(true).setProgress(100, progress, false)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, com.matthew.crs.MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker?.isActive != true) worker = scope.launch {
            val ran = mutableListOf<String>()
            while (true) {
                val job = ExportQueue.jobs.firstOrNull { it.status == "Queued" } ?: break
                ExportQueue.update(this@ExportService, job.id) { it.copy(status = "Exporting", message = "Preparing sources") }
                val started = android.os.SystemClock.elapsedRealtime()
                com.matthew.crs.Log.i("CRSExport", "started ${job.project.name}: ${job.settings}, ${job.project.width}x${job.project.height}, ${job.project.frameCount} frames, sources ${job.project.assets.map { "${it.name} ${it.kind} ${it.width}x${it.height}" }}")
                val task = scope.async(Dispatchers.IO) {
                    var last = 0L
                    val progress: (Float,String)->Unit = { fraction, phase ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - last >= 200 || fraction >= 1f) {
                            last = now
                            scope.launch {
                                ExportQueue.update(this@ExportService, job.id, persist = false) { if(it.status=="Exporting") it.copy(progress = fraction, message = phase) else it }
                                getSystemService(NotificationManager::class.java).notify(410, notification("${job.project.name} · $phase", (fraction * 100).toInt()))
                            }
                        }
                    }
                    if(job.settings.output==ExportOutput.CRAW_COMPACT) {
                        ExportQueue.deletePartialOutput(this@ExportService,job)
                        CompactConverter.export(this@ExportService,job,progress)
                    } else {
                        SequenceExporter.export(this@ExportService,job.project,job.settings,android.net.Uri.parse(job.destination),progress)
                        null
                    }
                }
                ExportQueue.activeTask = task
                try { val compactResult = task.await()
                    com.matthew.crs.Log.i("CRSExport", "completed in ${(android.os.SystemClock.elapsedRealtime() - started) / 1000} s")
                    if (job.settings.output == ExportOutput.MP4) ExportSpeed.record(this@ExportService, job.project, job.settings.denoise, (android.os.SystemClock.elapsedRealtime() - started) / 1000.0)
                    ExportQueue.update(this@ExportService, job.id) { it.copy(status = "Completed", progress = 1f, compact = compactResult, partialUri = null,
                        message = when(job.settings.output) {ExportOutput.ORIGINAL_CINEMA_DNG -> "Original CinemaDNG sequence saved"; ExportOutput.CRAW_COMPACT -> if(compactResult?.sourceCodec==com.matthew.crs.RAW_LITE_CODEC) "Converted; RAW Lite original kept" else "Dense copy verified; original kept"; else -> "Saved MP4"}) } }
                catch (cancelled: CancellationException) {
                    if (!scope.isActive) throw cancelled
                    ExportQueue.deletePartialOutput(this@ExportService, job)
                    ExportQueue.update(this@ExportService, job.id) { it.copy(status = "Cancelled", message = "Export canceled") }
                } catch (failure: Exception) {
                    com.matthew.crs.Log.e("CRSExport", "failed after ${(android.os.SystemClock.elapsedRealtime() - started) / 1000} s", failure)
                    ExportQueue.deletePartialOutput(this@ExportService, job)
                    ExportQueue.update(this@ExportService, job.id) { it.copy(status = "Failed", message = failure.message ?: "Export failed") }
                }
                finally { ExportQueue.activeTask = null; ran += job.id }
            }
            // A dismissable summary replaces the ongoing progress notification.
            val finished = ExportQueue.jobs.filter { it.id in ran && (it.status == "Completed" || it.status == "Failed") }
            stopForeground(STOP_FOREGROUND_REMOVE)
            finished.lastOrNull()?.let { last ->
                val failed = finished.count { it.status == "Failed" }
                getSystemService(NotificationManager::class.java).notify(411, Notification.Builder(this@ExportService, "exports")
                    .setSmallIcon(if (failed > 0) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_upload_done)
                    .setContentTitle(if (last.status == "Completed") "Export finished" else "Export failed")
                    .setContentText(if (last.status == "Completed") last.project.name else "${last.project.name}: ${last.message}")
                    .setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(this@ExportService, 1,
                        Intent(this@ExportService, com.matthew.crs.MainActivity::class.java).putExtra(com.matthew.crs.MainActivity.EXTRA_TAB, "exports"),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .build())
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) { ExportQueue.activeTask?.cancel(); stopSelf() }
    override fun onDestroy() { scope.cancel(); wakeLock?.let { if (it.isHeld) it.release() }; super.onDestroy() }
}
