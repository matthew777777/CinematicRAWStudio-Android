// SPDX-License-Identifier: Apache-2.0
#include "craw_compact.h"
#include <jni.h>
#include <stdexcept>
#include <thread>
#include <algorithm>
namespace {
void error(JNIEnv* env,const std::exception&e){env->ThrowNew(env->FindClass("java/io/IOException"),e.what());}
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_matthew_crs_project_CompactNative_nativeStart(JNIEnv* env,jclass,jint source,jint output,jboolean checkOnly){
    try{const unsigned cores=std::thread::hardware_concurrency();const unsigned threads=std::max(1u,cores>1?cores-1:1);
        auto session=checkOnly?crs::compact::verify(source,output,threads):crs::compact::convert(source,output,threads);
        return reinterpret_cast<jlong>(session.release());
    }catch(const std::exception&e){error(env,e);return 0;}
}
extern "C" JNIEXPORT jstring JNICALL
Java_com_matthew_crs_project_CompactNative_nativeStep(JNIEnv* env,jclass,jlong handle){
    try{if(!handle)throw std::runtime_error("Conversion session is closed");
        return env->NewStringUTF(crs::compact::json(reinterpret_cast<crs::compact::Session*>(handle)->step()).c_str());
    }catch(const std::exception&e){error(env,e);return nullptr;}
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_project_CompactNative_nativeClose(JNIEnv*,jclass,jlong handle){delete reinterpret_cast<crs::compact::Session*>(handle);}

#define LITE(h) reinterpret_cast<crs::compact::LiteSession*>(h)
extern "C" JNIEXPORT jlong JNICALL
Java_com_matthew_crs_project_RawLiteNative_nativeOpen(JNIEnv* env,jclass,jint source,jint output){
    try{const unsigned cores=std::thread::hardware_concurrency();
        return reinterpret_cast<jlong>(crs::compact::convertLite(source,output,std::max(1u,cores>1?cores-1:1)).release());
    }catch(const std::exception&e){error(env,e);return 0;}
}
extern "C" JNIEXPORT jintArray JNICALL
Java_com_matthew_crs_project_RawLiteNative_nativeInfo(JNIEnv* env,jclass,jlong handle){
    const auto i=LITE(handle)->info();const jint v[4]={i.width,i.height,jint(i.frames),jint(i.maxPacket)};
    auto a=env->NewIntArray(4);if(a)env->SetIntArrayRegion(a,0,4,v);return a;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_matthew_crs_project_RawLiteNative_nativePacket(JNIEnv* env,jclass,jlong handle,jint frame,jobject out){
    try{auto* p=static_cast<uint8_t*>(env->GetDirectBufferAddress(out));if(!p||frame<0)throw std::runtime_error("No decoder buffer");
        return jint(LITE(handle)->packet(size_t(frame),p,size_t(env->GetDirectBufferCapacity(out))));
    }catch(const std::exception&e){error(env,e);return -1;}
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_project_RawLiteNative_nativePicture(JNIEnv* env,jclass,jlong handle,jobject luma,jint stride){
    try{const auto* p=static_cast<const uint8_t*>(env->GetDirectBufferAddress(luma));const auto i=LITE(handle)->info();
        if(!p||(stride&1)||stride<i.width*2||env->GetDirectBufferCapacity(luma)<jlong(stride)*(i.height-1)+jlong(i.width)*2)throw std::runtime_error("The phone's video decoder gave a picture of the wrong size");
        LITE(handle)->picture(reinterpret_cast<const uint16_t*>(p),size_t(stride)/2);
    }catch(const std::exception&e){error(env,e);}
}
extern "C" JNIEXPORT jstring JNICALL
Java_com_matthew_crs_project_RawLiteNative_nativeFinish(JNIEnv* env,jclass,jlong handle){
    try{return env->NewStringUTF(crs::compact::json(LITE(handle)->finish()).c_str());}catch(const std::exception&e){error(env,e);return nullptr;}
}
extern "C" JNIEXPORT void JNICALL
Java_com_matthew_crs_project_RawLiteNative_nativeClose(JNIEnv*,jclass,jlong handle){delete LITE(handle);}
