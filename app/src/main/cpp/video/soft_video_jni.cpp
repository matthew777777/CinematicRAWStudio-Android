// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include "soft_video.h"

namespace {
void fail(JNIEnv* env, const char* text) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), text);
}
template <class T, class Work> T guarded(JNIEnv* env, T otherwise, Work work) {
    try { return work(); } catch (const std::exception& e) { fail(env, e.what()); } catch (...) { fail(env, "Video decoding failed"); }
    return otherwise;
}
unsigned cores() { return std::min(8u, std::max(1u, std::thread::hardware_concurrency())); }
crs::SoftVideo& at(jlong handle) { return *reinterpret_cast<crs::SoftVideo*>(handle); }
}

extern "C" JNIEXPORT jlong JNICALL Java_com_matthew_crs_project_SoftVideo_nativeOpen(JNIEnv* env, jclass, jint fd) {
    av_log_set_level(AV_LOG_ERROR);
    return guarded<jlong>(env, 0, [&] { return reinterpret_cast<jlong>(new crs::SoftVideo(fd)); });
}
extern "C" JNIEXPORT void JNICALL Java_com_matthew_crs_project_SoftVideo_nativeClose(JNIEnv*, jclass, jlong handle) { delete &at(handle); }

/** Numbers in the order SoftVideo.kt reads them; [names] gets the codec and pixel format. Null without a video track. */
extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_matthew_crs_project_SoftVideo_nativeInfo(JNIEnv* env, jclass, jlong handle, jobjectArray names) {
    return guarded<jdoubleArray>(env, nullptr, [&]() -> jdoubleArray {
        if (!at(handle).hasVideo()) return nullptr;
        const auto i = at(handle).info();
        const jdouble v[] = {double(i.width), double(i.height), double(i.rotation), double(i.bits), double(i.chromaX), double(i.chromaY), double(i.durationUs),
            double(i.frames), i.fps, double(i.matrix), double(i.transfer), double(i.fullRange), double(i.audio), double(i.decodable)};
        env->SetObjectArrayElement(names, 0, env->NewStringUTF(i.codec.c_str()));
        env->SetObjectArrayElement(names, 1, env->NewStringUTF(i.pixels.c_str()));
        auto out = env->NewDoubleArray(std::size(v));
        if (out) env->SetDoubleArrayRegion(out, 0, std::size(v), v);
        return out;
    });
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_matthew_crs_project_SoftVideo_nativeHasAudio(JNIEnv*, jclass, jlong handle) { return at(handle).hasAudio(); }

/** Leaves the picture at [target] in [output] and returns its time; [output] is untouched when it holds that picture already. */
extern "C" JNIEXPORT jlong JNICALL Java_com_matthew_crs_project_SoftVideo_nativeDecode(JNIEnv* env, jclass, jlong handle, jlong target, jint rotation,
    jboolean fullRange, jfloat kr, jfloat kb, jfloatArray lut, jfloat lutLow, jfloat lutHigh, jfloatArray matrix, jfloat hlgPeak,
    jobject output, jint outWidth, jint outHeight) {
    return guarded<jlong>(env, 0, [&]() -> jlong {
        auto* out = static_cast<uint16_t*>(env->GetDirectBufferAddress(output));
        if (!out || outWidth < 2 || outHeight < 2 || env->GetDirectBufferCapacity(output) < int64_t(outWidth) * outHeight * 8 ||
            env->GetArrayLength(matrix) != 9 || env->GetArrayLength(lut) < 2) throw std::invalid_argument("Invalid picture buffer");
        return at(handle).decode(target, cores(), [&](const crs::YuvFrame& frame) {
            const bool turned = rotation == 90 || rotation == 270;
            if ((turned ? outHeight : outWidth) > frame.width || (turned ? outWidth : outHeight) > frame.height) throw std::runtime_error("The picture size changes within the file");
            std::vector<float> table(size_t(env->GetArrayLength(lut)));
            env->GetFloatArrayRegion(lut, 0, jsize(table.size()), table.data());
            crs::YuvConversion c{fullRange == JNI_TRUE, kr, kb, table.data(), int(table.size()), lutLow, lutHigh, {}, hlgPeak, rotation};
            env->GetFloatArrayRegion(matrix, 0, 9, c.matrix);
            crs::convertYuv(frame, c, out, outWidth, outHeight, cores());
        });
    });
}

/** Appends 16-bit PCM to [fd]; returns the sample rate and channel count. */
extern "C" JNIEXPORT jintArray JNICALL Java_com_matthew_crs_project_SoftVideo_nativeAudio(JNIEnv* env, jclass, jlong handle, jint fd) {
    return guarded<jintArray>(env, nullptr, [&]() -> jintArray {
        const auto layout = at(handle).decodeAudio([&](const std::vector<int16_t>& pcm) {
            const auto* p = reinterpret_cast<const uint8_t*>(pcm.data());
            for (size_t left = pcm.size() * 2; left;) {
                const auto n = write(fd, p, left);
                if (n <= 0) throw std::runtime_error("Cannot store the audio");
                p += n; left -= size_t(n);
            }
        });
        const jint v[] = {layout.first, layout.second};
        auto out = env->NewIntArray(2);
        if (out) env->SetIntArrayRegion(out, 0, 2, v);
        return out;
    });
}
