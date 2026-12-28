// SPDX-License-Identifier: GPL-3.0-or-later
// Temporal noise reduction before the demosaic. Run: tests/native/temporal_merge_test.sh [take.craw [frame ...]]
#include "temporal_merge.h"
#include "bayer_prepare.h"
#include "hot_pixels.h"
#include "craw/Decoder.h"
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>

using Frame = craw::tools::RawFrame;
static int failures = 0;
static void check(bool ok, const std::string& what) { std::printf("%s %s\n", ok ? "ok  " : "FAIL", what.c_str()); failures += !ok; }

// A picture with a brightness ramp and some edges, with known noise.
static Frame scene(double slope, double offset, double black, double white, unsigned seed, bool cutAtBlack) {
    std::mt19937 random(seed);
    std::normal_distribution<double> normal;
    Frame f;
    f.width = 1920, f.height = 1080, f.black = {black, black, black, black}, f.white = white;
    f.pixels.resize(size_t{f.width} * f.height);
    for (uint32_t y = 0; y < f.height; ++y) for (uint32_t x = 0; x < f.width; ++x) {
        double level = (white - black) * .6 * std::pow(double(x) / f.width, 3);
        if ((x / 97 + y / 61) % 5 == 0) level *= .5;
        const double v = black + level + std::sqrt(slope * level + offset) * normal(random);
        f.pixels[size_t{y} * f.width + x] = uint16_t(std::clamp(std::floor(v + .5), cutAtBlack ? black : 0., white));
    }
    return f;
}
static void noiseIsMeasured() {
    struct Case { const char* name; double slope, offset, black, white; bool cut; };
    for (const Case& c : {Case{"night, 10 bit", 2.1, 15.5, 64, 1023, false}, Case{"day, 10 bit", .1, 1.0, 64, 1023, false}, Case{"14 bit", 1.5, 60, 1024, 16383, false},
                          Case{"cut off at black", 2.1, 15.5, 64, 1023, true}}) {
        std::vector<Frame> frames;
        for (unsigned i = 0; i < 8; ++i) frames.push_back(scene(c.slope, c.offset, c.black, c.white, i, c.cut));
        std::vector<const Frame*> p;
        for (const Frame& f : frames) p.push_back(&f);
        const crs::NoiseFit n = crs::measureNoise(p);
        const auto sigma = [&](double a, double b, double x) { return std::sqrt(a * x + b); };
        const double bright = sigma(n.slope, n.offset, .3 * c.white) / sigma(c.slope, c.offset + 1. / 12, .3 * c.white), dark = sigma(n.slope, n.offset, 0) / sigma(c.slope, c.offset + 1. / 12, 0);
        char text[200];
        std::snprintf(text, sizeof text, "%s: measured / real noise %.2f dark, %.2f bright", c.name, dark, bright);
        check(n.valid && std::abs(bright - 1) < .15 && (c.cut || std::abs(dark - 1) < .25), text);
    }
    Frame black = scene(0, 0, 64, 1023, 1, false);
    std::fill(black.pixels.begin(), black.pixels.end(), 64);
    check(!crs::measureNoise({&black}).valid, "an all-black picture has no noise to measure");
}

// Noise in the quietest blocks and the mean level, both as a share of the code range.
struct Seen { double noise, mean; };
static Seen look(const Frame& f, const std::vector<char>& quiet) {
    std::vector<double> noise; double mean = 0;
    const size_t W = f.width, H = f.height;
    size_t k = 0;
    for (size_t y = 0; y + 34 < H; y += 32) for (size_t x = 0; x + 34 < W; x += 32, ++k) {
        if (!quiet.empty() && !quiet[k]) continue;
        double s = 0;
        for (size_t b = 0; b < 32; b += 2) for (size_t a = 0; a < 32; a += 2) {
            const uint16_t* p = f.pixels.data() + (y + b) * W + x + a;
            const double d = (double(p[0]) - p[2] - p[2 * W] + p[2 * W + 2]) / 2;
            s += d * d;
        }
        noise.push_back(std::sqrt(s / 256));
    }
    for (size_t i = 0; i < f.pixels.size(); ++i) mean += f.pixels[i];
    std::sort(noise.begin(), noise.end());
    const double range = f.white - f.black[0];
    return {noise[quiet.empty() ? noise.size() / 5 : noise.size() / 2] / range, (mean / double(f.pixels.size()) - f.black[0]) / range};
}
static void take(const char* assets, const char* path, const std::vector<size_t>& indices) {
    craw::tools::Clip clip{std::string(path)};
    std::printf("%s: %zu frames\n", path, clip.frameCount());
    for (const bool hq : {false, true}) {
        crs::TemporalMerge merge(const_cast<char*>(assets), "", hq);
        for (const size_t i : indices) {
            Frame before = clip.frameRaw(i, 4);
            crs::fixHotPixels(before.pixels, before.width, before.height, false, before.hotPixels);
            const auto t = std::chrono::steady_clock::now();
            const Frame after = merge.frame(clip, i, 4);
            const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count();
            std::vector<double> all; std::vector<char> quiet;
            {   // the fifth of the blocks with the least structure, chosen on the recorded frame
                const size_t W = before.width;
                for (size_t y = 0; y + 34 < before.height; y += 32) for (size_t x = 0; x + 34 < W; x += 32) {
                    double s = 0;
                    for (size_t b = 0; b < 32; b += 2) for (size_t a = 0; a < 32; a += 2) {
                        const uint16_t* p = before.pixels.data() + (y + b) * W + x + a;
                        const double d = (double(p[0]) - p[2] - p[2 * W] + p[2 * W + 2]) / 2; s += d * d;
                    }
                    all.push_back(s);
                }
                std::vector<double> sorted = all; std::sort(sorted.begin(), sorted.end());
                for (double s : all) quiet.push_back(s <= sorted[sorted.size() / 5]);
            }
            const Seen a = look(before, quiet), b = look(after, quiet);
            size_t clippedBefore = 0, clippedAfter = 0, moved = 0;
            const auto s0 = crs::Highlights::startCodes(before.black, before.white), s1 = crs::Highlights::startCodes(after.black, after.white);
            for (size_t k = 0; k < before.pixels.size(); ++k) {
                const size_t p = (k / before.width & 1) * 2 + (k % before.width & 1);
                const bool was = before.pixels[k] > s0[p], is = after.pixels[k] > s1[p];
                clippedBefore += was, clippedAfter += is, moved += was != is;
            }
            char text[256];
            std::snprintf(text, sizeof text, "%s frame %zu: noise x%.2f, brightness %+.3f%%, clipped %zu -> %zu (%zu differ), %.0f ms",
                          hq ? "high" : "fast", i, b.noise / a.noise, 100 * (b.mean / a.mean - 1), clippedBefore, clippedAfter, moved, ms);
            check(b.noise < .75 * a.noise && std::abs(b.mean / a.mean - 1) < .01 && moved == 0, text);
        }
    }
}

int main(int argc, char** argv) {
    noiseIsMeasured();
    std::vector<size_t> indices;
    for (int i = 3; i < argc; ++i) indices.push_back(size_t(std::atoi(argv[i])));
    if (argc > 2) try { take(argv[1], argv[2], indices.empty() ? std::vector<size_t>{0} : indices); } catch (const std::exception& e) { check(false, e.what()); }
    std::printf(failures ? "%d failed\n" : "all passed\n", failures);
    return failures != 0;
}
