// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw
import android.content.Context
import android.hardware.HardwareBuffer
import android.net.Uri
import com.matthew.crs.CrawClip
import com.matthew.crs.FrameParams
import com.matthew.crs.PipelineTiming
import java.io.Closeable
import java.util.concurrent.locks.ReentrantLock

/** CRAW decoding and DualGreen demosaic, followed by RapidRAW's camera calibration.
 *
 * Decoding (CPU codec + binning into a slot blob) is split from GPU upload so
 * playback can decode ahead: [decodeAhead] runs on a producer thread into a
 * small ring of slots while the render thread grades the current frame.
 * [upload] itself stays on the caller's thread and reuses a ready slot. */
class RapidFrameSource private constructor(private val clip: CrawClip,private val span: Int,
    private val slots: List<Slot>, private val frameWidth: Int, private val frameHeight: Int,private val ownsClip: Boolean,
    /** Merges every frame with its neighbours; closed with this source. */
    private val denoise: com.matthew.crs.TemporalDenoise?=null): Closeable {
    class Slot(val buffer: HardwareBuffer) {
        val lock = ReentrantLock()
        @Volatile var frameIndex = -1
        var params: FrameParams? = null
        var neutral: FloatArray? = null
    }
    @Volatile private var decoding: Slot? = null
    @Volatile private var decodingIndex = -1
    @Volatile private var closedFlag = false
    private var activeDecodes = 0
    val info get()=clip.info
    val width get()=frameWidth
    val height get()=frameHeight
    private val matrices=requireNotNull(clip.camMatrices()) { "Source has no camera calibration matrices" }
    private var lastFrame=-1
    private var lastCompute: RapidComputeSession?=null
    private var lastMetadata: RapidSourceMetadata?=null

    private fun decodeInto(slot: Slot,index: Int,threads: Int=0) {
        slot.frameIndex=-1
        if(info.rgb) {
            slot.neutral=clip.decodeRgb(index,slot.buffer,threads) ?: error("Cannot decode recorded RGB frame ${index+1}")
            slot.params=null
        } else {
            val frame=clip.decodeToBlob(index,slot.buffer,span,threads,denoise) ?: error("Cannot decode frame ${index+1}")
            require(frame.width==width && frame.height==height) { "Decoded Bayer dimensions differ from the source" }
            slot.params=frame; slot.neutral=null
        }
        slot.frameIndex=index
    }
    private fun pickSlot(exclude: Int, protectFuture: Boolean): Slot? {
        // Eviction order: empty slots, then already-passed frames, then
        // stale frames beyond the newest request. Ready banked frames
        // (lastFrame < frameIndex < exclude, i.e. due+1/due+2) are the
        // renderer's next frames: the producer never evicts them (it skips
        // the decode instead); upload evicts the farthest banked frame when
        // it must decode the current frame now. Never the slot being
        // decoded or the last uploaded one.
        val usable = slots.filter { it!==decoding && it.frameIndex!=exclude && it.frameIndex!=lastFrame }
        return usable.firstOrNull { it.frameIndex<0 }
            ?: usable.firstOrNull { it.frameIndex in 0 until lastFrame }
            ?: usable.firstOrNull { it.frameIndex>exclude }
            ?: if (protectFuture) null else usable.maxByOrNull { it.frameIndex }
            ?: slots.firstOrNull { it.frameIndex!=exclude }
            ?: slots.firstOrNull()
    }
    /** Decode [index] into a free slot if not already resident. Producer-thread safe. */
    fun decodeAhead(index: Int) {
        if(index !in 0 until info.frames) return
        val slot=synchronized(this) {
            if(closedFlag || lastFrame==index || slots.any { it.frameIndex==index }) return
            val picked=pickSlot(index,protectFuture=true) ?: return
            activeDecodes++
            // Publish the in-flight decode inside the monitor: upload() (also
            // synchronized on this) must see it and wait on the slot instead
            // of starting a second decode of the same frame in another slot.
            picked.also { decoding=it; decodingIndex=index }
        }
        try {
            if(!slot.lock.tryLock()) return
            try {
                // Producer on big cores only (4): all-core decode drags on little
                // cores and contends with the render thread (6 measured slower).
                val threads=minOf(4,Runtime.getRuntime().availableProcessors())
                if(slot.frameIndex!=index) decodeInto(slot,index,threads)
            } finally {
                slot.lock.unlock()
            }
        } finally {
            synchronized(this) {
                if(decoding===slot) { decoding=null; decodingIndex=-1 }
                activeDecodes--; (this as java.lang.Object).notifyAll()
            }
        }
    }
    @Synchronized fun upload(index: Int,compute: RapidComputeSession): RapidSourceMetadata {
        require(index in 0 until info.frames)
        if(lastFrame==index && lastCompute===compute) return lastMetadata!!
        // Prefer a ready slot; otherwise wait for the producer's in-flight
        // decode of this frame instead of duplicating it on this thread.
        val ready=slots.firstOrNull { it.frameIndex==index }
        val slot: Slot = ready
            ?: ((if(decodingIndex==index) decoding else null) ?: pickSlot(index,protectFuture=false) ?: slots.first())
        val a=matrices.second.map { it.toFloat() }.toFloatArray()
        val d65=matrices.first.map { it.toFloat() }.toFloatArray()
        val lockStart=System.nanoTime()
        slot.lock.lock()
        PipelineTiming.record("preview.slot_wait",System.nanoTime()-lockStart)
        val metadata=try {
            // Proxy fallback decode uses the producer's 4 threads, not all
            // cores: with a producer decode running, hardware_concurrency
            // threads here oversubscribe the big cluster and slow both.
            // Full-size (export) keeps every core; nothing else runs.
            if(slot.frameIndex!=index) decodeInto(slot,index,if(span==0) 0 else minOf(4,Runtime.getRuntime().availableProcessors()))
            PipelineTiming.measure("preview.upload_gpu") {
                if(info.rgb) {
                    compute.uploadCameraFrame(slot.buffer,a,d65,slot.neutral!!)
                } else {
                    val frame=slot.params!!
                    val channels=when(frame.cfa) {
                        0 -> intArrayOf(0,1,2,3)
                        1 -> intArrayOf(1,0,3,2)
                        2 -> intArrayOf(2,3,0,1)
                        3 -> intArrayOf(3,2,1,0)
                        else -> error("Unknown Bayer phase")
                    }
                    compute.uploadBayerFrame(slot.buffer,channels,frame.black,frame.white,a,d65,frame.neutral)
                }
            }
        } finally { slot.lock.unlock() }
        lastFrame=index; lastCompute=compute; lastMetadata=metadata.copy(coordinateScale=width.toFloat()/info.width); return lastMetadata!!
    }
    override fun close() {
        // Drain in-flight producer decodes before closing slots/clip: the
        // native decoder reads the mmap'd source, so closing mid-decode is
        // a use-after-free (observed SIGSEGV in CrawDecode on exit).
        synchronized(this) {
            closedFlag=true
            while(activeDecodes>0) runCatching { (this as java.lang.Object).wait() }
        }
        slots.forEach { it.buffer.close() }; denoise?.close(); if(ownsClip) clip.close()
    }
    companion object {
        /** [denoise] works on full-size Bayer frames; proxies, binned RGB and single frames are shown as recorded. */
        fun open(context: Context,uri: Uri,proxy: Boolean=true,denoise: com.matthew.crs.DenoiseMode=com.matthew.crs.DenoiseMode.OFF): RapidFrameSource {
            val clip=CrawClip.open(context,uri) ?: error("Cannot open source: $uri")
            val merge=try {
                if(denoise==com.matthew.crs.DenoiseMode.OFF || proxy || clip.info.rgb || clip.info.isRawLite || clip.info.frames<2) null
                else com.matthew.crs.TemporalDenoise(context,denoise)
            } catch(failure: Throwable) { clip.close(); throw failure }
            return try { fromClip(clip,proxy,true,merge) } catch(failure: Throwable) { merge?.close(); throw failure }
        }
        internal fun fromClip(clip: CrawClip,proxy: Boolean,ownsClip: Boolean,denoise: com.matthew.crs.TemporalDenoise?=null): RapidFrameSource {
            val slots=mutableListOf<Slot>()
            try {
                require(!clip.info.isRawLite) { "This is a RAW Lite capture. Convert it to CRAW Dense in Library first" }
                // Proxy binning span: smallest same-colour block keeping the
                // long edge at most 768px, so grading runs on far fewer pixels
                // (the monitor caps at 1280; preview trades softness for frame
                // rate, stills keep full coordinate mapping via the scale).
                // 0 = full size (single slot, no prefetch).
                val span=if(!proxy) 0 else listOf(4,6,8,10,12,16,20).firstOrNull { maxOf(clip.info.width,clip.info.height)/it*2<=768 } ?: 20
                val width=if(span==0) clip.info.width and -2 else clip.info.width/span*2
                val height=if(span==0) clip.info.height and -2 else clip.info.height/span*2
                require(width>0 && height>0)
                // Proxy ring: last uploaded + next ready + one banked ahead
                // + one being decoded, so decode/grade spikes are absorbed
                // instead of stalling the next presentation. Full-size
                // (export) keeps two slots so the next frame decodes while
                // the current one grades.
                val count=if(span==0) 2 else 4
                repeat(count) {
                    val buffer=if(!clip.info.rgb) {
                        // BLOB width is in bytes: exactly the decoded output size.
                        HardwareBuffer.create(Math.multiplyExact(Math.multiplyExact(width,height),2),1,0x21,1,
                            HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                    } else HardwareBuffer.create(width,height,HardwareBuffer.RGBA_FP16,1,
                        HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                    slots+=Slot(buffer)
                }
                return RapidFrameSource(clip,span,slots,width,height,ownsClip,denoise)
            } catch(failure: Throwable) { slots.forEach { it.buffer.close() }; if(ownsClip) clip.close(); throw failure }
        }
    }
}
