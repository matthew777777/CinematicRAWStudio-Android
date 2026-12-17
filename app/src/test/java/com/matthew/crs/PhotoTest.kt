// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import com.matthew.crs.photo.PhotoInfo
import com.matthew.crs.photo.RawPhotoNames
import com.matthew.crs.project.*
import com.matthew.crs.rapidraw.*
import org.junit.Assert.*
import org.junit.Test

class PhotoTest {
    private val photo = SourceAsset(uri = "content://p", name = "IMG.CR3", kind = AssetKind.PHOTO, durationUs = 1_000_000,
        width = 8192, height = 6144, frames = 1, fps = 1.0)

    @Test fun photoIsOneFrameProject() {
        val (w, h) = projectSizeFor(photo.width, photo.height)
        val project = SequenceProject(width = w, height = h, rate = FrameRate(1)).append(photo)
        assertEquals(1, project.frameCount)
        assertEquals(0, SequenceSchedule(project).videoAt(0)!!.sourceFrame)
    }
    @Test fun audioStaysOffTheVideoTrack() {
        val audio = SourceAsset(uri = "content://a", name = "a.wav", kind = AssetKind.AUDIO, durationUs = 1_000_000, hasAudio = true)
        assertThrows(IllegalArgumentException::class.java) { SequenceProject().append(audio) }
    }
    @Test fun exportShrinksOnlyWhenMemoryIsShort() {
        val mb = 1L shl 20
        assertEquals(0, FrameStills.photoEdge(4096, 3072, 520 * mb))
        val edge = FrameStills.photoEdge(8192, 6144, 800 * mb)
        assertTrue("$edge", edge in 3500..5000)
        assertTrue(8192L * 6144 * 6 + edge.toLong() * edge * 3 / 4 * 36 <= 800 * mb)
        assertEquals(1600, FrameStills.photoEdge(8192, 6144, 100 * mb))
        assertEquals(0, FrameStills.photoEdge(1200, 900, 0))
    }
    @Test fun knowsRawFiles() {
        for (name in listOf("a.DNG", "b.cr3", "c.NEF", "d.arw", "e.raf")) assertTrue(name, RawPhotoNames.isRaw(name))
        for (name in listOf("a.craw", "b.jpg", "c", "dng")) assertFalse(name, RawPhotoNames.isRaw(name))
    }
    @Test fun readsPhotoInformation() {
        val info = PhotoInfo.parse("""{"width":4000,"height":6000,"make":"Canon","model":"Canon EOS R6","lens":"","sensor":"Bayer","iso":100,
            "exposureTime":0.01,"aperture":null,"focalLength":50.0,"taken":null,"temperature":5200.0,"tint":3.0,"sceneReferred":true,
            "dngBaseline":null,"highlightPreservation":0.5}""")
        assertEquals("Canon EOS R6", info.camera); assertEquals(100, info.iso); assertNull(info.aperture); assertNull(info.dngBaseline)
        assertTrue(info.metadata(.5f).baselineEnabled)
    }
    @Test fun tiffHeaderMatchesWriter() {
        val rgb = ShortArray(3 * 2 * 3) { it.toShort() }
        val file = StillImage.tiff16(3, 2, rgb); val head = StillImage.tiffHeader(3, 2)
        assertEquals(head.size + 3 * 2 * 6, file.size)
        assertArrayEquals(head, file.copyOf(head.size))
        assertEquals(4096 to 3072, StillImage.framedSize(4096, FrameGeometry(8192, 6144)))
    }

