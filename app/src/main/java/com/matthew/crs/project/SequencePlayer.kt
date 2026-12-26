// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.graphics.Bitmap
import android.media.*
import androidx.compose.runtime.*
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One serial owner for RAW/GPU resources; video follows the mixed audio output clock. */
class SequencePlayer(private val context: Context, initial: SequenceProject) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "SequenceVideo") }
    private val generation = AtomicLong()
    // Coalescing mailbox for seek/play tasks: while one preview renders, newer
    // seeks replace the pending one instead of queueing a stale render each.
    private val pendingPreview = AtomicReference<Runnable?>(null)
    private val previewDraining = AtomicBoolean(false)
    private fun schedulePreview(task: Runnable) {
        pendingPreview.set(task)
        if (previewDraining.compareAndSet(false, true)) {
            try { executor.execute { drainPreviews() } }
            catch (rejected: RejectedExecutionException) { previewDraining.set(false) }
        }
    }
    private fun drainPreviews() {
        try {
            while (true) {
                val next = pendingPreview.getAndSet(null) ?: break
                try { next.run() } catch (failure: Throwable) { com.matthew.crs.Log.w("SequencePlayer", "Preview task failed", failure) }
            }
        } finally {
            previewDraining.set(false)
            if (pendingPreview.get() != null && previewDraining.compareAndSet(false, true)) {
                try { executor.execute { drainPreviews() } }
                catch (rejected: RejectedExecutionException) { previewDraining.set(false) }
            }
        }
    }
    private val renderer = ProjectFrameRenderer(context, proxy = true)
    @Volatile private var current = initial
    @Volatile private var sound: SequenceSound? = null
    @Volatile private var closed = false
    var frame by mutableStateOf<Bitmap?>(null); private set
    /** True while playback presents through the SurfaceView (prototype flag). */
    var surfaceActive by mutableStateOf(false); private set
    /** Presented frames in the last second (debug counter, play loop only). */
    var presentedFps by mutableDoubleStateOf(0.0); private set
    private val presentStamps = ArrayDeque<Long>()
    private var lastFpsUpdateNs = 0L
    private fun pruneFps(nowNs: Long) {
        while (presentStamps.isNotEmpty() && nowNs - presentStamps.first() > 1_000_000_000L) presentStamps.removeFirst()
        presentedFps = presentStamps.size.toDouble()
        lastFpsUpdateNs = nowNs
    }
    private fun notePresented(nowNs: Long) {
        presentStamps.addLast(nowNs)
        if (nowNs - lastFpsUpdateNs > 250_000_000L) pruneFps(nowNs)
    }
    fun attachSurface(surface: android.view.Surface) { renderer.attachSurface(surface) }
    fun detachSurface() { renderer.detachSurface(); surfaceActive = false }
    fun surfaceSize(width: Int, height: Int) { renderer.setSurfaceSize(width, height) }
    var index by mutableLongStateOf(0); private set
    /** Playback ran to the end of the take and stopped there. */
    @Volatile private var endedAtTail = false
    var playing by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    /** The camera's white balance of the frame on screen. */
    var asShot by mutableStateOf<com.matthew.crs.rapidraw.WhiteBalance?>(null); private set

    private var view = ProjectFrameRenderer.View()
    /** Mask tint and the before/after comparison; redraws only when something changed. */
    fun show(next: ProjectFrameRenderer.View) {
        if (next == view) return
        view = next
        val resume = playing
        seek(index); if (resume) play()
    }
    /** Runs on the renderer's thread; null while playing, exporting or closed. */
    private suspend fun <T> onRenderer(work: (ProjectFrameRenderer, SequenceProject, Long) -> T?): T? {
        if (closed || playing || ExportQueue.running) return null
        val project = current; val at = index
        return kotlinx.coroutines.suspendCancellableCoroutine { next ->
            executor.execute {
                val result = if (next.isActive && !closed) runCatching { work(renderer, project, at) }
                    .onFailure { com.matthew.crs.Log.w("SequencePlayer", "Preview helper failed", it) }.getOrNull() else null
                next.resumeWith(Result.success(result))
            }
        }
    }
    suspend fun preview(grade: com.matthew.crs.rapidraw.RapidRawGrade, size: Int): Bitmap? = onRenderer { r, p, i -> r.preview(p, i, grade, size) }
    suspend fun pick(x: Float, y: Float): FloatArray? = onRenderer { r, p, i -> r.pick(p, i, x, y) }

    fun update(project: SequenceProject) {
        val resume = playing
        pause(); current = project; seek(index)
        if (resume) play()
    }
    fun seek(requested: Long) {
        if (closed) return
        if (ExportQueue.running) { error = "Preview is paused while exporting"; return }
        pause()
        val project = current; val shown = view
        val target = requested.coerceIn(0, (project.frameCount - 1).coerceAtLeast(0))
        index = target; busy = true; error = null; endedAtTail = false
        val token = generation.incrementAndGet()
        schedulePreview {
            if (generation.get() != token || closed) return@schedulePreview
            try {
                val rendered = renderer.render(project, target, shown)
                if (generation.get() == token) { frame = rendered; asShot = renderer.asShot }
            } catch (failure: Exception) { com.matthew.crs.Log.e("SequencePlayer", "Preview failed", failure); if (generation.get() == token) error = failure.message ?: "Preview failed" }
            finally { if (generation.get() == token) busy = false }
        }
    }
    fun play() {
        if (ExportQueue.running) { error = "Playback is paused while an export uses the RAW pipeline"; return }
        if (closed || playing || current.frameCount == 0L) return
        val project = current; val shown = view
        // Reaching the end (or sitting on the last frame) restarts from the top.
        val start = if (endedAtTail || index >= project.frameCount - 1) 0L else index
        endedAtTail = false
        val token = generation.incrementAndGet()
        playing = true; error = null
        schedulePreview {
            if (generation.get() != token || closed) return@schedulePreview
            val audio = SequenceSound(context, project, project.rate.time(start)); sound = audio
            try {
                audio.start()
                var last = -1L
                var surfaced = 0
                while (!closed && generation.get() == token) {
                    audio.failure?.let { throw IllegalStateException(it) }
                    val time = audio.positionUs
                    if (time >= project.durationUs) { endedAtTail = true; break }
                    val due = project.rate.frame(time).coerceAtMost(project.frameCount - 1)
                    if (due != last) {
                        renderer.noteDue(project, due)
                        // Decode one ahead and bank a second: the mailbox
                        // drops stale requests, and banked slots are never
                        // evicted by the producer (see RapidFrameSource).
                        renderer.prefetch(project, due + 1)
                        renderer.prefetch(project, due + 2)
                        if (com.matthew.crs.rapidraw.SurfacePreview.enabled && renderer.renderSurface(project, due, shown)) {
                            if (generation.get() != token) break
                            surfaceActive = true; index = due; last = due; busy = false
                            asShot = renderer.asShot
                            notePresented(System.nanoTime())
                            // Periodically also render a Bitmap so scopes (which
                            // read pixels) track the surface playback. The
                            // readback hitch (~15 ms) must stay rare or it
                            // breaks the 33 ms frame budget every time, so
                            // every ~3 s: paused/seek renders refresh scopes
                            // immediately anyway.
                            if (++surfaced % 90 == 0) {
                                runCatching { renderer.render(project, due, shown, cacheable = false) }
                                    .onSuccess { if (generation.get() == token) frame = it }
                            }
                        } else {
                            surfaceActive = false
                            val rendered = renderer.render(project, due, shown, cacheable = false)
                            if (generation.get() != token) break
                            frame = rendered; index = due; last = due; busy = false
                            asShot = renderer.asShot
                            notePresented(System.nanoTime())
                        }
                    } else {
                        val nowNs = System.nanoTime()
                        if (nowNs - lastFpsUpdateNs > 250_000_000L) pruneFps(nowNs)
                        Thread.sleep(2)
                    }
                }
            } catch (failure: Exception) { com.matthew.crs.Log.e("SequencePlayer", "Sequence playback failed", failure); if (generation.get() == token) error = failure.message ?: "Sequence playback failed" }
            finally {
                audio.stop()
                if (sound === audio) sound = null
                if (generation.get() == token) { playing = false; busy = false }
            }
        }
    }
    fun pause() {
        generation.incrementAndGet()
        val audio = sound
        if (playing && audio != null) index = current.rate.frame(audio.positionUs).coerceIn(0, (current.frameCount - 1).coerceAtLeast(0))
        playing = false; audio?.stop(); busy = false
    }
    fun releaseForExport() {
        if(closed) return
        pause()
        executor.execute { renderer.close() }
    }
    override fun close() {
        if (closed) return
        closed = true; pause()
        executor.execute { renderer.close() }; executor.shutdown()
    }
}

