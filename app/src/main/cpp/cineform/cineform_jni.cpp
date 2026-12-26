// SPDX-License-Identifier: AGPL-3.0-or-later
#include "cineform.h"
#include "../video_yuv.h"
#include <android/log.h>
#include <jni.h>
#include <memory>
#include <stdexcept>
#include <unistd.h>

namespace {
struct Handle {
    int fd = -1;
    crs::cineform::Movie movie;
    std::vector<uint8_t> data;
    crs::cineform::Picture picture;                  // kept: its memory is reused
    ~Handle() { if (fd >= 0) close(fd); }
};
void raise(JNIEnv* env, const char* what) { if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), what); }
Handle* from(jlong handle) { return reinterpret_cast<Handle*>(handle); }
}  // namespace

extern "C" {

/** 0 when the file has no CineForm track. Keeps its own copy of [fd]. */
JNIEXPORT jlong JNICALL Java_com_matthew_crs_project_CineForm_nativeOpen(JNIEnv* env, jclass, jint fd) {
    try {
        auto handle = std::make_unique<Handle>();
        handle->fd = dup(fd);
        return handle->fd >= 0 && handle->movie.open(handle->fd) ? reinterpret_cast<jlong>(handle.release()) : 0;
    } catch (const std::exception& e) { raise(env, e.what()); return 0; }
}

JNIEXPORT void JNICALL Java_com_matthew_crs_project_CineForm_nativeClose(JNIEnv*, jclass, jlong handle) { delete from(handle); }

/** Width and height as stored, rotation, frames, duration in us, H.273 primaries, transfer and matrix. */
JNIEXPORT jlongArray JNICALL Java_com_matthew_crs_project_CineForm_nativeInfo(JNIEnv* env, jclass, jlong handle) {
    const auto& m = from(handle)->movie;
    const jlong values[8] = {m.width, m.height, m.rotation, jlong(m.samples.size()), m.durationUs, m.primaries, m.transfer, m.matrix};
    jlongArray out = env->NewLongArray(8);
    if (out) env->SetLongArrayRegion(out, 0, 8, values);
    return out;
}

JNIEXPORT jint JNICALL Java_com_matthew_crs_project_CineForm_nativeFrameAt(JNIEnv*, jclass, jlong handle, jlong timeUs) { return jint(from(handle)->movie.at(timeUs)); }

/** Decodes frame [index] for an output of [outWidth] x [outHeight]; returns its bits and whether it is RGB: bits, or -bits. */
JNIEXPORT jint JNICALL Java_com_matthew_crs_project_CineForm_nativeDecode(JNIEnv* env, jclass, jlong handle, jint index, jint outWidth, jint outHeight) {
    auto* h = from(handle);
    try {
        const auto& m = h->movie;
        if (index < 0 || size_t(index) >= m.samples.size() || outWidth < 2 || outHeight < 2) throw std::runtime_error("No such frame");
        const bool turned = m.rotation == 90 || m.rotation == 270;
        const int w = turned ? outHeight : outWidth, n = turned ? outWidth : outHeight;
        int halvings = 0;
        while (halvings < 2 && (m.width >> (halvings + 1)) >= w && (m.height >> (halvings + 1)) >= n) ++halvings;
        crs::cineform::Movie::read(h->fd, m.samples[size_t(index)], h->data);
        crs::cineform::decode(h->data.data(), h->data.size(), halvings, std::min(8u, std::max(1u, std::thread::hardware_concurrency())), h->picture);
        return h->picture.rgb ? -h->picture.bits : h->picture.bits;
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, "CineForm", "frame %d: %s", index, e.what());
        raise(env, e.what()); return 0;
    }
}

/** The picture decoded last, as VideoYuv.convert writes one. */
JNIEXPORT void JNICALL Java_com_matthew_crs_project_CineForm_nativeConvert(JNIEnv* env, jclass, jlong handle, jboolean fullRange, jfloat kr, jfloat kb, jfloatArray lut,
    jfloat lutLow, jfloat lutHigh, jfloatArray matrix, jfloat hlgPeak, jobject output, jint outWidth, jint outHeight) {
    auto* h = from(handle);
    const auto& m = h->movie;
    const auto& p = h->picture;
    auto* out = static_cast<uint16_t*>(env->GetDirectBufferAddress(output));
    const bool turned = m.rotation == 90 || m.rotation == 270;
    // Coded sizes may be padded.
    const int width = std::min(m.width >> p.halvings, p.plane[0].width), height = std::min(m.height >> p.halvings, p.plane[0].height);
    if (!out || env->GetDirectBufferCapacity(output) < int64_t(outWidth) * outHeight * 8 || env->GetArrayLength(matrix) != 9 || env->GetArrayLength(lut) < 2 ||
        outWidth < 2 || outHeight < 2 || (turned ? outHeight : outWidth) > width || (turned ? outWidth : outHeight) > height) { raise(env, "The CineForm picture does not have the promised size"); return; }
    std::vector<float> table(size_t(env->GetArrayLength(lut)));
    env->GetFloatArrayRegion(lut, 0, jsize(table.size()), table.data());
    crs::YuvConversion c{fullRange == JNI_TRUE, kr, kb, table.data(), int(table.size()), lutLow, lutHigh, {}, hlgPeak, m.rotation};
    env->GetFloatArrayRegion(matrix, 0, 9, c.matrix);
    crs::YuvPlane plane[3];
    for (int i = 0; i < 3; ++i) plane[i] = {reinterpret_cast<const uint8_t*>(p.plane[i].samples.data()), p.plane[i].width * 2, 2};
    crs::YuvFrame frame{plane[0], plane[1], plane[2], 0, 0, width, height, p.bits, 0, p.rgb ? 0 : 1, 0, p.rgb};
    crs::convertYuv(frame, c, out, outWidth, outHeight, std::min(8u, std::max(1u, std::thread::hardware_concurrency())));
}

}  // extern "C"
