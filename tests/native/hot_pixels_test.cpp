// SPDX-License-Identifier: GPL-3.0-or-later
// Host test for app/src/main/cpp/hot_pixels.h:
//   c++ -std=c++17 -I app/src/main/cpp tests/native/hot_pixels_test.cpp -o /tmp/hot && /tmp/hot
#include "hot_pixels.h"

#include <cstdio>
#include <string>

static int failures = 0;
static void check(bool ok, const std::string& what) {
    std::printf("%-6s %s\n", ok ? "PASS" : "FAIL", what.c_str());
    failures += !ok;
}

int main() {
    const uint32_t W = 8, H = 8;
    std::vector<uint16_t> bayer(W * H);
    for (uint32_t y = 0; y < H; ++y)
        for (uint32_t x = 0; x < W; ++x) bayer[y * W + x] = static_cast<uint16_t>(100 + 10 * ((y & 1) * 2 + (x & 1)) + x / 2 + y / 2);
    const auto clean = bayer;

    auto f = bayer;
    f[3 * W + 4] = 1000;
    crs::fixHotPixels(f, W, H, false, {{4, 3}});
    check(f == clean, "a hot sample becomes the median of its same-colour neighbours (gradient kept)");

    f = bayer;
    f[0] = 1000;
    crs::fixHotPixels(f, W, H, false, {{0, 0}});
    check(f[0] == (clean[2] + clean[2 * W] + 1) / 2, "corner: the two neighbours inside the frame");

    // Two listed neighbours (the list is sorted by row, then column, as the
    // decoder gives it): neither is used for the other.
    f = bayer;
    f[2 * W + 2] = 1000;
    f[2 * W + 4] = 900;
    crs::fixHotPixels(f, W, H, false, {{2, 2}, {4, 2}});
    // (2,2): median of (0,2) 101, (2,0) 101, (2,4) 103; (4,2): of (6,2) 104, (4,0) 102, (4,4) 104.
    check(f[2 * W + 2] == 101 && f[2 * W + 4] == 104, "adjacent hot samples ignore each other");

    f = bayer;
    crs::fixHotPixels(f, W, H, false, {});
    crs::fixHotPixels(f, W, H, false, {{20, 1}});
    check(f == clean, "an empty list, or a pixel outside the frame, changes nothing");

    // RGB frames (2x2 cell per pixel: R G / B unused): a listed pixel fixes its three samples.
    std::vector<uint16_t> rgb = bayer;
    rgb[2 * W + 2] = rgb[2 * W + 3] = rgb[3 * W + 2] = 4000;
    crs::fixHotPixels(rgb, W, H, true, {{1, 1}});
    check(rgb[2 * W + 2] == clean[2 * W + 2] && rgb[2 * W + 3] == clean[2 * W + 3] && rgb[3 * W + 2] == clean[3 * W + 2] &&
              rgb[3 * W + 3] == clean[3 * W + 3],
          "RGB: every sample of a listed pixel is fixed, the unused one untouched");
    return failures ? 1 : 0;
}
