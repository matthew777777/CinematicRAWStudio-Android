// SPDX-License-Identifier: AGPL-3.0-or-later
// Decoded video frames to the RapidRAW engine's non-RAW input: the arithmetic of
// RapidRAW 1.7.3 shaders/video.wgsl (vd_to_working). Host test: tests/native/video_yuv_test.cpp
#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

namespace crs {

struct YuvPlane { const uint8_t* p; int row, pixel; };

/** [bits] over 8: 16-bit words, whose samples are [shift] bits up (P010: 6). Chroma is halved chromaX / chromaY times. [rgb]: the planes are R, G, B. */
struct YuvFrame { YuvPlane y, u, v; int cropX, cropY, width, height, bits, shift, chromaX = 1, chromaY = 1; bool rgb = false; };

struct YuvConversion {
    bool fullRange;
    float kr, kb;
    const float* lut;     // linear light for signals lutLow..lutHigh, evenly spaced
    int lutSize;
    float lutLow, lutHigh;
    float matrix[9];      // source primaries to linear Rec.2020, row-major
    float hlgPeak;        // HLG: display peak over SDR white, applied with the 1.2 system gamma; 0 = not HLG
    int rotation;         // clockwise display rotation: 0, 90, 180, 270
};

inline float halfToFloat(uint16_t h) {
    const int exponent = (h >> 10) & 31, mantissa = h & 1023;
    const float value = exponent ? std::ldexp(float(1024 + mantissa), exponent - 25) : std::ldexp(float(mantissa), -24);
    return h & 0x8000 ? -value : value;
}

inline uint16_t floatToHalf(float value) {
    uint32_t bits; std::memcpy(&bits, &value, 4);
    const uint32_t sign = (bits >> 16) & 0x8000, magnitude = bits & 0x7fffffff;
    if (magnitude >= 0x477ff000) return uint16_t(sign | 0x7bff);  // largest finite half; also infinities and NaN
    if (magnitude < 0x38800000) return uint16_t(sign | uint32_t(std::lrint(std::fabs(value) * 16777216.0f)));
    return uint16_t(sign | ((magnitude - 0x38000000 + 0xfff + ((magnitude >> 13) & 1)) >> 13));
}

/** Linear light to extended sRGB as half floats, by table over the top bits of the float. */
class SrgbHalf {
    static constexpr uint32_t kLow = (127 - 20) << 23, kHigh = (127 + 12) << 23, kShift = 12;
    std::vector<uint16_t> table;
public:
    SrgbHalf() : table((kHigh - kLow) >> kShift) {
        for (size_t i = 0; i < table.size(); ++i) {
            const uint32_t bits = kLow + (uint32_t(i) << kShift) + (1u << (kShift - 1));
            float x; std::memcpy(&x, &bits, 4);
            table[i] = floatToHalf(x <= 0.0031308f ? 12.92f * x : 1.055f * std::pow(x, 1.0f / 2.4f) - 0.055f);
        }
    }
    uint16_t operator()(float x) const {
        uint32_t bits; std::memcpy(&bits, &x, 4);
        const uint32_t magnitude = bits & 0x7fffffff;
        if (magnitude < kLow) return 0;
        return uint16_t(table[std::min<size_t>((magnitude - kLow) >> kShift, table.size() - 1)] | ((bits >> 16) & 0x8000));
    }
};

/** Whole-sample reads must stay inside each plane's buffer. */
inline bool yuvPlaneFits(const YuvPlane& plane, int right, int bottom, int bytes, int64_t capacity) {
    return plane.p && plane.row > 0 && plane.pixel >= bytes &&
        int64_t(bottom - 1) * plane.row + int64_t(right - 1) * plane.pixel + bytes <= capacity;
}

inline void convertYuv(const YuvFrame& f, const YuvConversion& c, uint16_t* out, int outWidth, int outHeight, unsigned threads) {
    static const SrgbHalf encode;
    const bool turned = c.rotation == 90 || c.rotation == 270;
    const int gridW = turned ? outHeight : outWidth, gridH = turned ? outWidth : outHeight;
    const bool wide = f.bits > 8;
    const float step = float(1 << (f.bits - 8)), top = float((1 << f.bits) - 1);
    const float black = c.fullRange ? 0.f : 16.f * step, yScale = 1.f / (c.fullRange ? top : 219.f * step);
    const float middle = 128.f * step, cScale = 1.f / (c.fullRange ? top : 224.f * step);
    const float kg = 1.f - c.kr - c.kb;
    const float crR = 2.f * (1.f - c.kr), cbB = 2.f * (1.f - c.kb);
    const float cbG = -c.kb * cbB / kg, crG = -c.kr * crR / kg;
    const float lutScale = (c.lutSize - 1) / (c.lutHigh - c.lutLow);

    // Where each output column (or row) reads: a box of luma samples and two chroma neighbours.
    struct Tap { int luma, a, b; float t; };
    const auto taps = [](int grid, int size, int crop, int box, int halved, float siting) {
        std::vector<Tap> result(grid);
        const int first = crop >> halved, last = (crop + size - 1) >> halved;
        for (int i = 0; i < grid; ++i) {
            const double centre = (i + 0.5) * size / grid;
            const int luma = std::clamp(int(std::floor(centre - box * 0.5 + 0.5)), 0, size - box) + crop;
            const float at = std::clamp(float((centre + crop) / (1 << halved) - 0.5 + siting), float(first), float(last));
            const int a = int(at);
            result[i] = {luma, a, std::min(a + 1, last), at - a};
        }
        return result;
    };
    const int boxX = std::max(1, int(double(f.width) / gridW + 1e-3)), boxY = std::max(1, int(double(f.height) / gridH + 1e-3));
    const auto columns = taps(gridW, f.width, f.cropX, boxX, f.chromaX, f.chromaX ? 0.25f : 0.f);  // MPEG chroma sits on the left luma sample
    const auto rows = taps(gridH, f.height, f.cropY, boxY, f.chromaY, 0.f);
    const float boxScale = 1.f / (boxX * boxY);

    const auto sample = [&](const YuvPlane& plane, int x, int y) -> float {
        const uint8_t* at = plane.p + int64_t(y) * plane.row + int64_t(x) * plane.pixel;
        if (!wide) return *at;
        uint16_t word; std::memcpy(&word, at, 2);
        return float(word >> f.shift);
    };
    const auto chroma = [&](const YuvPlane& plane, const Tap& x, const Tap& y) {
        const float a = sample(plane, x.a, y.a), b = sample(plane, x.b, y.a);
        const float d = sample(plane, x.a, y.b), e = sample(plane, x.b, y.b);
        const float upper = a + (b - a) * x.t, lower = d + (e - d) * x.t;
        return (upper + (lower - upper) * y.t - middle) * cScale;
    };
    const auto linear = [&](float signal) {
        const float at = std::clamp((signal - c.lutLow) * lutScale, 0.f, float(c.lutSize - 1));
        const int i = std::min(int(at), c.lutSize - 2);
        return c.lut[i] + (c.lut[i + 1] - c.lut[i]) * (at - i);
    };
    const uint16_t one = floatToHalf(1.f);
    const auto work = [&](int from, int to) {
        for (int oy = from; oy < to; ++oy) {
            uint16_t* o = out + size_t(oy) * outWidth * 4;
            for (int ox = 0; ox < outWidth; ++ox, o += 4) {
                int gx = ox, gy = oy;
                if (c.rotation == 90) { gx = oy; gy = gridH - 1 - ox; }
                else if (c.rotation == 180) { gx = gridW - 1 - ox; gy = gridH - 1 - oy; }
                else if (c.rotation == 270) { gx = gridW - 1 - oy; gy = ox; }
                const Tap& x = columns[gx]; const Tap& y = rows[gy];
                const auto level = [&](const YuvPlane& plane) {
                    float sum = 0;
                    for (int j = 0; j < boxY; ++j) for (int i = 0; i < boxX; ++i) sum += sample(plane, x.luma + i, y.luma + j);
                    return (sum * boxScale - black) * yScale;
                };
                float r, g, b;
                if (f.rgb) r = linear(level(f.y)), g = linear(level(f.u)), b = linear(level(f.v));
                else {
                    const float luma = level(f.y), cb = chroma(f.u, x, y), cr = chroma(f.v, x, y);
                    r = linear(luma + crR * cr), g = linear(luma + cbG * cb + crG * cr), b = linear(luma + cbB * cb);
                }
                if (c.hlgPeak > 0) {
                    const float gain = c.hlgPeak * std::pow(std::max(0.2627f * r + 0.6780f * g + 0.0593f * b, 1e-6f), 0.2f);
                    r *= gain; g *= gain; b *= gain;
                }
                o[0] = encode(c.matrix[0] * r + c.matrix[1] * g + c.matrix[2] * b);
                o[1] = encode(c.matrix[3] * r + c.matrix[4] * g + c.matrix[5] * b);
                o[2] = encode(c.matrix[6] * r + c.matrix[7] * g + c.matrix[8] * b);
                o[3] = one;
            }
        }
    };
    // A phone's cores differ in speed: each takes the next few rows when it is free.
    constexpr int kRows = 16;
    std::atomic<int> row{0};
    const auto take = [&] { for (int from; (from = row.fetch_add(kRows)) < outHeight;) work(from, std::min(from + kRows, outHeight)); };
    std::vector<std::thread> pool;
    for (int i = 1; i < std::clamp(int(threads), 1, outHeight); ++i) pool.emplace_back(take);
    take();
    for (auto& t : pool) t.join();
}

}  // namespace crs
