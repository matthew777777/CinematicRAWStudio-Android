// SPDX-License-Identifier: GPL-3.0-or-later
// Temporal noise reduction for export: every frame is merged with its neighbours in the take by RawLens's HDR+ (hdrplus/), on the
// untouched sensor codes, before highlight recovery and lens shading.
#pragma once
#include "common/Clip.h"

#include <cstdint>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

struct HdrPlusContext;

namespace crs {

/** Variance of a raw code: slope * (code - black) + offset. */
struct NoiseFit { double slope = 0, offset = 0; bool valid = false; };

/**
 * Noise of [frames], measured from the pictures themselves: the profile a phone writes into its takes can be off by several times in
 * either direction, and the merge depends on it. RawLens's estimate (RawSceneNoise.kt): diagonal differences of same-colour samples,
 * grouped by brightness; the median of each group ignores texture. Invalid when the pictures cannot tell, for example all black.
 */
NoiseFit measureNoise(const std::vector<const craw::tools::RawFrame*>& frames);

class TemporalMerge {
public:
    /** [assets]: AAssetManager on Android, the assets folder (const char*) elsewhere. Throws std::runtime_error without a usable GPU. */
    TemporalMerge(void* assets, const std::string& pipelineCache, bool highQuality);
    ~TemporalMerge();
    TemporalMerge(const TemporalMerge&) = delete;
    TemporalMerge& operator=(const TemporalMerge&) = delete;

    /** Frame [index] of [clip] with less noise; black and white levels are scaled up to keep the finer steps. Throws std::runtime_error. */
    craw::tools::RawFrame frame(const craw::tools::Clip& clip, size_t index, unsigned threads);

    /** Frames merged into one; fewer for very large sensors, to stay within a phone's memory. */
    static size_t windowFor(size_t pixels, size_t frames);
private:
    std::shared_ptr<const craw::tools::RawFrame> decoded(const craw::tools::Clip& clip, size_t index, unsigned threads);
    std::mutex lock;                                                     // one merge at a time per GPU context
    HdrPlusContext* gpu = nullptr;
    const bool hq;
    const craw::tools::Clip* source = nullptr;
    std::map<size_t, std::shared_ptr<const craw::tools::RawFrame>> window;
};

}  // namespace crs
