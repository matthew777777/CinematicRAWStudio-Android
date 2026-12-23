// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.photo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import com.matthew.crs.rapidraw.RapidSourceMetadata
import org.json.JSONObject
import java.io.Closeable
import java.io.FileInputStream

/** What a RAW file says about its picture. [width] and [height] are upright, at full resolution. */
data class PhotoInfo(
    val width: Int, val height: Int, val make: String, val model: String, val lens: String, val sensor: String,
    val iso: Int?, val exposureSeconds: Double?, val aperture: Double?, val focalLength: Double?, val taken: String?,
    val temperature: Double, val tint: Double, val sceneReferred: Boolean, val dngBaseline: Float?, val highlightPreservation: Float,
) {
    val megapixels: Double get() = width.toDouble() * height / 1e6
    /** "Canon EOS R6", without a maker's name twice. */
    val camera: String get() = if (model.startsWith(make, ignoreCase = true)) model else "$make $model".trim()

    /** RapidRAW's defaults: files without a baseline of their own open 0.7 EV brighter. */
    fun metadata(scale: Float) = RapidSourceMetadata(true, temperature, tint, sceneReferred = sceneReferred, dngBaseline = dngBaseline,
        highlightPreservation = highlightPreservation, baselineEnabled = true, baselineAmount = 0.7f, compensateHighlights = true, coordinateScale = scale)

    companion object {
        fun parse(text: String): PhotoInfo = JSONObject(text).run {
            fun number(key: String) = if (isNull(key)) null else getDouble(key)
            PhotoInfo(getInt("width"), getInt("height"), getString("make"), getString("model"), getString("lens"), getString("sensor"),
                number("iso")?.toInt(), number("exposureTime"), number("aperture"), number("focalLength"), if (isNull("taken")) null else getString("taken"),
                getDouble("temperature"), getDouble("tint"), getBoolean("sceneReferred"), number("dngBaseline")?.toFloat(), getDouble("highlightPreservation").toFloat())
        }
    }
}

object RawPhotoNames {
    /** What other cameras call their RAW files: every format the decoder reads. */
    private val EXTENSIONS = setOf("dng", "cr2", "cr3", "crw", "nef", "nrw", "arw", "sr2", "srf", "srw", "raf", "rw2", "rwl", "orf", "ori",
        "pef", "3fr", "fff", "iiq", "mos", "mef", "mrw", "dcr", "dcs", "kdc", "erf", "x3f", "ari", "raw", "cap", "eip", "qtk", "bay", "gpr", "k25", "ptx")
    fun isRaw(name: String) = name.substringAfterLast('.', "").lowercase() in EXTENSIONS
}

/** Memory this app can take before Android starts closing other apps. */
object PhotoMemory {
    fun available(context: Context): Long = android.app.ActivityManager.MemoryInfo().also {
        (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it)
    }.let { it.availMem - it.threshold }
}

/** How strongly the learned demosaic cleans noise: [scale] times the noise measured in the photo is what it is told. */
enum class NoiseRemoval(val title: String, val note: String, val scale: Int) {
    Low("Low", "Most fine detail, most grain", 1), Medium("Medium", "Less grain, almost the same detail in good light", 2), High("High", "Smoothest, fine texture gets softer", 4);
    fun save(context: Context) = context.getSharedPreferences("photos", Context.MODE_PRIVATE).edit().putString("noise-removal", name).apply()
    companion object {
        fun of(name: String?) = entries.find { it.name == name } ?: Medium
        fun load(context: Context) = of(context.getSharedPreferences("photos", Context.MODE_PRIVATE).getString("noise-removal", null))
    }
}

/** A decoded RAW photo of any camera (native memory, up to a few hundred MB): close it as soon as it is developed. */
class RawPhoto private constructor(private var handle: Long) : Closeable {
    val info = PhotoInfo.parse(String(nativeInfo(handle), Charsets.UTF_8))
    internal fun nativeHandle(): Long { check(handle != 0L) { "Photo is closed" }; return handle }
    /** Upright size with a long edge of at most [maxEdge] (0 = full size). */
    fun size(maxEdge: Int): Pair<Int, Int> = nativeSize(nativeHandle(), maxEdge).let { it[0] to it[1] }
    override fun close() { if (handle != 0L) { nativeClose(handle); handle = 0 } }

    companion object {
        init { System.loadLibrary("rapidrawhost") }

        fun open(context: Context, uri: Uri): RawPhoto {
            nativeNoiseRemoval(NoiseRemoval.load(context).scale)
            return context.contentResolver.openFileDescriptor(uri, "r")?.use { RawPhoto(nativeOpen(it.fd)) } ?: error("Cannot open this photo")
        }

        /** The camera's own JPEG, upright, or null when the file has none. Decoded at about the size asked for. */
        fun embeddedPreview(context: Context, uri: Uri, maxEdge: Int): Bitmap? = context.contentResolver.openFileDescriptor(uri, "r")?.use { file ->
            val (offset, width, height, orientation) = nativePreview(file.fd, maxEdge) ?: return null
            var sample = 1
            while (maxOf(width, height) / (sample * 2) >= maxEdge) sample *= 2
            val stream = FileInputStream(file.fileDescriptor).apply { channel.position(offset) }
            val picture = BitmapFactory.decodeStream(stream.buffered(1 shl 16), null, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scale = minOf(1f, maxEdge.toFloat() / maxOf(picture.width, picture.height))
            val matrix = Matrix().apply {
                setScale(scale, scale)
                if (orientation.toInt() in intArrayOf(2, 5, 7)) postScale(-1f, 1f)
                if (orientation.toInt() == 4) postScale(1f, -1f)
                when (orientation.toInt()) { 3 -> postRotate(180f); 6, 7 -> postRotate(90f); 5, 8 -> postRotate(270f) }
            }
            Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, matrix, true).also { if (it !== picture) picture.recycle() }
        }

        /** One photo is decoded at a time: each takes up to several hundred MB. */
        internal val decoding = Any()

        // The editor reads a photo's size first and develops it a moment later: decode it once.
        private var prepared: Pair<String, RawPhoto>? = null
        @Synchronized fun prepare(context: Context, uri: Uri): PhotoInfo {
            prepared?.second?.close(); prepared = null
            PhotoThumbs.trim(); com.matthew.crs.Thumbs.cache.evictAll()
            check(PhotoMemory.available(context) > 200L shl 20) { "Not enough free memory to open this photo. Close other apps and try again." }
            return synchronized(decoding) { open(context, uri) }.also { prepared = uri.toString() to it }.info
        }
        @Synchronized fun take(context: Context, uri: Uri): RawPhoto {
            val ready = prepared; prepared = null
            if (ready?.first == uri.toString()) return ready.second
            ready?.second?.close()
            return synchronized(decoding) { open(context, uri) }
        }
        /** Frees a prepared photo nobody developed, if it is [uri]. */
        @Synchronized fun release(uri: Uri) { if (prepared?.first == uri.toString()) { prepared?.second?.close(); prepared = null } }

        @JvmStatic private external fun nativeNoiseRemoval(scale: Int)
        @JvmStatic private external fun nativeOpen(fd: Int): Long
        @JvmStatic private external fun nativeClose(photo: Long)
        @JvmStatic private external fun nativeInfo(photo: Long): ByteArray
        @JvmStatic private external fun nativeSize(photo: Long, maxEdge: Int): IntArray
        @JvmStatic private external fun nativePreview(fd: Int, minEdge: Int): LongArray?
    }
}
