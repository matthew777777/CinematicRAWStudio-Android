// SPDX-License-Identifier: AGPL-3.0-or-later
// Independent bridge to pinned RapidRAW parameter preparation; no MLV headers.
#include <jni.h>
#include <cstddef>
#include <cstdint>
#include <vector>
#include <string>
#include <cstring>
#include <android/bitmap.h>
#include "p010_output.h"
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <algorithm>
#include <cerrno>
#include <memory>
#include <new>
#include <cmath>
#include <unistd.h>

extern "C" size_t crs_rapidraw_parameter_size();
extern "C" int32_t crs_rapidraw_set_output(uint8_t*, size_t, uint32_t);
extern "C" int32_t crs_rapidraw_set_source_peak(uint8_t*, size_t, float);
extern "C" intptr_t crs_rapidraw_prepare(const uint8_t*, size_t, double, double,
    uint32_t, uint32_t, float, float, uint32_t, float, uint32_t, int32_t, uint32_t, uint8_t*, size_t);
extern "C" void* crs_rapidraw_renderer_new(uint32_t,uint32_t);
extern "C" void crs_rapidraw_renderer_free(void*);
extern "C" int32_t crs_rapidraw_upload(void*, const uint16_t*, size_t, uint32_t);
extern "C" int32_t crs_rapidraw_render8(const void*,const uint8_t*,size_t,uint8_t*,size_t);
extern "C" size_t crs_rapidraw_last_error(uint8_t*,size_t);
extern "C" size_t crs_rapidraw_denoise_problem(uint8_t*,size_t);
extern "C" void crs_rapidraw_set_pipeline_cache_dir(const uint8_t*,size_t);
extern "C" int64_t crs_rapidraw_save_pipeline_cache();
extern "C" int32_t crs_rapidraw_upload_camera(void*,const uint16_t*,size_t,const float*,const float*,const float*,double*);
extern "C" int32_t crs_rapidraw_attach_surface(void*,void*);
extern "C" void crs_rapidraw_detach_surface(void*);
extern "C" void crs_rapidraw_set_surface_size(void*,uint32_t,uint32_t);
extern "C" int32_t crs_rapidraw_render_surface(const void*,const uint8_t*,size_t,const float*,uint32_t);
extern "C" int32_t crs_rapidraw_render16(const void*,const uint8_t*,size_t,uint16_t*,size_t);

extern "C" void* crs_photo_open(int32_t);
extern "C" void crs_photo_noise_removal(uint32_t);
extern "C" void crs_photo_free(void*);
extern "C" intptr_t crs_photo_info(const void*,uint8_t*,size_t);
extern "C" int32_t crs_photo_size(const void*,uint32_t,uint32_t*);
extern "C" int32_t crs_photo_upload(const void*,void*);
extern "C" int32_t crs_photo_preview(int32_t,uint32_t,uint64_t*);