private class SequenceSound(private val context: Context, private val project: SequenceProject, private val startUs: Long) {
    @Volatile private var track: AudioTrack? = null
    @Volatile private var running = false
    @Volatile var failure: String? = null; private set
    private var thread: Thread? = null
    private val stamp = AudioTimestamp()
    @Volatile private var queued = 0L
    // Monotonic latch: once the mixer thread releases the track at the end,
    // the live reading falls back to startUs; without latching, the play
    // loop would jump back to frame 0 and wedge there with playing=true.
    @Volatile private var peakUs = startUs
    val positionUs: Long get() {
        val output = track
        val computed = if (output == null) peakUs else runCatching {
            val frames = if (output.getTimestamp(stamp) && stamp.framePosition > 0) {
                minOf(queued, stamp.framePosition + ((System.nanoTime() - stamp.nanoTime) * 48000 / 1_000_000_000L).coerceAtLeast(0))
            } else output.playbackHeadPosition.toLong() and 0xffffffffL
            startUs + frames * 1_000_000L / 48000
        }.getOrDefault(peakUs)
        if (computed > peakUs) peakUs = computed
        return peakUs
    }
    fun start() {
        running = true
        thread = Thread({
            var output: AudioTrack? = null
            try {
                SequenceAudioMixer(context, project).use { mixer ->
                    val min = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                    output = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(maxOf(min * 2, 16384))
                        .setTransferMode(AudioTrack.MODE_STREAM).build()
                    val t = output!!
                    if (!running) return@use
                    track = t; t.play()
                    var sample = startUs * 48000 / 1_000_000
                    val end = (project.durationUs * 48000 + 999999) / 1_000_000
                    while (running && sample < end) {
                        val frames = minOf(2048L, end - sample).toInt()
                        val pcm = mixer.mix(sample, frames)
                        var written = 0
                        while (running && written < pcm.size) {
                            val n = t.write(pcm, written, pcm.size - written, AudioTrack.WRITE_BLOCKING)
                            check(n >= 0 || !running) { "Audio output failed ($n)" }
                            if (n > 0) { written += n; queued += n / 2 }
                        }
                        sample += frames
                    }
                    // Let the final queued samples reach the output before releasing the track.
                    while (running && positionUs < project.durationUs) Thread.sleep(5)
                }
            } catch (failure: Exception) { com.matthew.crs.Log.e("SequencePlayer", "Audio playback failed", failure); if (running) this.failure = failure.message ?: "Audio playback failed" }
            finally { track = null; output?.let { runCatching { it.stop() }; it.release() } }
        }, "SequenceAudio").apply { start() }
    }
    fun stop() {
        running = false
        track?.let { runCatching { it.pause(); it.flush(); it.stop() } }
    }
}
