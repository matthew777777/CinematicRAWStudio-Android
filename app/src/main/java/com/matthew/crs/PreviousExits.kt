// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Why earlier runs ended, from Android's own record. A crash inside a GPU driver
 * or a freeze ends the app without running any of its code, so the next launch
 * completes that run's log: the reason, its last system lines and the trace.
 */
internal object PreviousExits {
    private const val TAG = "PreviousExit"
    private const val PREFS = "logs"
    private const val SEEN = "last_exit_seen"
    private const val MAX_TRACE = 1 shl 20
    private var reported = false

    private fun name(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "app not responding"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
        ApplicationExitInfo.REASON_EXIT_SELF -> "exited by itself"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by a signal"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the user or an update"
        else -> "reason $reason"
    }
    private val CRASHES = setOf(ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)

    /** Once per process; later calls wait for the first. Blocking: call off the main thread. */
    @Synchronized fun report(context: Context) {
        if (reported) return
        reported = true
        try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val seen = prefs.getLong(SEEN, 0L)
            val exits = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 5).filter { it.timestamp > seen }
            for (exit in exits.sortedBy { it.timestamp }) {
                val summary = "${name(exit.reason)} at ${java.util.Date(exit.timestamp)}, status ${exit.status}, " +
                    "importance ${exit.importance}, memory ${exit.pss / 1024} MB PSS / ${exit.rss / 1024} MB RSS: ${exit.description ?: "no description"}"
                Log.i(TAG, "pid ${exit.pid}: $summary")
                val crashed = exit.reason in CRASHES
                val ending = buildString {
                    append("----- process ${exit.pid} ended: $summary -----\n")
                    if (crashed) {
                        append("----- its last system log lines -----\n").append(logcat("--pid=${exit.pid}", "-t", "400"))
                        append("----- crash buffer -----\n").append(logcat("-b", "crash", "-t", "300"))
                        trace(exit)?.let { append("----- trace -----\n").append(it) }
                    }
                }
                LogcatFileWriter.endPrevious(context, exit.pid, crashed, ending)
            }
            exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong(SEEN, it).apply() }
        } catch (failure: Exception) { Log.w(TAG, "Cannot read why the app ended", failure) }
    }

    /** The app's own lines are still in the system log after its process is gone. */
    private fun logcat(vararg arguments: String): String = try {
        val process = ProcessBuilder(listOf("/system/bin/logcat", "-d", "-v", "threadtime") + arguments).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
        text
    } catch (failure: Exception) { "not available: $failure\n" }

    /** A freeze has a text trace; a native crash a protobuf, of which the readable strings name the library and function. */
    private fun trace(exit: ApplicationExitInfo): String? = try {
        exit.traceInputStream?.use { input ->
            val bytes = ByteArray(MAX_TRACE); var length = 0
            while (length < bytes.size) { val n = input.read(bytes, length, bytes.size - length); if (n < 0) break; length += n }
            if (exit.reason == ApplicationExitInfo.REASON_ANR) String(bytes, 0, length) else readable(bytes, length)
        }
    } catch (failure: Exception) { "not available: $failure\n" }

    /** Runs of at least five printable characters, one per line. */
    fun readable(bytes: ByteArray, length: Int = bytes.size): String = buildString {
        var start = 0
        for (i in 0..length) {
            if (i < length && bytes[i] in 32..126) continue
            if (i - start >= 5) append(String(bytes, start, i - start, Charsets.US_ASCII)).append('\n')
            start = i + 1
        }
    }
}
