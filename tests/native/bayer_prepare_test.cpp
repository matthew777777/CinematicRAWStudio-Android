// SPDX-License-Identifier: GPL-3.0-or-later
// Blown highlights come out white, nothing else moves. Run: tests/native/bayer_prepare_test.sh
#include "bayer_prepare.h"
#include <cassert>
#include <cstdio>
#include <fstream>
#include <iterator>

using Frame = craw::tools::RawFrame;
static int failures = 0;
static void check(bool ok, const std::string& what) { std::printf("%s %s\n", ok ? "ok  " : "FAIL", what.c_str()); failures += !ok; }

// A grey wall with a round lamp: brightness 0.2 outside, [peak] in the middle (1 = green clips).
static Frame scene(int cfa, double white, float peak, bool shading) {
    Frame f;
    f.width = 960, f.height = 640, f.cfa = cfa, f.black = {64, 65, 63, 64}, f.white = white, f.neutral = {.48, 1, .63};
    f.pixels.resize(size_t{f.width} * f.height);
    const int* colour = crs::bayerColours(cfa);
    for (uint32_t y = 0; y < f.height; ++y) for (uint32_t x = 0; x < f.width; ++x) {
        const int p = (y & 1) * 2 + (x & 1);
        const float u = (x - 480.f) / 200, v = (y - 320.f) / 200, level = .2f + (peak - .2f) * std::exp(-(u * u + v * v));
        f.pixels[size_t{y} * f.width + x] = uint16_t(std::clamp(f.black[p] + level * f.neutral[colour[p]] * (white - f.black[p]) + .5, 0., white));
    }
    if (shading) f.shadingColumns = f.shadingRows = 3, f.shadingGains.assign(36, 2.f);
    return f;
}
// Over cells brighter than half the clip level: the worst difference between their white-balanced colours, the worst pink (green below
// both others), and the brightest value.
struct Seen { float tint, pink, top; };
static Seen look(const Frame& f, const std::vector<uint16_t>& out, uint32_t w, uint32_t h) {
    const int* colour = crs::bayerColours(f.cfa);
    Seen seen{};
    for (uint32_t y = 0; y < h; y += 2) for (uint32_t x = 0; x < w; x += 2) {
        float lo = 1e9f, hi = 0, rgb[3] = {};
        for (int p = 0; p < 4; ++p) {
            const float v = float((out[size_t(y + p / 2) * w + x + p % 2] - f.black[p]) / (crs::preparedWhite(f) - f.black[p]) / f.neutral[colour[p]]);
            lo = std::min(lo, v), hi = std::max(hi, v), rgb[colour[p]] += colour[p] == 1 ? v / 2 : v;
        }
        if (hi <= .5f) continue;
        seen.tint = std::max(seen.tint, hi / lo - 1), seen.pink = std::max(seen.pink, std::min(rgb[0], rgb[2]) / rgb[1] - 1), seen.top = std::max(seen.top, hi);
    }
    return seen;
}

