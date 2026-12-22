// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import com.matthew.crs.IncomingFiles.Kind
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class IncomingFilesTest {
    @Test fun eitherTheNameOrTheTypeIsEnough() {
        assertEquals(Kind.Photo, IncomingFiles.kind("IMG_1.DNG", "image/*"))
        assertEquals(Kind.Photo, IncomingFiles.kind("IMG_1.nef", "application/octet-stream"))
        assertEquals(Kind.Photo, IncomingFiles.kind("12345", "image/x-adobe-dng"))
        assertEquals(Kind.Footage, IncomingFiles.kind("take.craw", null))
        assertEquals(Kind.Footage, IncomingFiles.kind("12345", "video/mp4"))
        for ((name, type) in listOf("a.jpg" to "image/jpeg", "a.pdf" to "application/pdf", "a" to null)) assertEquals(name, Kind.Unsupported, IncomingFiles.kind(name, type))
    }

    @Test fun sharedPhotosAreNotCalledFrames() {
        fun type(name: String) = com.matthew.crs.photo.Photo.type(name, com.matthew.crs.photo.PhotoOrigin.Frame)
        assertEquals("Frame", type("take_000012_0a1b2c3d.dng")); assertEquals("NEF", type("DSC_1_0a1b2c3d4e5f.nef"))
    }

    /** Per action, the types the manifest offers the app for. */
    private fun offered(): Map<String, Set<String>> {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val filters = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("intent-filter")
        fun Element.values(tag: String, name: String) = getElementsByTagName(tag).let { all -> List(all.length) { (all.item(it) as Element).getAttribute(name) } }.filter { it.isNotEmpty() }
        return (0 until filters.length).map { filters.item(it) as Element }.flatMap { f ->
            f.values("action", "android:name").map { it.substringAfterLast('.') to f.values("data", "android:mimeType").toSet() } }.toMap()
    }

    @Test fun theManifestOffersEveryRawTypeEverywhere() {
        val types = offered(); val raw = IncomingFiles.RAW_TYPES.map { "image/$it" }
        for (action in listOf("VIEW", "EDIT", "SEND", "SEND_MULTIPLE")) assertTrue(action, types.getValue(action).containsAll(raw))
        for (action in listOf("VIEW", "EDIT", "SEND")) assertTrue(action, types.getValue(action).containsAll(listOf("video/mp4", "video/quicktime", "application/octet-stream")))
    }

    @Test fun otherFilesAreNotOffered() =
        assertTrue(offered().values.flatten().none { it == "*/*" || it == "image/*" || it == "image/jpeg" })
}
