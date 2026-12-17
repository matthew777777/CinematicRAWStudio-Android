// SPDX-License-Identifier: GPL-3.0-or-later
// Photo export: a graded frame, framed and converted once, then written by
// libjpeg-turbo (JPEG, Ultra HDR) or libjxl after the GPU session is closed.
// The encoder settings are those of RawLens (native_jpeg_encoder.cpp,
// ultra_hdr_writer.cpp, native_jxl_encoder.cpp).
#include <jni.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

#include <jxl/encode.h>
#include <jxl/resizable_parallel_runner.h>

#include "ParallelJpeg.h"
#include "UltrahdrMux.h"

extern "C" void* crs_rapidraw_graded_new(const void*, const uint8_t*, size_t, uint32_t*);
extern "C" const uint16_t* crs_rapidraw_graded_words(const void*);
extern "C" void crs_rapidraw_graded_free(void*);
extern "C" size_t crs_rapidraw_last_error(uint8_t*, size_t);

namespace {
using Bytes = std::vector<uint8_t>;
constexpr float kWhiteNits = 203.f;

enum Samples { kRgba8 = 0, kRgb16 = 1, kRgbHalf = 2 };

struct Still {
    int width = 0, height = 0;
    Samples samples = kRgba8;
    bool pq = false, p3 = false;
    Bytes rgba;                   // kRgba8
    std::vector<uint16_t> rgb;    // kRgb16, kRgbHalf
    float peak = 0.f;             // PQ: brightest channel in cd/m2
    Bytes map;                    // Ultra HDR gain map, RGBA8 at half size
    int mapWidth = 0, mapHeight = 0;
    float mapMax = 0.f;           // log2
};

float fromHalf(uint16_t h) {
    const int e = (h >> 10) & 31;
    const float m = float(h & 1023);
    if ((h & 0x8000) || (e == 31 && m != 0)) return 0.f;   // negative or NaN
    if (e == 31) return 65504.f;
    return e == 0 ? m * 0x1p-24f : std::ldexp(1.f + m * 0x1p-10f, e - 15);
}
uint16_t toHalf(float v) {
    if (!(v > 0.f)) return 0;
    if (v >= 65504.f) return 0x7bff;
    uint32_t bits;
    std::memcpy(&bits, &v, 4);
    const int e = int(bits >> 23) - 112;
    const uint32_t m = (bits & 0x7fffff) | 0x800000;
    if (e <= 0) return e < -10 ? 0 : uint16_t((m + (1u << (13 - e))) >> (14 - e));
    return uint16_t(((uint32_t(e) << 10) | ((bits >> 13) & 1023)) + ((bits >> 12) & 1));
}
const std::vector<float>& halves() {
    static const std::vector<float> table = [] {
        std::vector<float> t(65536);
        for (size_t i = 0; i < t.size(); ++i) t[i] = fromHalf(uint16_t(i));
        return t;
    }();
    return table;
}

struct Graded {
    uint32_t size[2]{};   // before handle, whose initialiser fills it
    void* handle;
    Graded(const void* renderer, const uint8_t* parameters, size_t length) : handle(crs_rapidraw_graded_new(renderer, parameters, length, size)) {
        if (handle) return;
        std::string text(4096, '\0');
        text.resize(crs_rapidraw_last_error(reinterpret_cast<uint8_t*>(text.data()), text.size()));
        throw std::runtime_error(text);
    }
    Graded(const Graded&) = delete;
    ~Graded() { crs_rapidraw_graded_free(handle); }
};

// Calls row(y, pixels) with the framed picture's RGB, from several threads.
template <class Row>
void frame(const Graded& graded, const float* m, int width, int height, Row row) {
    const auto& table = halves();
    const uint16_t* words = crs_rapidraw_graded_words(graded.handle);
    const int sw = int(graded.size[0]), sh = int(graded.size[1]);
    const int workers = std::clamp(int(std::thread::hardware_concurrency()), 1, 4);
    std::vector<std::vector<float>> lines(size_t(workers), std::vector<float>(size_t(width) * 3));
    auto work = [&](int t) {
        float* line = lines[size_t(t)].data();
        for (int y = t; y < height; y += workers) {
            for (int x = 0; x < width; ++x) {
                const float u = (x + .5f) / width, v = (y + .5f) / height;
                const float s = m[0] * u + m[1] * v + m[2], q = m[3] * u + m[4] * v + m[5];
                float* out = line + size_t(x) * 3;
                if (s < 0.f || s > 1.f || q < 0.f || q > 1.f) { out[0] = out[1] = out[2] = 0.f; continue; }
                const float px = std::clamp(s * sw - .5f, 0.f, sw - 1.f), py = std::clamp(q * sh - .5f, 0.f, sh - 1.f);
                const int x0 = int(px), y0 = int(py), x1 = std::min(x0 + 1, sw - 1), y1 = std::min(y0 + 1, sh - 1);
                const float fx = px - x0, fy = py - y0;
                const uint16_t *a = words + (size_t(y0) * sw + x0) * 4, *b = words + (size_t(y0) * sw + x1) * 4;
                const uint16_t *c = words + (size_t(y1) * sw + x0) * 4, *d = words + (size_t(y1) * sw + x1) * 4;
                for (int k = 0; k < 3; ++k) {
                    const float above = table[a[k]] * (1 - fx) + table[b[k]] * fx, below = table[c[k]] * (1 - fx) + table[d[k]] * fx;
                    out[k] = above * (1 - fy) + below * fy;
                }
            }
            row(y, line, t);
        }
    };
    std::vector<std::thread> pool;
    for (int t = 1; t < workers; ++t) pool.emplace_back(work, t);
    work(0);
    for (auto& t : pool) t.join();
}

// The HDR grade is BT.2020 with the BT.709 curve, 1.0 = 203 cd/m2 (prepare_for in lib.rs).
float decode709(float e) { return e < 4.5f * .01805397f ? e / 4.5f : std::pow((e + .09929683f) / 1.09929683f, 1.f / .45f); }
float decodeSrgb(float e) { return e <= .04045f ? e / 12.92f : std::pow((e + .055f) / 1.055f, 2.4f); }
float encodePq(float nits) {
    const float y = std::pow(std::clamp(nits / 10000.f, 0.f, 1.f), .1593017578125f);
    return std::pow((.8359375f + 18.8515625f * y) / (1.f + 18.6875f * y), 78.84375f);
}

void renderStill(Still& still, const void* renderer, const uint8_t* parameters, size_t length, const float* m) {
    const Graded graded(renderer, parameters, length);
    const size_t row = size_t(still.width);
    if (still.samples == kRgba8) still.rgba.resize(row * still.height * 4);
    else still.rgb.resize(row * still.height * 3);
    float peaks[4]{};
    frame(graded, m, still.width, still.height, [&](int y, float* line, int t) {
        if (still.pq) for (size_t i = 0; i < row * 3; ++i) {
            const float nits = decode709(line[i]) * kWhiteNits;
            peaks[t] = std::max(peaks[t], nits);
            line[i] = encodePq(nits);
        }
        if (still.samples == kRgba8) {
            uint8_t* out = still.rgba.data() + size_t(y) * row * 4;
            for (size_t x = 0; x < row; ++x) {
                for (int k = 0; k < 3; ++k) out[x * 4 + k] = uint8_t(std::min(line[x * 3 + k], 1.f) * 255.f + .5f);
                out[x * 4 + 3] = 255;
            }
        } else {
            uint16_t* out = still.rgb.data() + size_t(y) * row * 3;
            for (size_t i = 0; i < row * 3; ++i)
                out[i] = still.samples == kRgb16 ? uint16_t(std::min(line[i], 1.f) * 65535.f + .5f) : toHalf(std::min(line[i], 1.f));
        }
    });
    still.peak = *std::max_element(peaks, peaks + 4);
}

// How much brighter than the JPEG each part of the HDR grade is, per channel.
void addGainMap(Still& still, const void* renderer, const uint8_t* parameters, size_t length, const float* m) {
    const Graded graded(renderer, parameters, length);
    static const float to709[9] = {1.660491f, -.587641f, -.072850f, -.124550f, 1.132900f, -.008349f, -.018151f, -.100579f, 1.118730f};
    static const float toP3[9] = {1.343578f, -.282180f, -.061399f, -.065297f, 1.075788f, -.010490f, .002822f, -.019599f, 1.016777f};
    const float* to = still.p3 ? toP3 : to709;
    float srgb[256];
    for (int i = 0; i < 256; ++i) srgb[i] = decodeSrgb(i / 255.f);
    constexpr float kOffset = .015625f;
    const float wide = std::log2(1000.f / kWhiteNits);
    still.mapWidth = std::max(1, still.width / 2);
    still.mapHeight = std::max(1, still.height / 2);
    std::vector<uint16_t> gains(size_t(still.mapWidth) * still.mapHeight * 3);
    std::vector<uint32_t> histogram[4];
    for (auto& h : histogram) h.assign(1024, 0);
    frame(graded, m, still.mapWidth, still.mapHeight, [&](int y, float* line, int t) {
        for (int x = 0; x < still.mapWidth; ++x) {
            float hdr[3], top = 0.f;
            for (int k = 0; k < 3; ++k) line[x * 3 + k] = decode709(line[x * 3 + k]);
            for (int k = 0; k < 3; ++k) hdr[k] = std::max(0.f, to[k * 3] * line[x * 3] + to[k * 3 + 1] * line[x * 3 + 1] + to[k * 3 + 2] * line[x * 3 + 2]);
            for (int k = 0; k < 3; ++k) {
                float sdr = 0.f;
                for (int j = 0; j < 4; ++j) {
                    const int bx = std::min(x * 2 + (j & 1), still.width - 1), by = std::min(y * 2 + (j >> 1), still.height - 1);
                    sdr += srgb[still.rgba[(size_t(by) * still.width + bx) * 4 + k]] * .25f;
                }
                // Never darker than the JPEG itself.
                const float gain = std::clamp(std::log2((hdr[k] + kOffset) / (sdr + kOffset)), 0.f, wide);
                gains[(size_t(y) * still.mapWidth + x) * 3 + k] = uint16_t(gain / wide * 65535.f + .5f);
                top = std::max(top, gain);
            }
            histogram[t][size_t(std::min(1023.f, top / wide * 1023.f))]++;
        }
    });
    // The map's range ends where all but 0.1 % of the picture does.
    uint64_t seen = 0;
    const uint64_t target = uint64_t(double(gains.size() / 3) * .999);
    int bin = 0;
    for (; bin < 1023; ++bin) {
        for (auto& h : histogram) seen += h[size_t(bin)];
        if (seen >= target) break;
    }
    still.mapMax = std::clamp(std::ceil((bin + 1) / 1023.f * wide * 4.f) / 4.f, 1.f, wide);
    still.map.resize(gains.size() / 3 * 4);
    const float scale = wide / still.mapMax * 255.f / 65535.f;
    for (size_t i = 0; i < gains.size() / 3; ++i) {
        for (size_t k = 0; k < 3; ++k) still.map[i * 4 + k] = uint8_t(std::min(255.f, gains[i * 3 + k] * scale + .5f));
        still.map[i * 4 + 3] = 255;
    }
}

void writeAll(int fd, const void* data, size_t size) {
    auto* at = static_cast<const uint8_t*>(data);
    while (size > 0) {
        const ssize_t n = write(fd, at, size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) throw std::runtime_error("Cannot write the picture. Is the storage full?");
        at += n;
        size -= size_t(n);
    }
}

void encodeJpeg(const uint8_t* rgba, int width, int height, int quality, int subsampling, const Bytes* icc, rawlens::encoding::jpeg::ParallelJpegOutput& out) {
    rawlens::encoding::jpeg::ParallelJpegInput in;
    in.rgba = rgba; in.width = width; in.height = height; in.stride = size_t(width) * 4;
    in.quality = quality; in.yuv444 = subsampling == 444; in.yuv420 = subsampling == 420;
    if (icc) { in.icc = icc->data(); in.iccSize = icc->size(); }
    std::string error;
    if (!rawlens::encoding::jpeg::encodeParallel(in, out, error)) throw std::runtime_error("JPEG encoding failed: " + error);
}
Bytes join(const rawlens::encoding::jpeg::ParallelJpegOutput& jpeg) {
    Bytes all;
    all.reserve(jpeg.size());
    for (const auto& p : jpeg.pieces) all.insert(all.end(), p.data, p.data + p.size);
    return all;
}

void writeJpeg(Still& still, int fd, int quality, int subsampling, const Bytes& icc, const Bytes& exif) {
    if (still.rgba.empty()) throw std::runtime_error("Not a JPEG picture");
    Bytes app1 = {'E', 'x', 'i', 'f', 0, 0};
    app1.insert(app1.end(), exif.begin(), exif.end());
    rawlens::encoding::jpeg::ParallelJpegOutput base;
    encodeJpeg(still.rgba.data(), still.width, still.height, quality, subsampling, &icc, base);
    if (!still.map.empty()) {
        Bytes().swap(still.rgba);
        rawlens::encoding::jpeg::ParallelJpegOutput map;
        encodeJpeg(still.map.data(), still.mapWidth, still.mapHeight, 92, 444, nullptr, map);
        rawlens::gainmap::UltrahdrMuxParams mux;
        mux.gainMapMaxLog2 = mux.hdrCapacityMaxLog2 = still.mapMax;
        const Bytes a = join(base), b = join(map);
        Bytes file;
        const auto result = rawlens::gainmap::UltrahdrMux::assemble(a.data(), a.size(), b.data(), b.size(), app1.data(), app1.size(), mux, file);
        if (!result.ok) throw std::runtime_error(result.error);
        writeAll(fd, file.data(), file.size());
        return;
    }
    // EXIF goes right after the start marker and JFIF header.
    const auto& head = base.pieces.front();
    size_t split = 2;
    if (head.size > 6 && head.data[2] == 0xff && head.data[3] == 0xe0) split += 2 + (size_t(head.data[4]) << 8 | head.data[5]);
    const size_t field = app1.size() + 2;
    if (field > 65535 || split > head.size) throw std::runtime_error("Invalid JPEG metadata");
    const uint8_t marker[4] = {0xff, 0xe1, uint8_t(field >> 8), uint8_t(field)};
    writeAll(fd, head.data, split);
    writeAll(fd, marker, 4);
    writeAll(fd, app1.data(), app1.size());
    writeAll(fd, head.data + split, head.size - split);
    for (size_t i = 1; i < base.pieces.size(); ++i) writeAll(fd, base.pieces[i].data, base.pieces[i].size);
}

void writeJxl(Still& still, int fd, int bits, int exponentBits, int quality, int effort, int decodingSpeed, const Bytes& exif) {
    if (still.rgb.empty()) throw std::runtime_error("Not a JPEG XL picture");
    std::unique_ptr<JxlEncoder, void (*)(JxlEncoder*)> encoder(JxlEncoderCreate(nullptr), JxlEncoderDestroy);
    std::unique_ptr<void, void (*)(void*)> runner(JxlResizableParallelRunnerCreate(nullptr), JxlResizableParallelRunnerDestroy);
    if (!encoder || !runner) throw std::bad_alloc();
    auto* e = encoder.get();
    auto check = [&](JxlEncoderStatus status) {
        if (status == JXL_ENC_SUCCESS) return;
        const auto code = JxlEncoderGetError(e);
        if (code == JXL_ENC_ERR_OOM) throw std::bad_alloc();
        throw std::runtime_error("JPEG XL encoding failed (" + std::to_string(int(code)) + ")");
    };
    JxlResizableParallelRunnerSetThreads(runner.get(), std::min<uint32_t>(4, JxlResizableParallelRunnerSuggestThreads(uint32_t(still.width), uint32_t(still.height))));
    check(JxlEncoderSetParallelRunner(e, JxlResizableParallelRunner, runner.get()));
    auto* options = JxlEncoderFrameSettingsCreate(e, nullptr);
    JxlBasicInfo basic;
    JxlEncoderInitBasicInfo(&basic);
    basic.xsize = uint32_t(still.width); basic.ysize = uint32_t(still.height);
    basic.num_color_channels = 3;
    basic.bits_per_sample = uint32_t(bits); basic.exponent_bits_per_sample = uint32_t(exponentBits);
    if (still.pq) basic.intensity_target = std::max(still.peak, kWhiteNits);
    const bool lossless = quality >= 100;
    basic.uses_original_profile = lossless ? JXL_TRUE : JXL_FALSE;
    if (lossless) {
        check(JxlEncoderSetFrameDistance(options, 0.f));
        // As darktable and RawLens: no lossless mode for half float (darktable #17487).
        if (!(bits == 16 && exponentBits > 0)) check(JxlEncoderSetFrameLossless(options, JXL_TRUE));
    } else check(JxlEncoderSetFrameDistance(options, JxlEncoderDistanceFromQuality(float(quality))));
    check(JxlEncoderFrameSettingsSetOption(options, JXL_ENC_FRAME_SETTING_EFFORT, effort));
    check(JxlEncoderFrameSettingsSetOption(options, JXL_ENC_FRAME_SETTING_DECODING_SPEED, decodingSpeed));
    // Large photos are read in tiles; whole, the encoder needs several times the picture's memory.
    if (size_t(still.width) * still.height > 6000000) check(JxlEncoderFrameSettingsSetOption(options, JXL_ENC_FRAME_SETTING_BUFFERING, 2));
    check(JxlEncoderSetBasicInfo(e, &basic));
    JxlColorEncoding color{};
    color.color_space = JXL_COLOR_SPACE_RGB;
    color.white_point = JXL_WHITE_POINT_D65;
    color.rendering_intent = JXL_RENDERING_INTENT_PERCEPTUAL;
    color.primaries = still.pq ? JXL_PRIMARIES_2100 : still.p3 ? JXL_PRIMARIES_P3 : JXL_PRIMARIES_SRGB;
    color.transfer_function = still.pq ? JXL_TRANSFER_FUNCTION_PQ : JXL_TRANSFER_FUNCTION_SRGB;
    check(JxlEncoderSetColorEncoding(e, &color));
    check(JxlEncoderUseBoxes(e));
    Bytes box(4, 0);
    box.insert(box.end(), exif.begin(), exif.end());
    check(JxlEncoderAddBox(e, "Exif", box.data(), box.size(), JXL_FALSE));

    JxlChunkedFrameInputSource source{};
    source.opaque = &still;
    source.get_color_channels_pixel_format = [](void* opaque, JxlPixelFormat* format) {
        *format = {3, static_cast<Still*>(opaque)->samples == kRgb16 ? JXL_TYPE_UINT16 : JXL_TYPE_FLOAT16, JXL_NATIVE_ENDIAN, 0};
    };
    source.get_color_channel_data_at = [](void* opaque, size_t x, size_t y, size_t, size_t, size_t* stride) -> const void* {
        auto& s = *static_cast<Still*>(opaque);
        *stride = size_t(s.width) * 6;
        return s.rgb.data() + (y * s.width + x) * 3;
    };
    source.get_extra_channel_pixel_format = [](void*, size_t, JxlPixelFormat*) {};
    source.get_extra_channel_data_at = [](void*, size_t, size_t, size_t, size_t, size_t, size_t*) -> const void* { return nullptr; };
    source.release_buffer = [](void*, const void*) {};
    check(JxlEncoderAddChunkedFrame(options, JXL_TRUE, source));
    JxlEncoderCloseInput(e);
    Bytes out(1 << 20);
    for (;;) {
        uint8_t* next = out.data();
        size_t room = out.size();
        const auto status = JxlEncoderProcessOutput(e, &next, &room);
        writeAll(fd, out.data(), size_t(next - out.data()));
        if (status == JXL_ENC_NEED_MORE_OUTPUT) continue;
        check(status);
        break;
    }
}

Bytes read(JNIEnv* env, jbyteArray array) {
    Bytes out(array ? size_t(env->GetArrayLength(array)) : 0);
    if (!out.empty()) env->GetByteArrayRegion(array, 0, jsize(out.size()), reinterpret_cast<jbyte*>(out.data()));
    return out;
}
template <class Work>
void guarded(JNIEnv* env, Work work) {
    try { work(); }
    catch (const std::bad_alloc&) { env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Not enough memory for this picture size"); }
    catch (const std::exception& failure) { env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), failure.what()); }
}
}  // namespace

