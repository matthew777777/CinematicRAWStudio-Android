# Backlog

Requested features that are not built yet.

## Photo info screen: more RAW details

Requested 2026-12-17. The photo Info sheet shows resolution, sensor type, file size and capture settings. Add:

- [ ] **Previews:** how many the file holds, and the type of each (format and size, for example "JPEG 1920 × 1440").
- [ ] **CFA pattern:** the order of the color filters, for example RGGB, next to the sensor type. Quad Bayer needs to show its 4×4 layout, and X-Trans has a 6×6 one. Leave it out for files without a color filter.
- [ ] **Black and white level:** one number when all channels match, otherwise one per channel.
- [ ] **Derived bit depth:** worked out from the white level (1023 is 10-bit, 4095 is 12-bit, 16383 is 14-bit). Label it as derived: the file can store its samples in a larger container.
- [ ] **35 mm equivalent focal length:** show this in place of the real focal length, which says little on a phone (10 mm in the example). Read it from the EXIF tag `FocalLengthIn35mmFilm` (0xA405). When the file does not have it, show the real focal length, labeled as such.

Where to start:

- The sheet is in `photo/PhotosScreen.kt`. Its values come from `PhotoInfo` in `photo/RawPhoto.kt`, which parses JSON from `rapidraw-core/src/photo/`.
- The decoder already provides the CFA and both levels. Record the levels before `apply_scaling()` in `photo/mod.rs`, which can run while the file is opened.
- Previews need new work: the present preview search stops at the first one of a handy size, so it cannot count them.

## Photo quality: further Quad Bayer and lens work

Found 2026-12-19 while improving Quad Bayer photos (vivo V2454A test files).

- [ ] **Lateral chromatic aberration:** edges far from the center show cyan and yellow fringes (the church spire in `IMG_20261219_092006.dng`). The phone writes a `WarpRectilinear` opcode, but its coefficients are the identity, so it corrects nothing. Estimate how much red and blue are scaled about the center compared with green, by matching edges, and resample them, as RawTherapee's automatic CA correction does.
- [ ] **Noise-aware learned step:** the learned Quad Bayer step (`photo/quad.rs`, step 5) is trained on clean pictures plus some with shot noise. The DNG `NoiseProfile` tag gives each photo's real noise; picking filters by it would let the step denoise in the shadows and stay sharp in bright areas.
- [ ] **Sensitivity calibration per camera:** the sub-pixel gains are measured on every photo. Busy pictures have few flat areas to measure, which leaves the corners poorly measured. Keeping a running measurement per camera module (make, model, image size) would fix that.
