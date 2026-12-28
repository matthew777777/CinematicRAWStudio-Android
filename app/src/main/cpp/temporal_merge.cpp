// SPDX-License-Identifier: GPL-3.0-or-later
#include "temporal_merge.h"

#include "bayer_prepare.h"
#include "craw/Decoder.h"
#include "hdrplus/hdrplus_host.h"
#include "hdrplus/hdrplus_parallel.h"
#include "hdrplus/hdrplus_platform.h"
#include "hot_pixels.h"

#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace crs {
namespace {

using craw::tools::RawFrame;

double middle(std::vector<double>& v) {
    const auto mid = v.begin() + v.size() / 2;
    std::nth_element(v.begin(), mid, v.end());
    if (v.size() % 2) return *mid;
    return (*mid + *std::max_element(v.begin(), mid)) / 2;
}

struct Sample { double level, difference; };

/** Up to 64 x 64 places of a frame, one sample per colour site at each. */
void collect(const RawFrame& f, std::vector<Sample>& out) {
    constexpr size_t kGrid = 64;
    const size_t W = f.width, H = f.height, nx = std::min(kGrid, W / 4), ny = std::min(kGrid, H / 4), first = out.size();
    std::vector<uint8_t> touchesBlack;
    size_t below = 0, total = nx * ny * 4;
    for (size_t gy = 0; gy < ny; ++gy) for (size_t gx = 0; gx < nx; ++gx) for (size_t p = 0; p < 4; ++p) {
        const size_t x = gx * (W / 4) / nx * 4 + p % 2, y = gy * (H / 4) / ny * 4 + p / 2;
        const uint16_t* s = f.pixels.data() + y * W + x;
        const double a = s[0], b = s[2], c = s[2 * W], d = s[2 * W + 2], black = f.black[p];
        if (a < black) ++below;
        const double low = std::min({a, b, c, d});
        if (low <= 0 || std::max({a, b, c, d}) >= f.white) continue;     // clipped samples hide their noise
        touchesBlack.push_back(low <= black);
        out.push_back({(a + b + c + d) / 4 - black, (a - b - c + d) / 2});
    }
    if (below * 100 >= total) return;
    // Cut off at black by the camera: what is left at the cut looks less noisy than it is.
    size_t kept = first;
    for (size_t i = first; i < out.size(); ++i) if (!touchesBlack[i - first]) out[kept++] = out[i];
    out.resize(kept);
}

}  // namespace

NoiseFit measureNoise(const std::vector<const RawFrame*>& frames) {
    std::vector<Sample> samples;
    for (const RawFrame* f : frames) if (f->width >= 4 && f->height >= 4) collect(*f, samples);
    const size_t bins = size_t(std::cbrt(double(samples.size())));
    if (bins < 3) return {};
    std::sort(samples.begin(), samples.end(), [](const Sample& a, const Sample& b) { return a.level < b.level; });
    double sxx = 0, sx1 = 0, s11 = 0, sx = 0, s1 = 0;
    size_t measured = 0;
    std::vector<double> group;
    for (size_t bin = 0; bin < bins; ++bin) {
        const size_t from = bin * samples.size() / bins, to = (bin + 1) * samples.size() / bins;
        group.clear();
        for (size_t i = from; i < to; ++i) group.push_back(samples[i].difference);
        const double centre = middle(group);
        for (double& v : group) v = std::abs(v - centre);
        const double sigma = middle(group) / 0.6744897501960817, variance = sigma * sigma;
        if (!(variance > 0)) continue;                                   // lost in whole codes
        ++measured;
        const double level = std::max(0.0, (samples[(from + to - 1) / 2].level + samples[(from + to) / 2].level) / 2);
        const double u = level / variance, v = 1 / variance;             // every group counts the same, relative to its noise
        sxx += u * u, sx1 += u * v, s11 += v * v, sx += u, s1 += v;
    }
    if (measured < 3 || 2 * measured < bins) return {};
    const double det = sxx * s11 - sx1 * sx1;
    double a = det > 0 ? (sx * s11 - s1 * sx1) / det : -1, b = det > 0 ? (s1 * sxx - sx * sx1) / det : -1;
    if (!(a >= 0) || !(b >= 0)) {
        if (!(b >= 0) && sxx > 0 && sx > 0) a = sx / sxx, b = 0;
        else if (s11 > 0 && s1 > 0) a = 0, b = s1 / s11;
        else return {};
    }
    return {a, std::max(b, 1.0 / 12), true};                             // whole codes alone are this noisy
}

TemporalMerge::TemporalMerge(void* assets, const std::string& pipelineCache, bool highQuality) : hq(highQuality) {
    char message[512] = {};
    gpu = hdrplus_create(message, sizeof message);
    if (!gpu) throw std::runtime_error(message);
    if (!pipelineCache.empty()) hdrplus_set_pipeline_cache_path(gpu, pipelineCache.c_str());
    if (hdrplus_load_shaders(gpu, assets, message, sizeof message) != hdrplus_shader_count()) {
        hdrplus_destroy(gpu);
        throw std::runtime_error(message[0] ? message : "hdrplus: shaders missing");
    }
}

TemporalMerge::~TemporalMerge() { hdrplus_destroy(gpu); }

size_t TemporalMerge::windowFor(size_t pixels, size_t frames) { return std::min<size_t>(frames, pixels > 17'000'000 ? 4 : 8); }

