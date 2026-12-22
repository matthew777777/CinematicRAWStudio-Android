// SPDX-License-Identifier: AGPL-3.0-or-later
// Host test for app/src/main/cpp/video_yuv.h:
//   c++ -O2 -std=c++20 -I app/src/main/cpp tests/native/video_yuv_test.cpp -o /tmp/yuv && /tmp/yuv
#include "video_yuv.h"

#include <chrono>
#include <cstdio>
#include <string>

static int failures = 0;
static void check(bool ok, const std::string& what) {
    std::printf("%-6s %s\n", ok ? "PASS" : "FAIL", what.c_str());
    failures += !ok;
}
static bool near(float a, float b, float tolerance) { return std::fabs(a - b) <= tolerance; }
static float srgb(float x) { return x <= 0.0031308f ? 12.92f * x : 1.055f * std::pow(x, 1 / 2.4f) - 0.055f; }

struct Picture {  // P010-like or 8-bit semi-planar storage with padded rows
    int w, h, bits, row;
    std::vector<uint8_t> y, c;
    Picture(int w, int h, int bits) : w(w), h(h), bits(bits), row((w + 14) * (bits > 8 ? 2 : 1)), y(size_t(row) * h), c(size_t(row) * ((h + 1) / 2)) {}
    void put(std::vector<uint8_t>& plane, int at, int code) {
        if (bits == 8) plane[at] = uint8_t(code);
        else { const uint16_t word = uint16_t(code << 6); std::memcpy(&plane[at], &word, 2); }
    }
    int bytes() const { return bits > 8 ? 2 : 1; }
    void luma(int x, int yy, int code) { put(y, yy * row + x * bytes(), code); }
    void chroma(int x, int yy, int cb, int cr) { put(c, yy * row + x * 2 * bytes(), cb); put(c, yy * row + (x * 2 + 1) * bytes(), cr); }
    void fill(int code, int cb, int cr) {
        for (int j = 0; j < h; ++j) for (int i = 0; i < w; ++i) luma(i, j, code);
        for (int j = 0; j < (h + 1) / 2; ++j) for (int i = 0; i < (w + 1) / 2; ++i) chroma(i, j, cb, cr);
    }
    crs::YuvFrame frame(int cropX = 0, int cropY = 0, int cw = 0, int ch = 0) const {
        return {{y.data(), row, bytes()}, {c.data(), row, 2 * bytes()}, {c.data() + bytes(), row, 2 * bytes()}, cropX, cropY, cw ? cw : w, ch ? ch : h, bits, bits > 8 ? 16 - bits : 0};
    }
};

