// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.app.ActivityManager
import android.app.Application

/** Process entry point: the log runs before any activity, export or GPU work, so a crash in those is in it. */
class CrsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The app must start even where logging cannot.
        runCatching { LogcatFileWriter.installCrashHandler(this) }
        runCatching { if (AppLogs.enabled(this)) LogcatFileWriter.start(this) }
        runCatching {
            val memory = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            Log.i("CrsApp", "started; memory ${memory.availMem shr 20} of ${memory.totalMem shr 20} MB free, " +
                "app limit ${Runtime.getRuntime().maxMemory() shr 20} MB, free storage ${filesDir.usableSpace shr 20} MB")
        }
        Thread({ PreviousExits.report(this) }, "previous-exits").start()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.i("CrsApp", "system asks to free memory, level $level")
    }
}
