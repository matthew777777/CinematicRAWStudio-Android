// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** The log reaches Downloads by itself, and a run ended from outside is completed on the next launch. */
class LogDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun logIsInDownloads() {
        val marker = "marker ${System.nanoTime()}"
        Log.i("LogDeviceTest", marker)
        val uri = LogcatFileWriter.exportLatestToDownloads(context)!!
        assertTrue(context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }.contains(marker))
        // Saving again updates the same file.
        assertEquals(uri, LogcatFileWriter.exportLatestToDownloads(context))
        context.contentResolver.query(uri, arrayOf(MediaStore.Downloads.RELATIVE_PATH), null, null, null)!!.use {
            assertTrue(it.moveToFirst()); assertEquals(AppLogs.FOLDER, it.getString(0))
        }
    }

    @Test fun endedRunIsCompleted() {
        val folder = File(context.getExternalFilesDir(null), LogcatFileWriter.DIR_NAME)
        val old = File(folder, LogcatFileWriter.sessionFileName(System.currentTimeMillis() - 1000))
        old.writeText("Cinematic RAW Studio log session ${old.name}\npackage=x pid=99999999; model=x\nlast line\n")
        assertEquals(old.name, LogcatFileWriter.endPrevious(context, 99999999, true, "----- ended: native crash -----"))
        assertTrue(old.readText().endsWith("last line\n----- ended: native crash -----\n"))
        assertEquals(old.name, LogcatFileWriter.consumeCrashMarker(context))
        assertNull(LogcatFileWriter.consumeCrashMarker(context))
        old.delete()
    }
}
