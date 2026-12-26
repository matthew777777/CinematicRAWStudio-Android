// SPDX-License-Identifier: GPL-3.0-or-later
// From decoded sensor codes to the frame the demosaic gets: clipped highlights rebuilt, lens shading applied and, for playback,
// same-colour samples binned. All of it reads the untouched codes, because only they tell which samples the sensor clipped.
#pragma once
#include "common/Clip.h"
#include "highlight/highlight_net.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace crs {

// Rebuilt highlights may be this many times brighter than the sensor's clip level: HEADROOM in tools/port_dualgreen.py is the same.
constexpr float kHeadroom = 4.f;

template <class F> void parallelRows(uint32_t rows, unsigned threads, const F& work) {
    std::vector<std::thread> pool;
    const unsigned n = std::max(1u, std::min(threads, rows));
    for (unsigned t = 0; t < n; ++t) pool.emplace_back(work, rows * t / n, rows * (t + 1) / n);
    for (auto& th : pool) th.join();
}

/** Colour (0 R, 1 G, 2 B) of the 2 x 2 sites. */
inline const int* bayerColours(int cfa) {
    static const int k[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    return k[cfa & 3];
}
/** Shading plane (R, Gr, Gb, B) of the 2 x 2 sites. */
inline std::array<int, 4> shadingPlanes(const int* colour) {
    std::array<int, 4> plane{};
    for (int pos = 0; pos < 4; ++pos) {
        const int c = colour[pos];
        const bool rowHasRed = colour[pos & 2] == 0 || colour[(pos & 2) | 1] == 0;
        plane[pos] = c == 0 ? 0 : c == 2 ? 3 : rowHasRed ? 1 : 2;
    }
    return plane;
}
inline bool hasShading(const craw::tools::RawFrame& raw) {
    return raw.shadingColumns > 0 && raw.shadingRows > 0 && raw.shadingGains.size() == size_t{raw.shadingColumns} * raw.shadingRows * 4;
}

/**
 * The network's last answer, for playback: it changes slowly and takes longer than the rest of a frame, so the next kFrames - 1 frames
 * use it too. Their pixels are still rebuilt from their own samples. Export asks the network about every frame.
 */
class GuideCache {
    static constexpr int kFrames = 4;
    std::mutex lock;
    int frame = -1;
    unsigned span = 0;
    std::shared_ptr<const rawlens::highlight::Guide> guide;
public:
    std::shared_ptr<const rawlens::highlight::Guide> find(int index, unsigned s) {
        std::lock_guard<std::mutex> l(lock);
        return guide && s == span && index >= frame && index - frame < kFrames ? guide : nullptr;
    }
    void keep(int index, unsigned s, std::shared_ptr<const rawlens::highlight::Guide> g) {
        std::lock_guard<std::mutex> l(lock);
        frame = index, span = s, guide = std::move(g);
    }
};

/**
 * RawLens's highlight recovery for one frame. The network says which colour the clipped pixels of each block have; every clipped
 * channel is then rebuilt from the channels beside it that did not clip (recoverBayer in highlight_net.cpp, the same rule).
 * Without a network the colour is neutral: white.
 */
class Highlights {
    static constexpr float kLo = .97f, kHi = .987f, kEps = 1e-3f;     // kFixLo, kFixHi of highlight_net.cpp
    std::shared_ptr<const rawlens::highlight::Guide> answer;          // null: nothing clipped, or no network
    std::array<float, 3> lwb{};
    std::array<int, 4> cell{};
    static float soft(float v) { const float t = std::clamp((v - kLo) / (kHi - kLo), 0.f, 1.f); return t * t * (3.f - 2.f * t); }
    void at(uint32_t x, uint32_t y, float o[4]) const {
        o[0] = o[1] = o[2] = o[3] = 0.f;
        if (!answer) return;
        const rawlens::highlight::Guide& guide = *answer;
        const float fx = std::clamp((x + .5f) / guide.block - .5f, 0.f, float(guide.width - 1)), fy = std::clamp((y + .5f) / guide.block - .5f, 0.f, float(guide.height - 1));
        const int x0 = int(fx), y0 = int(fy), x1 = std::min(x0 + 1, guide.width - 1), y1 = std::min(y0 + 1, guide.height - 1);
        const float tx = fx - x0, ty = fy - y0;
        const auto g = [&](int xx, int yy, int k) { return guide.rgba[(size_t(yy) * guide.width + xx) * 4 + k]; };
        for (int k = 0; k < 4; ++k) o[k] = (g(x0, y0, k) * (1 - tx) + g(x1, y0, k) * tx) * (1 - ty) + (g(x0, y1, k) * (1 - tx) + g(x1, y1, k) * tx) * ty;
    }
public:
    /** Samples up to this level (1 = clip) stay as they are. */
    static constexpr float kStart = kLo;
    /** The first code above that level at each of the 2 x 2 sites, less one. */
    static std::array<uint16_t, 4> startCodes(const std::array<double, 4>& black, double white) {
        std::array<uint16_t, 4> start{};
        for (int i = 0; i < 4; ++i) start[i] = uint16_t(std::clamp(black[i] + kLo * (white - black[i]), 0.0, 65535.0));
        return start;
    }
    /** [codes]: sensor codes, or their binned means, in the 2 x 2 layout [colours]. [neutral]: camera RGB of white. [known]: whether
     *  anything clipped, when the caller has seen the samples behind the means. */
    Highlights(const rawlens::highlight::Net* net, const uint16_t* codes, uint32_t width, uint32_t height, const std::array<double, 4>& black, double white,
               const int* colours, const std::array<double, 3>& neutral, unsigned threads, GuideCache* cache = nullptr, int frame = 0, unsigned span = 0,
               int known = -1) {
        float wb[3] = {1.f, 1.f, 1.f};
        for (int c = 0; c < 3; ++c) {
            if (neutral[c] > 0 && neutral[1] > 0) wb[c] = float(neutral[1] / neutral[c]);
            lwb[c] = std::log(wb[c]);
        }
        std::copy(colours, colours + 4, cell.begin());
        if (!net) return;
        // Most frames have nothing to repair.
        const std::array<uint16_t, 4> start = startCodes(black, white);
        std::atomic<bool> clipped{known > 0};
        if (known < 0) parallelRows(height, threads, [&](uint32_t y0, uint32_t y1) {
            for (uint32_t y = y0; y < y1 && !clipped.load(std::memory_order_relaxed); ++y) {
                const uint16_t *row = codes + size_t{y} * width, even = start[(y & 1) * 2], odd = start[(y & 1) * 2 + 1];
                unsigned any = 0;
                for (uint32_t x = 0; x + 1 < width; x += 2) any |= unsigned(row[x] > even) | unsigned(row[x + 1] > odd);
                if (any) clipped = true;
            }
        });
        if (!clipped) return;
        if (cache && (answer = cache->find(frame, span))) return;
        const float levels[4] = {float(black[0]), float(black[1]), float(black[2]), float(black[3])};
        auto guide = std::make_shared<rawlens::highlight::Guide>(
            rawlens::highlight::look(*net, codes, int(width), int(width), int(height), levels, float(white), cell.data(), wb, 1.f, int(std::min(threads, 6u))));
        if (guide->rgba.empty()) return;
        answer = std::move(guide);
        if (cache) cache->keep(frame, span, answer);
    }
    /** The most a finished sample of channel [c] may hold: the same white-balanced level for all three, so the ceiling is white too. */
    float ceiling(int c) const { return kHeadroom * std::exp(std::min({lwb[0], lwb[1], lwb[2]}) - lwb[c]); }
    /** A clipped channel [c] with the level [own]. [level]: mean of each colour around it, [alive]: share of them that did not clip. */
    float rebuild(uint32_t x, uint32_t y, int c, float own, const float level[3], const float alive[3], float strength) const {
        float f[4], r[3];
        at(x, y, f);
        const float D[3] = {f[0], 0.f, f[1]};
        for (int k = 0; k < 3; ++k) r[k] = std::log(std::max(level[k], kEps)) + lwb[k] - D[k];
        const int a = c == 0 ? 1 : 0, b = c == 2 ? 1 : 2;
        float z = (alive[a] * r[a] + alive[b] * r[b]) / (alive[a] + alive[b] + 1e-4f);
        if (c == 1) z += f[2] * alive[0] * alive[2] * (r[0] - r[2]);
        const float core = std::max({lwb[0] - D[0], lwb[1] - D[1], lwb[2] - D[2]}) + f[3];
        const float t = 1.f - (1.f - alive[a]) * (1.f - alive[b]);
        const float mine = std::log(std::max(own, kEps)) + lwb[c], d = strength * (D[c] + t * z + (1.f - t) * core - mine);
        return d > 0 ? std::exp(mine + d - lwb[c]) : own;
    }
    /** Site (x, y) of a mosaic; [value](x, y) gives its samples, 1 = clip. */
    template <class V> float site(uint32_t x, uint32_t y, uint32_t width, uint32_t height, const V& value) const {
        const float own = std::min(value(x, y), 1.f);
        if (own <= kLo) return own;
        float sum[3] = {}, count[3] = {}, alive[3] = {};
        for (uint32_t yy = y ? y - 1 : 0; yy <= std::min(y + 1, height - 1); ++yy)
            for (uint32_t xx = x ? x - 1 : 0; xx <= std::min(x + 1, width - 1); ++xx) {
                const int c = cell[(yy & 1) * 2 + (xx & 1)];
                const float v = std::min(value(xx, yy), 1.f);
                sum[c] += std::max(v, kEps), count[c] += 1.f, alive[c] += 1.f - soft(v);
            }
        for (int c = 0; c < 3; ++c) sum[c] = count[c] > 0 ? sum[c] / count[c] : 1.f, alive[c] = count[c] > 0 ? alive[c] / count[c] : 0.f;
        return rebuild(x, y, cell[(y & 1) * 2 + (x & 1)], own, sum, alive, soft(own));
    }
    /** What rebuilding one 2 x 2 cell of samples (1 = clip) adds to each. (x, y): the bin that averages it; its mean alone does not
     *  tell that some of it clipped. */
    void mend(uint32_t x, uint32_t y, const float value[4], float add[4]) const {
        float v[4], survives[4], level[3] = {}, alive[3] = {}, count[3] = {};
        for (int p = 0; p < 4; ++p) {
            v[p] = std::min(value[p], 1.f), survives[p] = 1.f - soft(v[p]);
            level[cell[p]] += v[p], alive[cell[p]] += survives[p], count[cell[p]] += 1.f;
        }
        for (int c = 0; c < 3; ++c) level[c] /= count[c], alive[c] /= count[c];
        for (int p = 0; p < 4; ++p) add[p] = survives[p] < 1.f ? rebuild(x * 2, y * 2, cell[p], v[p], level, alive, 1.f - survives[p]) - v[p] : 0.f;
    }
};

/** Codes are 16 bit: a white level too high for the headroom is lowered. */
inline float codeScale(const craw::tools::RawFrame& raw) {
    const double low = *std::min_element(raw.black.begin(), raw.black.end()), high = *std::max_element(raw.black.begin(), raw.black.end());
    return float(std::min(1.0, (65535.0 - high) / (kHeadroom * std::max(1.0, raw.white - low))));
}
/** The white level of prepared frames. */
inline double preparedWhite(const craw::tools::RawFrame& raw) { return (raw.white - raw.black[0]) * codeScale(raw) + raw.black[0]; }

/**
 * Highlights and lens shading at full size: (v - black) * gain + black, with the CRAW TUI developer's interpolation (grid points at
 * cell centres, bilinear, edges clamped).
 */
inline void prepareFull(const craw::tools::RawFrame& raw, const rawlens::highlight::Net* net, uint16_t* dst, unsigned threads) {
    const uint32_t W = raw.width, H = raw.height;
    const int* colour = bayerColours(raw.cfa);
    const std::array<int, 4> plane = shadingPlanes(colour);
    const bool shaded = hasShading(raw);
    const int cols = shaded ? raw.shadingColumns : 1, rows = shaded ? raw.shadingRows : 1;
    static const float kNone[4] = {1.f, 1.f, 1.f, 1.f};
    const float* G = shaded ? raw.shadingGains.data() : kNone;
    const float scale = codeScale(raw);
    const Highlights highlights(net, raw.pixels.data(), W, H, raw.black, raw.white, colour, raw.neutral, threads);
    float black[4], inv[4];
    for (int i = 0; i < 4; ++i) black[i] = float(raw.black[i]), inv[i] = float(1.0 / std::max(1.0, raw.white - raw.black[i]));
    float ceiling[4];
    for (int i = 0; i < 4; ++i) ceiling[i] = std::min(65535.f, highlights.ceiling(colour[i]) / inv[i] * scale + black[i]);
    const auto value = [&](uint32_t x, uint32_t y) { const int p = (y & 1) * 2 + (x & 1); return (raw.pixels[size_t{y} * W + x] - black[p]) * inv[p]; };
    struct Tap { int i0, i1; float w; };
    const auto taps = [](uint32_t n, int points) {
        std::vector<Tap> out(n);
        for (uint32_t k = 0; k < n; ++k) {
            const double g = std::clamp((k + 0.5) / n * points - 0.5, 0.0, points - 1.0);
            const int i0 = static_cast<int>(g);
            out[k] = {i0, std::min(i0 + 1, points - 1), static_cast<float>(g - i0)};
        }
        return out;
    };
    const auto colTap = taps(W, cols), rowTap = taps(H, rows);
    parallelRows(H, threads, [&](uint32_t y0, uint32_t y1) {
        for (uint32_t y = y0; y < y1; ++y) {
            const Tap& ry = rowTap[y];
            const uint16_t* s = raw.pixels.data() + size_t{y} * W;
            uint16_t* d = dst + size_t{y} * W;
            for (uint32_t x = 0; x < W; ++x) {
                const int pos = static_cast<int>((y & 1) * 2 + (x & 1));
                const Tap& cx = colTap[x];
                const auto at = [&](int xx, int yy) { return G[(size_t(yy) * cols + xx) * 4 + plane[pos]]; };
                const float top = at(cx.i0, ry.i0) + (at(cx.i1, ry.i0) - at(cx.i0, ry.i0)) * cx.w;
                const float bot = at(cx.i0, ry.i1) + (at(cx.i1, ry.i1) - at(cx.i0, ry.i1)) * cx.w;
                const float gain = (top + (bot - top) * ry.w) * scale;
                const float b = black[pos];
                float v = s[x] - b;
                if (v * inv[pos] > Highlights::kStart) v = highlights.site(x, y, W, H, value) / inv[pos];
                d[x] = static_cast<uint16_t>(std::clamp(v * gain + b + 0.5f, 0.f, ceiling[pos]));
            }
        }
    });
}

/**
 * Playback proxy: every span x span source block becomes one 2 x 2 cell of the same phase, each site the mean of its colour in the
 * block; then highlights and shading as above.
 */
inline void prepareBinned(const craw::tools::RawFrame& raw, const rawlens::highlight::Net* net, uint16_t* dst, unsigned threads, unsigned span,
                          GuideCache* cache = nullptr, int frame = 0) {
    const uint32_t S = span, W = raw.width, H = raw.height, OW = W / S * 2, OH = H / S * 2;
    const int* colour = bayerColours(raw.cfa);
    const std::array<int, 4> plane = shadingPlanes(colour);
    const bool shaded = hasShading(raw);
    const int cols = raw.shadingColumns, rows = raw.shadingRows;
    const float scale = codeScale(raw), samples = float(S / 2) * float(S / 2);
    float black[4], inv[4];
    for (int i = 0; i < 4; ++i) black[i] = float(raw.black[i]), inv[i] = float(1.0 / std::max(1.0, raw.white - raw.black[i]));
    // Means keep their fraction: rounded to codes twice, a 10-bit sky would show bands.
    thread_local std::vector<float> keptMeans;
    thread_local std::vector<uint16_t> keptCodes;
    thread_local std::vector<uint8_t> keptClipped;                       // bins with clipped samples
    keptMeans.resize(size_t{OW} * OH), keptCodes.resize(size_t{OW} * OH), keptClipped.assign(size_t{OW / 2} * (OH / 2), 0);
    float* const means = keptMeans.data();
    uint16_t* const codes = keptCodes.data();
    uint8_t* const clipped = keptClipped.data();
    const std::array<uint16_t, 4> start = Highlights::startCodes(raw.black, raw.white);
    std::atomic<bool> anyClipped{false};
    parallelRows(OH / 2, threads, [&](uint32_t y0, uint32_t y1) {
        for (uint32_t cy = y0; cy < y1; ++cy) for (uint32_t cx = 0; cx < OW / 2; ++cx) {
            const uint16_t* const block = raw.pixels.data() + size_t(cy) * S * W + size_t(cx) * S;
            uint32_t sum[4] = {}, over = 0;
            for (uint32_t dy = 0; dy < S; dy += 2) {
                const uint16_t *a = block + size_t{dy} * W, *b = a + W;
                for (uint32_t dx = 0; dx < S; dx += 2) {
                    sum[0] += a[dx], sum[1] += a[dx + 1], sum[2] += b[dx], sum[3] += b[dx + 1];
                    over |= uint32_t(a[dx] > start[0]) | uint32_t(a[dx + 1] > start[1]) | uint32_t(b[dx] > start[2]) | uint32_t(b[dx + 1] > start[3]);
                }
            }
            for (int p = 0; p < 4; ++p) {
                const size_t at = size_t(cy * 2 + p / 2) * OW + cx * 2 + p % 2;
                means[at] = float(sum[p]) / samples, codes[at] = static_cast<uint16_t>(means[at] + .5f);
            }
            if (!over) continue;
            anyClipped = true;
            clipped[size_t{cy} * (OW / 2) + cx] = 1;
            // The network has to know it too: a site that lost more than a quarter of its samples counts as clipped.
            uint32_t lost[4] = {};
            for (uint32_t dy = 0; dy < S; dy += 2) {
                const uint16_t *a = block + size_t{dy} * W, *b = a + W;
                for (uint32_t dx = 0; dx < S; dx += 2) lost[0] += a[dx] > start[0], lost[1] += a[dx + 1] > start[1], lost[2] += b[dx] > start[2], lost[3] += b[dx + 1] > start[3];
            }
            for (int p = 0; p < 4; ++p) if (float(lost[p]) * 4.f > samples) codes[size_t(cy * 2 + p / 2) * OW + cx * 2 + p % 2] = static_cast<uint16_t>(raw.white);
        }
    });
    const Highlights highlights(net, codes, OW, OH, raw.black, raw.white, colour, raw.neutral, threads, cache, frame, span, anyClipped);
    float ceiling[4];
    for (int i = 0; i < 4; ++i) ceiling[i] = std::min(65535.f, highlights.ceiling(colour[i]) / inv[i] * scale + black[i]);
    if (anyClipped) parallelRows(OH / 2, threads, [&](uint32_t y0, uint32_t y1) {
        for (uint32_t cy = y0; cy < y1; ++cy) for (uint32_t cx = 0; cx < OW / 2; ++cx) {
            if (!clipped[size_t{cy} * (OW / 2) + cx]) continue;
            const uint16_t* const block = raw.pixels.data() + size_t(cy) * S * W + size_t(cx) * S;
            float add[4] = {};
            for (uint32_t dy = 0; dy < S; dy += 2) {
                const uint16_t *a = block + size_t{dy} * W, *b = a + W;
                for (uint32_t dx = 0; dx < S; dx += 2) if (a[dx] > start[0] || a[dx + 1] > start[1] || b[dx] > start[2] || b[dx + 1] > start[3]) {
                    const float v[4] = {(a[dx] - black[0]) * inv[0], (a[dx + 1] - black[1]) * inv[1], (b[dx] - black[2]) * inv[2], (b[dx + 1] - black[3]) * inv[3]};
                    float more[4];
                    highlights.mend(cx, cy, v, more);
                    for (int p = 0; p < 4; ++p) add[p] += more[p];
                }
            }
            for (int p = 0; p < 4; ++p) means[size_t(cy * 2 + p / 2) * OW + cx * 2 + p % 2] += add[p] / samples / inv[p];
        }
    });
    // Gain grid interpolated vertically once per output row (per plane), then horizontally per block.
    const auto axis = [](double f, int points, int& i0, int& i1, float& w) {
        const double g = std::clamp(f * points - 0.5, 0.0, points - 1.0);
        i0 = static_cast<int>(g); i1 = std::min(i0 + 1, points - 1); w = static_cast<float>(g - i0);
    };
    std::vector<int> cx0(OW / 2), cx1(OW / 2);
    std::vector<float> cw(OW / 2);
    for (uint32_t q = 0; q < OW / 2; ++q) axis((q * S + S / 2.0) / W, std::max(cols, 1), cx0[q], cx1[q], cw[q]);
    parallelRows(OH, threads, [&](uint32_t y0, uint32_t y1) {
        std::vector<float> rowGain(shaded ? size_t(cols) * 4 : 0);
        for (uint32_t oy = y0; oy < y1; ++oy) {
            const uint32_t py = oy & 1, by = (oy >> 1) * S + py;
            if (shaded) {
                int r0i, r1i; float wy;
                axis((by + (S - 2) / 2 + 0.5) / H, rows, r0i, r1i, wy);
                const float* G = raw.shadingGains.data();
                for (size_t k = 0; k < rowGain.size(); ++k)
                    rowGain[k] = G[size_t(r0i) * cols * 4 + k] + (G[size_t(r1i) * cols * 4 + k] - G[size_t(r0i) * cols * 4 + k]) * wy;
            }
            uint16_t* d = dst + size_t{oy} * OW;
            for (uint32_t ox = 0; ox < OW; ++ox) {
                const int pos = static_cast<int>(py * 2 + (ox & 1));
                const float b = black[pos];
                float g = scale;
                if (shaded) {
                    const uint32_t q = ox >> 1;
                    const float a0 = rowGain[size_t(cx0[q]) * 4 + plane[pos]], a1 = rowGain[size_t(cx1[q]) * 4 + plane[pos]];
                    g *= a0 + (a1 - a0) * cw[q];
                }
                const float v = means[size_t{oy} * OW + ox] - b;
                d[ox] = static_cast<uint16_t>(std::clamp(v * g + b + 0.5f, 0.f, ceiling[pos]));
            }
        }
    });
}

/**
 * Recorded RGB (binned) takes: cells of R, G / B, unused. Every n x n cells become one RGBA half-float pixel of [dst], black 0 and
 * white 1, with highlights and shading as above. [stride] counts pixels; cells beyond outW * n and outH * n are left out.
 */
template <class Half> void prepareRgb(const craw::tools::RawFrame& raw, const rawlens::highlight::Net* net, Half* dst, size_t stride, uint32_t outW, uint32_t outH,
                                      unsigned n, unsigned threads, GuideCache* cache = nullptr, int frame = 0) {
    // With a second green in the unused sample the network reads cells like a Bayer frame.
    static const int cell[4] = {0, 1, 2, 1}, plane[3] = {0, 1, 3};
    const uint32_t W = raw.width, H = raw.height, OW = outW * 2, S = n * 2;
    thread_local std::vector<float> keptMeans;
    thread_local std::vector<uint16_t> keptCodes;
    thread_local std::vector<uint8_t> keptClipped;                       // bins with clipped samples
    keptMeans.resize(size_t{outW} * outH * 3), keptCodes.resize(size_t{OW} * outH * 2), keptClipped.assign(size_t{outW} * outH, 0);
    float* const means = keptMeans.data();
    uint16_t* const codes = keptCodes.data();
    uint8_t* const clipped = keptClipped.data();
    const float samples = float(n) * float(n);
    const std::array<double, 4> levels = {raw.black[0], raw.black[1], raw.black[2], raw.black[1]};
    const std::array<uint16_t, 4> start = Highlights::startCodes(levels, raw.white);
    float black[3], inv[3];
    for (int c = 0; c < 3; ++c) black[c] = float(raw.black[c]), inv[c] = float(1.0 / std::max(1.0, raw.white - raw.black[c]));
    std::atomic<bool> anyClipped{false};
    parallelRows(outH, threads, [&](uint32_t y0, uint32_t y1) {
        for (uint32_t y = y0; y < y1; ++y) for (uint32_t x = 0; x < outW; ++x) {
            uint32_t sum[3] = {}, over = 0;
            const uint16_t* const block = raw.pixels.data() + size_t(y) * S * W + size_t(x) * S;
            for (uint32_t dy = 0; dy < S; dy += 2) {
                const uint16_t *a = block + size_t{dy} * W, *b = a + W;
                for (uint32_t dx = 0; dx < S; dx += 2) {
                    sum[0] += a[dx], sum[1] += a[dx + 1], sum[2] += b[dx];
                    over |= uint32_t(a[dx] > start[0]) | uint32_t(a[dx + 1] > start[1]) | uint32_t(b[dx] > start[2]);
                }
            }
            float* m = means + (size_t{y} * outW + x) * 3;
            for (int c = 0; c < 3; ++c) m[c] = float(sum[c]) / samples;
            for (int p = 0; p < 4; ++p) codes[size_t(y * 2 + p / 2) * OW + x * 2 + p % 2] = static_cast<uint16_t>(m[cell[p]] + .5f);
            if (!over) continue;
            anyClipped = true;
            clipped[size_t{y} * outW + x] = 1;
            uint32_t lost[4] = {};
            for (uint32_t dy = 0; dy < S; dy += 2) {
                const uint16_t *a = block + size_t{dy} * W, *b = a + W;
                for (uint32_t dx = 0; dx < S; dx += 2) lost[0] += a[dx] > start[0], lost[1] += a[dx + 1] > start[1], lost[2] += b[dx] > start[2];
            }
            lost[3] = lost[1];
            for (int p = 0; p < 4; ++p) if (float(lost[p]) * 4.f > samples) codes[size_t(y * 2 + p / 2) * OW + x * 2 + p % 2] = static_cast<uint16_t>(raw.white);
        }
    });
    const Highlights highlights(net, codes, OW, outH * 2, levels, raw.white, cell, raw.neutral, threads, cache, frame, S, anyClipped);
    const float ceiling[3] = {highlights.ceiling(0), highlights.ceiling(1), highlights.ceiling(2)};
    const bool shaded = hasShading(raw);
    const int cols = shaded ? raw.shadingColumns : 1, rows = shaded ? raw.shadingRows : 1;
    struct Tap { int i0, i1; float w; };
    // [odd]: the channel's sample is the second one of its cell in this direction.
    const auto taps = [&](uint32_t count, int points, uint32_t size, int odd) {
        std::vector<Tap> out(count);
        for (uint32_t k = 0; k < count; ++k) {
            const double g = std::clamp((k * S + (S - 2) / 2 + odd + 0.5) / size * points - 0.5, 0.0, points - 1.0);
            const int i0 = static_cast<int>(g);
            out[k] = {i0, std::min(i0 + 1, points - 1), static_cast<float>(g - i0)};
        }
        return out;
    };
    const std::vector<Tap> across[2] = {taps(outW, cols, W, 0), taps(outW, cols, W, 1)}, down[2] = {taps(outH, rows, H, 0), taps(outH, rows, H, 1)};
    parallelRows(outH, threads, [&](uint32_t y0, uint32_t y1) {
        for (uint32_t y = y0; y < y1; ++y) for (uint32_t x = 0; x < outW; ++x) {
            const float* m = means + (size_t{y} * outW + x) * 3;
            Half* o = dst + (size_t{y} * stride + x) * 4;
            float rgb[3];
            for (int c = 0; c < 3; ++c) rgb[c] = std::max(0.f, (m[c] - black[c]) * inv[c]);
            if (clipped[size_t{y} * outW + x]) {
                const uint16_t* const block = raw.pixels.data() + size_t(y) * S * W + size_t(x) * S;
                for (uint32_t dy = 0; dy < S; dy += 2) {
                    const uint16_t *a = block + size_t{dy} * W, *b = a + W;
                    for (uint32_t dx = 0; dx < S; dx += 2) if (a[dx] > start[0] || a[dx + 1] > start[1] || b[dx] > start[2]) {
                        const float green = (a[dx + 1] - black[1]) * inv[1], v[4] = {(a[dx] - black[0]) * inv[0], green, (b[dx] - black[2]) * inv[2], green};
                        float more[4];
                        highlights.mend(x, y, v, more);
                        for (int c = 0; c < 3; ++c) rgb[c] += more[c] / samples;
                    }
                }
            }
            for (int c = 0; c < 3; ++c) {
                float gain = 1.f;
                if (shaded) {
                    const Tap &tx = across[c == 1][x], &ty = down[c == 2][y];
                    const auto at = [&](int xx, int yy) { return raw.shadingGains[(size_t(yy) * cols + xx) * 4 + plane[c]]; };
                    const float a = at(tx.i0, ty.i0) + (at(tx.i1, ty.i0) - at(tx.i0, ty.i0)) * tx.w, b = at(tx.i0, ty.i1) + (at(tx.i1, ty.i1) - at(tx.i0, ty.i1)) * tx.w;
                    gain = a + (b - a) * ty.w;
                }
                o[c] = static_cast<Half>(std::min(rgb[c] * gain, ceiling[c]));
            }
            o[3] = static_cast<Half>(1.f);
        }
    });
}

}  // namespace crs
