// SPDX-License-Identifier: GPL-3.0-or-later
//
// CRAW source decoding, capture calibration, audio and original CinemaDNG.
// All development and editing is performed by the RapidRAW engine.
#include "craw_compact.h"
#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>

#include "bayer_prepare.h"
#include "hot_pixels.h"
#include "common/Clip.h"
#include "craw/Decoder.h"
#include "p010_output.h"
#include "temporal_merge.h"

#include <algorithm>
#include <cmath>
#include <array>
#include <cerrno>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>
#include <chrono>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

struct Handle {
    explicit Handle(const std::string& path) : clip(path) {}
    Handle(int fd, const std::string& name) : clip(fd, name) {}
    craw::tools::Clip clip;
    crs::GuideCache guides;
};

Handle* from(jlong h) { return reinterpret_cast<Handle*>(h); }

// RawLens's highlight network (assets/highlight/hlnet.bin), one for the process. Null: rebuilt highlights are plain white.
std::mutex networkLock;
std::shared_ptr<const rawlens::highlight::Net> loadedNetwork;
std::shared_ptr<const rawlens::highlight::Net> network() { std::lock_guard<std::mutex> l(networkLock); return loadedNetwork; }

std::string jstr(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

std::string escape(const std::string& s) {
    std::string o;
    for (char c : s) {
        if (c == '"' || c == '\\') o += '\\';
        if (static_cast<unsigned char>(c) >= 0x20) o += c;
    }
    return o;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_matthew_crs_CrawClip_nativeLoadHighlights(JNIEnv* env, jclass, jbyteArray weights) {
    std::vector<uint8_t> bytes(static_cast<size_t>(env->GetArrayLength(weights)));
    env->GetByteArrayRegion(weights, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte*>(bytes.data()));
    auto net = rawlens::highlight::load(bytes.data(), bytes.size());
    std::lock_guard<std::mutex> l(networkLock);
    loadedNetwork = net;
    return net != nullptr;
}

// Temporal noise reduction for one export; throws RuntimeException when this phone's GPU cannot do it.
JNIEXPORT jlong JNICALL
Java_com_matthew_crs_TemporalDenoise_nativeOpen(JNIEnv* env, jclass, jobject assets, jstring cache, jboolean highQuality) {
    try {
        return reinterpret_cast<jlong>(new crs::TemporalMerge(AAssetManager_fromJava(env, assets), jstr(env, cache), highQuality));
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/lang/RuntimeException"), e.what());
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_matthew_crs_TemporalDenoise_nativeClose(JNIEnv*, jclass, jlong h) { delete reinterpret_cast<crs::TemporalMerge*>(h); }

JNIEXPORT jlong JNICALL
Java_com_matthew_crs_CrawClip_nativeOpen(JNIEnv* env, jclass, jstring path) {
    try {
        return reinterpret_cast<jlong>(new Handle(jstr(env, path)));
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_WARN, "CrawClip", "open failed: %s", e.what());
        return 0;
    }
}

// Opens from a content-provider descriptor (memory-mapped; the caller may
// close `fd` afterwards). SAF files cannot be reopened by path.
JNIEXPORT jlong JNICALL
Java_com_matthew_crs_CrawClip_nativeOpenFd(JNIEnv* env, jclass, jint fd, jstring name) {
    try {
        const auto t0 = std::chrono::steady_clock::now();
        auto* h = new Handle(fd, jstr(env, name));
        __android_log_print(ANDROID_LOG_INFO, "CrawClip", "open %s: %.0f ms mapped=%d", jstr(env, name).c_str(),
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count(),
            h->clip.reader().mapped());
        return reinterpret_cast<jlong>(h);
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_WARN, "CrawClip", "open failed: %s", e.what());
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_matthew_crs_CrawClip_nativeClose(JNIEnv*, jclass, jlong h) {
    delete from(h);
}

// {"width","height","frames","fps","rgb","camera","iso","exposure","audioRate","audioChannels","audioBits","wavSize"}
JNIEXPORT jstring JNICALL
Java_com_matthew_crs_CrawClip_nativeInfo(JNIEnv* env, jclass, jlong h) {
    auto* p = from(h);
    if (!p) return nullptr;
    const auto& c = p->clip;
    const auto [w, hh] = c.imageSize();
    const auto& a = c.audio();
    double iso = 0, exposure = 0;
    std::array<double, 3> neutral{0, 0, 0};
    int codec = 0, bitDepth = 0;
    if (c.frameCount() > 0) {
        try {
            // Metadata only: decoding frame 0 here (single-threaded) made
            // every open pay a full frame decode just for ISO/neutral.
            const auto raw = c.frameMeta(0);
            iso = raw.iso;
            exposure = raw.exposureSeconds;
            neutral = raw.neutral;
        } catch (...) {
        }
        try {
            const auto rec = c.reader().frame(0);
            const auto fi = craw::probeFrame(rec.payload, rec.payloadSize);
            codec = fi.codec;
            bitDepth = fi.bitDepth;
        } catch (...) {
        }
        if (c.isRawLite()) codec = crs::compact::kRawLiteCodec;
    }
    char buf[1024];
    std::snprintf(buf, sizeof buf,
                  "{\"width\":%u,\"height\":%u,\"frames\":%zu,\"fps\":%.6f,\"rgb\":%s,\"camera\":\"%s\","
                  "\"iso\":%.0f,\"exposure\":%.9f,\"audioRate\":%u,\"audioChannels\":%d,\"audioBits\":%d,"
                  "\"wavSize\":%llu,\"recovered\":%s,\"codec\":%d,\"bitDepth\":%d,\"make\":\"%s\",\"model\":\"%s\","
                  "\"neutral\":[%.9f,%.9f,%.9f]}",
                  w, hh, c.frameCount(), c.info().fpsNum / c.info().fpsDen, c.isRgb() ? "true" : "false",
                  escape(c.info().uniqueModel).c_str(), iso, exposure, a.sampleRate, a.channels,
                  a.format == 1 ? 16 : a.format ? 24 : 0, static_cast<unsigned long long>(a.format ? c.wavSize() : 0),
                  c.reader().recovered() ? "true" : "false", codec, bitDepth, escape(c.info().make).c_str(),
                  escape(c.info().model).c_str(), neutral[0], neutral[1], neutral[2]);
    return env->NewStringUTF(buf);
}

// Embedded CRAW RGB preview as [width, height, ARGB...]; null when there is none.
JNIEXPORT jintArray JNICALL
Java_com_matthew_crs_CrawClip_nativePreview(JNIEnv* env, jclass, jlong h) {
    auto* p = from(h);
    if (!p) return nullptr;
    try {
        const craw::RgbImage image = p->clip.reader().thumbnailRgb();
        if (image.width == 0) return nullptr;
        const size_t pixels = size_t{image.width} * image.height;
        std::vector<jint> out(pixels + 2);
        out[0] = static_cast<jint>(image.width);
        out[1] = static_cast<jint>(image.height);
        for (size_t i = 0; i < pixels; ++i) {
            const uint8_t* s = image.rgb.data() + 3 * i;
            out[i + 2] = static_cast<jint>(0xFF000000u | uint32_t{s[0]} << 16 | uint32_t{s[1]} << 8 | s[2]);
        }
        const auto array = env->NewIntArray(static_cast<jsize>(out.size()));
        if (array) env->SetIntArrayRegion(array, 0, static_cast<jsize>(out.size()), out.data());
        return array;
    } catch (const std::exception&) {
        return nullptr;  // damaged: the gallery develops a frame instead
    }
}

// Decodes Bayer frame `index` straight into `blob` (a BLOB AHardwareBuffer
// of width * height uint16 samples, the RawLens GPU input) and returns the
// frame parameters the GPU grade needs:
//   [width, height, cfa, black0..3 (2x2 row-major), white, neutral R, G, B,
//    shadeCols, shadeRows, gains (R, Gr, Gb, B per point)...]
// Null for RGB (binned) frames or on error. `denoise`: a TemporalMerge that
// merges the frame with its neighbours first (full size only), or 0; when it
// fails, RuntimeException says why.
JNIEXPORT jfloatArray JNICALL
Java_com_matthew_crs_CrawClip_nativeDecodeToBlob(JNIEnv* env, jclass, jlong h, jint index, jobject blob, jint spanParam,
                                                 jint threadCount, jlong denoise) {
    auto* p = from(h);
    if (!p || p->clip.isRgb() || index < 0 || static_cast<size_t>(index) >= p->clip.frameCount()) return nullptr;
    AHardwareBuffer* hb = AHardwareBuffer_fromHardwareBuffer(env, blob);
    if (!hb) return nullptr;
    try {
        const unsigned threads = threadCount > 0 ? static_cast<unsigned>(threadCount) : std::max(1u, std::thread::hardware_concurrency());
        const auto c0 = std::chrono::steady_clock::now();
        craw::tools::RawFrame raw;
        thread_local std::vector<uint16_t> buf;
        if (denoise) {
            try {
                raw = reinterpret_cast<crs::TemporalMerge*>(denoise)->frame(p->clip, static_cast<size_t>(index), threads);
            } catch (const std::exception& e) {
                __android_log_print(ANDROID_LOG_ERROR, "CrawClip", "temporal noise reduction, frame %d: %s", index, e.what());
                env->ThrowNew(env->FindClass("java/lang/RuntimeException"), e.what());
                return nullptr;
            }
        } else {
        // Read the compressed frame ahead in one request instead of a page
        // fault per 4 KB (content-provider files are served through FUSE).
        const auto rec = p->clip.reader().frame(static_cast<size_t>(index));
        {
            static const uintptr_t page = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
            const uintptr_t a = reinterpret_cast<uintptr_t>(rec.payload) & ~(page - 1);
            madvise(reinterpret_cast<void*>(a), reinterpret_cast<uintptr_t>(rec.payload) + rec.payloadSize - a, MADV_WILLNEED);
        }
        // Metadata (header + JSON) and samples separately, so the sample
        // buffer can be reused between frames on this thread: frameRaw's
        // fresh 16 MB vector per frame is mmap'd and faulted in every time.
        // decodeFrame verifies the frame CRC exactly as frameRaw does.
        raw = p->clip.frameMeta(static_cast<size_t>(index));
        craw::decodeFrame(rec.payload, rec.payloadSize, buf, threads);
        raw.pixels.swap(buf);
        crs::fixHotPixels(raw.pixels, raw.width, raw.height, false, raw.hotPixels);
        }
        const auto decodedAt = std::chrono::steady_clock::now();
        const auto c1 = std::chrono::steady_clock::now();
        // span 4 = half size, 8 = quarter size; the blob only needs the
        // binned output, not the full decoded frame.
        const unsigned span = spanParam > 0 ? static_cast<unsigned>(spanParam) : 0;
        const uint32_t ow = span ? raw.width / span * 2 : raw.width;
        const uint32_t oh = span ? raw.height / span * 2 : raw.height;
        const size_t bytes = size_t{ow} * oh * 2;
        AHardwareBuffer_Desc d{};
        AHardwareBuffer_describe(hb, &d);
        if (static_cast<size_t>(d.width) * d.height < bytes) return nullptr;
        void* dst = nullptr;
        if (AHardwareBuffer_lock(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &dst) != 0) return nullptr;
        const auto net = network();
        if (span) crs::prepareBinned(raw, net.get(), static_cast<uint16_t*>(dst), threads, span, &p->guides, index);
        else crs::prepareFull(raw, net.get(), static_cast<uint16_t*>(dst), threads);
        AHardwareBuffer_unlock(hb, nullptr);
        if (!denoise) raw.pixels.swap(buf);  // keep the buffer (and its capacity) for reuse
        const auto copiedAt = std::chrono::steady_clock::now();
        static int logged = 0;
        if (logged++ % 15 == 0)
            __android_log_print(ANDROID_LOG_INFO, "CrawClip", "decode %.1f ms, shade+copy %.1f ms",
                std::chrono::duration<double, std::milli>(c1 - c0).count(),
                std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - c1).count());
        std::vector<float> out = {static_cast<float>(ow), static_cast<float>(oh), static_cast<float>(raw.cfa)};
        for (double b : raw.black) out.push_back(static_cast<float>(b));
        out.push_back(static_cast<float>(crs::preparedWhite(raw)));
        for (double n : raw.neutral) out.push_back(static_cast<float>(n));
        out.push_back(0);  // shading already applied above
        out.push_back(0);
        // Diagnostic tail, milliseconds; first 13 metadata entries stay unchanged.
        out.push_back(std::chrono::duration<float, std::milli>(decodedAt - c0).count());
        out.push_back(std::chrono::duration<float, std::milli>(c1 - decodedAt).count());
        out.push_back(std::chrono::duration<float, std::milli>(copiedAt - c1).count());
        jfloatArray arr = env->NewFloatArray(static_cast<jsize>(out.size()));
        env->SetFloatArrayRegion(arr, 0, static_cast<jsize>(out.size()), out.data());
        return arr;
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_WARN, "CrawClip", "decode %d failed: %s", index, e.what());
        return nullptr;
    }
}

// XYZ-to-camera calibration matrices, daylight followed by tungsten.
JNIEXPORT jdoubleArray JNICALL
Java_com_matthew_crs_CrawClip_nativeCamMatrices(JNIEnv* env, jclass, jlong h) {
    auto* p = from(h);
    if (!p) return nullptr;
    const auto& i = p->clip.info();
    const std::vector<double>* d65 = nullptr;
    const std::vector<double>* a = nullptr;
    auto pick = [&](int ill, const std::vector<double>& m) {
        if (m.size() != 9) return;
        if (ill == 21 || ill == 20 || ill == 23) d65 = &m;  // D65 / D55 / D50 class
        else if (ill == 17 || ill == 3) a = &m;            // Standard A / tungsten
    };
    pick(i.illuminant1, i.colorMatrix1);
    pick(i.illuminant2, i.colorMatrix2);
    if (!d65) d65 = i.colorMatrix1.size() == 9 ? &i.colorMatrix1 : a;
    if (!a) a = d65;
    if (!d65) return nullptr;
    double out[18];
    std::copy(d65->begin(), d65->end(), out);
    std::copy(a->begin(), a->end(), out + 9);
    jdoubleArray arr = env->NewDoubleArray(18);
    env->SetDoubleArrayRegion(arr, 0, 18, out);
    return arr;
}

// Reads WAV bytes [offset, offset + len) into `dst`; returns the count.
JNIEXPORT jint JNICALL
Java_com_matthew_crs_CrawClip_nativeReadWav(JNIEnv* env, jclass, jlong h, jlong offset, jbyteArray dst, jint len) {
    auto* p = from(h);
    if (!p || p->clip.audio().format == 0 || offset < 0) return -1;
    std::vector<uint8_t> tmp(static_cast<size_t>(std::max(len, 0)));
    const size_t n = p->clip.readWav(static_cast<uint64_t>(offset), tmp.data(), tmp.size());
    env->SetByteArrayRegion(dst, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(tmp.data()));
    return static_cast<jint>(n);
}

// Use the existing CRAW CinemaDNG writer; original samples and calibration are preserved.
JNIEXPORT jint JNICALL
Java_com_matthew_crs_CrawClip_nativeWriteDng(JNIEnv*, jclass, jlong h, jint index, jint fd) {
    auto* p = from(h);
    if (!p || index < 0 || static_cast<size_t>(index) >= p->clip.frameCount() || fd < 0) return -1;
    try {
        const auto bytes = p->clip.frameDng(static_cast<size_t>(index), 0, std::max(1u, std::thread::hardware_concurrency()));
        size_t at = 0;
        while (at < bytes.size()) {
            const ssize_t n = write(fd, bytes.data() + at, bytes.size() - at);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return -2;
            at += static_cast<size_t>(n);
        }
        return 0;
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, "CrawClip", "CinemaDNG export: %s", e.what());
        return -3;
    }
}

JNIEXPORT jint JNICALL
Java_com_matthew_crs_project_P010Output_nativeBlack(JNIEnv* env,jclass,jobject image,jint w,jint h) {
    return blackP010Image(env,image,w,h);
}


// Recorded RGB cells contain ungraded camera-linear R,G/B,unused samples.
// Unpack/normalize capture values only; RapidRAW handles WB, matrix and grading.
JNIEXPORT jfloatArray JNICALL
Java_com_matthew_crs_CrawClip_nativeDecodeRgb(JNIEnv* env, jclass, jlong handle, jint index, jobject hardware, jint threadCount) {
    auto* p = from(handle);
    if (!p || !p->clip.isRgb() || index < 0 || size_t(index) >= p->clip.frameCount()) return nullptr;
    auto* buffer = AHardwareBuffer_fromHardwareBuffer(env, hardware);
    AHardwareBuffer_Desc desc{};
    if (buffer) AHardwareBuffer_describe(buffer, &desc);
    if (!buffer || desc.format != AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT || desc.width == 0 || desc.height == 0) return nullptr;
    try {
        const unsigned threads = threadCount > 0 ? unsigned(threadCount) : std::max(1u, std::thread::hardware_concurrency());
        const auto began = std::chrono::steady_clock::now();
        const auto rec = p->clip.reader().frame(size_t(index));
        auto raw = p->clip.frameMeta(size_t(index));
        thread_local std::vector<uint16_t> kept;     // see nativeDecodeToBlob
        craw::decodeFrame(rec.payload, rec.payloadSize, kept, threads);
        raw.pixels.swap(kept);
        crs::fixHotPixels(raw.pixels, raw.width, raw.height, true, raw.hotPixels);
        const auto decoded = std::chrono::steady_clock::now();
        const unsigned n = std::min(raw.width / 2 / desc.width, raw.height / 2 / desc.height);
        if (n == 0) { __android_log_print(ANDROID_LOG_ERROR, "CrawClip", "RGB frame %ux%u is smaller than its output %ux%u", raw.width / 2, raw.height / 2, desc.width, desc.height); return nullptr; }
        void* memory = nullptr;
        if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &memory) != 0) return nullptr;
        crs::prepareRgb(raw, network().get(), static_cast<_Float16*>(memory), desc.stride, desc.width, desc.height, n, threads, n > 1 ? &p->guides : nullptr, index);
        AHardwareBuffer_unlock(buffer, nullptr);
        static int logged = 0;
        if (logged++ % 15 == 0)
            __android_log_print(ANDROID_LOG_INFO, "CrawClip", "RGB decode %.1f ms, prepare %.1f ms", std::chrono::duration<double, std::milli>(decoded - began).count(),
                std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - decoded).count());
        raw.pixels.swap(kept);
        const float neutral[3] = {float(raw.neutral[0]), float(raw.neutral[1]), float(raw.neutral[2])};
        auto result = env->NewFloatArray(3);
        if (result) env->SetFloatArrayRegion(result, 0, 3, neutral);
        return result;
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, "CrawClip", "Recorded RGB decode: %s", e.what());
        return nullptr;
    }
}

}  // extern "C"
