// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.provider.OpenableColumns
import com.matthew.crs.*
import java.io.File

object ProjectMedia {
    fun name(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Media"
    fun audioFile(context: Context, asset: SourceAsset) = File(context.filesDir, "project-audio/${asset.id}.wav")
    fun importRaw(context: Context, uri: Uri): SourceAsset {
        val name = name(context, uri)
        require(name.endsWith(".craw", true)) { "Choose a .craw capture" }
        return CrawClip.open(context, uri)?.use { clip ->
            val i = clip.info
            require(i.frames > 0) { "This capture has no readable frames" }
            require(!i.isRawLite) { "This is a RAW Lite capture. Convert it to CRAW Dense in Library first" }
            // Still bursts record no frame rate (fps 0); the timeline only
            // needs a positive rate, so fall back to 30 like CompactConverter.
            val fps = if (i.fps > 0) i.fps else 30.0
            val asset = SourceAsset(uri = uri.toString(), name = name, kind = AssetKind.CRAW,
                durationUs = (i.frames * 1_000_000.0 / fps).toLong(), width = i.width, height = i.height,
                frames = i.frames, fps = fps, hasAudio = i.hasAudio, rgb = i.rgb)
            if (i.hasAudio) {
                val file = audioFile(context, asset); file.parentFile!!.mkdirs()
                val temp = File(file.path + ".part")
                try {
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(65536); var offset = 0L
                        while (offset < i.wavSize) {
                            val n = clip.readWav(offset, buffer, minOf(buffer.size.toLong(), i.wavSize - offset).toInt())
                            check(n > 0) { "Cannot read camera audio" }
                            output.write(buffer, 0, n); offset += n
                        }
                    }
                    WavPcm(temp).use { }
                    check(temp.renameTo(file)) { "Cannot store camera audio" }
                } finally { temp.delete() }
                asset.copy(audioFile = file.name)
            } else asset
        } ?: error("Cannot open $name. Choose the source again to grant access.")
    }
    /** A RAW photo of any camera as a one-frame source. */
    fun importPhoto(context: Context, uri: Uri): SourceAsset {
        val info = com.matthew.crs.photo.RawPhoto.prepare(context, uri)
        return SourceAsset(uri = uri.toString(), name = name(context, uri), kind = AssetKind.PHOTO,
            durationUs = 1_000_000, width = info.width, height = info.height, frames = 1, fps = 1.0)
    }
    /** An MP4/MOV video (log, SDR or HDR) as a timeline source; its log encoding can be changed in the editors. */
    fun importVideo(context: Context, uri: Uri): SourceAsset {
        val name = name(context, uri)
        val probe = EncodedVideoSource.probe(context, uri, name)
        return SourceAsset(uri = uri.toString(), name = name, kind = AssetKind.VIDEO,
            durationUs = probe.durationUs, width = probe.width, height = probe.height,
            frames = probe.frames, fps = probe.fps, hasAudio = probe.hasAudio,
            log = SourceColor.load(context, uri), rotation = probe.rotation)
    }
    private val VIDEO_NAMES = setOf("mp4", "mov", "m4v", "mkv", "webm")
    fun isVideoName(name: String) = name.substringAfterLast('.', "").lowercase() in VIDEO_NAMES
    /** Whether [uri] should be imported as video rather than a CRAW capture. */
    fun isVideo(context: Context, uri: Uri): Boolean =
        context.contentResolver.getType(uri)?.startsWith("video/") == true || isVideoName(name(context, uri))
    /** A CRAW capture or an MP4/MOV video. */
    fun importFootage(context: Context, uri: Uri): SourceAsset = if (isVideo(context, uri)) importVideo(context, uri) else importRaw(context, uri)
    /** A file's name without its footage extension. */
    fun title(name: String) = if (isVideoName(name)) name.substringBeforeLast('.') else name.removeSuffix(".craw")
    fun importAudio(context: Context, uri: Uri): SourceAsset {
        val asset = SourceAsset(uri = uri.toString(), name = name(context, uri), kind = AssetKind.AUDIO,
            durationUs = 1, hasAudio = true)
        val file = audioFile(context, asset)
        AudioImport.decode(context, uri, file)
        return WavPcm(file).use { asset.copy(durationUs = it.frameCount * 1_000_000L / it.rate, audioFile = file.name) }
    }
    fun ensureAudio(context: Context, asset: SourceAsset): File {
        val file = audioFile(context, asset)
        if (file.exists()) return file
        if (asset.kind == AssetKind.AUDIO || asset.kind == AssetKind.VIDEO) AudioImport.decode(context, Uri.parse(asset.uri), file)
        else CrawClip.open(context, Uri.parse(asset.uri))?.use { clip ->
            file.parentFile!!.mkdirs()
            val temp = File(file.path + ".part")
            try {
                temp.outputStream().use { output ->
                    val buf = ByteArray(65536); var at = 0L
                    while (at < clip.info.wavSize) {
                        val n = clip.readWav(at, buf, minOf(buf.size.toLong(), clip.info.wavSize - at).toInt())
                        check(n > 0) { "Cannot restore audio from ${asset.name}" }; output.write(buf, 0, n); at += n
                    }
                }
                WavPcm(temp).use { }
                check(temp.renameTo(file))
            } finally { temp.delete() }
        } ?: error("Missing source: ${asset.name}. Relink it in the clip inspector.")
        return file
    }
}