std::shared_ptr<const RawFrame> TemporalMerge::decoded(const craw::tools::Clip& clip, size_t index, unsigned threads) {
    if (const auto it = window.find(index); it != window.end()) return it->second;
    auto raw = std::make_shared<RawFrame>(clip.frameMeta(index));
    const auto rec = clip.reader().frame(index);
    craw::decodeFrame(rec.payload, rec.payloadSize, raw->pixels, threads);
    if (raw->pixels.size() < size_t{raw->width} * raw->height) throw std::runtime_error("frame is incomplete");
    fixHotPixels(raw->pixels, raw->width, raw->height, false, raw->hotPixels);
    window[index] = raw;
    return raw;
}

RawFrame TemporalMerge::frame(const craw::tools::Clip& clip, size_t index, unsigned threads) {
    std::lock_guard<std::mutex> l(lock);
    if (source != &clip) window.clear(), source = &clip;
    const auto meta = clip.frameMeta(index);
    const size_t count = clip.frameCount(), n = windowFor(size_t{meta.width} * meta.height, count);
    // As many frames after as before, one more after; at the ends of the take the window stays inside it.
    const size_t first = std::min(index - std::min(index, (n - 1) / 2), count - n);
    std::erase_if(window, [&](const auto& kept) { return kept.first < first || kept.first >= first + n; });

    std::vector<std::shared_ptr<const RawFrame>> frames;
    int at = 0;
    const auto reference = decoded(clip, index, threads);
    for (size_t i = first; i < first + n; ++i) {
        const auto f = i == index ? reference : decoded(clip, i, threads);
        if (i == index) at = int(frames.size());
        else if (f->width != reference->width || f->height != reference->height || f->cfa != reference->cfa) continue;
        frames.push_back(f);
    }
    const RawFrame& ref = *reference;
    if (frames.size() < 2) return ref;

    // Another ISO has other noise; the merge asks for that of the frame it keeps.
    std::vector<const RawFrame*> alike;
    for (const auto& f : frames) if (f->iso == ref.iso) alike.push_back(f.get());
    const NoiseFit noise = measureNoise(alike);
    if (!noise.valid) { HP_LOGI("frame %zu: no noise to measure, kept as it is", index); return ref; }

    std::vector<const uint16_t*> pixels;
    std::vector<float> black, white, light, neutral;
    bool lit = true, coloured = true;
    for (const auto& f : frames) {
        pixels.push_back(f->pixels.data());
        for (double b : f->black) black.push_back(float(b));
        white.push_back(float(f->white));
        light.push_back(float(f->iso * f->exposureSeconds));
        lit &= std::isfinite(light.back()) && light.back() > 0;
        for (double c : f->neutral) neutral.push_back(float(c)), coloured &= std::isfinite(c) && c > 0;
    }

    // The mean of several frames is finer than a code: 10-bit codes become 14-bit ones.
    RawFrame out = clip.frameMeta(index);
    float scale = 1;
    while (ref.white * scale * 2 <= 16383) scale *= 2;
    for (double& b : out.black) b *= scale;
    out.white *= scale;
    out.pixels.resize(size_t{ref.width} * ref.height);

    struct Sink { const RawFrame* ref; RawFrame* out; std::array<uint16_t, 4> start; float black[4], range[4], scale; } sink;
    sink.ref = &ref, sink.out = &out, sink.start = Highlights::startCodes(ref.black, ref.white), sink.scale = scale;
    for (int p = 0; p < 4; ++p) sink.black[p] = float(out.black[p]), sink.range[p] = float(out.white - out.black[p]);

    HdrPlusParams params;
    hdrplus_default_params(&params);
    params.high_quality = hq;
    params.noise_slope = float(noise.slope), params.noise_offset = float(noise.offset);
    params.iso_time = lit ? light.data() : nullptr;
    params.color_factors = coloured ? neutral.data() : nullptr;
    params.write_output_user = &sink;
    params.write_output = [](void* user, const float* src, size_t begin, size_t size) {
        const Sink& s = *static_cast<const Sink*>(user);
        const size_t W = s.ref->width;
        hdrplus_parallel(int(size / W), [&](int a, int b, int) {
            for (size_t y = begin / W + size_t(a), last = begin / W + size_t(b); y < last; ++y) {
                const float* in = src + (y * W - begin);
                const uint16_t* own = s.ref->pixels.data() + y * W;
                uint16_t* d = s.out->pixels.data() + y * W;
                for (size_t x = 0; x < W; ++x) {
                    const size_t p = (y & 1) * 2 + (x & 1);
                    // Highlight recovery goes by which samples clipped: those stay as recorded, and no other becomes one.
                    if (own[x] > s.start[p]) d[x] = uint16_t(std::min(own[x] * s.scale, 65535.f));
                    else d[x] = uint16_t(std::clamp(in[x] * s.range[p] + s.black[p] + .5f, 0.f, s.start[p] * s.scale));
                }
            }
        });
        return 0;
    };
    char message[512] = {};
    if (hdrplus_merge(gpu, pixels.data(), black.data(), white.data(), int(frames.size()), int(ref.width), int(ref.height), at, &params, nullptr,
                      message, sizeof message) != 0)
        throw std::runtime_error(message);
    static int logged = 0;
    if (logged++ % 30 == 0) HP_LOGI("frame %zu of %zu: %zu merged, noise %.4f x + %.3f, gpu %.0f ms", index, count, frames.size(), noise.slope, noise.offset, hdrplus_last_gpu_ms(gpu));
    return out;
}

}  // namespace crs
