#!/bin/sh
# Temporal noise reduction on the host. With a take it also merges frames of it, on a desktop Vulkan driver (macOS: LunarG SDK).
#   tests/native/temporal_merge_test.sh [take.craw [frame ...]]
set -e
ROOT=$(cd "$(dirname "$0")/../.." && pwd); CPP="$ROOT/app/src/main/cpp"; CRAW="$ROOT/third_party/craw"
[ -n "$VULKAN_SDK" ] || VULKAN_SDK=$(ls -d "$HOME"/VulkanSDK/*/macOS 2>/dev/null | sort -V | tail -1)
[ -n "$VULKAN_SDK" ] || { echo "Set VULKAN_SDK"; exit 1; }
OUT=$(mktemp -d); trap 'rm -rf "$OUT"' EXIT
for f in "$ROOT/tests/native/temporal_merge_test.cpp" "$CPP/temporal_merge.cpp" "$CPP/hdrplus/hdrplus_host.cpp" "$CPP/hdrplus/hdrplus_run.cpp" \
    "$CPP/common/vulkan_pipeline_cache.cpp" "$CPP/highlight/highlight_net.cpp" "$CRAW/decoder/src/Decoder.cpp" "$CRAW/decoder/src/Dense.cpp" \
    "$CRAW/decoder/src/Reader.cpp" "$CRAW/decoder/tools/common/Clip.cpp"; do
    c++ -std=c++20 -O2 -c -I "$CPP" -I "$CRAW/decoder/include" -I "$CRAW/decoder/tools" -I "$CRAW/decoder/src" -isystem "$VULKAN_SDK/include" \
        "$f" -o "$OUT/$(echo "$f" | cksum | cut -d' ' -f1).o" &
    pids="$pids $!"
done
for p in $pids; do wait "$p"; done
c++ "$OUT"/*.o -L "$VULKAN_SDK/lib" -lvulkan -Wl,-rpath,"$VULKAN_SDK/lib" -o "$OUT/test"
"$OUT/test" "$ROOT/app/src/main/assets" "$@"
