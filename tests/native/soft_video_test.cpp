// SPDX-License-Identifier: GPL-3.0-or-later
// Host test for app/src/main/cpp/video/soft_video.h: tests/native/soft_video_test.sh
// Every fixture is 25 fps grey, frame n at 10-bit luma 200 + 10 n, with a 1 kHz tone of 4096 / sqrt(2) (mono panned to stereo; AAC overshoots a little).
#include "video/soft_video.h"

#include <chrono>
#include <cstdio>
#include <fcntl.h>

static int failures = 0;
static void check(bool ok, const std::string& what) { std::printf("%-6s %s\n", ok ? "PASS" : "FAIL", what.c_str()); failures += !ok; }

int main(int count, char** files) {
    for (int n = 1; n < count; ++n) {
        const std::string name = std::string(files[n]).substr(std::string(files[n]).rfind('/') + 1);
        const int fd = open(files[n], O_RDONLY);
        try {
            crs::SoftVideo video(fd);
            close(fd);  // it keeps its own
            const auto i = video.info();
            check(i.decodable && i.audio && i.frames == 50 && std::fabs(i.fps - 25) < 1e-6 && i.width == 640 && i.height == 360,
                name + ": " + i.codec + " " + i.pixels + ", " + std::to_string(i.frames) + " frames, rotation " + std::to_string(i.rotation));
            check(i.rotation == (name.find("rotated") != std::string::npos ? 90 : 0), name + ": rotation");
            bool right = true; std::string wrong;
            for (int frame : {0, 1, 2, 3, 3, 10, 49, 48, 5, 30, 31, 33, 49, 0}) {
                static float code;
                video.decode(int64_t((frame + 0.5) * 40000), 4, [&](const crs::YuvFrame& f) {
                    uint16_t word; const auto* at = f.y.p + 180 * f.y.row + 320 * f.y.pixel;
                    if (f.bits > 8) std::memcpy(&word, at, 2); else word = *at;
                    code = float(word >> f.shift) / float(1 << (f.bits - 8)) * 4;
                });
                if (std::fabs(code - (200 + 10 * frame)) > 4) { right = false; wrong += " " + std::to_string(frame) + "=" + std::to_string(code); }
            }
            check(right, name + ": the right frame forwards, backwards, skipping and at the end" + wrong);
            size_t samples = 0; int peak = 0;
            const auto layout = video.decodeAudio([&](const std::vector<int16_t>& pcm) { samples += pcm.size(); for (int v : pcm) peak = std::max(peak, std::abs(v)); });
            check(layout.first == 48000 && layout.second == 2 && std::fabs(samples / 2 / 48000.0 - 2) < 0.06 && peak > 2700 && peak < 3500,
                name + ": two seconds of audio, peak " + std::to_string(peak));
        } catch (const std::exception& e) { check(false, name + ": " + e.what()); }
    }
    const int bad = open(__FILE__, O_RDONLY);
    try { crs::SoftVideo video(bad); check(false, "a text file is refused"); } catch (const std::exception&) { check(true, "a text file is refused"); }
    close(bad);
    return failures ? 1 : 0;
}
