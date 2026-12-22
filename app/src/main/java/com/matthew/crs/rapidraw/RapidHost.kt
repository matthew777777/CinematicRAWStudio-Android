// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class RapidSourceMetadata(val isRaw: Boolean,val asShotTemperature: Double,val asShotTint: Double,
    val sceneReferred: Boolean=false,val dngBaseline: Float?=null,val highlightPreservation: Float=0f,
    val baselineEnabled: Boolean=false,val baselineAmount: Float=0f,val compensateHighlights: Boolean=false,val upstreamTonemapperOverride: Int=-1,val coordinateScale: Float=1f,
    /** Brightest scene value the source can hold, 1 = SDR white: video only (RAW has its own curve). */
    val sourcePeak: Float=1f)
/** What a graded frame is for. [Hdr]: BT.2020 with highlights up to 1000 cd/m2. Order matches crs_rapidraw_prepare. */
enum class RenderTarget { Srgb, Hdr, DisplayP3 }
object RapidHost {
    init { System.loadLibrary("rapidrawhost") }
    /** [overlay] tints that mask layer in the preview (see crs_rapidraw_set_output). */
    fun prepare(grade: RapidRawGrade,metadata: RapidSourceMetadata,overlay: Int?=null,target: RenderTarget=RenderTarget.Srgb): ByteBuffer {
        require(metadata.asShotTemperature.isFinite() && metadata.asShotTint.isFinite())
        val bytes=nativePrepare(JSONObject(grade.encode()).getJSONObject("parameters").toString().toByteArray(Charsets.UTF_8),
            metadata.asShotTemperature,metadata.asShotTint,metadata.isRaw,metadata.sceneReferred,metadata.dngBaseline ?: Float.NaN,
            metadata.highlightPreservation,metadata.baselineEnabled,metadata.baselineAmount,metadata.compensateHighlights,
            metadata.upstreamTonemapperOverride,grade.output.ordinal or (grade.lutInput.ordinal shl 8) or ((overlay?.plus(1) ?: 0) shl 16),target.ordinal,metadata.sourcePeak)
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply { put(bytes); flip() }
    }
    @JvmStatic private external fun nativePrepare(json: ByteArray,temperature: Double,tint: Double,raw: Boolean,scene: Boolean,
        dngBaseline: Float,preservation: Float,baselineEnabled: Boolean,baseline: Float,compensate: Boolean,tonemapper: Int,outputMode: Int,target: Int,sourcePeak: Float): ByteArray
}
