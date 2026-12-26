// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.photo

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.util.LruCache
import com.matthew.crs.CrawClip
import com.matthew.crs.project.ProjectMedia
import com.matthew.crs.rapidraw.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Where a photo in the Photos tab comes from; decides what removing it does. Frame: a file of the app's own. */
enum class PhotoOrigin { Folder, Imported, Frame }
data class Photo(val uri: Uri, val name: String, val bytes: Long, val modified: Long, val origin: PhotoOrigin) {
    /** "Frame" for one taken out of a capture, otherwise the file type. Photos other apps sent end in a longer id. */
    val type: String get() = type(name, origin)
    companion object {
        private val RECEIVED = Regex("_[0-9a-f]{12}\\.[a-z0-9]+$")
        fun type(name: String, origin: PhotoOrigin) =
            if (origin == PhotoOrigin.Frame && !RECEIVED.containsMatchIn(name)) "Frame" else name.substringAfterLast('.').uppercase()
    }
}

/** The photos of the Photos tab: a chosen folder, single imports, and frames taken out of CRAW takes. */
object PhotoLibrary {
    /** The last listing: the tab shows it at once and looks for changes behind it. */
    @Volatile var latest: List<Photo>? = null; internal set
    /** View options with their filters, while the app runs. */
    internal var options: com.matthew.crs.GalleryOptions? = null
    private fun prefs(context: Context) = context.getSharedPreferences("photos", Context.MODE_PRIVATE)
    fun folders(context: Context): List<Uri> = com.matthew.crs.LibraryFolders.list(context, "photos")
    fun addFolder(context: Context, tree: Uri): List<Uri> {
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return com.matthew.crs.LibraryFolders.add(context, "photos", tree)
    }
    fun removeFolder(context: Context, tree: Uri): List<Uri> = com.matthew.crs.LibraryFolders.remove(context, "photos", tree)
    /** Folders the last listing could not read. */
    @Volatile var unavailable: Set<Uri> = emptySet(); private set
    private fun imports(context: Context): List<String> =
        JSONArray(prefs(context).getString("imports", "[]")).let { a -> List(a.length()) { a.getString(it) } }
    private fun saveImports(context: Context, uris: List<String>) =
        prefs(context).edit().putString("imports", JSONArray(uris).toString()).apply()