    private data class Item(val name: String, val date: Long, val mark: Mark = Mark(), val type: String = "DNG")
    private fun GalleryOptions.names(items: List<Item>, edited: Set<String> = emptySet()) =
        arrange(items, { it.mark }, { it.name in edited }, { setOf(it.type) }, { it.name }, { it.date }, { 0 }).map { it.name }
    @Test fun galleryFiltersAndSorts() {
        val items = listOf(Item("b", 1, Mark(3, Flag.Pick)), Item("A", 2, Mark(5, null, ColorLabel.Red), "CR3"), Item("c", 3))
        assertEquals(listOf("c", "A", "b"), GalleryOptions().names(items))
        assertEquals(listOf("A", "b", "c"), GalleryOptions(GallerySort.Name, true).names(items))
        assertEquals(listOf("A", "b", "c"), GalleryOptions(GallerySort.Rating).names(items))
        assertEquals(listOf("A", "b"), GalleryOptions(rating = 3).names(items))
        assertEquals(listOf("b"), GalleryOptions(rating = 3, rule = RatingRule.Exactly).names(items))
        assertEquals(listOf("c"), GalleryOptions(rating = 0, rule = RatingRule.Exactly).names(items))
        assertEquals(listOf("c", "A"), GalleryOptions(flags = setOf(null)).names(items))
        assertEquals(listOf("A"), GalleryOptions(labels = setOf(ColorLabel.Red)).names(items))
        assertEquals(listOf("A"), GalleryOptions(types = setOf("CR3")).names(items))
        assertEquals(listOf("c", "A"), GalleryOptions(edited = false).names(items, setOf("b")))
    }
    @Test fun marksSurviveSaving() {
        val marks = mapOf("content://a" to Mark(4, Flag.Reject, ColorLabel.Blue), "content://b" to Mark(1))
        assertEquals(marks, LibraryMarks.decode(LibraryMarks.encode(marks)))
    }

    @Test fun kelvinFollowsRapidRaw() {
        val defaults = RapidDefaults.schema.defaults(); val asShot = WhiteBalance(5000.0, 10.0)
        assertEquals(asShot, WhiteBalance.of(defaults, asShot))
        // 20 steps of 1.5 mired from 200 mired.
        val old = WhiteBalance.of(defaults.withValue("temperature", 20).withValue("tint", -10), asShot)
        assertEquals(1e6 / 170, old.temperature, 1e-6); assertEquals(-5.0, old.tint, 1e-9)
        val set = defaults.withValue("temperature", 20).withWhiteBalance(WhiteBalance(3200.0, 4.0), asShot)
        assertEquals(WhiteBalance(3200.0, 4.0), WhiteBalance.of(set, WhiteBalance(7000.0, 0.0)))
        assertEquals(defaults.encode(), set.withWhiteBalance(asShot, asShot).encode())
    }
    @Test fun scrollingDoesNotMoveSliders() {
        assertEquals(DragIntent.Scroll, dragIntent(6f, 12f, 14f))
        assertEquals(DragIntent.Scroll, dragIntent(14f, 9f, 14f))
        assertEquals(DragIntent.Undecided, dragIntent(13f, 1f, 14f))
        assertEquals(DragIntent.Slide, dragIntent(-15f, 3f, 14f))
    }
    @Test fun exportOptionsSurviveSavingAndStayValid() {
        val options = StillOptions(StillFormat.JXL, JpegOptions(88, ChromaSubsampling.Yuv444, true, true), JxlOptions(false, JxlDepth.Bit12, false, 90, 4, 2, true))
        assertEquals(options, StillOptions.decode(options.encode()))
        assertEquals(JxlDepth.Bit10, JxlOptions(pq = true, depth = JxlDepth.Bit8).resolved().depth)
        assertFalse(JxlOptions(depth = JxlDepth.Bit12, halfFloat = true).resolved().halfFloat)
        assertTrue(JxlOptions().isLossless); assertFalse(JxlOptions(halfFloat = true).isLossless)
    }
    @Test fun exifHoldsCaptureInformation() {
        val b = java.nio.ByteBuffer.wrap(StillMetadata("Canon", "EOS R6", "RF50", 400, 1 / 250.0, 2.8, 50.0, "2026:12:17 10:00:00").exif(6000, 4000, false)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun entry(ifd: Int, tag: Int) = (0 until b.getShort(ifd)).map { ifd + 2 + it * 12 }.first { b.getShort(it).toInt() and 0xffff == tag }
        val sub = b.getInt(entry(8, 0x8769) + 8)
        assertEquals(400, b.getShort(entry(sub, 0x8827) + 8).toInt()); assertEquals(6000, b.getInt(entry(sub, 0xA002) + 8)); assertEquals(-1, b.getShort(entry(sub, 0xA001) + 8).toInt())
        val shutter = b.getInt(entry(sub, 0x829A) + 8); assertEquals(250.0, b.getInt(shutter + 4).toDouble() / b.getInt(shutter), .01)
        val model = b.getInt(entry(8, 0x0110) + 8); assertEquals('E'.code.toByte(), b.get(model))
    }
}
