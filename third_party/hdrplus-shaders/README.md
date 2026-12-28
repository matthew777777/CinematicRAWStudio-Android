# HDR+ merge shaders (sources)

Sources of `app/src/main/assets/spirv/hdrplus/*.spv`, used by temporal noise reduction in video export. Copied unchanged,
with `app/src/main/cpp/hdrplus/` and `app/src/main/cpp/common/vulkan_pipeline_cache.*`, from RawLens commit
`f66876efb6cef41c310adac614f976577e3b653f` (GPL-3.0-or-later). RawLens ported them from Burst Photo
(https://github.com/martin-marek/hdr-plus-swift, GPL-3.0); see `UPSTREAM.md`.

To rebuild: `./build.sh` here, then copy the `.spv` files to the assets folder.
