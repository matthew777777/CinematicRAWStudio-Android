// SPDX-License-Identifier: GPL-3.0-or-later
// CineForm (GoPro CFHD) video: Android has no decoder for it. Reads what RawLens records and other current encoders write:
// progressive frames that stand alone, 4:2:2 10-bit or RGB 12-bit, in QuickTime files. Counterpart of RawLens tools/video/cfhd-vk;
// the code tables come from the GoPro CineForm SDK (Apache-2.0 OR MIT). Host test: tests/native/cineform_test.sh
#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace crs::cineform {

/** A decoded picture: Y Cb Cr, or R G B. */
struct Picture {
    struct Plane { int width = 0, height = 0; std::vector<int16_t> samples; };   // tightly packed
    Plane plane[3];
    bool rgb = false;
    int halvings = 0;
    int bits = 10;                                   // samples are 0 .. (1 << bits) - 1
};

/**
 * Decodes one sample. [halvings]: 0 to 2 times half the size; those pictures are made of plain averages, and take far less time.
 * Throws std::runtime_error when the sample is damaged or of a kind this decoder does not know.
 */
void decode(const uint8_t* data, size_t size, int halvings, unsigned threads, Picture& out);

/** The CineForm track of a QuickTime or MP4 file. */
struct Movie {
    int width = 0, height = 0, rotation = 0;         // as stored; [rotation] clockwise turns it upright
    int primaries = 2, transfer = 2, matrix = 2;     // ITU-T H.273; 2 = not said
    double fps = 0;
    int64_t durationUs = 0;
    struct Sample { int64_t offset; uint32_t size; int64_t timeUs; };
    std::vector<Sample> samples;

    /** False: not a file with a CineForm track. Throws when it is one but cannot be read. */
    bool open(int fd);
    /** The last frame at or before [timeUs], or the first. */
    size_t at(int64_t timeUs) const;
    static void read(int fd, const Sample& sample, std::vector<uint8_t>& out);
};

}  // namespace crs::cineform
