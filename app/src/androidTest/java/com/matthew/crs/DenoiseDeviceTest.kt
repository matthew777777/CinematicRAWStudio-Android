// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.rapidraw.*
import org.junit.Test

/**
 * Noise reduction on the phone's GPU, at the editor's preview size and larger,
 * compiled once and then from the pipeline cache. Rendering must always work;
 * where the driver refuses noise reduction it is left out, and the log says why.
 */
class DenoiseDeviceTest {
    @Test fun noiseReductionRenders() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        RapidComputeSession.usePipelineCache(context.codeCacheDir)
        val grade = RapidDefaults.schema.defaults().withValue("colorNoiseReduction", 14).withValue("lumaNoiseReduction", 20)
        val random = java.util.Random(7)
        val failures = mutableListOf<String>()
        for (round in 1..2) for ((w, h) in listOf(1600 to 1204, 4096 to 3082)) {
            // A chart with sensor-like noise, so the noise estimate has something to measure.
            val frame = RapidComputeSession.chart(w, h)
            for (i in 0 until w * h * 4) if (i % 4 != 3) frame.putShort(i * 2, android.util.Half.toHalf(
                (android.util.Half.toFloat(frame.getShort(i * 2)) + random.nextGaussian().toFloat() * .03f).coerceAtLeast(0f)))
            val start = System.nanoTime()
            val outcome = runCatching { RapidComputeSession(w, h).use { session ->
                session.uploadLinearFrame(frame, true)
                session.render(grade, RapidSourceMetadata(true, 6504.0, 0.0)).recycle()
            } }
            val error = outcome.exceptionOrNull()?.message?.replace('\n', ' ')
            if (error != null) failures += "round $round ${w}x$h: $error"
            android.util.Log.i("CRSDenoise", "round $round ${w}x$h: ${(System.nanoTime() - start) / 1_000_000} ms, " +
                "render ${error ?: "ok"}, noise reduction ${RapidComputeSession.denoiseProblem ?: "on"}")
            RapidComputeSession.savePipelineCache()
        }
        check(failures.isEmpty()) { failures.joinToString("\n") }
    }
}
