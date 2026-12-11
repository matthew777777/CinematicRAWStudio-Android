# Cinematic RAW Studio for Android

Cinematic RAW Studio for Android lets you open CRAW camera recordings, develop and grade the footage, and assemble edited clips with sound into a video.

The app keeps the original camera recording separate from the creative edit. You can export the original sensor data as CinemaDNG/WAV, or render your grade and timeline as an MP4.

[Download the latest release](https://github.com/matthew777777/CinematicRAWStudio-Android/releases)

## What you can do

### Open and review footage
- Browse CRAW recordings from Android storage.
- View recording information and preview frames.
- Work with Bayer RAW and recordings that already contain RGB data.
- Keep source recordings unchanged while editing.

### Grade the image
The grading panel includes exposure and tonal controls, white balance, colour wheels, curves, HSL, detail and noise controls, effects, LUTs and local masks.

The preview includes an RGB histogram and luma waveform. These scopes describe the displayed, graded image; they are not raw sensor histograms.

### Edit a sequence
- Create and reopen saved projects.
- Place clips on a timeline, trim, split, move and remove them.
- Keep camera audio linked to its video and add separate audio tracks.
- Adjust clip grades, audio gain, mute and solo.
- Preview with audio and export the edited sequence.

The current editor is a straightforward timeline. It does not provide transitions or automatic ripple editing.

### Export
| Export | What it contains |
|---|---|
| MP4 video | The edited grade and timeline, with optional mixed AAC audio. Hardware-supported H.264 or HEVC; HEVC Main10 is available where the device supports it. |
| Original CinemaDNG + WAV | Original recorded RAW frames, capture metadata/calibration and source audio. Creative grades and timeline trims are not baked into this conversion. |
| CRAW Compact | A lossless desktop-style archive conversion of the source take. It preserves decoded source samples and ancillary recording data; it does not bake in the creative grade. |

The current Android MP4 export is SDR. HDR, ProRes, APV and DNx export are not part of this version.

## Requirements

- Android 11 (API 30) or newer.
- ARM64 or ARMv7 device.
- A Vulkan implementation that supports the formats used by the grading compute pipeline.

The grading renderer requires Vulkan. There is no CPU grading fallback for unsupported devices; the app reports the problem rather than silently switching to a different image pipeline.

## Build from source

You need the Android SDK, NDK 27.0.12077973, Rust/Cargo and the Android Rust targets:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
```

Set `sdk.dir` in `local.properties`, then build:

```sh
./gradlew :app:assembleDeviceTest
./gradlew :app:assembleRelease
```

The release build uses R8, resource shrinking and optimized native code. Without a configured release keystore, the build uses the standard debug signing key; that is suitable for local testing, not a production release.

To sign with your own key, set these environment variables before building:

```sh
export CRS_KEYSTORE=/absolute/path/to/release.jks
export CRS_KEY_ALIAS=your-key-alias
export CRS_KEYSTORE_PASSWORD=your-keystore-password
export CRS_KEY_PASSWORD=your-key-password
./gradlew :app:assembleRelease
```

Do not commit keystores or passwords to the repository.

## Documentation

The README is the user-facing overview. The files below contain detailed instructions and engineering notes:

| Document | What it covers |
|---|---|
| [Editor guide](docs/editor-ui.md) | Grading controls, scopes and interface behaviour. |
| [Projects and export](docs/projects-and-export.md) | Timeline model, playback, audio and video export. |
| [CRAW Compact conversion](docs/compact-conversion.md) | Archive conversion, verification and source-retention safeguards. |
| [CRAW RAW14 notes](docs/dcg14-craw.md) | 14-bit source handling and validation. |
| [RapidRAW engine](docs/rapidraw-engine.md) | Vulkan grading architecture and current validation status. |
| [Grading audit](docs/grading-audit.md) | Control and rendering parity notes. |
| [Pipeline benchmarks](docs/pipeline-benchmark.md) | Recorded performance measurements and their scope. |

Some files under `docs/` are engineering history, migration records or benchmark archives. They describe a particular checkpoint and should not be read as a promise that every historical implementation remains in the current app.

## Current limitations and validation

The app's Vulkan grading path has been checked with automated fixtures and tests on selected GPU families. That does not establish sustained real-footage playback or export speed on every Android device.

Native 30 fps playback and sustained export throughput have not been established for the current renderer. Performance depends on the phone's GPU, memory bandwidth, thermal state, source resolution and hardware video encoder. Do not treat synthetic shader timings as end-to-end playback or export frame rates.

Unsupported grading features in an imported grade are rejected rather than silently omitted. Original CinemaDNG/WAV conversion is source-preserving; it does not render the creative grade.

## How the Android app fits into the project

The Android app uses the shared CRAW format and the C++ Decoder/Encoder code. Its editing and grading layer is built around a Rust host and Vulkan compute pipeline. The desktop TUI is a separate application and does not share the Android renderer.

The format definition and cross-platform tools are maintained in the [Cinematic RAW Studio Spec](https://github.com/matthew777777/CinematicRAWStudio-Spec).

## Licenses and third-party code

The Android project includes components with different licenses. In particular, the RapidRAW grading component is AGPL-3.0, the RawLens MHC reference is GPL-3.0-or-later, and the CRAW libraries are Apache-2.0. See the bundled license texts, source snapshots and notices before redistributing builds or modified versions.