/** One RapidRAW Vulkan engine for scheduled playback and full-resolution exports. */
class ProjectFrameRenderer(private val context: Context, private val proxy: Boolean = false,
    /** Longest edge a photo is developed at; 0 = its own. */
    private val photoEdge: Int = if (proxy) PHOTO_PREVIEW_EDGE else 0,
    private val denoise: com.matthew.crs.DenoiseMode = com.matthew.crs.DenoiseMode.OFF) : AutoCloseable {
    companion object {
        const val PHOTO_PREVIEW_EDGE = 1600
        /** [graded] as its [geometry] frames it, at the same scale; [graded] itself when unframed, else it is recycled. */
        internal fun framed(graded: Bitmap, geometry: com.matthew.crs.rapidraw.FrameGeometry): Bitmap {
            if (geometry.isIdentity) return graded
            val scale = graded.width.toDouble() / geometry.sourceWidth  // graded frame vs full resolution
            val out = Bitmap.createBitmap((geometry.outputWidth * scale).toInt().coerceAtLeast(2), (geometry.outputHeight * scale).toInt().coerceAtLeast(2), Bitmap.Config.ARGB_8888)
            drawFramed(Canvas(out).apply { drawColor(Color.BLACK) }, graded, geometry, out.width, out.height, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            graded.recycle()
            return out
        }
        private fun drawFramed(canvas: Canvas, bitmap: Bitmap, geometry: com.matthew.crs.rapidraw.FrameGeometry, width: Int, height: Int, paint: Paint) {
            val aspect = (geometry.outputWidth / geometry.outputHeight).toFloat()
            val w = minOf(width.toFloat(), height * aspect); val h = w / aspect
            val left = (width - w) / 2; val top = (height - h) / 2
            val toBitmap = android.graphics.Matrix().apply {
                setValues(geometry.destinationToBitmap(bitmap.width, bitmap.height, left, top, w, h) + floatArrayOf(0f, 0f, 1f))
            }
            val toCanvas = android.graphics.Matrix()
            check(toBitmap.invert(toCanvas)) { "Framing cannot be drawn" }
            canvas.save(); canvas.clipRect(left, top, left + w, top + h)
            canvas.drawBitmap(bitmap, toCanvas, paint)
            canvas.restore()
        }
    }
    // CPU decode-ahead: while the render thread grades frame N, a producer
    // thread decodes+bins upcoming frames into free slots (RapidFrameSource).
    // Requests coalesce through a tiny mailbox: the producer always works on
    // the newest needed frame and skips indices the audio clock has passed,
    // instead of decoding a FIFO of stale prefetches while the renderer starves.
    private val decodeLock = Object()
    private val decodeQueue = ArrayDeque<Pair<com.matthew.crs.rapidraw.RapidFrameSource, Int>>()
    @Volatile private var decodeShutdown = false
    @Volatile private var latestDueSourceFrame = -1
    private val decodeThread = Thread({
        while (!decodeShutdown) {
            val (src, index) = synchronized(decodeLock) {
                while (decodeQueue.isEmpty() && !decodeShutdown) runCatching { decodeLock.wait() }
                if (decodeQueue.isEmpty()) null else decodeQueue.removeFirst()
            } ?: break
            if (index < latestDueSourceFrame || src !== source) continue
            runCatching { src.decodeAhead(index) }
        }
    }, "CrawDecode").apply { isDaemon = true; start() }
    private fun scheduleDecode(src: com.matthew.crs.rapidraw.RapidFrameSource, index: Int) {
        synchronized(decodeLock) {
            if (decodeQueue.none { it.first === src && it.second == index }) {
                if (decodeQueue.size >= 4) decodeQueue.removeFirst()
                decodeQueue.addLast(src to index)
            }
            decodeLock.notify()
        }
    }
    private fun prefetchNext(project: SequenceProject, frame: Long, sample: VideoSample) {
        val src = source ?: return
        for (ahead in 1..1) {
            val next = SequenceSchedule(project).videoAt(project.rate.time(frame + ahead)) ?: return
            if (next.asset.id != sample.asset.id || next.sourceFrame != sample.sourceFrame + ahead) return
            scheduleDecode(src, next.sourceFrame)
        }
    }
    /** Decode-ahead by timeline frame (used with the audio due frame, which
     *  runs ahead of the last rendered frame while catching up). */
    fun prefetch(project: SequenceProject, frame: Long) {
        val src = source ?: return
        if (assetId == null) return
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: return
        if (sample.asset.id != assetId) return
        scheduleDecode(src, sample.sourceFrame)
    }
    /** The audio due frame: producer skips queued indices below this. */
    fun noteDue(project: SequenceProject, frame: Long) {
        if (assetId == null) return
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: return
        if (sample.asset.id == assetId) latestDueSourceFrame = sample.sourceFrame
    }
    private var assetId: String? = null
    @Volatile private var source: com.matthew.crs.rapidraw.RapidFrameSource? = null
    private var compute: com.matthew.crs.rapidraw.RapidComputeSession? = null
    // Surface presentation (prototype, SurfacePreview flag): pending until the
    // session exists, then attached; falls back to Bitmaps on any failure.
    @Volatile private var pendingSurface: android.view.Surface? = null
    @Volatile private var surfaceSize: Pair<Int, Int>? = null
    @Volatile var surfaceAttached = false
        private set
    fun attachSurface(surface: android.view.Surface) {
        pendingSurface = surface
        val session = compute ?: return
        surfaceAttached = runCatching { session.attachSurface(surface) }.getOrDefault(false)
        if (surfaceAttached) surfaceSize?.let { session.setSurfaceSize(it.first, it.second) }
    }
    fun detachSurface() {
        pendingSurface = null
        runCatching { compute?.detachSurface() }
        surfaceAttached = false
    }
    fun setSurfaceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surfaceSize = width to height
        runCatching { compute?.setSurfaceSize(width, height) }
    }
    fun hasSurface(): Boolean = pendingSurface != null
    private var metadata: com.matthew.crs.rapidraw.RapidSourceMetadata? = null
    private var outputs = emptyArray<Bitmap>()
    private var next = 0
    // Immutable copies handed to Compose. Publishing a scratch buffer directly
    // tears: the UI thread can still be drawing it while this thread clears
    // and redraws it two frames later (visible as the preview cut in half
    // while scrubbing sliders). Published copies must NEVER be recycled
    // manually: Compose display lists can retain them arbitrarily long
    // during fast scrubbing, and drawing a recycled bitmap crashes. They
    // are reclaimed by GC once Compose drops the reference.
    private fun publish(scratch: Bitmap): Bitmap =
        Bitmap.createBitmap(scratch, 0, 0, scratch.width, scratch.height)
    private data class CachedFrame(val bitmap: Bitmap, val metadata: com.matthew.crs.rapidraw.RapidSourceMetadata)
    private val cache = object : LinkedHashMap<String, CachedFrame>(16, .75f, true) {}
    private var cachedGrade: String? = null
    private var cachedGradeHash = ""
    private fun gradeHash(encoded: String): String {
        if(cachedGrade != encoded) {
            cachedGrade = encoded
            cachedGradeHash = java.security.MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
        return cachedGradeHash
    }
    private var cacheBytes = 0L
    private val cacheLimit = 64L * 1024 * 1024
    private fun cacheFrame(key: String, bitmap: Bitmap, sourceMetadata: com.matthew.crs.rapidraw.RapidSourceMetadata) {
        if (!proxy || bitmap.allocationByteCount > cacheLimit) return
        cache[key] = CachedFrame(bitmap, sourceMetadata); cacheBytes += bitmap.allocationByteCount
        while (cacheBytes > cacheLimit && cache.isNotEmpty()) {
            val entry = cache.entries.iterator().next()
            cacheBytes -= entry.value.bitmap.allocationByteCount
            entry.value.bitmap.recycle(); cache.remove(entry.key)
        }
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private fun prepare(sample: VideoSample) {
        check(sample.clip.legacyGrade == null) { "${sample.asset.name} has a legacy grade. Reset its grade to render with RapidRAW." }
        if (sample.asset.kind == AssetKind.PHOTO) { preparePhoto(sample.asset); return }
        if (sample.asset.kind == AssetKind.VIDEO) { prepareEncodedVideo(sample); return }
        if (assetId != sample.asset.id) {
            closeSource()
            val opened = com.matthew.crs.rapidraw.RapidFrameSource.open(context, Uri.parse(sample.asset.uri), proxy, denoise)
            source = opened
            val created = com.matthew.crs.rapidraw.RapidComputeSession(opened.width, opened.height)
            compute = created
            assetId = sample.asset.id
            pendingSurface?.let { pending ->
                surfaceAttached = runCatching { created.attachSurface(pending) }.onFailure { com.matthew.crs.Log.w("ProjectFrameRenderer", "Cannot attach the preview surface", it) }.getOrDefault(false)
                if (surfaceAttached) surfaceSize?.let { created.setSurfaceSize(it.first, it.second) }
            }
        }
        metadata = PipelineTiming.measure("preview.decode_upload") { source!!.upload(sample.sourceFrame, compute!!) }
    }
    private var encodedSource: EncodedVideoSource? = null
    private var encodedLog: CameraLog? = null
    /** Decodes and linearizes the video frame; reopens when the asset or its log encoding changes. */
    private fun prepareEncodedVideo(sample: VideoSample) {
        val asset = sample.asset
        if (assetId != asset.id || encodedLog != asset.log) {
            closeSource()
            val opened = EncodedVideoSource(context, asset, proxy)
            encodedSource = opened; encodedLog = asset.log
            val created = com.matthew.crs.rapidraw.RapidComputeSession(opened.width, opened.height)
            compute = created
            assetId = asset.id
            pendingSurface?.let { pending ->
                surfaceAttached = runCatching { created.attachSurface(pending) }.onFailure { com.matthew.crs.Log.w("ProjectFrameRenderer", "Cannot attach the preview surface", it) }.getOrDefault(false)
                if (surfaceAttached) surfaceSize?.let { created.setSurfaceSize(it.first, it.second) }
            }
        }
        metadata = PipelineTiming.measure("preview.decode_upload") { encodedSource!!.upload(sample.sourceFrame, compute!!) }
    }
    /** Develops a photo once; the RAW data is released as soon as the GPU has the picture. */
    private fun preparePhoto(asset: SourceAsset) {
        if (assetId == asset.id && metadata != null) return
        closeSource()
        val uri = Uri.parse(asset.uri)
        com.matthew.crs.photo.RawPhoto.take(context, uri).use { photo ->
            val (width, height) = photo.size(photoEdge)
            val created = com.matthew.crs.rapidraw.RapidComputeSession(width, height)
            compute = created
            metadata = created.uploadPhoto(photo)
            captured = photo.info.run { StillMetadata(make, model, lens, iso, exposureSeconds, aperture, focalLength, taken) }
            assetId = asset.id
        }
    }
    /** What the monitor shows besides the saved grade; never part of an export.
     *  [framing] false shows the whole frame, uncropped (while framing or masking). */
    data class View(val overlayMask: String? = null, val original: Boolean = false, val framing: Boolean = true)
    private fun geometry(sample: VideoSample, framing: Boolean = true): com.matthew.crs.rapidraw.FrameGeometry =
        if (!framing) com.matthew.crs.rapidraw.FrameGeometry(sample.asset.width, sample.asset.height)
        else com.matthew.crs.rapidraw.FrameGeometry.of(sample.clip.grade.grade(), sample.asset.width, sample.asset.height)
    private fun viewGrade(clip: SequenceClip, view: View) =
        if (view.original) com.matthew.crs.rapidraw.RapidDefaults.schema.defaults(clip.grade.grade().output) else clip.grade.grade()
    private var renderCount = 0
    fun render(project: SequenceProject, frame: Long, view: View = View(), cacheable: Boolean = true): Bitmap {
        if (PipelineTiming.enabled && ++renderCount % 30 == 0) {
            com.matthew.crs.Log.i("PipelineTiming", PipelineTiming.snapshot())
            PipelineTiming.reset()
        }
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame))
        // Unframed, the monitor takes the whole frame's shape.
        val (canvasWidth, canvasHeight) = if (!view.framing && sample != null) projectSizeFor(sample.asset.width, sample.asset.height) else project.width to project.height
        val monitorEdge = if (sample?.asset?.kind == AssetKind.PHOTO) photoEdge.toDouble() else 1280.0
        val monitorScale = if (proxy) minOf(1.0, monitorEdge / maxOf(canvasWidth, canvasHeight)) else 1.0
        val monitorWidth = (canvasWidth * monitorScale).toInt().coerceAtLeast(2)
        val monitorHeight = (canvasHeight * monitorScale).toInt().coerceAtLeast(2)
        if (outputs.firstOrNull()?.width != monitorWidth || outputs.firstOrNull()?.height != monitorHeight) {
            // A published monitor bitmap may still be referenced by Compose.
            outputs = Array(2) { Bitmap.createBitmap(monitorWidth, monitorHeight, Bitmap.Config.ARGB_8888) }
        }
        val out = outputs[next]; next = 1 - next
        if (sample == null) { Canvas(out).drawColor(Color.BLACK); return publish(out) }
        val geometry = geometry(sample, view.framing)
        check(sample.clip.legacyGrade == null) { "Reset this clip's legacy grade before rendering" }
        val key = "${sample.asset.uri}:${sample.sourceFrame}:${sample.asset.log}:${gradeHash(sample.clip.grade.encoded)}:$view"
        val cached = if (proxy) cache[key] else null
        val bitmap = if (cached != null) { metadata = cached.metadata; cached.bitmap } else {
            prepare(sample)
            viewGrade(sample.clip, view).let { grade ->
                PipelineTiming.measure("preview.grade_readback") {
                    compute!!.render(grade, metadata!!, view.overlayMask?.let { com.matthew.crs.rapidraw.RapidMasks.layer(grade, it) })
                }
            }.also { if (cacheable) cacheFrame(key, it, metadata!!) }
        }
        if (!cacheable && proxy) prefetchNext(project, frame, sample)
        // Fresh playback frames that already fit the monitor publish directly:
        // no Canvas scale and no extra copy. Ownership passes to Compose;
        // like publish() copies, these must never be recycled here.
        if (cached == null && !cacheable && geometry.isIdentity && bitmap.width <= out.width && bitmap.height <= out.height &&
            kotlin.math.abs(bitmap.width.toFloat() / bitmap.height - out.width.toFloat() / out.height) <= 0.02f * (out.width.toFloat() / out.height)) {
            return bitmap
        }
        val canvas = Canvas(out); canvas.drawColor(Color.BLACK)
        try {
            if (geometry.isIdentity) {
                val scale = minOf(out.width.toFloat() / bitmap.width, out.height.toFloat() / bitmap.height)
                val width = bitmap.width * scale; val height = bitmap.height * scale
                canvas.drawBitmap(bitmap, null, RectF((out.width-width)/2, (out.height-height)/2,
                    (out.width+width)/2, (out.height+height)/2), paint)
            } else drawFramed(canvas, bitmap, geometry, out.width, out.height, paint)
        } finally { if (cached == null && (!proxy || cache[key]?.bitmap !== bitmap)) bitmap.recycle() }
        return PipelineTiming.measure("preview.present") { publish(out) }
    }
    /** Grade and present directly to the attached surface. False = no usable
     *  surface right now; callers fall back to the Bitmap path. */
    fun renderSurface(project: SequenceProject, frame: Long, view: View = View()): Boolean {
        if (PipelineTiming.enabled && ++renderCount % 30 == 0) {
            com.matthew.crs.Log.i("PipelineTiming", PipelineTiming.snapshot())
            PipelineTiming.reset()
        }
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: return false
        check(sample.clip.legacyGrade == null) { "Reset this clip's legacy grade before rendering" }
        prepare(sample)
        if (!surfaceAttached) {
            val pending = pendingSurface ?: return false
            surfaceAttached = runCatching { compute!!.attachSurface(pending) }.onFailure { com.matthew.crs.Log.w("ProjectFrameRenderer", "Cannot attach the preview surface", it) }.getOrDefault(false)
            if (surfaceAttached) surfaceSize?.let { compute!!.setSurfaceSize(it.first, it.second) }
            if (!surfaceAttached) return false
        }
        val grade = viewGrade(sample.clip, view)
        val framing = geometry(sample, view.framing).framing()
        return PipelineTiming.measure("preview.grade_surface") {
            runCatching {
                compute!!.renderSurface(grade, metadata!!, view.overlayMask?.let { com.matthew.crs.rapidraw.RapidMasks.layer(grade, it) }, framing)
            }.getOrElse { com.matthew.crs.Log.w("ProjectFrameRenderer", "Surface render failed", it); false }
        }
    }

    /** [hdr]: HLG / BT.2020 instead of BT.709 SDR. */
    fun renderP010(project: SequenceProject, frame: Long, image: android.media.Image, hdr: Boolean = false) {
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame))
        if (sample == null) {
            check(P010Output.black(image, project.width, project.height)) { "Encoder did not expose writable P010 planes" }
            return
        }
        prepare(sample)
        compute!!.writeP010(sample.clip.grade.grade(), metadata!!, image, project.width, project.height, geometry(sample).framing(), hdr)
    }

    /** One frame for a still, framed by its grade, at the renderer's resolution (full for a non-proxy renderer): 8-bit, for JPEG. */
    fun still8(project: SequenceProject, frame: Long): Bitmap {
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: error("No picture at this frame")
        prepare(sample)
        val graded = compute!!.render(sample.clip.grade.grade(), metadata!!)
        return framed(graded, geometry(sample))
    }

    /** [frame] graded and framed for a JPEG or JPEG XL file, with the photo's capture information. */
    fun still(project: SequenceProject, frame: Long, options: StillOptions): Pair<com.matthew.crs.rapidraw.StillFrame, StillMetadata?> {
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: error("No picture at this frame")
        prepare(sample)
        val jxl = options.jxl.takeIf { options.format == StillFormat.JXL }
        val samples = when { jxl == null -> com.matthew.crs.rapidraw.StillFrame.Samples.Rgba8; jxl.isFloat -> com.matthew.crs.rapidraw.StillFrame.Samples.RgbHalf
            else -> com.matthew.crs.rapidraw.StillFrame.Samples.Rgb16 }
        return compute!!.still(sample.clip.grade.grade(), metadata!!, geometry(sample), samples, pq = jxl?.pq == true,
            p3 = jxl?.displayP3 ?: options.jpeg.displayP3, gainMap = jxl == null && options.jpeg.ultraHdr) to captured
    }
    private var captured: StillMetadata? = null

    /** [still8]'s counterpart as a 16-bit TIFF; returns its width and height. */
    fun writeTiff16(project: SequenceProject, frame: Long, fd: Int): Pair<Int, Int> {
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: error("No picture at this frame")
        prepare(sample)
        return compute!!.writeTiff16(sample.clip.grade.grade(), metadata!!, geometry(sample), fd)
    }

    /** 16-bit framed still: width, height and RGB samples (display-encoded, 0..65535). */
    fun still16(project: SequenceProject, frame: Long): Triple<Int, Int, ShortArray> {
        val sample = SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: error("No picture at this frame")
        prepare(sample)
        val session = compute!!
        val halves = session.render16(sample.clip.grade.grade(), metadata!!)
        return com.matthew.crs.rapidraw.StillImage.frame16(halves, session.outputWidth, session.outputHeight, geometry(sample))
    }

    /** The clip at [frame] with [grade], at most [size] px wide: LUT previews. */
    fun preview(project: SequenceProject, frame: Long, grade: com.matthew.crs.rapidraw.RapidRawGrade, size: Int): Bitmap? {
        prepare(SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: return null)
        val full = compute!!.render(grade, metadata!!)
        val scaled = Bitmap.createScaledBitmap(full, size, (size.toLong() * full.height / full.width).toInt().coerceAtLeast(1), true)
        if (scaled !== full) full.recycle()
        return scaled
    }
    /** Mask reference colour at source pixel ([x], [y]) of the clip at [frame]. */
    fun pick(project: SequenceProject, frame: Long, x: Float, y: Float): FloatArray? {
        prepare(SequenceSchedule(project).videoAt(project.rate.time(frame)) ?: return null)
        val scale = metadata!!.coordinateScale; val session = compute!!
        return session.pick((x * scale).toInt().coerceIn(0, session.width - 1), (y * scale).toInt().coerceIn(0, session.height - 1))
    }
    val asShot: com.matthew.crs.rapidraw.WhiteBalance? get() = metadata?.let { com.matthew.crs.rapidraw.WhiteBalance(it.asShotTemperature, it.asShotTint) }
    private fun closeSource() {
        runCatching { compute?.detachSurface() }; surfaceAttached = false
        compute?.close(); compute = null
        source?.close(); source = null
        encodedSource?.close(); encodedSource = null; encodedLog = null
        metadata = null; assetId = null; captured = null
    }
    // Published bitmaps are deliberately not recycled here either (see
    // publish): Compose may still be drawing the last copy while the
    // screen tears down. Dropping references lets GC reclaim them.
    override fun close() {
        decodeShutdown = true
        synchronized(decodeLock) { decodeLock.notifyAll() }
        closeSource(); cache.values.forEach { it.bitmap.recycle() }; cache.clear(); cacheBytes = 0; outputs = emptyArray()
    }
}

object P010Output {
    init { System.loadLibrary("crs") }
    fun black(image: android.media.Image, width: Int, height: Int): Boolean = nativeBlack(image, width, height) == 0
    @JvmStatic private external fun nativeBlack(image: android.media.Image, width: Int, height: Int): Int
}
