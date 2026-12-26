// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import androidx.test.platform.app.InstrumentationRegistry
import com.matthew.crs.rapidraw.*
import org.junit.Test

/**
 * The app's own order: warm-up at start, then an editor session at a clip's size,
 * with each look. A driver that refuses a pipeline loses the shared device, and
 * then every later session fails; the CRSGpu log names what it refused.
 */
class GpuStartDeviceTest {
    @Test fun editorRendersAfterWarmUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        RapidComputeSession.usePipelineCache(context.codeCacheDir)
        RapidComputeSession.warmUp()
        val failures = mutableListOf<String>()
        fun step(name: String, run: () -> Unit) {
            val error = runCatching(run).exceptionOrNull()?.let { (it.message ?: it.toString()).replace('\n', ' ') }
            android.util.Log.i("CRSGpuStart", "$name: ${error ?: "ok"}")
            if (error != null) failures += "$name: $error"
        }
        val raw = RapidSourceMetadata(true, 6504.0, 0.0)
        val plain = RapidDefaults.schema.defaults()
        val busy = listOf("sharpness" to 30, "clarity" to 30, "dehaze" to 20, "structure" to 20, "shadows" to 30, "vignetteAmount" to -30,
            "grainAmount" to 30, "glowAmount" to 20, "halationAmount" to 20, "flareAmount" to 20).fold(plain) { grade, (key, value) -> grade.withValue(key, value) }
        // The second round comes after the pipelines specialized in the background have been compiled.
        for (round in 1..2) {
            for ((w, h) in listOf(1920 to 1080, 4096 to 3072)) for (output in RapidOutput.entries) for ((name, grade) in listOf("plain" to plain, "busy" to busy))
                step("round $round ${w}x$h $output $name") { RapidComputeSession(w, h).use { session ->
                    session.uploadLinearFrame(RapidComputeSession.chart(w, h), true)
                    session.render(grade.withOutput(output), raw).recycle()
                    if (h == 1080) session.render16(grade.withOutput(output), raw)
                } }
            if (round == 1) Thread.sleep(20_000)
        }
        check(failures.isEmpty()) { failures.joinToString("\n") }
    }
}
