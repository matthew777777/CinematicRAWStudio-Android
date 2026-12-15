// SPDX-License-Identifier: GPL-3.0-or-later
// Recorded hot pixels (CRAW SPEC 2.2), fixed in the decoded codes before the
// frame goes to the GPU: each listed sample becomes the median of the
// same-colour samples two away that are not listed themselves. RGB frames
// list pixels, so every sample of a listed 2x2 cell is fixed. Same rule as
// the desktop TUI (src/Develop.cpp), so both show the same picture.
#pragma once
#include <algorithm>
#include <array>
#include <cstdint>
#include <utility>
#include <vector>

namespace crs {

inline void fixHotPixels(std::vector<uint16_t>& pixels, uint32_t width, uint32_t height, bool rgbCells,
                         const std::vector<std::array<uint32_t, 2>>& hot /* sorted by y, then x */) {
    if (hot.empty() || pixels.size() < size_t{width} * height) return;
    const auto byRow = [](const std::array<uint32_t, 2>& a, const std::array<uint32_t, 2>& b) {
        return a[1] != b[1] ? a[1] < b[1] : a[0] < b[0];
    };
    const auto listed = [&](uint32_t x, uint32_t y) {
        const std::array<uint32_t, 2> p = rgbCells ? std::array<uint32_t, 2>{x / 2, y / 2} : std::array<uint32_t, 2>{x, y};
        return std::binary_search(hot.begin(), hot.end(), p, byRow);
    };
    // Every median comes from the original codes (all are computed before any
    // is written), so the result does not depend on the order of the list.
    std::vector<std::pair<size_t, uint16_t>> fixed;
    fixed.reserve(hot.size() * (rgbCells ? 3 : 1));
    const auto fix = [&](uint32_t x, uint32_t y) {
        if (x >= width || y >= height) return;
        uint16_t n[4];
        int k = 0;
        const int64_t at[4][2] = {{int64_t{x} - 2, y}, {int64_t{x} + 2, y}, {x, int64_t{y} - 2}, {x, int64_t{y} + 2}};
        for (const auto& [nx, ny] : at)
            if (nx >= 0 && ny >= 0 && nx < width && ny < height && !listed(uint32_t(nx), uint32_t(ny)))
                n[k++] = pixels[size_t(ny) * width + size_t(nx)];
        if (k == 0) return;
        std::sort(n, n + k);
        fixed.emplace_back(size_t{y} * width + x, k & 1 ? n[k / 2] : static_cast<uint16_t>((uint32_t{n[k / 2 - 1]} + n[k / 2] + 1) / 2));
    };
    for (const auto& p : hot) {
        if (!rgbCells) { fix(p[0], p[1]); continue; }
        for (uint32_t c = 0; c < 3; ++c) fix(2 * p[0] + (c & 1), 2 * p[1] + (c >> 1));
    }
    for (const auto& [at, value] : fixed) pixels[at] = value;
}

}  // namespace crs
