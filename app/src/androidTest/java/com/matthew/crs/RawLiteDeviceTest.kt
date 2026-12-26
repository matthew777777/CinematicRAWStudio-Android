// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.net.Uri
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.project.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Converts Android/data/<app>/files/rawlite/take_LITE.craw with the phone's own video decoder. */
class RawLiteDeviceTest {
    @Test fun phoneDecoderMakesANormalCapture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.getExternalFilesDir(null), "rawlite")
        val source = File(folder, "take_LITE.craw")
        assumeTrue("no test capture", source.exists())
        val uri = Uri.fromFile(source)
        val before = CrawClip.open(context, uri)!!.use { it.info }
        assertTrue(before.isRawLite)
        assertThrows(IllegalArgumentException::class.java) { ProjectMedia.importRaw(context, uri) }
        val (project, parent) = CompactConverter.prepare(context, uri)
        val job = ExportJob(project = project, settings = ExportSettings(output = ExportOutput.CRAW_COMPACT), destination = parent.toString())
        val started = System.nanoTime()
        val result = runBlocking { CompactConverter.export(context, job) { _, _ -> } }
        val seconds = (System.nanoTime() - started) / 1e9
        CrawClip.open(context, Uri.parse(result.uri))!!.use { clip ->
            assertEquals("Dense", clip.info.codecName)
            assertEquals(before.frames, clip.info.frames)
            assertEquals(before.wavSize, clip.info.wavSize)
            assertEquals(before.width to before.height, clip.info.width to clip.info.height)
        }
        assertTrue(source.exists())
        // Readable for adb, to compare with the desktop converter's result.
        folder.listFiles()?.forEach { it.setReadable(true, false) }
        Log.i("RawLiteTest", "%d frames in %.1f s, %d -> %d bytes, %s".format(before.frames, seconds, result.sourceBytes, result.outputBytes, result.name))
    }
}
