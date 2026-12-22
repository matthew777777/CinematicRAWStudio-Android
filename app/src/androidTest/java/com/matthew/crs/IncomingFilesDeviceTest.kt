// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.photo.PhotoLibrary
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class IncomingFilesDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun offered(action: String, type: String): Boolean {
        val uri = Uri.parse("content://media/external/images/media/1")
        val intent = Intent(action).apply { if (action == Intent.ACTION_SEND) setType(type).putExtra(Intent.EXTRA_STREAM, uri) else setDataAndType(uri, type) }
        return context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).any { it.activityInfo.packageName == context.packageName }
    }

    @Test fun androidOffersTheAppForDngAndVideoButNotJpeg() {
        for (action in listOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT, Intent.ACTION_SEND)) {
            for (type in listOf("image/x-adobe-dng", "image/dng", "image/*", "video/mp4")) assertTrue("$action $type", offered(action, type))
            for (type in listOf("image/jpeg", "application/pdf")) assertFalse("$action $type", offered(action, type))
        }
    }

    @Test fun severalFilesAreSortedOut() {
        val sent = listOf("One.dng", "Two.NEF", "Holiday.jpg", "Clip.mp4").mapIndexed { i, name -> File(context.cacheDir, name).apply { writeBytes(ByteArray(3000) { (it * 5 + i).toByte() }) } }
        val before = PhotoLibrary.listWithoutFolder(context).map { it.uri }.toSet()
        try {
            val share = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(sent.map { Uri.fromFile(it) }))
            val received = IncomingFiles.receive(context, IncomingFiles.uris(share))
            assertEquals(2, received.photos); assertNull(received.open)
            assertTrue(received.problem!!, "Holiday.jpg" in received.problem!! && "one at a time" in received.problem!!)
            assertEquals(setOf("DNG", "NEF"), PhotoLibrary.listWithoutFolder(context).filter { it.uri !in before }.map { it.type }.toSet())
        } finally {
            PhotoLibrary.listWithoutFolder(context).filter { it.uri !in before }.forEach { File(it.uri.path!!).delete() }
            sent.forEach { it.delete() }
        }
    }

    @Test fun aSharedPhotoIsCopiedOnce() {
        val sent = File(context.cacheDir, "Shared Photo.dng").apply { writeBytes(ByteArray(5000) { (it * 7).toByte() }) }
        val first = PhotoLibrary.receive(context, Uri.fromFile(sent))
        try {
            assertEquals(first, PhotoLibrary.receive(context, Uri.fromFile(sent)))
            assertArrayEquals(sent.readBytes(), File(first.path!!).readBytes())
            assertTrue(PhotoLibrary.listWithoutFolder(context).any { it.uri == first })
        } finally { File(first.path!!).delete(); sent.delete() }
    }
}
