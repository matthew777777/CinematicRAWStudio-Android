// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Context
import java.io.Closeable
import java.io.File

/** Temporal noise reduction of an export: how each Bayer frame is merged with its neighbours in the take. */
enum class DenoiseMode(val label: String) { OFF("Off"), FAST("Fast"), HIGH("High quality") }

/**
 * RawLens's HDR+ merge on this phone's GPU (cpp/temporal_merge.h). It keeps the last frames of one take, so it belongs to one
 * open source, and is closed after the source's last decode. Throws when the GPU cannot run it: the export then fails with the
 * reason instead of leaving the noise in.
 */
class TemporalDenoise(context: Context, mode: DenoiseMode) : Closeable {
    internal var handle: Long
        private set
    init {
        require(mode != DenoiseMode.OFF)
        handle = try { nativeOpen(context.assets, File(context.cacheDir, "hdrplus.bin").path, mode == DenoiseMode.HIGH) }
            catch (failure: RuntimeException) { throw IllegalStateException("Temporal noise reduction does not work on this phone's GPU. Turn it off to export. (${failure.message})", failure) }
    }
    override fun close() { if (handle != 0L) { nativeClose(handle); handle = 0 } }
    private companion object {
        init { System.loadLibrary("crs") }
        @JvmStatic external fun nativeOpen(assets: android.content.res.AssetManager, cache: String, highQuality: Boolean): Long
        @JvmStatic external fun nativeClose(handle: Long)
    }
}
