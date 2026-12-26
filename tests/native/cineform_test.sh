#!/bin/sh
# CineForm decoder on the host, against files made by ffmpeg (needs ffmpeg and a python3 with numpy).
set -e
cd "$(dirname "$0")/../.."
OUT=$(mktemp -d); trap 'rm -rf "$OUT"' EXIT
PY=python3; python3 -c 'import numpy' 2>/dev/null || PY=/usr/bin/python3
c++ -std=c++20 -O2 -Wall -Wextra -I app/src/main/cpp tests/native/cineform_test.cpp app/src/main/cpp/cineform/cineform.cpp -o "$OUT/test"
for CASE in "yuv422p10le film3+ 1920x1080" "yuv422p10le film1 1280x720" "yuv422p10le low 720x576" "yuv422p10le film1 1440x1080" "yuv422p10le high 2704x1520" "gbrp12le film1 1280x720"; do
    set -- $CASE
    ffmpeg -v error -y -f lavfi -i "testsrc2=s=$3:r=24" -frames:v 2 -vf format=$1 -f rawvideo "$OUT/in.raw"
    ffmpeg -v error -y -f rawvideo -pix_fmt $1 -s $3 -r 24 -i "$OUT/in.raw" -c:v cfhd -quality $2 "$OUT/a.mov"
    ffmpeg -v error -y -i "$OUT/a.mov" -pix_fmt $1 -f rawvideo "$OUT/ffmpeg.raw"
    for HALVE in 0 1 2; do "$OUT/test" "$OUT/a.mov" 1 $HALVE "$OUT/$HALVE.raw"; done
    "$PY" - "$OUT" $1 $3 <<'P'
import sys, numpy as np
out, pix, size = sys.argv[1:]; w, h = map(int, size.split('x')); rgb = pix == 'gbrp12le'; peak = 4095 if rgb else 1023
def split(name, last, w, h):
    a = np.fromfile(f'{out}/{name}.raw', '<u2').astype(float); cw = w if rgb else w // 2; n = w * h + 2 * cw * h
    a = a[-n:] if last else a[:n]
    p = [a[:w * h].reshape(h, w), a[w * h:w * h + cw * h].reshape(h, cw), a[w * h + cw * h:].reshape(h, cw)]
    return p
def order(p): return [p[2], p[0], p[1]] if rgb else p          # ffmpeg stores G B R
source, theirs, ours = order(split('in', True, w, h)), order(split('ffmpeg', True, w, h)), split('0', False, w, h)
psnr = lambda a, b: 10 * np.log10(peak ** 2 / max(np.mean(np.concatenate([(x - y).ravel() for x, y in zip(a, b)]) ** 2), 1e-9))
far = max(abs(a - b).max() for a, b in zip(ours, theirs))
# ffmpeg expands large values on a slightly different curve than the CineForm SDK, so single samples differ by a few codes.
assert far <= (32 if rgb else 8), f'{far} codes from ffmpeg'
assert psnr(ours, source) > psnr(theirs, source) - .7, 'further from the source than ffmpeg'
for k in (1, 2):
    small = split(str(k), False, w >> k, h >> k); n = 1 << k
    for a, b in zip(small, ours):
        m = b.reshape(b.shape[0] // n, n, b.shape[1] // n, n).mean((1, 3)); d = abs(a / 4 - m)
        assert d.mean() < .2 * (4 if rgb else 1) and d.max() < 24 * (4 if rgb else 1), f'reduced picture {k}: {d.mean():.3f}, {d.max():.1f}'
print(f'ok   {pix} {size}: at most {far:.0f} codes from ffmpeg, {psnr(ours, source):.2f} dB to the source (ffmpeg {psnr(theirs, source):.2f})')
P
done
"$OUT/test" "$OUT/a.mov" 0 0 damage
