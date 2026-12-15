> Historical checkpoint; superseded by the AI-free MHC/RapidRAW delivery in [rapidraw-engine.md](rapidraw-engine.md).

> Historical report: superseded by the current DualGreen/RapidRAW renderer. Removed-backend instructions, architecture and measurements below must not be used as current implementation or performance acceptance. See `docs/rcd-history-removal-2026-11-10.md`.


# MLV-App parity

> **Historical checkpoint.** This document records parity tests for the retired MLV-App processing backend. It is retained for engineering history and must not be used as current architecture or release acceptance. The app now uses the DualGreen/RapidRAW renderer; see [RapidRAW engine](rapidraw-engine.md).

The results below describe only the source pin, host build, Android build and test commands recorded at this checkpoint.

Grading and raw-stage tools are MLV-App's own code (`third_party/mlv-app`,
vendored unchanged from MLV-App c4357a3 by `tools/sync_mlvapp.sh`), with documented
patches in `tools/patches/mlv-app/`. Parity is measured on a real
CRAW frame, host build (MLV-App's release flags) against the app's Android
arm64 build on the phone.

## Image processing — `tests/mlvapp-parity/run.sh`

| stage | host vs Android (of 65535) |
|---|---|
| exposure, white balance, contrast, saturation, vibrance, toning, gradation and Hue-vs curves, sharpening, CA, vignette, base pipeline | 0 (bit-exact) |
| clarity, shadows/highlights, RBF denoise (recursive bilateral filter) | ≤ 13 in 0.01–0.02 % of samples (Apple libm vs bionic) |
| all stages together | ≤ 61 (< ¼ of an 8-bit step) |

Every stage is independent of the thread count.

## Raw-stage tools — `tests/mlvapp-parity/run_rawtools.sh take.craw`

Vertical stripes, bad pixels (auto/force), pattern noise and chroma smoothing
(2×2/3×3/5×5) are each bit-exact host vs Android, and the Android build is
deterministic for every case (1 vs 8 threads, and between runs).

Open issue (reported by the test, not gating): combinations after vertical
stripe correction differ host vs Android by up to 1 (bad pixels, pattern
noise) and up to 21–25 code values (chroma smoothing) of 1023, and the host
reference itself changed between runs for these combinations. The Android
result does not vary. Root cause not yet isolated.

## Vulkan grade — `adb shell am instrument -w -e headless true -e gpuparity true com.matthew.crs.test/com.matthew.crs.ProjectInstrumentation`

`app/src/main/shaders/mlv_grade.comp` is MLV-App's per-pixel loop
(`apply_processing_object`) in fp32, reading MLV-App's own tables (lookups
that run back to back are composed on the CPU — exact). The test runs the
same RCD frame through the shader and through MLV-App's CPU code, for each
stage alone, all stages together, and all-minus-one.

MLV-App computes some steps in double (exposure factor, white balance and
AgX matrix sums); Mali-G615 has no fp64 (`shaderFloat64=0`), so the shader
uses fp32, as RawLens does. Values that land next to an integer boundary
round differently by 1, which the steep gamma near black magnifies. Result
(Xiaomi 25080RABDG, 4080×2040 take): 0.06–1.6 % of pixels differ, mean
|diff| 0.0005–0.027, max 1–221 (of 65535). Gate: max ≤ 256, mean ≤ 0.05,
< 2 % of pixels — a porting error fails all three by orders of magnitude
(the `0003` bug showed max 62197, mean 75).

Not in the shader (the CPU path runs them): blur-based clarity and
shadows/highlights, gradient, LUT, film filter, grain, denoisers, CA
desaturation, sharpening, chroma separation, dual ISO.

## MLV-App bugs found

- `0001` Sharpen read an uninitialised pointer on the last row (`p_row` set
  instead of `n_row`); the last row changed with the thread count. Patched.
- `0002` Bad pixels were interpolated in place in a parallel loop; neighbouring
  bad pixels made the result depend on thread timing. Patched (sequential).
- `0003` Luma vs saturation indexed its 36000-entry table with
  `(uint16_t)(hsl[2] * 36000.0)`; hue vs luma can lift V above 1, so the
  index ran past the table (out-of-bounds read of the processing object).
  Found by the Vulkan parity test (saturated yellows came out with garbage
  saturation). Patched: the index stops at the last entry.
- Chroma smoothing (c4357a3): the UI passes `CS_2x2/3x3/5x5 = 1/2/3` to
  `chroma_smooth()`, which handles 2/3/5 — in MLV-App "2×2" does nothing and
  "3×3"/"5×5" run 2×2/3×3 (the test confirms method 1 is a no-op). The app
  runs the method each label names.
- Apple-only chroma-smoothing path (GCD) reads scratch memory it never wrote
  (results change with `MallocPreScribble`); the app uses the OpenMP path.

## Display transforms and highlight correction

See [grading audit](grading-audit.md) for complete UI/API coverage and the
Filament AgX / ACES 2.0 additions. Patch `0004` deliberately changes early
WB clipping and saturated-sensor neutral clipping (reconstruction off), plus neutral desaturation, and adds the
scene-linear display-transform hook. The older parity measurements above
predate this patch; host-vs-Android still compares the same patched code.

## Deliberate differences

- As-shot white balance: MLV-App maps the camera WB mode to preset kelvins;
  the app finds the kelvin/tint at which MLV-App renders the take's
  AsShotNeutral grey (MLV-App's own processing is the reference).
- Map-file bad pixels, focus pixels and dual ISO (Canon-specific), dark frame
  and deflicker (disabled in MLV-App) are not offered.