    /** Keeps [uris] in the tab, newest first. Returns the names of files that are not RAW photos. */
    fun import(context: Context, uris: List<Uri>): List<String> {
        val (raw, other) = uris.partition { RawPhotoNames.isRaw(ProjectMedia.name(context, it)) }
        raw.forEach { runCatching { context.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        val added = raw.map { it.toString() }
        synchronized(this) { saveImports(context, added + (imports(context) - added.toSet())) }
        return other.map { ProjectMedia.name(context, it) }
    }

    /** A folder that cannot be read is left out and noted in [unavailable]; the rest stay listed. */
    fun list(context: Context): Result<List<Photo>> = runCatching {
        val seen = HashSet<String>()
        val read = folders(context).associateWith { runCatching { inFolder(context, it) } }
        unavailable = read.filterValues { it.isFailure }.keys
        (frames(context) + imported(context) + read.values.flatMap { it.getOrDefault(emptyList()) })
            .filter { seen.add("${it.name}|${it.bytes}|${if (it.origin == PhotoOrigin.Frame) it.uri else ""}") }
            .sortedByDescending { it.modified }
    }
    fun listWithoutFolder(context: Context): List<Photo> = (frames(context) + imported(context)).sortedByDescending { it.modified }

    private fun inFolder(context: Context, tree: Uri): List<Photo> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return query(context, children) { DocumentsContract.buildDocumentUriUsingTree(tree, it) }
    }
    private fun query(context: Context, children: Uri, document: (String) -> Uri): List<Photo> {
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val out = ArrayList<Photo>()
        context.contentResolver.query(children, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                if (RawPhotoNames.isRaw(name)) out += Photo(document(c.getString(0)), name, c.getLong(2), c.getLong(3), PhotoOrigin.Folder)
            }
        }
        return out
    }
    private fun imported(context: Context): List<Photo> = imports(context).mapNotNull { text ->
        val uri = Uri.parse(text)
        // A provider may leave out columns, or have lost the file: then it is not listed.
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                fun column(name: String) = c.getColumnIndex(name)
                val size = column(android.provider.OpenableColumns.SIZE); val date = column(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                Photo(uri, c.getString(column(android.provider.OpenableColumns.DISPLAY_NAME)), if (size >= 0) c.getLong(size) else 0,
                    if (date >= 0) c.getLong(date) else 0, PhotoOrigin.Imported)
            }
        }.getOrNull()
    }

    private fun frameFolder(context: Context) = File(context.filesDir, "photos")
    private fun frames(context: Context): List<Photo> = frameFolder(context).listFiles { f -> RawPhotoNames.isRaw(f.name) }.orEmpty()
        .map { Photo(Uri.fromFile(it), it.name, it.length(), it.lastModified(), PhotoOrigin.Frame) }

    /**
     * Frame [index] (from 0) of a take as a DNG photo with the take's [grade] to start from.
     * The same frame again opens the photo as it was left.
     */
    fun fromTake(context: Context, take: Uri, name: String, index: Int, grade: RapidRawGrade): Uri {
        val id = MessageDigest.getInstance("SHA-256").digest(take.toString().toByteArray()).take(4).joinToString("") { "%02x".format(it) }
        val base = name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(60)
        val file = File(frameFolder(context).apply { mkdirs() }, "${base}_${"%06d".format(index + 1)}_$id.dng")
        val uri = Uri.fromFile(file)
        if (file.exists()) return uri
        val part = File(file.path + ".part")
        try {
            CrawClip.open(context, take)?.use { clip ->
                android.os.ParcelFileDescriptor.open(part, android.os.ParcelFileDescriptor.MODE_CREATE or android.os.ParcelFileDescriptor.MODE_TRUNCATE or
                    android.os.ParcelFileDescriptor.MODE_READ_WRITE).use { check(clip.writeOriginalDng(index, it.fd)) { "Cannot read frame ${index + 1}" } }
            } ?: error("Cannot open the capture")
            RapidGradeStore.save(context, uri.toString(), grade)
            check(part.renameTo(file)) { "Cannot store the photo" }
        } finally { part.delete() }
        return uri
    }

    /** Asks to read [uri] after this session too; false when the sender lends it only for now. */
    fun keepAccess(context: Context, uri: Uri): Boolean =
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess

    /**
     * Keeps a RAW photo another app opened or shared, and returns where. Permission to read it usually ends with this
     * session, so the app stores a copy, named after its contents: the same photo again opens with its edits.
     */
    fun receive(context: Context, uri: Uri): Uri {
        val name = ProjectMedia.name(context, uri)
        if (RawPhotoNames.isRaw(name) && uri.scheme == "content" && keepAccess(context, uri)) { import(context, listOf(uri)); return uri }
        val folder = frameFolder(context).apply { mkdirs() }
        val part = File.createTempFile("incoming", ".part", folder)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            (context.contentResolver.openInputStream(uri) ?: error("the file is unavailable")).use { input ->
                java.security.DigestOutputStream(part.outputStream(), digest).use { input.copyTo(it, 1 shl 18) }
            }
            check(part.length() > 0) { "the file is empty" }
            val id = digest.digest().take(6).joinToString("") { "%02x".format(it) }
            val extension = if (RawPhotoNames.isRaw(name)) name.substringAfterLast('.').lowercase() else "dng"
            val file = File(folder, "${name.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9_-]"), "_").take(60)}_$id.$extension")
            check(file.exists() || part.renameTo(file)) { "the photo cannot be stored" }
            return Uri.fromFile(file)
        } finally { part.delete() }
    }

    /** Takes a photo out of the tab. Only a frame's own copy is deleted; other files are never touched. */
    fun remove(context: Context, photo: Photo) {
        when (photo.origin) {
            PhotoOrigin.Frame -> check(File(requireNotNull(photo.uri.path)).delete()) { "Cannot delete ${photo.name}" }
            PhotoOrigin.Imported -> {
                synchronized(this) { saveImports(context, imports(context) - photo.uri.toString()) }
                runCatching { context.contentResolver.releasePersistableUriPermission(photo.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            PhotoOrigin.Folder -> error("Photos of a folder stay while the folder is chosen")
        }
        PhotoThumbs.forget(context, photo.uri)
    }
}

/** Small pictures for the grid: the edited look once a photo was opened, the camera's JPEG or a quick development before. */
object PhotoThumbs {
    private const val EDGE = 420
    private val cache = object : LruCache<String, Bitmap>(24 shl 20) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount }
    /** Changes when a thumbnail does. */
    val revision = androidx.compose.runtime.mutableIntStateOf(0)
    private fun folder(context: Context) = File(context.cacheDir, "photo-thumbs").apply { mkdirs() }
    private fun key(uri: Uri) = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    private fun file(context: Context, uri: Uri) = File(folder(context), key(uri) + ".jpg")

    fun cached(uri: Uri): Bitmap? = cache.get(uri.toString())
    /** Frees the pictures in memory; the disk keeps them. */
    fun trim() = cache.evictAll()
    private fun read(path: String): Bitmap? = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
    // Stored thumbnails read in parallel; previews are cut out of their files a few at a
    // time, developments one at a time. Tiles that leave the screen leave the queue.
    private val previews = Semaphore(3)
    private val developments = Mutex()
    suspend fun load(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        cached(uri)?.let { return@withContext it }
        read(file(context, uri).path)?.let { cache.put(uri.toString(), it); return@withContext it }
        val edited = runCatching { RapidGradeStore.load(context, uri.toString(), RapidDefaults.schema) }.getOrNull()
        var made = if (edited == null) previews.withPermit { runCatching { RawPhoto.embeddedPreview(context, uri, EDGE) }.getOrNull() } else null
        if (made == null) made = developments.withLock {
            // Files without a preview are developed, which waits until the phone has room for it.
            while (PhotoMemory.available(context) < DEVELOP_BYTES) delay(2000)
            ensureActive()
            runCatching { synchronized(RawPhoto.decoding) { develop(context, uri, edited ?: RapidDefaults.schema.defaults()) } }
                .onFailure { com.matthew.crs.Log.w("PhotoThumbs", "No thumbnail", it) }.getOrNull()
        }
        made?.let { store(context, uri, it) }
    }
    private const val DEVELOP_BYTES = 500L shl 20
    private fun develop(context: Context, uri: Uri, grade: RapidRawGrade): Bitmap = RawPhoto.open(context, uri).use { photo ->
        val (w, h) = photo.size(EDGE)
        val graded = RapidComputeSession(w, h).use { it.render(grade, it.uploadPhoto(photo)) }
        com.matthew.crs.project.ProjectFrameRenderer.framed(graded, FrameGeometry.of(grade, photo.info.width, photo.info.height))
    }
    private fun store(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        runCatching {
            val target = file(context, uri); val part = File(target.path + ".part")
            part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }; part.renameTo(target)
        }
        val small = bitmap.copy(Bitmap.Config.RGB_565, false) ?: bitmap
        cache.put(uri.toString(), small)
        return small
    }
    /** The editor's last picture becomes the thumbnail. */
    fun update(context: Context, uri: Uri, edited: Bitmap) {
        val scale = EDGE.toFloat() / maxOf(edited.width, edited.height)
        val small = if (scale >= 1f) edited else Bitmap.createScaledBitmap(edited, (edited.width * scale).toInt().coerceAtLeast(1), (edited.height * scale).toInt().coerceAtLeast(1), true)
        store(context, uri, small); revision.intValue++
    }
    fun forget(context: Context, uri: Uri) { cache.remove(uri.toString()); file(context, uri).delete(); revision.intValue++ }
}