int main(int, char** argv) {
    std::ifstream file(argv[1], std::ios::binary);
    const std::vector<char> bytes((std::istreambuf_iterator<char>(file)), {});
    const auto net = rawlens::highlight::load(reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size());
    check(net != nullptr, "network loads");
    check(!rawlens::highlight::load(reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size() - 2), "a cut-off network is refused");
    for (const auto* n : {static_cast<const rawlens::highlight::Net*>(nullptr), net.get()})
        for (int cfa = 0; cfa < 4; ++cfa)
            for (const double white : {1023., 16383., 65535.})
                for (const float peak : {.9f, 1.6f, 12.f})
                    for (const unsigned span : {0u, 4u}) {
                        const bool shading = cfa & 1;
                        const Frame f = scene(cfa, white, peak, shading);
                        const uint32_t w = span ? f.width / span * 2 : f.width, h = span ? f.height / span * 2 : f.height;
                        std::vector<uint16_t> out(size_t{w} * h);
                        if (span) crs::prepareBinned(f, n, out.data(), 4, span); else crs::prepareFull(f, n, out.data(), 4);
                        const Seen s = look(f, out, w, h);
                        char name[160];
                        std::snprintf(name, sizeof name, "%s cfa %d white %.0f peak %.1f span %u: tint %.3f, pink %.3f, brightest %.2f", n ? "network" : "plain", cfa, white, peak, span, s.tint, s.pink, s.top);
                        // The network may keep a trace of colour where nothing survived, and a binned cell spans some of the lamp's slope.
                        check(s.tint < (n ? .2f : .06f) && s.pink < .03f && s.top > .85f * std::min(peak, 1.f), name);
                    }
    // Without clipping and shading a frame passes through untouched, and binning is the plain mean.
    const Frame calm = scene(2, 1023, .9f, false);
    std::vector<uint16_t> out(calm.pixels.size());
    crs::prepareFull(calm, net.get(), out.data(), 4);
    check(out == calm.pixels, "a frame without clipping is bit-identical");
    // Playback reuses an answer for the next frames only.
    const Frame lamp = scene(2, 1023, 3, false);
    crs::GuideCache cache;
    std::vector<uint16_t> first(size_t{480} * 320), again(first.size());
    crs::prepareBinned(lamp, net.get(), first.data(), 4, 4, &cache, 10);
    check(cache.find(10, 4) && cache.find(13, 4) && !cache.find(14, 4) && !cache.find(9, 4) && !cache.find(10, 6), "answer kept for four frames of one size");
    crs::prepareBinned(lamp, net.get(), again.data(), 4, 4, &cache, 11);
    check(first == again, "a reused answer gives the same picture");
    // A playback pixel over leaves in front of a blown sky: its mean is far below the clip level, its sky part is still clipped.
    for (const auto* n : {static_cast<const rawlens::highlight::Net*>(nullptr), net.get()}) {
        Frame f = scene(0, 1023, .2f, false);
        for (uint32_t y = 0; y < f.height; ++y) for (uint32_t x = 0; x < f.width; ++x) {
            const int p = (y & 1) * 2 + (x & 1), c = crs::bayerColours(0)[p];
            const double level = (x / 2) % 6 < 3 ? 1.5 : .1;
            f.pixels[size_t{y} * f.width + x] = uint16_t(std::min(f.black[p] + level * f.neutral[c] * (f.white - f.black[p]) + .5, f.white));
        }
        std::vector<uint16_t> mixed(size_t{160} * 106);
        crs::prepareBinned(f, n, mixed.data(), 4, 12);
        const Seen s = look(f, mixed, 160, 106);
        char name[120];
        std::snprintf(name, sizeof name, "%s partly clipped bins: tint %.3f, pink %.3f, level %.2f (true .80)", n ? "network" : "plain", s.tint, s.pink, s.top);
        check(s.tint < (n ? .2f : .06f) && s.pink < .03f && s.top > .7f && s.top < 1.f, name);
    }
    // Recorded RGB takes: the same scenes as cells of R, G / B, unused, at full size and binned, also to sizes that leave a rest.
    for (const auto* n : {static_cast<const rawlens::highlight::Net*>(nullptr), net.get()})
        for (const float peak : {.9f, 1.6f, 12.f})
            for (const unsigned bin : {1u, 3u, 7u}) {
                Frame f = scene(0, 16383, peak, bin == 3);
                for (uint32_t y = 0; y < f.height; y += 2) for (uint32_t x = 0; x < f.width; x += 2) {
                    uint16_t *a = &f.pixels[size_t{y} * f.width + x], *b = a + f.width;
                    b[0] = b[1], b[1] = 0;                                            // Bayer R G / G B -> R G / B -
                }
                f.black = {64, 65, 64, 0}, f.cfa = 4;
                const uint32_t w = f.width / 2 / bin, h = f.height / 2 / bin, stride = w + 5;
                std::vector<float> rgba(size_t{stride} * h * 4, -1.f);
                crs::prepareRgb(f, n, rgba.data(), stride, w, h, bin, 4);
                float tint = 0, pink = 0, top = 0; bool rest = true;
                for (uint32_t y = 0; y < h; ++y) for (uint32_t x = 0; x < stride; ++x) {
                    const float* o = &rgba[(size_t{y} * stride + x) * 4];
                    if (x >= w) { rest &= o[0] == -1.f; continue; }
                    const float r = o[0] / float(f.neutral[0]), g = o[1], b = o[2] / float(f.neutral[2]), hi = std::max({r, g, b});
                    if (hi <= .5f) continue;
                    tint = std::max(tint, hi / std::min({r, g, b}) - 1), pink = std::max(pink, std::min(r, b) / g - 1), top = std::max(top, hi);
                }
                char name[160];
                std::snprintf(name, sizeof name, "%s RGB peak %.1f bin %u: tint %.3f, pink %.3f, brightest %.2f", n ? "network" : "plain", peak, bin, tint, pink, top);
                check(tint < (n ? .2f : .06f) && pink < .03f && top > .85f * std::min(peak, 1.f) && rest, name);
            }
    std::printf("%d failures\n", failures);
    return failures != 0;
}