#define STILL(name) Java_com_matthew_crs_rapidraw_StillFrame_##name

extern "C" JNIEXPORT jlong JNICALL STILL(nativeRender)(JNIEnv* env, jclass, jlong renderer, jobject parameters, jobject hdrParameters,
        jfloatArray toSource, jint width, jint height, jint samples, jboolean pq, jboolean p3) {
    auto still = std::make_unique<Still>();
    guarded(env, [&] {
        if (width < 1 || height < 1 || env->GetArrayLength(toSource) != 6) throw std::runtime_error("Invalid picture size");
        float m[6];
        env->GetFloatArrayRegion(toSource, 0, 6, m);
        still->width = width; still->height = height; still->samples = Samples(samples); still->pq = pq; still->p3 = p3;
        auto data = [&](jobject buffer) { return static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer)); };
        renderStill(*still, reinterpret_cast<void*>(renderer), data(parameters), size_t(env->GetDirectBufferCapacity(parameters)), m);
        if (hdrParameters) addGainMap(*still, reinterpret_cast<void*>(renderer), data(hdrParameters), size_t(env->GetDirectBufferCapacity(hdrParameters)), m);
    });
    return env->ExceptionCheck() ? 0 : reinterpret_cast<jlong>(still.release());
}
extern "C" JNIEXPORT void JNICALL STILL(nativeFree)(JNIEnv*, jclass, jlong still) { delete reinterpret_cast<Still*>(still); }
extern "C" JNIEXPORT void JNICALL STILL(nativeJpeg)(JNIEnv* env, jclass, jlong still, jint fd, jint quality, jint subsampling, jbyteArray icc, jbyteArray exif) {
    guarded(env, [&] { writeJpeg(*reinterpret_cast<Still*>(still), fd, quality, subsampling, read(env, icc), read(env, exif)); });
}
extern "C" JNIEXPORT void JNICALL STILL(nativeJxl)(JNIEnv* env, jclass, jlong still, jint fd, jint bits, jint exponentBits, jint quality, jint effort, jint decodingSpeed, jbyteArray exif) {
    guarded(env, [&] { writeJxl(*reinterpret_cast<Still*>(still), fd, bits, exponentBits, quality, effort, decodingSpeed, read(env, exif)); });
}
