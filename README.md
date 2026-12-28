# Cinematic RAW Studio for Android

**Shoot RAW. Grade it on your phone. Deliver cinema.**

Cinematic RAW Studio turns an Android phone into a RAW video suite. Open CRAW camera recordings, grade them with the full RapidRAW 1.7.3 engine on the phone's Vulkan GPU, cut clips with sound into a sequence, and deliver anything from a quick vertical clip to a 10-bit HDR master. You can do all of it on the phone.

Your original sensor data is never touched. Every edit is a grade on top of it, so you can always go back to the RAW, render an MP4, export CinemaDNG + WAV for a desktop editor, or archive the capture losslessly as CRAW Dense.

- **A real RAW developer, not a filter app.** Curves, color wheels, HSL, LUTs (including V-Log, S-Log3 and LogC3), masks, noise reduction, grain and halation, with AgX and ACES 2.0 looks.
- **Frame it like cinema.** 2.39:1, 1.85:1, 16:9 and 9:16 for vertical video, with straighten, turns and flips. The export takes the frame's shape.
- **Blown highlights stay white.** Skies, clouds and lamps that overexposed in a CRAW take are repaired with RawLens's small highlight network, in preview and export.
- **CineForm and binned RGB.** GoPro CineForm `.mov` files (4:2:2 10-bit and RGB 12-bit, as RawLens records them) and binned RGB `.craw` takes play, grade and export like everything else.
- **HDR that survives.** HLG export in HEVC Main10 keeps RAW highlights for HDR screens and still plays correctly on SDR ones.
- **Stills from motion.** Open any burst or video frame as a RAW photo and grade it on its own, or save it as a JPEG, a 16-bit TIFF or the original DNG.
- **A RAW photo editor for other cameras too.** Import DNG, CR3, NEF, ARW, RAF and more, including Quad Bayer phone sensors, and edit them with the same engine.
- **Fast where it counts.** Playback presents straight from the GPU, and the engine starts in about 0.2 s after the first launch.

