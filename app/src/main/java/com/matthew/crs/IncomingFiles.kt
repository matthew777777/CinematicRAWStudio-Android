// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.matthew.crs.photo.PhotoLibrary
import com.matthew.crs.photo.RawPhotoNames
import com.matthew.crs.project.ProjectMedia

/** Files other apps hand over: Open With, Edit In and Share. */
object IncomingFiles {
    enum class Kind { Photo, Footage, Unsupported }

    /** RAW photo types (the manifest lists them too), without "image/". */
    val RAW_TYPES = setOf("x-adobe-dng", "dng", "x-dng", "x-canon-cr2", "x-canon-cr3", "x-canon-crw",
        "x-nikon-nef", "x-nikon-nrw", "x-sony-arw", "x-sony-sr2", "x-sony-srf", "x-fuji-raf",
        "x-panasonic-rw2", "x-panasonic-raw", "x-olympus-orf", "x-pentax-pef", "x-samsung-srw", "x-hasselblad-3fr",
        "x-kodak-dcr", "x-kodak-kdc", "x-minolta-mrw", "x-sigma-x3f")

    /** Senders often know only one of the two: a gallery may say just "image/…", a file manager only the name. */
    fun kind(name: String, type: String?): Kind {
        val mime = type.orEmpty().lowercase()
        return when {
            RawPhotoNames.isRaw(name) || mime.removePrefix("image/") in RAW_TYPES -> Kind.Photo
            name.endsWith(".craw", ignoreCase = true) || ProjectMedia.isVideoName(name) || mime.startsWith("video/") -> Kind.Footage
            else -> Kind.Unsupported
        }
    }

    @Suppress("DEPRECATION") // The typed getters fail on some Android 13 builds.
    fun uris(intent: Intent?): List<Uri> = when (intent?.action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
        Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty().filterNotNull()
        else -> listOfNotNull(intent?.data)
    }.filter { it.scheme == "content" || it.scheme == "file" }.distinct()

    /** [open]: the file to edit now. [photos]: how many were added to Photos. [problem]: what to tell the user. */
    class Received(val open: Uri?, val photos: Int, val problem: String?)

    fun receive(context: Context, uris: List<Uri>): Received {
        val photos = ArrayList<Uri>(); val footage = ArrayList<Uri>(); val problems = ArrayList<String>()
        for (uri in uris) {
            val name = ProjectMedia.name(context, uri)
            try {
                when (kind(name, runCatching { context.contentResolver.getType(uri) }.getOrNull())) {
                    Kind.Photo -> photos += PhotoLibrary.receive(context, uri)
                    // Too large to copy: read in place.
                    Kind.Footage -> { PhotoLibrary.keepAccess(context, uri); footage += uri }
                    Kind.Unsupported -> problems += "“$name” is not a RAW photo, a .craw capture or a video."
                }
            } catch (e: Exception) { Log.w("IncomingFiles", "Cannot receive $name ($uri)", e); problems += "Cannot open “$name”: ${e.message ?: "the other app does not share it"}" }
        }
        val single = uris.size == 1
        if (!single && footage.isNotEmpty()) problems += "Videos and .craw captures open one at a time."
        return Received(if (single) (photos + footage).firstOrNull() else null, photos.size, problems.takeIf { it.isNotEmpty() }?.joinToString("\n"))
    }
}