int main() {
    std::vector<float> identity(6145);
    for (int i = 0; i < 6145; ++i) identity[i] = -0.25f + 1.5f * i / 6144;
    const auto conversion = [&](int rotation = 0, bool full = false) {
        return crs::YuvConversion{full, 0.2126f, 0.0722f, identity.data(), 6145, -0.25f, 1.25f, {1, 0, 0, 0, 1, 0, 0, 0, 1}, 0, rotation};
    };
    const auto run = [&](const crs::YuvFrame& f, const crs::YuvConversion& c, int w, int h, unsigned threads = 3) {
        std::vector<uint16_t> out(size_t(w) * h * 4, 0xffff);
        crs::convertYuv(f, c, out.data(), w, h, threads);
        std::vector<float> values(out.size());
        for (size_t i = 0; i < out.size(); ++i) values[i] = crs::halfToFloat(out[i]);
        return values;
    };

    bool halves = true;
    for (uint32_t h = 0; h < 0x7c00; ++h) halves &= crs::floatToHalf(crs::halfToFloat(uint16_t(h))) == h && crs::floatToHalf(-crs::halfToFloat(uint16_t(h))) == (h | 0x8000);
    check(halves, "half floats round-trip");
    const crs::SrgbHalf encode; float worst = 0;
    for (float x = 1e-5f; x < 100; x *= 1.0007f) worst = std::max(worst, std::fabs(crs::halfToFloat(encode(x)) / srgb(x) - 1));
    check(worst < 0.0012f && near(crs::halfToFloat(encode(-0.5f)), -srgb(0.5f), 0.001f), "extended sRGB by table, relative error " + std::to_string(worst));

    for (int bits : {8, 10}) {
        const int step = 1 << (bits - 8);
        Picture p(16, 8, bits);
        p.fill(235 * step, 128 * step, 128 * step);
        auto v = run(p.frame(), conversion(), 16, 8);
        check(near(v[0], 1, 0.002f) && near(v[1], 1, 0.002f) && near(v[2], 1, 0.002f) && v[3] == 1, std::to_string(bits) + "-bit limited white is 1");
        p.fill(16 * step, 128 * step, 128 * step);
        v = run(p.frame(), conversion(), 16, 8);
        check(near(v[0], 0, 0.001f), std::to_string(bits) + "-bit limited black is 0");
        // Rec.709 pure red at signal level 0.5: Y = .2126 * .5, Cb = -Y / 1.8556, Cr = (.5 - Y) / 1.5748.
        const float y = 0.1063f, cb = -y / 1.8556f, cr = (0.5f - y) / 1.5748f;
        p.fill(int(std::lround((16 + 219 * y) * step)), int(std::lround((128 + 224 * cb) * step)), int(std::lround((128 + 224 * cr) * step)));
        v = run(p.frame(), conversion(), 16, 8);
        check(near(v[0], srgb(0.5f), 0.006f) && std::fabs(v[1]) < 0.06f && std::fabs(v[2]) < 0.06f, std::to_string(bits) + "-bit red decodes with Rec.709 weights");
        p.fill((256 * step) - 1, 128 * step, 128 * step);
        v = run(p.frame(), conversion(0, true), 16, 8);
        check(near(v[1], 1, 0.002f), std::to_string(bits) + "-bit full-range white is 1");
    }

    // Each pixel its own code: orientation, crop and box averaging.
    Picture p(8, 4, 10);
    p.fill(0, 512, 512);
    const auto code = [](int x, int y) { return 100 + 20 * x + 200 * y; };
    for (int y = 0; y < 4; ++y) for (int x = 0; x < 8; ++x) p.luma(x, y, code(x, y));
    const auto value = [&](float c) { return srgb(c / 1023); };
    auto v = run(p.frame(), conversion(0, true), 8, 4);
    bool exact = true;
    for (int y = 0; y < 4; ++y) for (int x = 0; x < 8; ++x) exact &= near(v[(y * 8 + x) * 4], value(code(x, y)), 0.002f);
    check(exact, "full size reads every sample exactly");
    v = run(p.frame(), conversion(90, true), 4, 8);
    check(near(v[0], value(code(0, 3)), 0.002f) && near(v[3 * 4], value(code(0, 0)), 0.002f), "90 degrees: the left column becomes the top row");
    v = run(p.frame(), conversion(180, true), 8, 4);
    check(near(v[0], value(code(7, 3)), 0.002f), "180 degrees");
    v = run(p.frame(), conversion(270, true), 4, 8);
    check(near(v[0], value(code(7, 0)), 0.002f) && near(v[3 * 4], value(code(7, 3)), 0.002f), "270 degrees: the right column becomes the top row");
    v = run(p.frame(2, 2, 4, 2), conversion(0, true), 4, 2);
    check(near(v[0], value(code(2, 2)), 0.002f) && near(v[7 * 4], value(code(5, 3)), 0.002f), "crop");
    v = run(p.frame(), conversion(0, true), 4, 2);
    check(near(v[0], value((code(0, 0) + code(1, 0) + code(0, 1) + code(1, 1)) / 4.f), 0.002f), "half size averages 2 x 2 samples");

    auto hlg = conversion(0, true); hlg.hlgPeak = 1000 / 203.f;
    p.fill(1023, 512, 512);
    v = run(p.frame(), hlg, 8, 4);
    check(near(v[0], srgb(1000 / 203.f), 0.01f), "HLG peak is 1000 cd/m2 over 203");

    Picture big(3840, 2160, 10);
    big.fill(500, 480, 540);
    std::vector<uint16_t> out(size_t(3840) * 2160 * 4);
    const auto t = std::chrono::steady_clock::now();
    for (int i = 0; i < 5; ++i) crs::convertYuv(big.frame(), conversion(), out.data(), 3840, 2160, 4);
    std::printf("       UHD, 4 threads: %.1f ms\n", std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count() / 5);
    return failures ? 1 : 0;
}