static void renderError(JNIEnv* env) {
    std::vector<uint8_t> bytes(4096);
    bytes.resize(crs_rapidraw_last_error(bytes.data(),bytes.size()));
    std::string message(bytes.begin(),bytes.end());
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),message.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeDenoiseProblem(JNIEnv* env,jclass) {
    std::vector<uint8_t> bytes(1024);
    bytes.resize(crs_rapidraw_denoise_problem(bytes.data(),bytes.size()));
    return env->NewStringUTF(std::string(bytes.begin(),bytes.end()).c_str());
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeSetPipelineCacheDir(JNIEnv* env,jclass,jstring dir) {
    const char* chars=env->GetStringUTFChars(dir,nullptr);
    crs_rapidraw_set_pipeline_cache_dir(reinterpret_cast<const uint8_t*>(chars),std::strlen(chars));
    env->ReleaseStringUTFChars(dir,chars);
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeSavePipelineCache(JNIEnv*,jclass) {
    return crs_rapidraw_save_pipeline_cache();
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeCreate(JNIEnv* env,jclass,jint width,jint height) {
    auto* renderer=crs_rapidraw_renderer_new(width,height);
    if(!renderer) renderError(env);
    return reinterpret_cast<jlong>(renderer);
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeClose(JNIEnv*,jclass,jlong handle) {
    crs_rapidraw_renderer_free(reinterpret_cast<void*>(handle));
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeUpload(JNIEnv* env,jclass,jlong handle,jobject source,jboolean raw) {
    auto* words=static_cast<uint16_t*>(env->GetDirectBufferAddress(source));
    const auto capacity=env->GetDirectBufferCapacity(source);
    if(capacity<0 || crs_rapidraw_upload(reinterpret_cast<void*>(handle),words,static_cast<size_t>(capacity)/2,raw)!=0) renderError(env);
}
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeUploadCamera(JNIEnv* env,jclass,jlong handle,jobject hardware,jfloatArray matrixA,jfloatArray matrixD65,jfloatArray cameraNeutral) {
    if(env->GetArrayLength(matrixA)!=9||env->GetArrayLength(matrixD65)!=9||env->GetArrayLength(cameraNeutral)!=3){
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid camera calibration lengths");return nullptr;
    }
    float a[9],d65[9],neutral[3];
    env->GetFloatArrayRegion(matrixA,0,9,a);env->GetFloatArrayRegion(matrixD65,0,9,d65);env->GetFloatArrayRegion(cameraNeutral,0,3,neutral);
    auto* buffer=AHardwareBuffer_fromHardwareBuffer(env,hardware);
    AHardwareBuffer_Desc desc{};if(buffer)AHardwareBuffer_describe(buffer,&desc);
    if(!buffer||desc.format!=AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT){
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Expected RGBA16F source");return nullptr;
    }
    void* data=nullptr;
    if(AHardwareBuffer_lock(buffer,AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,-1,nullptr,&data)!=0){
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Cannot read source");return nullptr;
    }
    std::vector<uint16_t> words(size_t(desc.width)*desc.height*4);
    for(uint32_t y=0;y<desc.height;++y)std::memcpy(words.data()+size_t(y)*desc.width*4,
        static_cast<uint16_t*>(data)+size_t(y)*desc.stride*4,size_t(desc.width)*8);
    AHardwareBuffer_unlock(buffer,nullptr);
    double wb[2]{};
    if(crs_rapidraw_upload_camera(reinterpret_cast<void*>(handle),words.data(),words.size(),a,d65,neutral,wb)!=0){renderError(env);return nullptr;}
    auto result=env->NewDoubleArray(2);if(result)env->SetDoubleArrayRegion(result,0,2,wb);return result;
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeRender(JNIEnv* env,jclass,jlong handle,jobject parameters,jobject bitmap) {
    auto* bytes=static_cast<uint8_t*>(env->GetDirectBufferAddress(parameters));
    const auto capacity=env->GetDirectBufferCapacity(parameters);
    AndroidBitmapInfo info{};
    if(capacity<0 || AndroidBitmap_getInfo(env,bitmap,&info)!=ANDROID_BITMAP_RESULT_SUCCESS || info.format!=ANDROID_BITMAP_FORMAT_RGBA_8888) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Expected RGBA8888 bitmap and direct parameter buffer");return;
    }
    void* pixels=nullptr;
    if(AndroidBitmap_lockPixels(env,bitmap,&pixels)!=ANDROID_BITMAP_RESULT_SUCCESS){
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Cannot access output bitmap");return;
    }
    // Packed rows (the usual CPU bitmap layout): render straight into the
    // bitmap instead of allocating a frame-sized copy first.
    if(info.stride==size_t(info.width)*4){
        const int code=crs_rapidraw_render8(reinterpret_cast<void*>(handle),bytes,static_cast<size_t>(capacity),
            static_cast<uint8_t*>(pixels),size_t(info.stride)*info.height);
        AndroidBitmap_unlockPixels(env,bitmap);
        if(code!=0){renderError(env);return;}
        return;
    }
    std::vector<uint8_t> output(size_t(info.width)*info.height*4);
    const int code=crs_rapidraw_render8(reinterpret_cast<void*>(handle),bytes,static_cast<size_t>(capacity),output.data(),output.size());
    if(code!=0){AndroidBitmap_unlockPixels(env,bitmap);renderError(env);return;}
    for(uint32_t y=0;y<info.height;++y) std::memcpy(static_cast<uint8_t*>(pixels)+size_t(y)*info.stride,output.data()+size_t(y)*info.width*4,size_t(info.width)*4);
    AndroidBitmap_unlockPixels(env,bitmap);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeAttachSurface(JNIEnv* env,jclass,jlong handle,jobject surface) {
    auto* window = ANativeWindow_fromSurface(env, surface);
    if (!window) { renderError(env); return 0; }
    if (crs_rapidraw_attach_surface(reinterpret_cast<void*>(handle), window) != 1) {
        ANativeWindow_release(window); renderError(env); return 0;
    }
    return 1;
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeDetachSurface(JNIEnv*,jclass,jlong handle) {
    crs_rapidraw_detach_surface(reinterpret_cast<void*>(handle));
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeSetSurfaceSize(JNIEnv*,jclass,jlong handle,jint width,jint height) {
    if (width > 0 && height > 0) crs_rapidraw_set_surface_size(reinterpret_cast<void*>(handle), static_cast<uint32_t>(width), static_cast<uint32_t>(height));
}
extern "C" JNIEXPORT jint JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeRenderSurface(JNIEnv* env,jclass,jlong handle,jobject parameters,jfloatArray framingArray,jint mode) {
    auto* bytes=static_cast<uint8_t*>(env->GetDirectBufferAddress(parameters));
    const auto capacity=env->GetDirectBufferCapacity(parameters);
    if (!bytes || capacity < 0 || !framingArray || env->GetArrayLength(framingArray) != 7) { renderError(env); return 0; }
    float framing[7]; env->GetFloatArrayRegion(framingArray, 0, 7, framing);
    const int code = crs_rapidraw_render_surface(reinterpret_cast<void*>(handle), bytes, static_cast<size_t>(capacity), framing, static_cast<uint32_t>(mode));
    if (code < 0) { renderError(env); return 0; }
    return code;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_matthew_crs_rapidraw_RapidHost_nativePrepare(JNIEnv* env, jclass, jbyteArray json,
    jdouble temperature, jdouble tint, jboolean raw, jboolean scene,
    jfloat dngBaseline, jfloat preservation, jboolean baselineEnabled, jfloat baseline,
    jboolean compensate, jint tonemapper, jint outputMode, jint target, jfloat sourcePeak) {
    if (!json) return nullptr;
    const auto length = env->GetArrayLength(json);
    std::vector<uint8_t> text(static_cast<size_t>(length));
    env->GetByteArrayRegion(json, 0, length, reinterpret_cast<jbyte*>(text.data()));
    if (env->ExceptionCheck()) return nullptr;
    std::vector<uint8_t> buffer(crs_rapidraw_parameter_size());
    const auto result = crs_rapidraw_prepare(text.data(), length,
        temperature, tint, raw, scene, dngBaseline, preservation,
        baselineEnabled, baseline, compensate, tonemapper, static_cast<uint32_t>(target), buffer.data(), buffer.size());
    if (result < 0 || crs_rapidraw_set_output(buffer.data(), buffer.size(), static_cast<uint32_t>(outputMode)) != 0 ||
        crs_rapidraw_set_source_peak(buffer.data(), buffer.size(), sourcePeak) != 0) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "RapidRAW parameter preparation failed");
        return nullptr;
    }
    auto bytes = env->NewByteArray(static_cast<jsize>(buffer.size()));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(buffer.size()), reinterpret_cast<const jbyte*>(buffer.data()));
    return bytes;
}

extern "C" int32_t crs_rapidraw_pick(const void*,uint32_t,uint32_t,float*);
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativePick(JNIEnv* env,jclass,jlong handle,jint x,jint y) {
    float rgb[3];
    if(x<0||y<0||crs_rapidraw_pick(reinterpret_cast<void*>(handle),uint32_t(x),uint32_t(y),rgb)!=0){renderError(env);return nullptr;}
    auto result=env->NewFloatArray(3);
    if(result)env->SetFloatArrayRegion(result,0,3,rgb);
    return result;
}

// The graded RGB16F frame is fitted and converted to P010 entirely on Vulkan.
extern "C" int32_t crs_rapidraw_render_p010(const void*,const uint8_t*,size_t,uint32_t,uint32_t,const float*,uint8_t*,size_t);
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeP010(JNIEnv* env,jclass,jlong handle,jobject parameters,jobject image,jint width,jint height,jfloatArray framingArray) {
    auto* params=static_cast<uint8_t*>(env->GetDirectBufferAddress(parameters));
    const auto size=env->GetDirectBufferCapacity(parameters);
    if(!params||size<0||width<2||height<2||width%2||height%2||!framingArray||env->GetArrayLength(framingArray)!=8) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid P010 parameters");return;
    }
    float framing[8]; env->GetFloatArrayRegion(framingArray,0,8,framing);
    std::vector<uint16_t> pixels(size_t(width)*height*3/2);
    if(crs_rapidraw_render_p010(reinterpret_cast<void*>(handle),params,size_t(size),uint32_t(width),uint32_t(height),framing,reinterpret_cast<uint8_t*>(pixels.data()),pixels.size()*2)!=0){renderError(env);return;}
    const auto* chroma=pixels.data()+size_t(width)*height;
    if(p010PlanesToImage(env,image,pixels.data(),chroma,width,height)!=0 && !env->ExceptionCheck()) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Encoder did not expose writable P010 planes");
    }
}

extern "C" int32_t crs_rapidraw_upload_bayer(void*,const uint16_t*,size_t,const int32_t*,const float*,float,const float*,const float*,const float*,double*);
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeUploadBayer(JNIEnv* env,jclass,jlong handle,jobject hardware,
    jint width,jint height,jintArray channelArray,jfloatArray levelArray,jfloat white,jfloatArray matrixA,jfloatArray matrixD65,jfloatArray cameraNeutral) {
    if(width<8||height<8||width%2||height%2||env->GetArrayLength(channelArray)!=4||env->GetArrayLength(levelArray)!=4||
        env->GetArrayLength(matrixA)!=9||env->GetArrayLength(matrixD65)!=9||env->GetArrayLength(cameraNeutral)!=3) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid Bayer frame layout/calibration");return nullptr;
    }
    auto* buffer=AHardwareBuffer_fromHardwareBuffer(env,hardware);
    AHardwareBuffer_Desc desc{};if(buffer)AHardwareBuffer_describe(buffer,&desc);
    if(!buffer||desc.format!=AHARDWAREBUFFER_FORMAT_BLOB||uint64_t(desc.width)*desc.height<uint64_t(width)*height*2) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Demosaic requires a packed Bayer blob");return nullptr;
    }
    int32_t channels[4];float levels[4],a[9],d65[9],neutral[3];
    env->GetIntArrayRegion(channelArray,0,4,channels);env->GetFloatArrayRegion(levelArray,0,4,levels);
    env->GetFloatArrayRegion(matrixA,0,9,a);env->GetFloatArrayRegion(matrixD65,0,9,d65);env->GetFloatArrayRegion(cameraNeutral,0,3,neutral);
    void* data=nullptr;
    if(AHardwareBuffer_lock(buffer,AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,-1,nullptr,&data)!=0) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Cannot read packed Bayer frame");return nullptr;
    }
    double wb[2]{};
    const int code=crs_rapidraw_upload_bayer(reinterpret_cast<void*>(handle),static_cast<uint16_t*>(data),size_t(width)*height,channels,levels,white,a,d65,neutral,wb);
    AHardwareBuffer_unlock(buffer,nullptr);
    if(code!=0){renderError(env);return nullptr;}
    auto result=env->NewDoubleArray(2);if(result)env->SetDoubleArrayRegion(result,0,2,wb);return result;
}

extern "C" int32_t crs_rapidraw_configure(void*,const uint8_t*,size_t,float,uint32_t,uint32_t*);
extern "C" JNIEXPORT jintArray JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeConfigure(JNIEnv* env,jclass,jlong handle,jbyteArray json,jfloat scale,jboolean raw) {
    const auto length=env->GetArrayLength(json);std::vector<uint8_t> text(size_t(length),0);
    env->GetByteArrayRegion(json,0,length,reinterpret_cast<jbyte*>(text.data()));
    uint32_t dims[2]{};
    if(crs_rapidraw_configure(reinterpret_cast<void*>(handle),text.data(),text.size(),scale,raw,dims)!=0){renderError(env);return nullptr;}
    auto result=env->NewIntArray(2);if(result) {const jint values[2]={jint(dims[0]),jint(dims[1])};env->SetIntArrayRegion(result,0,2,values);}return result;
}

// The graded frame as RGBA half floats (display-encoded, 1.0 = white): 16-bit stills.
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeRender16(JNIEnv* env,jclass,jlong handle,jobject parameters,jshortArray output) {
    auto* bytes=static_cast<uint8_t*>(env->GetDirectBufferAddress(parameters));
    const auto capacity=env->GetDirectBufferCapacity(parameters);
    if(!bytes||capacity<0||!output){env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid 16-bit render buffers");return;}
    std::vector<uint16_t> words(static_cast<size_t>(env->GetArrayLength(output)));
    if(crs_rapidraw_render16(reinterpret_cast<void*>(handle),bytes,static_cast<size_t>(capacity),words.data(),words.size())!=0){renderError(env);return;}
    env->SetShortArrayRegion(output,0,static_cast<jsize>(words.size()),reinterpret_cast<const jshort*>(words.data()));
}

// RAW photos (com.matthew.crs.photo.RawPhoto).
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_photo_RawPhoto_nativeNoiseRemoval(JNIEnv*,jclass,jint scale) { crs_photo_noise_removal(static_cast<uint32_t>(std::max(scale,1))); }
extern "C" JNIEXPORT jlong JNICALL
Java_com_matthew_crs_photo_RawPhoto_nativeOpen(JNIEnv* env,jclass,jint fd) {
    auto* photo=crs_photo_open(fd);
    if(!photo) renderError(env);
    return reinterpret_cast<jlong>(photo);
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_photo_RawPhoto_nativeClose(JNIEnv*,jclass,jlong photo) { crs_photo_free(reinterpret_cast<void*>(photo)); }
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_matthew_crs_photo_RawPhoto_nativeInfo(JNIEnv* env,jclass,jlong photo) {
    std::vector<uint8_t> text(16384);
    const auto length=crs_photo_info(reinterpret_cast<void*>(photo),text.data(),text.size());
    if(length<0){renderError(env);return nullptr;}
    auto result=env->NewByteArray(static_cast<jsize>(length));
    if(result) env->SetByteArrayRegion(result,0,static_cast<jsize>(length),reinterpret_cast<const jbyte*>(text.data()));
    return result;
}
extern "C" JNIEXPORT jintArray JNICALL
Java_com_matthew_crs_photo_RawPhoto_nativeSize(JNIEnv* env,jclass,jlong photo,jint maxEdge) {
    uint32_t size[2]{};
    if(maxEdge<0||crs_photo_size(reinterpret_cast<void*>(photo),static_cast<uint32_t>(maxEdge),size)!=0){renderError(env);return nullptr;}
    const jint values[2]{static_cast<jint>(size[0]),static_cast<jint>(size[1])};
    auto result=env->NewIntArray(2);if(result)env->SetIntArrayRegion(result,0,2,values);return result;
}
// Offset, width, height and EXIF orientation of the camera's JPEG; null when the file has none.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_matthew_crs_photo_RawPhoto_nativePreview(JNIEnv* env,jclass,jint fd,jint minEdge) {
    uint64_t found[4]{};
    const int code=crs_photo_preview(fd,static_cast<uint32_t>(std::max(minEdge,0)),found);
    if(code<0){renderError(env);return nullptr;}
    if(code>0) return nullptr;
    jlong values[4];for(int i=0;i<4;++i) values[i]=static_cast<jlong>(found[i]);
    auto result=env->NewLongArray(4);if(result)env->SetLongArrayRegion(result,0,4,values);return result;
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeUploadPhoto(JNIEnv* env,jclass,jlong handle,jlong photo) {
    if(crs_photo_upload(reinterpret_cast<void*>(photo),reinterpret_cast<void*>(handle))!=0) renderError(env);
}

static float halfToFloat(uint16_t h) {
    const int exponent=(h>>10)&31;const float mantissa=float(h&1023);
    if(exponent==31) return mantissa!=0.f||(h&0x8000)?0.f:1.f;
    const float value=exponent==0?mantissa*0x1p-24f:std::ldexp(1.f+mantissa*0x1p-10f,exponent-15);
    return (h&0x8000)?0.f:std::min(value,1.f);
}
static bool writeAll(int fd,const void* data,size_t size) {
    auto* at=static_cast<const uint8_t*>(data);
    while(size>0) {
        const ssize_t n=write(fd,at,size);
        if(n<0&&errno==EINTR) continue;
        if(n<=0) return false;
        at+=n;size-=size_t(n);
    }
    return true;
}
// StillImage.frame16 and the TIFF's pixels, without a copy on the Java heap: photos reach 50 MP.
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_rapidraw_RapidComputeSession_nativeWriteTiff16(JNIEnv* env,jclass,jlong handle,jobject parameters,
        jint width,jint height,jfloatArray toSource,jint outWidth,jint outHeight,jbyteArray header,jint fd) {
    auto* bytes=static_cast<uint8_t*>(env->GetDirectBufferAddress(parameters));
    const auto capacity=env->GetDirectBufferCapacity(parameters);
    if(!bytes||capacity<0||width<1||height<1||outWidth<1||outHeight<1||env->GetArrayLength(toSource)!=6){
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid TIFF render buffers");return;}
    float m[6];env->GetFloatArrayRegion(toSource,0,6,m);
    std::vector<uint8_t> head(size_t(env->GetArrayLength(header)));
    env->GetByteArrayRegion(header,0,static_cast<jsize>(head.size()),reinterpret_cast<jbyte*>(head.data()));
    const size_t count=size_t(width)*height*4;
    std::unique_ptr<uint16_t[]> source(new(std::nothrow) uint16_t[count]);
    if(!source){env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Not enough memory for this picture size");return;}
    if(crs_rapidraw_render16(reinterpret_cast<void*>(handle),bytes,size_t(capacity),source.get(),count)!=0){renderError(env);return;}
    std::vector<float> table(65536);
    for(size_t i=0;i<table.size();++i) table[i]=halfToFloat(uint16_t(i));
    std::vector<uint16_t> rows(size_t(outWidth)*3*64);
    bool written=writeAll(fd,head.data(),head.size());
    for(int top=0;written&&top<outHeight;top+=64) {
        const int lines=std::min(64,outHeight-top);
        for(int line=0;line<lines;++line) for(int x=0;x<outWidth;++x) {
            const float u=(x+.5f)/outWidth,v=(top+line+.5f)/outHeight;
            const float s=m[0]*u+m[1]*v+m[2],t=m[3]*u+m[4]*v+m[5];
            uint16_t* out=rows.data()+(size_t(line)*outWidth+x)*3;
            if(s<0.f||s>1.f||t<0.f||t>1.f){out[0]=out[1]=out[2]=0;continue;}
            const float px=std::clamp(s*width-.5f,0.f,width-1.f),py=std::clamp(t*height-.5f,0.f,height-1.f);
            const int x0=int(px),y0=int(py),x1=std::min(x0+1,width-1),y1=std::min(y0+1,height-1);
            const float fx=px-x0,fy=py-y0;
            const uint16_t *a=&source[(size_t(y0)*width+x0)*4],*b=&source[(size_t(y0)*width+x1)*4],
                *c=&source[(size_t(y1)*width+x0)*4],*d=&source[(size_t(y1)*width+x1)*4];
            for(int k=0;k<3;++k) {
                const float above=table[a[k]]*(1-fx)+table[b[k]]*fx,below=table[c[k]]*(1-fx)+table[d[k]]*fx;
                out[k]=uint16_t((above*(1-fy)+below*fy)*65535.f+.5f);
            }
        }
        written=writeAll(fd,rows.data(),size_t(outWidth)*lines*6);
    }
    if(!written) env->ThrowNew(env->FindClass("java/io/IOException"),"Cannot write the picture. Is the storage full?");
}
