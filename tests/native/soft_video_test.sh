#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Tests video/soft_video.h against the FFmpeg libraries installed on this computer. Needs ffmpeg and pkg-config.
set -e
root=$(cd "$(dirname "$0")/../.." && pwd); work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
make_video() { # name, pixel format, codec options...
    name=$1; format=$2; shift 2
    ffmpeg -v error -f lavfi -i "color=black:s=640x360:r=25:d=2,format=yuv444p10,geq=lum='200+10*N':cb=512:cr=512,format=$format" \
        -f lavfi -i "sine=1000:r=48000:d=2,aformat=channel_layouts=stereo" -color_range tv "$@" "$work/$name"
}
make_video prores422.mov yuv422p10le -c:v prores_ks -profile:v 3 -c:a pcm_s24le &
make_video prores4444.mov yuv444p10le -c:v prores_ks -profile:v 4 -c:a pcm_s16be &
make_video hevc422.mp4 yuv422p10le -c:v libx265 -x265-params log-level=error:crf=6 -tag:v hvc1 -c:a aac &
wait
make_video h264-422.mov yuv422p10le -c:v libx264 -crf 6 -c:a pcm_s16le &
make_video h264-444.mp4 yuv444p -c:v libx264 -crf 6 -c:a aac &
make_video dnxhr.mov yuv422p10le -c:v dnxhd -profile:v dnxhr_hqx -c:a pcm_s16le &
wait
ffmpeg -v error -display_rotation:v:0 -90 -i "$work/prores422.mov" -map 0 -c copy "$work/rotated.mov"
${CXX:-c++} -O2 -std=c++20 -Wall -I"$root/app/src/main/cpp" "$root/tests/native/soft_video_test.cpp" \
    $(pkg-config --cflags --libs libavformat libavcodec libavutil) -o "$work/test"
"$work/test" "$work"/*.mov "$work"/*.mp4
