// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.hardware.HardwareBuffer
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.json.JSONObject

class RapidComputeSession(val width: Int,val height: Int): Closeable {
    private var handle: Long
    private var sourceRaw: Boolean?=null
    /** Size of the graded frame the last render produced. */
    var outputWidth=width
        private set
    var outputHeight=height
        private set
    init { require(width>0 && height>0); com.matthew.crs.Log.i("RapidComputeSession","new ${width}x$height"); handle=nativeCreate(width,height); check(handle!=0L) }
    /** RAW: scene-linear Rec.2020 light. Otherwise the engine expects that light sRGB-encoded (extended above 1). */
    @Synchronized fun uploadLinearFrame(frame: ByteBuffer,isRaw: Boolean) {
        check(handle!=0L); require(frame.isDirect && frame.capacity().toLong()==width.toLong()*height*8)
        nativeUpload(handle,frame,isRaw); sourceRaw=isRaw
    }
    /** Develops [photo] at this session's size, which must come from [com.matthew.crs.photo.RawPhoto.size]. */
    @Synchronized fun uploadPhoto(photo: com.matthew.crs.photo.RawPhoto): RapidSourceMetadata {
        check(handle!=0L); nativeUploadPhoto(handle,photo.nativeHandle()); sourceRaw=true
        return photo.info.metadata(maxOf(width,height).toFloat()/maxOf(photo.info.width,photo.info.height))
    }
    @Synchronized fun uploadCameraFrame(frame: HardwareBuffer,a: FloatArray,d65: FloatArray,neutral: FloatArray): RapidSourceMetadata {
        check(handle!=0L); require(frame.width==width && frame.height==height && a.size==9 && d65.size==9 && neutral.size==3)
        val wb=nativeUploadCamera(handle,frame,a,d65,neutral); sourceRaw=true
        return RapidSourceMetadata(true,wb[0],wb[1])
    }
    @Synchronized fun uploadBayerFrame(frame: HardwareBuffer,channels: IntArray,levels: FloatArray,white: Float,
        a: FloatArray,d65: FloatArray,neutral: FloatArray): RapidSourceMetadata {
        check(handle!=0L)
        val wb=nativeUploadBayer(handle,frame,width,height,channels,levels,white,a,d65,neutral)
        sourceRaw=true; return RapidSourceMetadata(true,wb[0],wb[1])
    }
    // Last packed grade of this session: during playback the grade is constant
    // across frames, and re-encoding/re-parsing it (plus nativeConfigure) per
    // frame was pure overhead. The native side keeps masks/LUT/scale bound
    // across source uploads, so a cache hit needs no re-configure. As-shot
    // temperature/tint are compared with a sub-perceptual tolerance because
    // AWB metadata shifts by tiny amounts between frames.
    private var cachedGrade: RapidRawGrade?=null
    private var cachedMetadata: RapidSourceMetadata?=null
    private var cachedOverlay: Int?=null
    private var cachedTarget=RenderTarget.Srgb
    private var cachedPacked: ByteBuffer?=null
    private fun samePackingInputs(a: RapidSourceMetadata,b: RapidSourceMetadata): Boolean =
        a.isRaw==b.isRaw && a.sceneReferred==b.sceneReferred && a.dngBaseline==b.dngBaseline &&
        a.highlightPreservation==b.highlightPreservation && a.baselineEnabled==b.baselineEnabled &&
        a.baselineAmount==b.baselineAmount && a.compensateHighlights==b.compensateHighlights &&
        a.upstreamTonemapperOverride==b.upstreamTonemapperOverride && a.coordinateScale==b.coordinateScale && a.sourcePeak==b.sourcePeak &&
        kotlin.math.abs(a.asShotTemperature-b.asShotTemperature)<0.5 &&
        kotlin.math.abs(a.asShotTint-b.asShotTint)<0.05
    private fun parameters(grade: RapidRawGrade,metadata: RapidSourceMetadata,overlay: Int?=null,target: RenderTarget=RenderTarget.Srgb): ByteBuffer {
        check(handle!=0L && sourceRaw==metadata.isRaw)
        val cached=cachedPacked
        if(cached!=null && cachedGrade===grade && cachedOverlay==overlay && cachedTarget==target && cachedMetadata!=null && samePackingInputs(cachedMetadata!!,metadata))
            return cached
        val values=JSONObject(grade.encode()).getJSONObject("parameters").toString().toByteArray(Charsets.UTF_8)
        val dims=nativeConfigure(handle,values,metadata.coordinateScale,metadata.isRaw)
        outputWidth=dims[0]; outputHeight=dims[1]
        val packed=RapidHost.prepare(grade,metadata,overlay,target)
        cachedGrade=grade; cachedMetadata=metadata; cachedOverlay=overlay; cachedTarget=target; cachedPacked=packed
        return packed
    }
    @Synchronized fun render(grade: RapidRawGrade,metadata: RapidSourceMetadata,overlay: Int?=null): Bitmap {
        val packed=parameters(grade,metadata,overlay)
        val bitmap=Bitmap.createBitmap(outputWidth,outputHeight,Bitmap.Config.ARGB_8888)
        try { nativeRender(handle,packed,bitmap) } catch(failure: Throwable) { bitmap.recycle(); throw failure } finally { noteDenoise() }; return bitmap
    }
    /** Reference colour for a colour or luminance mask at a pixel of the uploaded frame. */
    @Synchronized fun pick(x: Int,y: Int): FloatArray { check(handle!=0L); return nativePick(handle,x,y) }
    /** Attach a presentation surface (takes its own ANativeWindow reference). */
    @Synchronized fun attachSurface(surface: android.view.Surface): Boolean {
        check(handle!=0L); return nativeAttachSurface(handle,surface)==1
    }
    @Synchronized fun detachSurface() { if(handle!=0L) nativeDetachSurface(handle) }
    @Synchronized fun setSurfaceSize(width: Int,height: Int) {
        if(handle!=0L && width>0 && height>0) nativeSetSurfaceSize(handle,width,height)
    }
    /** Grade and present to the attached surface. False = no usable surface now. */
    /** [framing]: FrameGeometry.toSource() and the framed width / height; null = the whole frame. */
    @Synchronized fun renderSurface(grade: RapidRawGrade,metadata: RapidSourceMetadata,overlay: Int?=null,framing: FloatArray?=null): Boolean {
        val packed=parameters(grade,metadata,overlay)
        val f=framing ?: floatArrayOf(1f,0f,0f,0f,1f,0f,width.toFloat()/height)
        require(f.size==7)
        try { return nativeRenderSurface(handle,packed,f,grade.output.ordinal)==1 } finally { noteDenoise() }
    }
    /** [framing] as for [renderSurface]; [hdr] writes HLG / BT.2020 instead of BT.709 SDR. */
    @Synchronized fun writeP010(grade: RapidRawGrade,metadata: RapidSourceMetadata,image: android.media.Image,outputWidth: Int,outputHeight: Int,
                                framing: FloatArray?=null,hdr: Boolean=false) {
        val packed=parameters(grade,metadata,target=if(hdr) RenderTarget.Hdr else RenderTarget.Srgb)
        val f=(framing ?: floatArrayOf(1f,0f,0f,0f,1f,0f,width.toFloat()/height)).also { require(it.size==7) } + (if(hdr) 1f else 0f)
        require(outputWidth%2==0 && outputHeight%2==0 && image.width>=outputWidth && image.height>=outputHeight)
        require(image.planes.size==3) { "Writable P010 Y/U/V plane views required" }
        nativeP010(handle,packed,image,outputWidth,outputHeight,f)
    }
    /** The graded frame (unframed) as display-encoded RGBA half floats, [outputWidth] x [outputHeight]: 16-bit stills. */
    @Synchronized fun render16(grade: RapidRawGrade,metadata: RapidSourceMetadata): ShortArray {
        val packed=parameters(grade,metadata)
        return ShortArray(outputWidth*outputHeight*4).also { nativeRender16(handle,packed,it) }
    }
    /** The graded picture framed by [geometry], for a JPEG or JPEG XL file. [gainMap] adds what Ultra HDR needs. */
    @Synchronized fun still(grade: RapidRawGrade,metadata: RapidSourceMetadata,geometry: FrameGeometry,samples: StillFrame.Samples,
                            pq: Boolean,p3: Boolean,gainMap: Boolean): StillFrame {
        val packed=parameters(grade,metadata,target=if(pq) RenderTarget.Hdr else if(p3) RenderTarget.DisplayP3 else RenderTarget.Srgb)
        val hdr=if(gainMap) RapidHost.prepare(grade,metadata,target=RenderTarget.Hdr) else null
        val (w,h)=StillImage.framedSize(outputWidth,geometry)
        return StillFrame.render(handle,packed,hdr,geometry.toSource(),w,h,samples,pq,p3)
    }
    /** [render16], framed by [geometry], as a 16-bit TIFF. Returns the picture's width and height. */
    @Synchronized fun writeTiff16(grade: RapidRawGrade,metadata: RapidSourceMetadata,geometry: FrameGeometry,fd: Int): Pair<Int,Int> {
        val packed=parameters(grade,metadata)
        val (w,h)=StillImage.framedSize(outputWidth,geometry)
        nativeWriteTiff16(handle,packed,outputWidth,outputHeight,geometry.toSource(),w,h,StillImage.tiffHeader(w,h),fd)
        return w to h
    }
    @Synchronized override fun close() { if(handle!=0L) { nativeClose(handle); handle=0 } }
    companion object {
        /** Why noise reduction is off on this phone's GPU; null while it works. Known after the first render that asks for it. */
        var denoiseProblem by androidx.compose.runtime.mutableStateOf<String?>(null); private set
        private fun noteDenoise() { val problem=nativeDenoiseProblem().ifEmpty { null }; if(problem!=denoiseProblem) denoiseProblem=problem }
        @JvmStatic private external fun nativeDenoiseProblem(): String
        init { System.loadLibrary("rapidrawhost") }
        @Volatile private var warmed = false
        /** Compiles the shared device's pipelines once at app startup, so the
         *  first editor frame does not stall on shader compilation. [onProgress]
         *  reports staged completion (0..1) for the startup screen; failures
         *  are ignored here — a later real render surfaces them. */
        /** Keeps compiled GPU pipelines in [dir] between launches; call before the first session. */
        fun usePipelineCache(dir: java.io.File) = nativeSetPipelineCacheDir(dir.absolutePath)

        /** Saves the pipelines compiled so far; cheap when nothing changed. */
        fun savePipelineCache() {
            val bytes = runCatching { nativeSavePipelineCache() }.getOrDefault(-1)
            com.matthew.crs.Log.i("RapidWarmup", "pipeline cache saved: $bytes bytes")
        }

        fun warmUp(onProgress: (Float) -> Unit = {}) {
            synchronized(this) {
                if (warmed) {
                    onProgress(1f)
                    return
                }
                warmed = true
            }
            val t0 = android.os.SystemClock.elapsedRealtime()
            fun stage(name: String) = com.matthew.crs.Log.i("RapidWarmup", "$name at ${android.os.SystemClock.elapsedRealtime() - t0} ms")
            try {
                onProgress(0.1f)
                RapidComputeSession(64, 64).use { compute ->
                    stage("device")
                    onProgress(0.4f)
                    // Compile DualGreen + calibration pipelines too (first real
                    // Bayer upload otherwise stalls on them for seconds).
                    val blob = android.hardware.HardwareBuffer.create(64 * 64 * 2, 1, 0x21, 1,
                        android.hardware.HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                    try {
                        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                        val metadata = compute.uploadBayerFrame(blob, intArrayOf(0, 1, 2, 3),
                            floatArrayOf(0f, 0f, 0f, 0f), 65535f, identity, identity, floatArrayOf(1f, 1f, 1f))
                        compute.render(RapidDefaults.schema.defaults(), metadata).recycle()
                    } finally { blob.close() }
                    stage("bayer pipelines")
                    onProgress(0.7f)
                    compute.uploadLinearFrame(chart(64, 64), true)
                    onProgress(0.85f)
                    compute.render(RapidDefaults.schema.defaults(), RapidSourceMetadata(true, 6504.0, 0.0)).recycle()
                    stage("linear pipelines")
                }
                savePipelineCache()
            } catch (failure: Throwable) {
                com.matthew.crs.Log.w("RapidComputeSession", "GPU warmup failed", failure)
            }
            onProgress(1f)
        }
        fun chart(width: Int,height: Int): ByteBuffer = ByteBuffer.allocateDirect(width*height*8).order(ByteOrder.LITTLE_ENDIAN).apply {
            for(y in 0 until height) for(x in 0 until width) {
                putShort(android.util.Half.toHalf(x.toFloat()/(width-1).coerceAtLeast(1)*2f))
                putShort(android.util.Half.toHalf(y.toFloat()/(height-1).coerceAtLeast(1)))
                putShort(android.util.Half.toHalf((x+y).toFloat()/(width+height-2).coerceAtLeast(1)))
                putShort(android.util.Half.toHalf(1f))
            }; flip()
        }
        @JvmStatic private external fun nativeUploadBayer(handle: Long,source: HardwareBuffer,width: Int,height: Int,channels: IntArray,levels: FloatArray,white: Float,a: FloatArray,d65: FloatArray,neutral: FloatArray): DoubleArray
        @JvmStatic private external fun nativePick(handle: Long,x: Int,y: Int): FloatArray
        @JvmStatic private external fun nativeConfigure(handle: Long,json: ByteArray,coordinateScale: Float,raw: Boolean): IntArray
        @JvmStatic private external fun nativeCreate(width: Int,height: Int): Long
        @JvmStatic private external fun nativeSetPipelineCacheDir(dir: String)
        @JvmStatic private external fun nativeSavePipelineCache(): Long
        @JvmStatic private external fun nativeClose(handle: Long)
        @JvmStatic private external fun nativeUpload(handle: Long,source: ByteBuffer,raw: Boolean)
        @JvmStatic private external fun nativeUploadCamera(handle: Long,source: HardwareBuffer,a: FloatArray,d65: FloatArray,neutral: FloatArray): DoubleArray
        @JvmStatic private external fun nativeRender(handle: Long,parameters: ByteBuffer,bitmap: Bitmap)
        @JvmStatic private external fun nativeP010(handle: Long,parameters: ByteBuffer,image: android.media.Image,outputWidth: Int,outputHeight: Int,framing: FloatArray)
        @JvmStatic private external fun nativeRender16(handle: Long,parameters: ByteBuffer,output: ShortArray)
        @JvmStatic private external fun nativeUploadPhoto(handle: Long,photo: Long)
        @JvmStatic private external fun nativeWriteTiff16(handle: Long,parameters: ByteBuffer,width: Int,height: Int,toSource: FloatArray,outWidth: Int,outHeight: Int,header: ByteArray,fd: Int)
        @JvmStatic private external fun nativeAttachSurface(handle: Long,surface: android.view.Surface): Int
        @JvmStatic private external fun nativeDetachSurface(handle: Long)
        @JvmStatic private external fun nativeSetSurfaceSize(handle: Long,width: Int,height: Int)
        @JvmStatic private external fun nativeRenderSurface(handle: Long,parameters: ByteBuffer,framing: FloatArray,mode: Int): Int
    }
}
