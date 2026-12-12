// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw
import android.content.Context
import android.hardware.HardwareBuffer
import android.net.Uri
import com.matthew.crs.CrawClip
import java.io.Closeable

/** CRAW decoding and DualGreen demosaic, followed by RapidRAW's camera calibration. */
class RapidFrameSource private constructor(private val clip: CrawClip,private val binning: Int,
    private val blob: HardwareBuffer?,private val camera: HardwareBuffer?, private val frameWidth: Int, private val frameHeight: Int,private val ownsClip: Boolean): Closeable {
    val info get()=clip.info
    val width get()=frameWidth
    val height get()=frameHeight
    private val matrices=requireNotNull(clip.camMatrices()) { "Source has no camera calibration matrices" }
    private var lastFrame=-1
    private var lastCompute: RapidComputeSession?=null
    private var lastMetadata: RapidSourceMetadata?=null
    @Synchronized fun upload(index: Int,compute: RapidComputeSession): RapidSourceMetadata {
        require(index in 0 until info.frames)
        if(lastFrame==index && lastCompute===compute) return lastMetadata!!
        val a=matrices.second.map { it.toFloat() }.toFloatArray()
        val d65=matrices.first.map { it.toFloat() }.toFloatArray()
        val metadata=if(info.rgb) {
            val neutral=clip.decodeRgb(index,camera!!) ?: error("Cannot decode recorded RGB frame ${index+1}")
            compute.uploadCameraFrame(camera,a,d65,neutral)
        } else {
            val frame=clip.decodeToBlob(index,blob!!,binning) ?: error("Cannot decode frame ${index+1}")
            require(frame.width==width && frame.height==height) { "Decoded Bayer dimensions differ from the source" }
            val channels=when(frame.cfa) {
                0 -> intArrayOf(0,1,2,3)
                1 -> intArrayOf(1,0,3,2)
                2 -> intArrayOf(2,3,0,1)
                3 -> intArrayOf(3,2,1,0)
                else -> error("Unknown Bayer phase")
            }
            compute.uploadBayerFrame(blob,channels,frame.black,frame.white,a,d65,frame.neutral)
        }
        lastFrame=index; lastCompute=compute; lastMetadata=metadata.copy(coordinateScale=width.toFloat()/info.width); return lastMetadata!!
    }
    override fun close() { camera?.close(); blob?.close(); if(ownsClip) clip.close() }
    companion object {
        fun open(context: Context,uri: Uri,proxy: Boolean=true): RapidFrameSource {
            val clip=CrawClip.open(context,uri) ?: error("Cannot open source: $uri")
            return fromClip(clip,proxy,true)
        }
        internal fun fromClip(clip: CrawClip,proxy: Boolean,ownsClip: Boolean): RapidFrameSource {
            var blob: HardwareBuffer?=null; var camera: HardwareBuffer?=null
            try {
                // Proxy binning: 1 = half size, 2 = quarter size for very large
                // sources (an 8K still's half-size proxy is still 4096px wide,
                // with full-size GPU intermediates). 0 = full size.
                val binning=when {
                    !proxy -> 0
                    maxOf(clip.info.width,clip.info.height)>5120 -> 2
                    else -> 1
                }
                val span=if(binning==0) 1 else 4*binning
                val width=if(binning==0) clip.info.width and -2 else clip.info.width/span*2
                val height=if(binning==0) clip.info.height and -2 else clip.info.height/span*2
                require(width>0 && height>0)
                if(!clip.info.rgb) {
                    // BLOB width is in bytes: exactly the decoded output size.
                    blob=HardwareBuffer.create(Math.multiplyExact(Math.multiplyExact(width,height),2),1,0x21,1,
                        HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                } else camera=HardwareBuffer.create(width,height,HardwareBuffer.RGBA_FP16,1,
                    HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_CPU_WRITE_OFTEN)
                return RapidFrameSource(clip,binning,blob,camera,width,height,ownsClip)
            } catch(failure: Throwable) { camera?.close(); blob?.close(); if(ownsClip) clip.close(); throw failure }
        }
    }
}
