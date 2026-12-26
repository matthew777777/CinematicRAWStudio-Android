// SPDX-License-Identifier: GPL-3.0-or-later
// cineform_test file.mov frame halvings out.raw : planar 16-bit samples; prints size, bits and time. With "damage": cut and changed frames.
#include "cineform/cineform.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <stdexcept>
#include <unistd.h>
using namespace crs::cineform;
int main(int argc, char** argv) {
    if (argc < 5) return 2;
    const int fd = open(argv[1], O_RDONLY);
    Movie movie;
    if (!movie.open(fd)) { std::puts("not CineForm"); return 3; }
    std::vector<uint8_t> data;
    Movie::read(fd, movie.samples.at(size_t(atoi(argv[2]))), data);
    Picture p;
    if (!strcmp(argv[4], "damage")) {
        int refused = 0;
        std::srand(1);
        for (int k = 0; k < 400; ++k) {
            auto bad = data;
            if (k % 2) bad.resize(size_t(std::rand()) % data.size());
            else for (int n = 0; n < 8; ++n) bad[size_t(std::rand()) % (n < 4 ? std::min<size_t>(600, bad.size()) : bad.size())] ^= uint8_t(1 + std::rand() % 255);
            try { decode(bad.data(), bad.size(), k % 3, 4, p); } catch (const std::runtime_error&) { ++refused; }
        }
        std::printf("damage: 400 changed frames, %d refused, none crashed\n", refused);
        return 0;
    }
    double best = 1e9;
    for (int k = 0; k < 5; ++k) {
        const auto t = std::chrono::steady_clock::now();
        decode(data.data(), data.size(), atoi(argv[3]), 8, p);
        best = std::min(best, std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count());
    }
    FILE* f = std::fopen(argv[4], "wb");
    for (const auto& plane : p.plane) std::fwrite(plane.samples.data(), 2, plane.samples.size(), f);
    std::fclose(f);
    std::printf("%dx%d turn %d, %zu frames, %.3f fps, colour %d/%d/%d; picture %dx%d + %dx%d, %d bits, %s, %.1f ms\n", movie.width, movie.height, movie.rotation,
        movie.samples.size(), movie.fps, movie.primaries, movie.transfer, movie.matrix, p.plane[0].width, p.plane[0].height, p.plane[1].width, p.plane[1].height,
        p.bits, p.rgb ? "RGB" : "YCbCr", best);
}
