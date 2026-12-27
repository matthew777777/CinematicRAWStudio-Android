# RapidRAW 1.7.3 Vulkan engine

This is the current architecture and validation guide for the Android grading renderer. It describes the pinned RapidRAW 1.7.3 engine, the DualGreen (RawLens) demosaic stage, the Vulkan execution path and the checks that have actually been run. It is the authoritative technical companion to the user-facing [README](../README.md).

The presence of an offline shader pass or a parity test does not by itself establish sustained 30 fps playback or export on every phone. The validation section distinguishes exact-function checks, compiler checks and device-level measurements.

Since 0.3.0, Cinematic RAW Studio uses RapidRAW 1.7.3 for preview and delivery. The active snapshot is pinned under `third_party/rapidraw-1.7-reference` and verified by `tools/verify_rapidraw_reference.py`. The [README](../README.md) lists the Android toolset.

## Implementation

The default single-take editor and project renderer now call the independent RapidRAW Rust engine. The old MLV Kotlin editor, CPU/GPU processing, native linkage, source tree, raw-tools stages and old RCD backend/shaders are removed. The CRAW TUI CPU developer is also removed from this repository/build.

DualGreen runs as three compute passes: green, moiré repair and camera RGB. The shaders, their source commit, hashes and licence are frozen under `third_party/dualgreen-reference`; `tools/port_dualgreen.py` extracts the passes and `--check` verifies them. The shader compiler omits its `-O` SPIR-V rewrite because that rewrite generated an import pattern rejected by Naga.

CRAW takes get RawLens's highlight recovery before the demosaic (`app/src/main/cpp/bayer_prepare.h`), on the sensor codes and before lens shading, because only there it is known which samples clipped. `app/src/main/cpp/highlight/highlight_net.{h,cpp}` and `app/src/main/assets/highlight/hlnet.bin` are unchanged copies from RawLens as of 2026-12-27 (network format `HLN2`, not yet committed there; SHA-256 `24e8e03d03b002f4…` for the `.cpp`, `1a749a097dad4e89…` for the network; GPL-3.0-or-later; how it was trained is in its `tools/models/highlight/README.md`). Rebuilt samples may be up to four times brighter than the clip level, so `tools/port_dualgreen.py` raises the demosaic's upper limit to match; the ceiling is the same white-balanced level for all channels, which keeps it white. Export asks the network about every frame that has clipped samples. Playback reuses one answer for up to four frames. Without the network file, clipped highlights become plain white.

DualGreen and RapidRAW share one wgpu device/queue. Bayer data is decoded into a CPU-accessible blob and uploaded once. Camera RGB remains on the GPU through dual-illuminant calibration and the grading graph. A recorded-RGB source adapter unpacks recorded camera-linear cells and uses the same new grade path.

The synthetic suite covers default/exposure, tonal, detail/noise, glow/halation/flare, grain, monochrome, RapidRAW AgX, retained Filament/ACES outputs, wheels, curves, HSL, radial/brush masks and LUTs. Masks are rasterized only when their definitions/scale change; their adjustments execute in the compute graph. Imported LUTs use app-owned storage and the exact upstream parsers/sampling code.

Preview now assembles tiles on the GPU and reads back once per frame. Main10 export assembles the unchanged high-precision RGB16F shader output on the GPU, then fits and converts it to limited-range BT.709 P010 on the GPU. Persistent output/readback buffers are reused. The remaining CPU operation is copying finished P010 words into the encoder's stride-aware Y/U/V views; RGB grading/conversion is not performed there. The plane helper handles U/V views whose final row limits do not cover the entire shared interleaved allocation.

Single-take and timeline playback use `SequencePlayer`, its generation-based stale-frame suppression and mixed-audio master clock. Preview uses an explicitly labeled proxy and 64 MiB graded-frame cache. Full-resolution export does not use proxy frames. `releaseForExport` relinquishes native preview resources while queued exports run. Export settings and projects contain immutable complete RapidRAW grade snapshots.

Projects are version 2. Earlier RapidRAW grade envelopes migrate with their saved values. Pre-RapidRAW project receipts are preserved and require a reset before grading. Per-source grades and copied settings use separate RapidRAW storage. Original CinemaDNG/WAV export remains source-preserving.

## Mobile grading

The renderer builds 1.7 tone-base, guided coefficients and scene statistics on demand and caches them for the source frame. Contrast can require scene statistics even when the local tone controls are neutral. The visible scopes run outside the grading graph on bounded samples of the displayed bitmap.

## Adapters

Three padding words of the parameter block carry settings RapidRAW does not have: the output transform, the log encoding a scene-referred LUT receives, and the mask shown in red in the preview. All are zero by default, which is upstream behaviour. The red tint exists only in the 8-bit preview pass, so it cannot reach an export.

Colour and brightness masks store the picked reference colour, not only the picked position, so the mask stays on the same colour while the picture moves.

## Validation

The host fixture renders every tool, every mask type, the LUT inputs and the red tint, and checks that a reset returns the exact default picture. DualGreen is checked on scenes with known true colour in all four Bayer phases (46 dB), with measured samples kept within 0.003.

### Earlier results for 0.2.0


The 0.2.0 work passed 7 Rust core tests, Android JVM tests, and 96 Vulkan offline compiler jobs on Adreno A750, Mali-G615 and Mali-G720. On a Mali-G615 device, the optimized graph matched the equivalent eager RapidRAW 1.7 graph byte for byte across 54 RGBA8, RGBA16F and P010 fixture files. The fixture also checks measured CFA samples and flat fields in all four Bayer phases.

The fixture covers synthetic grading and readback. Sustained real-footage playback, export throughput, and gesture validation on Android remain separate checks. Earlier renderer numbers are preserved in the [November benchmark](benchmarks/2026-11-23/rapidraw-mobile-vulkan.md).