[**Download the latest release →**](https://github.com/matthew777777/CinematicRAWStudio-Android/releases)

## What you can do

### Open and review footage
- Browse CRAW recordings from Android storage.
- View recording information and preview frames.
- Work with Bayer RAW and recordings that already contain RGB data.
- Keep source recordings unchanged while editing.

### Grade the image
- Exposure, contrast, brightness, highlights/shadows, whites/blacks.
- White balance in kelvin with tint, starting from the camera's as-shot values, saturation, vibrance and hue.
- HSL mixer, four color wheels, color calibration and monochrome controls.
- Point and parametric curves, including the original curve scaling/math.
- Sharpening, clarity/dehaze/structure, GPU luma/chroma noise reduction and chromatic aberration adjustments.
- Glow/halation/flare, vignette, grain and pixelate.
- A LUT list (cube, 3dl, Hald) with previews on the current frame. A LUT can work on the finished picture or take V-Log, S-Log3 or LogC3.
- Masks placed on the picture: gradient, radial, rectangle, pen, brush, color, brightness and whole frame, combined by adding, subtracting or intersecting. Each mask has its own light, curves, color, detail and effect settings.
- RapidRAW, Filament AgX and ACES 2.0 output transforms.

The **Video Scopes** menu shows an RGB histogram and luma waveform. These scopes describe the displayed, graded image; they are not raw sensor histograms. Double-tap a grading slider, its name or its number to reset it.

AI inference/models, generated patches, depth/normal-map effects, negative-film conversion and lens/perspective geometry are not included.

The **Crop** tab frames a capture with RapidRAW's own geometry keys: shapes (original, 16:9, 2.39:1, 1.85:1, 4:3, 1:1, 4:5, 9:16), size, straighten (±45°, always cropped clear of black corners), quarter turns and flips. Framing is applied after grading, so masks, vignette and scopes use the whole frame. A single capture exports at its frame's shape (a 9:16 crop makes a 9:16 file); in a sequence, framed clips are letterboxed into the canvas. Imported grades with active unsupported tools fail explicitly rather than render an incomplete grade.

### Organize captures and photos
- Both galleries have RapidRAW-style **View Options**: sort by date, name, size or rating (captures also by length) in either direction, three thumbnail sizes, whole or cropped pictures, and details on or off.
- Rate with stars, pick or reject, and add a color label from the long-press menu. Filter by rating, flag, label, edit status and file type.
- Save settings as named **presets** and choose what each one includes (light, color, curves, LUT and more). Apply a preset in the editor, from the long-press menu or to several selected items; everything it does not include stays as it was.
- Select several items to mark them, paste settings, apply a preset, reset edits or delete them together. Ratings, flags and labels are kept in the app and are not written to the files.

### Edit RAW photos
- The Library and the **Photos** tab can each list several folders: Library Options → **Captures Folders**, Photo Options → **Photo Folders**. Removing a folder only takes it off the list.
- The **Photos** tab holds photos from the folders you choose, single imports, photos sent by other apps, and frames taken out of captures.
- Galleries and file managers list the app under **Edit**, **Open With** and **Share** for RAW photos, MP4/MOV videos and `.craw` captures. A photo that is only lent to the app is copied into Photos, so its edits stay; Back returns to the other app. Several photos can be shared at once.
- In a capture, the camera button beside the picture (or menu → **Edit Frame as Photo**) makes a DNG photo of the current frame and opens it with the capture's grade. The capture is not changed. The photo is stored in the app; use its **Save DNG** action to keep a copy elsewhere, because uninstalling the app deletes it.
- Files are read with [rawler](https://github.com/dnglab/dnglab), the decoder RapidRAW uses. Checked with sample files from Apple, Canon (CR2, sRAW, CR3), Fujifilm (Bayer and X-Trans), Hasselblad, Leica (color and monochrome), Nikon, Olympus, Panasonic, Pentax, Phase One, Samsung and Sony. Cameras rawler does not know are refused with a message; see its [camera list](https://github.com/dnglab/dnglab/blob/main/SUPPORTED_CAMERAS.md).
- **Quad Bayer** (4×4 color filter) DNGs are demosaiced directly at full resolution, without first being rearranged to Bayer:
  - **Sensitivity matching.** Off the optical axis, the four pixels under one color filter collect different amounts of light, up to 10% apart in the corners of a phone's main camera. A full-size demosaic turns that into a crosshatch. The app measures the difference in the flat areas of each photo and evens it out, along with any difference between the two green blocks.
  - **Learned refinement.** A learned step corrects the demosaic's own errors. Like Google's BLADE, it picks a small linear filter for each pixel by its position in the 4×4 pattern and the local edge direction, strength and coherence. Trained with `examples/quad_learn.rs` on Kodak and McMaster pictures, it adds 1.1 dB on held-out Kodak pictures. It runs when a photo is developed at more than half its size, such as a full-size export. Editor previews are smaller and use 2×2 binning, as the sensor does.
- Every grading tool, mask and crop of the capture editor works on photos. Pinch or double-tap to zoom. The editor works on a preview up to 1600 pixels long; export develops the file again at full size.
- Export as JPEG, JPEG XL or 16-bit TIFF (see [Export](#export)). If the phone does not have the memory for a very large photo, it is saved as large as fits and the app tells you the size. A full-size 50 MP export needs about 2.8 GB of available memory.

### Edit a sequence
- Create and reopen saved projects.
- Add CRAW captures or MP4/MOV videos. Log footage (S-Log3, V-Log, LogC3/LogC4, Canon Log 3, F-Log2, N-Log, Apple Log, DJI D-Log/M and more) is linearized with the profile picked in the clip inspector or editor (**Source Color**), then graded like everything else; SDR/HLG/PQ files use their own tags.
- Place clips on a timeline, trim, split, move and remove them.
- Keep camera audio linked to its video and add separate audio tracks.
- Adjust clip grades, audio gain, mute and solo.
- Preview with audio and export the edited sequence.

Video follows the mixed audio's output clock. Preview uses a labelled half-size Bayer proxy and a cache of graded frames; export uses full source resolution. The current editor is a straightforward timeline. It does not provide transitions or automatic ripple editing.

### Export
| Export | What it contains |
|---|---|
| MP4 video | The edited grade and timeline, with optional mixed AAC audio. Hardware-supported H.264 or HEVC; HEVC Main10 is available where the device supports it, plain (Rec.709) or as **HDR HLG** (BT.2100: BT.2020 primaries, 1000 cd/m² peak, SDR white at 203 cd/m²), which keeps RAW highlights above white and still plays on SDR screens. AgX and ACES looks are tone mapped for SDR, so with them HLG files stay at SDR brightness. |
| ↳ Temporal noise reduction | Off, Fast or High quality. For Bayer CRAW takes: RawLens's HDR+ merges each frame with its neighbours (8 in all) on the sensor data, before highlight recovery and developing. The noise is measured from the footage. It makes exports slower, and the preview does not show it. |
| Photo or still frame | The graded, framed picture at full resolution with its capture information (EXIF in JPEG and JPEG XL). For a frame of a capture: editor menu → Save Frame, which can also save the original RAW frame as DNG. |
| ↳ JPEG | RawLens's settings: quality 1–100, 4:2:2, 4:4:4 or 4:2:0 chroma, sRGB or Display P3, and Ultra HDR with a color gain map. |
| ↳ JPEG XL | RawLens's settings: SDR or HDR PQ (BT.2100), 8, 10, 12 or 16 bit, 16-bit or 32-bit float, quality 4–100 (100 is lossless for integer formats), effort 1–9, decoding speed 0–4, sRGB or Display P3. |
| ↳ TIFF | Uncompressed 16-bit sRGB. |
| Original CinemaDNG + WAV | Original recorded RAW frames, capture metadata/calibration and source audio. Creative grades and timeline trims are not baked into this conversion. |
| RAW Lite captures | Experimental RawLens recordings (`..._LITE.craw`) made by the phone's video chip. Opening one offers to convert it to CRAW Dense, once, with the phone's video decoder; after that it can be edited and exported like any capture. The small original is kept. |
| CRAW Dense | A lossless conversion of the source capture to codec 5 in its original directory. It preserves source samples, metadata, audio and motion data, verifies the new file completely, and only then offers to keep or delete the original. No original is removed automatically. See [the conversion workflow](docs/compact-conversion.md). |

The current Android MP4 export is SDR. HDR, ProRes, APV and DNx export are not part of this version.

## How the image is processed

1. CRAW decoding and recorded capture calibration, including the recorded hot pixels (SPEC 2.2), each replaced by the median of its same-color neighbors.
2. DualGreen demosaic, pinned by source commit and file hashes in `third_party/dualgreen-reference/manifest.json`.
3. RapidRAW 1.7.3 host parameter preparation and Vulkan compute grading (`b47d0f1746b083425a65eb2b234e0bdf65356bd5`). Existing grade files load with their saved parameters and render with the 1.7.3 algorithms.
4. Preview frame assembly on the GPU; Main10 fitting/BT.709 P010 conversion on the GPU, followed by a bounded readback/copy into MediaCodec's planes.

There is one renderer for single-capture editing, project monitoring and exports. The old MLV-App processing, CPU grading fallback, RCD backend and old editor controls have been removed.

## Requirements

- Android 11 (API 30) or newer.
- ARM64 or ARMv7 device.
- A Vulkan implementation that supports the formats used by the grading compute pipeline.

The grading renderer requires Vulkan. There is no CPU grading fallback for unsupported devices; the app reports the problem rather than silently switching to a different image pipeline.

## Build from source

You need JDK 21 or newer, the Android SDK (platform 37.2), NDK 30.0.16248370, CMake 4.4.5, Rust/Cargo and the Android Rust targets:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
```

Set `sdk.dir` in `local.properties`, then build:

```sh
./gradlew :app:assembleDeviceTest     # unminified test build
./gradlew :app:assembleRelease        # release (R8, resource shrinking, -O3 native)
```

The native build compiles the CRAW libraries and the Rust RapidRAW host. The first build downloads the pinned sources of libjpeg-turbo and libjxl; for an offline libjxl set the CMake option `CRS_LIBJXL_SOURCE`. On a laptop it can saturate every core; to keep the machine usable:

```sh
nice -n 19 ./gradlew --max-workers=2 :app:assembleRelease
```

### Release signing

Release builds read the key from the environment; nothing is stored in the repository:

```sh
export CRS_KEYSTORE=/absolute/path/to/release.jks
export CRS_KEY_ALIAS=your-key-alias
export CRS_KEYSTORE_PASSWORD=your-keystore-password
export CRS_KEY_PASSWORD=your-key-password
./gradlew :app:assembleRelease
```

If `CRS_KEYSTORE` points at a missing file, or a password or the alias is missing, the build stops. Without `CRS_KEYSTORE`, release builds are signed with the standard debug key, so anyone can build and install them; that is suitable for local testing, not a production release. Check the signer with `apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk`.

Do not commit keystores or passwords to the repository.

### Headless checks

```sh
python3 tools/verify_craw_sources.py
python3 tests/compact/run.py
c++ -std=c++17 -I app/src/main/cpp tests/native/hot_pixels_test.cpp -o /tmp/hot_pixels && /tmp/hot_pixels
python3 tools/verify_rapidraw_reference.py
python3 tools/generate_rapidraw_schema.py --check
python3 tools/port_rapidraw_core.py --check
python3 tools/port_rapidraw_renderer.py --check
python3 tools/port_rapidraw_masks.py --check
python3 tools/port_dualgreen.py --check
tests/native/bayer_prepare_test.sh
tests/native/cineform_test.sh
cargo test --locked --manifest-path app/src/main/rust/rapidraw-core/Cargo.toml --lib
cargo run --locked --features gpu --manifest-path app/src/main/rust/rapidraw-core/Cargo.toml --bin render-fixture -- /tmp/crs-rapidraw-fixtures
./gradlew :app:testDeviceTestUnitTest :app:assembleDeviceTest :app:assembleDeviceTestAndroidTest :app:assembleRelease
```

The Android instrumentation runner supports headless engine/source and project/video/audio checks. A local APK build does not imply device deployment or visual QA.

## Documentation

The README is the user-facing overview. The files below contain detailed instructions and engineering notes:

| Document | What it covers |
|---|---|
| [Editor guide](docs/editor-ui.md) | Grading controls, scopes and interface behavior. |
| [Projects and export](docs/projects-and-export.md) | Timeline model, playback, audio and video export. |
| [CRAW Dense conversion](docs/compact-conversion.md) | Archive conversion, verification and source-retention safeguards. |
| [CRAW RAW14 notes](docs/dcg14-craw.md) | 14-bit source handling and validation. |
| [RapidRAW engine](docs/rapidraw-engine.md) | Vulkan grading architecture and current validation status. |
| [Grading audit](docs/grading-audit.md) | Control and rendering parity notes. |
| [Pipeline benchmarks](docs/pipeline-benchmark.md) | Recorded performance measurements and their scope. |
| [Shader analysis](tools/shader-analysis/README.md) | Building and comparing the mobile Vulkan shaders. |

Some files under `docs/` are engineering history, migration records or benchmark archives. They describe a particular checkpoint and should not be read as a promise that every historical implementation remains in the current app.

## Current limitations and validation

The app's Vulkan grading path has been checked with automated fixtures and tests on selected GPU families. That does not establish sustained real-footage playback or export speed on every Android device.

Native 30 fps playback and sustained export throughput have not been established for the current renderer. Performance depends on the phone's GPU, memory bandwidth, thermal state, source resolution and hardware video encoder. Earlier RCD/MLV performance results do not validate the current pipeline, and synthetic shader timings are not end-to-end playback or export frame rates.

Unsupported grading features in an imported grade are rejected rather than silently omitted. Original CinemaDNG/WAV conversion is source-preserving; it does not render the creative grade.

## How the Android app fits into the project

The Android shell is Kotlin/Compose and uses the shared CRAW format and the C++ Decoder/Encoder code for source decoding. Demosaic, grading and delivery run on Vulkan through an independent Rust host. Frozen upstream code and generated adapters are kept separate so changes are reviewable. The desktop TUI is a separate application and does not share the Android renderer.

The format definition and cross-platform tools are maintained in the [Cinematic RAW Studio Spec](https://github.com/matthew777777/CinematicRAWStudio-Spec).

## Licenses and third-party code

| Component | Use | License |
|---|---|---|
| RapidRAW reference/core/shaders | Parameter preparation and Vulkan grading | AGPL-3.0 |
| rawler (dnglab) | Reading camera RAW photos | LGPL-2.1 |
| DualGreen reference (RawLens) | Bayer demosaic | GPL-3.0-or-later |
| CRAW encoder/decoder and Clip helper | Source decoding, metadata, audio and original DNG | Apache-2.0 |
| libjpeg-turbo | JPEG export; based in part on the work of the Independent JPEG Group | IJG, BSD-3-Clause, zlib |
| libjxl (Highway, Brotli, skcms) | JPEG XL export | BSD-3-Clause, MIT |
| RawLens | Highlight recovery network, HDR+ merge, parallel JPEG encoder, Ultra HDR container | GPL-3.0-or-later |
| Burst Photo (hdr-plus-swift), through RawLens | The HDR+ merge that RawLens ported to Vulkan | GPL-3.0 |
| GoPro CineForm SDK | Code tables of the CineForm video decoder | Apache-2.0 (or MIT) |
| OpenColorIO ACES 2.0 | Retained output-transform reference | BSD-3-Clause |
| Google Filament AgX | Retained output transform | Apache-2.0 |

App sources retain their notices. Bundled component licenses are available in About. See the bundled license texts, source snapshots and notices before redistributing builds or modified versions; distribution must comply with the included RapidRAW AGPL terms.
