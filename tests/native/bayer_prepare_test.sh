#!/bin/sh
# Highlight recovery before the demosaic, on the host.
set -e
cd "$(dirname "$0")/../.."
OUT=$(mktemp -d); trap 'rm -rf "$OUT"' EXIT
c++ -std=c++20 -O2 -Wall -Wextra -I app/src/main/cpp -I third_party/craw/decoder/include -I third_party/craw/decoder/tools \
    tests/native/bayer_prepare_test.cpp app/src/main/cpp/highlight/highlight_net.cpp -o "$OUT/test"
"$OUT/test" app/src/main/assets/highlight/hlnet.bin
