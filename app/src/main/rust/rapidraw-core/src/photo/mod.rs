// SPDX-License-Identifier: AGPL-3.0-or-later
// RAW photos from any camera: rawler decodes the file, then one tile at a time is
// demosaiced, highlight-recovered, colour-calibrated, scaled and turned upright, so a
// 50 MP photo never exists as a full-size float image. The calibration follows
// RapidRAW's decode/raw_processing.rs (github.com/CyberTimon/RapidRAW, b9f3419).
mod demosaic;
mod develop;
mod exposure;
mod ffi;
mod hgf;
mod views;
mod hot_pixels;
mod quad;

use demosaic::{Mosaic, Pattern, Scratch, mosaic_domain};
use develop::{Camera, Highlights};
use glam::Vec3;
use half::f16;
use rawler::{
    RawImageData,
    decoders::{Decoder, Orientation, RawDecodeParams},
    dng::opcodes::OpcodeStage,
    imgop::{Dim2, Point, Rect, matrix::FlatMatrix, raw::apply_linearization_table, xyz::Illuminant},
    rawimage::{RawImage, RawPhotometricInterpretation},
    rawsource::RawSource,
};
use rayon::prelude::*;

use crate::baseline_exposure::RawExposure;
use crate::color_space::{GamutCompression, fit_gamut, gamut_limits, srgb_to_working};
use crate::white_balance::WhiteBalance;

const HIGHLIGHT_HEADROOM: f32 = 1000.0;
/// Source pixels along one side of a tile.
const TILE: usize = 256;
/// Threads that develop one photo.
const WORKERS: usize = 6;

pub struct Photo {
    raw: RawImage,
    /// The picture area, in stored pixels.
    crop: Rect,
    orientation: Orientation,
    /// White balance gains of an RGB mosaic or RGB image.
    balance: Option<[f32; 3]>,
    calibration: Option<CameraToWorking>,
    floating: bool,
    pub info: Info,
    /// Quad Bayer sensitivities, measured the first time a size needs them.
    gains: std::sync::OnceLock<Option<std::sync::Arc<quad::SubGains>>>,
    /// Quad Bayer: where blocks are in reversed order; measured once.
    views: std::sync::OnceLock<Option<std::sync::Arc<views::Views>>>,
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Info {
    /// Upright full-resolution size.
    pub width: usize,
    pub height: usize,
    pub make: String,
    pub model: String,
    pub lens: String,
    pub sensor: &'static str,
    pub iso: Option<u32>,
    pub exposure_time: Option<f64>,
    pub aperture: Option<f64>,
    pub focal_length: Option<f64>,
    pub taken: Option<String>,
    pub temperature: f64,
    pub tint: f64,
    pub scene_referred: bool,
    pub dng_baseline: Option<f32>,
    pub highlight_preservation: f32,
}

struct CameraToWorking {
    matrix: [[f32; 4]; 3],
    compression: [Option<GamutCompression>; 3],
}

impl CameraToWorking {
    fn new(raw: &RawImage) -> Option<Self> {
        let color_matrix = as_shot_color(raw)
            .map(|(_, matrix)| matrix)
            .or_else(|| primary_color_matrix(raw).cloned())?;
        if color_matrix.len() % 3 != 0 || color_matrix.len() > 12 {
            return None;
        }
        let primaries = crate::white_balance::camera_to_working(&color_matrix, &camera_neutral(raw))?;
        let mut matrix = [[0.0f32; 4]; 3];
        for (channel, primary) in primaries.iter().enumerate() {
            for (row, value) in matrix.iter_mut().zip(primary) {
                row[channel] = *value;
            }
        }
        Some(Self { matrix, compression: gamut_limits(&primaries).map(GamutCompression::new) })
    }

    #[inline]
    fn pixel(&self, camera: &[f32]) -> [f32; 3] {
        let rgb = self.matrix.map(|row| row.iter().zip(camera).map(|(m, c)| m * c).sum::<f32>());
        fit_gamut(rgb, &self.compression)
    }

    fn camera(&self, wb: [f32; 3]) -> Camera {
        Camera {
            wb,
            matrix: self.matrix.map(|row| [row[0], row[1], row[2]]),
            compression: self.compression,
            clamp_limit: HIGHLIGHT_HEADROOM,
        }
    }
}

fn primary_color_matrix(raw: &RawImage) -> Option<&FlatMatrix> {
    raw.best_color_matrix().map(|(_, matrix)| matrix)
}

fn illuminant_color_matrix(raw: &RawImage, illuminant: Illuminant) -> Option<&FlatMatrix> {
    let profile = raw.as_shot_camera_profile()?;
    profile.color_matrix[profile.slot_of(illuminant)?].as_ref()
}

fn camera_neutral(raw: &RawImage) -> [f32; 4] {
    if raw.wb_coeffs[0].is_nan() { [1.0; 4] } else { raw.wb_coeffs.map(|c| 1.0 / c) }
}

fn as_shot_color(raw: &RawImage) -> Option<(WhiteBalance, FlatMatrix)> {
    let neutral = camera_neutral(raw);
    if let (Some(a), Some(d65)) =
        (illuminant_color_matrix(raw, Illuminant::A), illuminant_color_matrix(raw, Illuminant::D65))
    {
        return WhiteBalance::from_dual_illuminant_camera_neutral(a, d65, &neutral);
    }
    let matrix = primary_color_matrix(raw)?;
    WhiteBalance::from_camera_neutral(matrix, &neutral).map(|wb| (wb, matrix.clone()))
}

fn apply_opcodes(raw: &mut RawImage, stage: OpcodeStage) {
    if let Err(e) = raw.apply_opcode_list(stage) {
        log::warn!("DNG {stage} was not applied: {e}");
    }
}

fn swaps_axes(orientation: Orientation) -> bool {
    matches!(
        orientation,
        Orientation::Transpose | Orientation::Rotate90 | Orientation::Transverse | Orientation::Rotate270
    )
}

/// Where the stored pixel (`x`, `y`) of a `w` x `h` picture lands once upright.
fn upright(orientation: Orientation, w: usize, h: usize, x: usize, y: usize) -> (usize, usize) {
    match orientation {
        Orientation::Normal => (x, y),
        Orientation::HorizontalFlip => (w - 1 - x, y),
        Orientation::Rotate180 => (w - 1 - x, h - 1 - y),
        Orientation::VerticalFlip => (x, h - 1 - y),
        Orientation::Transpose => (y, x),
        Orientation::Rotate90 => (h - 1 - y, x),
        Orientation::Transverse => (h - 1 - y, w - 1 - x),
        Orientation::Rotate270 => (y, w - 1 - x),
    }
}

/// DNG DefaultCrop within the sensor's active area (raw_processing.rs, default_crop).
fn mosaic_crop(raw: &RawImage, domain: Rect) -> Rect {
    raw.crop_area
        .and_then(|crop| crop.intersect(&domain))
        .filter(|crop| !crop.is_empty())
        .unwrap_or(domain)
}

fn linear_crop(raw: &RawImage) -> Rect {
    let full = Rect::new(Point::zero(), raw.dim());
    raw.crop_area
        .or(raw.active_area)
        .filter(|crop| !crop.is_empty())
        .and_then(|crop| crop.intersect(&full))
        .unwrap_or(full)
}

fn is_mosaic(raw: &RawImage) -> bool {
    matches!(raw.photometric, RawPhotometricInterpretation::Cfa(_))
}

impl Photo {
    pub fn open(source: &RawSource) -> Result<Self, String> {
        let decoder = rawler::get_decoder(source).map_err(|e| format!("Not a RAW file this app can read: {e}"))?;
        let mut raw = decoder
            .raw_image(source, &RawDecodeParams::default(), false)
            .map_err(|e| format!("Cannot decode this RAW file: {e}"))?;
        raw.wb_coeffs = exposure::neutralize_wb_if_multiexposure(raw.wb_coeffs, source.buf());
        let (orientation, mut info) = describe(decoder.as_ref(), source, &raw);
        let floating = matches!(raw.data, RawImageData::Float(_));
        apply_opcodes(&mut raw, OpcodeStage::List1);
        let row = raw.width * raw.cpp;
        if let Some(table) = raw.linearization_table.take()
            && let RawImageData::Integer(samples) = &mut raw.data
        {
            apply_linearization_table(samples, row, &table);
        }
        hot_pixels::repair_hot_pixels(&mut raw);

        let calibration = CameraToWorking::new(&raw);
        let rgb = match &raw.photometric {
            RawPhotometricInterpretation::Cfa(config) =>
                raw.cpp == 1 && config.cfa.is_rgb() && config.cfa.unique_colors() == 3,
            _ => raw.cpp == 3,
        };
        let balance = (rgb && calibration.is_some() && is_mosaic(&raw)).then(|| {
            if raw.wb_coeffs[0].is_nan() { [1.0; 3] } else { std::array::from_fn(|c| raw.wb_coeffs[c]) }
        });
        let stored = matches!(raw.data, RawImageData::Integer(_)) && raw.dng_opcodes_2.is_none();
        let scale = |raw: &mut RawImage| -> Result<(), String> {
            raw.apply_scaling().map_err(|e| e.to_string())?;
            apply_opcodes(raw, OpcodeStage::List2);
            Ok(())
        };
        if balance.is_some() {
            if !(stored && demosaic::black_levels(&raw).is_some()) {
                scale(&mut raw)?;
            }
        } else if !(stored && raw.cpp == 3 && plain_levels(&raw).is_some()) {
            scale(&mut raw)?;
        }
        let mosaic = balance.and_then(|wb| Mosaic::new(&raw, wb)).map(|m| (m.pattern, m.domain()));
        info.sensor = match (&mosaic, raw.cpp, is_mosaic(&raw)) {
            (Some((Pattern::Bayer, _)), ..) => "Bayer",
            (Some((Pattern::Quad, _)), ..) => "Quad Bayer",
            (Some((Pattern::XTrans, _)), ..) => "X-Trans",
            (Some((Pattern::Nona, _)), ..) => "Nona Bayer",
            (Some((Pattern::Hexa, _)), ..) => "4 x 4 Bayer",
            (None, _, true) => "Other color filter",
            (None, 1, _) => "Monochrome",
            _ => "Full color",
        };
        let mut balance = balance;
        let crop = if let Some((_, domain)) = mosaic {
            mosaic_crop(&raw, domain)
        } else {
            if is_mosaic(&raw) {
                // A colour filter without a demosaic of its own (RGBE, very small files).
                if matches!(raw.data, RawImageData::Integer(_)) {
                    scale(&mut raw)?;
                }
                let domain = mosaic_domain(&raw);
                raw = raw.linearize().map_err(|e| format!("This sensor's color filter is not supported: {e}"))?;
                log::info!("Generic demosaic of {domain:?}");
                balance = None;
            }
            if !matches!(raw.cpp, 1 | 3 | 4) || (raw.cpp == 4 && calibration.is_none()) {
                return Err(format!("RAW files with {} color channels are not supported", raw.cpp));
            }
            linear_crop(&raw)
        };
        (info.width, info.height) =
            if swaps_axes(orientation) { (crop.d.h, crop.d.w) } else { (crop.d.w, crop.d.h) };
        Ok(Self { raw, crop, orientation, balance, calibration, floating, info, gains: Default::default(), views: Default::default() })
    }

    /// Upright size with a long edge of at most `max_edge` (0: full size).
    pub fn size(&self, max_edge: usize) -> (usize, usize) {
        let (w, h) = (self.info.width, self.info.height);
        let long = w.max(h);
        if max_edge == 0 || long <= max_edge {
            return (w, h);
        }
        let scale = max_edge as f64 / long as f64;
        let fit = |v: usize| ((v as f64 * scale).round() as usize).max(1);
        (fit(w), fit(h))
    }

    /// Develops at `width` x `height` (from [`Self::size`]) in scene-linear working-space
    /// RGBA16F. `sink` receives upright rectangles: x, y, width, height, pixels.
    pub fn develop(
        &self, width: usize, height: usize,
        mut sink: impl FnMut(usize, usize, usize, usize, &[u16]) -> Result<(), String>,
    ) -> Result<(), String> {
        let (ow, oh) = if swaps_axes(self.orientation) { (height, width) } else { (width, height) };
        if ow == 0 || oh == 0 || ow > self.crop.d.w || oh > self.crop.d.h {
            return Err("Photos are developed at their own size or smaller".into());
        }
        let source = Source::new(self, ow)?;
        let (sx, sy) = (source.crop.d.w as f64 / ow as f64, source.crop.d.h as f64 / oh as f64);
        let side = if matches!(&source.pixels, Pixels::Mosaic(m) if m.is_learned()) { 2 * TILE } else { TILE };
        let (tw, th) = (((side as f64 / sx) as usize).max(16), ((side as f64 / sy) as usize).max(16));
        let tiles: Vec<(usize, usize)> =
            (0..oh).step_by(th).flat_map(|y| (0..ow).step_by(tw).map(move |x| (x, y))).collect();
        // A worker's buffers take over 10 MB: few workers, and buffers that are reused.
        let workers = rayon::current_num_threads().clamp(1, WORKERS);
        let pool = rayon::ThreadPoolBuilder::new().num_threads(workers).build().map_err(|e| e.to_string())?;
        let spare = std::sync::Mutex::new(Vec::new());
        for batch in tiles.chunks(4 * workers) {
            let done: Vec<_> = pool.install(|| batch
                .par_iter()
                .map(|&(x, y)| {
                    let mut scratch = spare.lock().unwrap().pop().unwrap_or_else(Scratch::new);
                    let (w, h) = (tw.min(ow - x), th.min(oh - y));
                    let pixels = source.tile(&mut scratch, [x, y, w, h], (sx, sy), (ow, oh));
                    spare.lock().unwrap().push(scratch);
                    self.turn(&pixels, [x, y, w, h], (ow, oh))
                })
                .collect());
            for (x, y, w, h, words) in done {
                sink(x, y, w, h, &words)?;
            }
        }
        Ok(())
    }

    fn turn(&self, pixels: &[[f32; 3]], [x, y, w, h]: [usize; 4], (ow, oh): (usize, usize)) -> (usize, usize, usize, usize, Vec<u16>) {
        let a = upright(self.orientation, ow, oh, x, y);
        let b = upright(self.orientation, ow, oh, x + w - 1, y + h - 1);
        let (left, top) = (a.0.min(b.0), a.1.min(b.1));
        let (tw, th) = (a.0.max(b.0) - left + 1, a.1.max(b.1) - top + 1);
        let mut words = vec![f16::ONE.to_bits(); tw * th * 4];
        for (i, pixel) in pixels.iter().enumerate() {
            let (px, py) = upright(self.orientation, ow, oh, x + i % w, y + i / w);
            let at = ((py - top) * tw + px - left) * 4;
            for c in 0..3 {
                words[at + c] = f16::from_f32(pixel[c]).to_bits();
            }
        }
        (left, top, tw, th, words)
    }
}

/// Black and white level per channel when they are the same for every pixel.
fn plain_levels(raw: &RawImage) -> Option<[[f32; 2]; 3]> {
    let black = &raw.blacklevel;
    if black.cpp != 3 || black.width != 1 || black.height != 1
        || black.delta_h.iter().chain(&black.delta_v).any(|d| d.n != 0) {
        return None;
    }
    let area = Rect::new(Point::zero(), raw.dim());
    let white = |c: usize| raw.whitelevel.0.get(c).or(raw.whitelevel.0.first()).map(|&w| w as f32);
    let mut levels = [[0.0; 2]; 3];
    for (c, level) in levels.iter_mut().enumerate() {
        let black = black.level(0, 0, c, area);
        *level = [black, 1.0 / (white(c)? - black).max(1.0)];
    }
    Some(levels)
}

enum Pixels<'a> {
    Mosaic(Mosaic<'a>),
    /// The highlight model itself is fine enough: thumbnails.
    Binned,
    /// RGB data with white balance gains and levels, or scaled data of any channel count.
    Stored([[f32; 2]; 3]),
}

/// Pixels to develop from: the photo itself, or a binned copy where that has enough of them.
struct Source<'a> {
    photo: &'a Photo,
    pixels: Pixels<'a>,
    crop: Rect,
    /// Where the highlight model's pixel 0 is.
    origin: Point,
    highlights: Option<Highlights>,
}

impl<'a> Source<'a> {
    fn new(photo: &'a Photo, out_width: usize) -> Result<Self, String> {
        let raw = &photo.raw;
        if let (Some(wb), Some(calibration)) = (photo.balance, &photo.calibration) {
            let mosaic = Mosaic::new(raw, wb).ok_or("Unsupported color filter")?;
            let camera = calibration.camera(wb);
            let shift = develop::shift(&camera, mosaic.floor());
            let (domain, size) = (mosaic.domain(), mosaic.pattern.bin());
            let (model, dim) = mosaic.bin();
            let reduced = |origin: (usize, usize), by: usize, limit: Dim2| {
                let x = (photo.crop.p.x - domain.p.x).saturating_sub(origin.0).div_ceil(by);
                let y = (photo.crop.p.y - domain.p.y).saturating_sub(origin.1).div_ceil(by);
                let (w, h) = ((photo.crop.d.w / by).min(limit.w - x), (photo.crop.d.h / by).min(limit.h - y));
                Rect::new(Point::new(x, y), Dim2::new(w, h))
            };
            if photo.crop.d.w / size >= out_width && dim.w > 1 && dim.h > 1 {
                let crop = reduced((0, 0), size, dim);
                if crop.d.w >= out_width {
                    let highlights = Highlights::new(model, dim.w, dim.h, 1.0, camera, shift);
                    return Ok(Self { photo, pixels: Pixels::Binned, crop, origin: Point::zero(), highlights: Some(highlights) });
                }
            }
            let gains = matches!(mosaic.pattern, Pattern::Quad | Pattern::Nona | Pattern::Hexa).then(|| photo.gains.get_or_init(|| mosaic.measure_gains()).clone()).flatten();
            let mosaic = mosaic.with_gains(gains);
            let views = (mosaic.pattern == Pattern::Quad).then(|| photo.views.get_or_init(|| mosaic.measure_views()).clone()).flatten();
            let mosaic = mosaic.with_views(views);
            if photo.crop.d.w / 2 >= out_width
                && let Some(half) = mosaic.quad_to_bayer()
            {
                let crop = reduced(mosaic.quad_origin(), 2, half.domain().d);
                if crop.d.w >= out_width {
                    let highlights = Highlights::new(model, dim.w, dim.h, size as f32 / 2.0, camera, shift).without_pixels();
                    return Ok(Self { photo, pixels: Pixels::Mosaic(half), crop, origin: Point::zero(), highlights: Some(highlights) });
                }
            }
            let highlights = Highlights::new(model, dim.w, dim.h, size as f32, camera, shift).without_pixels();
            return Ok(Self { photo, pixels: Pixels::Mosaic(mosaic), crop: photo.crop, origin: domain.p, highlights: Some(highlights) });
        }
        let levels = match raw.data {
            RawImageData::Integer(_) => plain_levels(raw).ok_or("Image data was not scaled")?,
            RawImageData::Float(_) => [[0.0, 1.0]; 3],
        };
        Ok(Self { photo, pixels: Pixels::Stored(levels), crop: photo.crop, origin: photo.crop.p, highlights: None })
    }

    /// Output rectangle `x, y, w, h`, every pixel the mean of the source area it covers.
    fn tile(&self, scratch: &mut Scratch, [x, y, w, h]: [usize; 4], (sx, sy): (f64, f64), (ow, oh): (usize, usize)) -> Vec<[f32; 3]> {
        let (cw, ch) = (self.crop.d.w, self.crop.d.h);
        if (ow, oh) == (cw, ch) {
            return self.read(scratch, Rect::new(Point::new(x, y), Dim2::new(w, h)));
        }
        let cover = |from: usize, count: usize, scale: f64, limit: usize| {
            let first = (from as f64 * scale).floor() as usize;
            let last = (((from + count) as f64 * scale).ceil() as usize).min(limit);
            let spans: Vec<(usize, Vec<f32>)> = (from..from + count)
                .map(|i| {
                    let (a, b) = (i as f64 * scale, (i + 1) as f64 * scale);
                    let (start, end) = (a.floor() as usize, (b.ceil() as usize).min(limit));
                    let weights = (start..end)
                        .map(|p| (((p + 1) as f64).min(b) - (p as f64).max(a)).max(0.0) as f32)
                        .collect();
                    (start - first, weights)
                })
                .collect();
            (first, last - first, spans)
        };
        let (x0, cols, across) = cover(x, w, sx, cw);
        let (y0, rows, down) = cover(y, h, sy, ch);
        let data = self.read(scratch, Rect::new(Point::new(x0, y0), Dim2::new(cols, rows)));
        let mut out = vec![[0.0f32; 3]; w * h];
        for (row, (top, weights_y)) in out.chunks_exact_mut(w).zip(&down) {
            for (pixel, (left, weights_x)) in row.iter_mut().zip(&across) {
                let mut sum = [0.0f32; 3];
                let mut total = 0.0;
                for (j, wy) in weights_y.iter().enumerate() {
                    for (p, wx) in data[(top + j) * cols + left..].iter().zip(weights_x) {
                        let weight = wx * wy;
                        total += weight;
                        for c in 0..3 {
                            sum[c] += weight * p[c];
                        }
                    }
                }
                *pixel = sum.map(|v| v / total.max(1e-9));
            }
        }
        out
    }

    /// Scene-linear working-space colour of `rect`, relative to the crop.
    fn read(&self, scratch: &mut Scratch, rect: Rect) -> Vec<[f32; 3]> {
        let (left, top) = (self.crop.p.x + rect.p.x, self.crop.p.y + rect.p.y);
        let mut out = vec![[0.0f32; 3]; rect.d.w * rect.d.h];
        match &self.pixels {
            Pixels::Mosaic(mosaic) => mosaic.demosaic(scratch, Rect::new(Point::new(left, top), rect.d), &mut out),
            Pixels::Binned => {
                let (data, stride) = self.highlights.as_ref().expect("binned photos have a model").model();
                for (y, row) in out.chunks_exact_mut(rect.d.w).enumerate() {
                    let start = (top + y) * stride + left;
                    row.copy_from_slice(&data[start..start + rect.d.w]);
                }
            }
            Pixels::Stored(levels) => {
                let (raw, channels) = (&self.photo.raw, self.photo.raw.cpp);
                for (y, row) in out.chunks_exact_mut(rect.d.w).enumerate() {
                    for (x, pixel) in row.iter_mut().enumerate() {
                        let at = ((top + y) * raw.width + left + x) * channels;
                        let mut p = [0.0f32; 4];
                        for (c, p) in p.iter_mut().enumerate().take(channels) {
                            *p = match &raw.data {
                                RawImageData::Integer(data) => (data[at + c] as f32 - levels[c][0]) * levels[c][1],
                                RawImageData::Float(data) => data[at + c],
                            };
                        }
                        *pixel = self.photo.plain(&p[..channels]);
                    }
                }
                return out;
            }
        }
        if let Some(highlights) = &self.highlights {
            for (i, pixel) in out.iter_mut().enumerate() {
                let (x, y) = (left + i % rect.d.w - self.origin.x, top + i / rect.d.w - self.origin.y);
                *pixel = highlights.developed(x, y, *pixel);
            }
        }
        out
    }
}

impl Photo {
    /// Monochrome, demosaiced and uncalibrated files (the end of develop_raw_image upstream).
    fn plain(&self, p: &[f32]) -> [f32; 3] {
        if p.len() == 1 {
            return [p[0].clamp(0.0, HIGHLIGHT_HEADROOM); 3];
        }
        let camera = self.calibration.as_ref().map_or([p[0], p[1], p[2]], |m| m.pixel(p));
        let [r, g, b] = camera.map(|c| c.max(0.0));
        let recovered = Vec3::from_array(if self.floating { [r, g, b] } else { recover_clipped_pixel(r, g, b) });
        let rgb = if self.calibration.is_some() { recovered } else { srgb_to_working() * recovered };
        rgb.clamp(Vec3::ZERO, Vec3::splat(HIGHLIGHT_HEADROOM)).to_array()
    }
}

fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn smootherstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * t * (t * (t * 6.0 - 15.0) + 10.0)
}

fn recover_clipped_pixel(r: f32, g: f32, b: f32) -> [f32; 3] {
    let peak = r.max(g).max(b);
    if peak <= 0.50 {
        return [r, g, b];
    }
    let mut g = g;
    let blend = smootherstep(0.50, 1.5, peak);
    let magenta = (r.min(b) - g).max(0.0);
    if magenta > 0.0 {
        let target = r.min(b) * 0.80 + ((r + b) * 0.5) * 0.20;
        g += (target - g).max(0.0) * blend * smoothstep(0.0, 0.25, magenta / peak);
    }
    g += (r.min(b) - g).max(0.0) * blend;
    let peak = r.max(g).max(b);
    let low = r.min(g).min(b);
    let knee = smoothstep(0.50, 1.5, peak);
    if knee <= 0.0 {
        return [r, g, b];
    }
    let neutrality = (low / peak.max(1e-5)).clamp(0.0, 1.0);
    let burn = smoothstep(0.60, 3.0, peak);
    let fade = (knee * (neutrality * 0.85 + burn * 0.15)).clamp(0.0, 1.0);
    let fade = fade * fade * (3.0 - 2.0 * fade);
    [r, g, b].map(|v| v * (1.0 - fade) + peak * fade)
}

fn orientation_of(decoder: &dyn Decoder, source: &RawSource) -> Orientation {
    decoder
        .raw_metadata(source, &RawDecodeParams::default())
        .ok()
        .and_then(|metadata| metadata.exif.orientation)
        .and_then(Orientation::from_u16)
        .unwrap_or(Orientation::Normal)
}

fn describe(decoder: &dyn Decoder, source: &RawSource, raw: &RawImage) -> (Orientation, Info) {
    let mono = raw.cpp == 1 && !is_mosaic(raw);
    let exposure: RawExposure = exposure::read(decoder, source, mono);
    let wb = (!mono).then(|| as_shot_color(raw)).flatten().map_or_else(WhiteBalance::reference, |(wb, _)| wb);
    let metadata = decoder.raw_metadata(source, &RawDecodeParams::default()).ok();
    let exif = metadata.as_ref().map(|m| &m.exif);
    let ratio = |n: f64, d: f64| (d != 0.0 && n.is_finite()).then_some(n / d).filter(|v| *v > 0.0);
    let info = Info {
        width: 0,
        height: 0,
        make: raw.clean_make.clone(),
        model: raw.clean_model.clone(),
        lens: metadata.as_ref().and_then(|m| m.lens.as_ref()).map(|l| l.lens_name.clone())
            .or_else(|| exif?.lens_model.clone()).unwrap_or_default().trim_end_matches('\0').trim().into(),
        sensor: "",
        iso: exif.and_then(|e| e.iso_speed_ratings.map(u32::from).filter(|&v| v != 0 && v != 65535)
            .or(e.iso_speed).or(e.recommended_exposure_index)),
        exposure_time: exif.and_then(|e| e.exposure_time).and_then(|v| ratio(v.n as f64, v.d as f64)),
        aperture: exif.and_then(|e| e.fnumber).and_then(|v| ratio(v.n as f64, v.d as f64)),
        focal_length: exif.and_then(|e| e.focal_length).and_then(|v| ratio(v.n as f64, v.d as f64)),
        taken: exif.and_then(|e| e.date_time_original.clone().or_else(|| e.create_date.clone()))
            .map(|v| v.trim_end_matches('\0').trim().to_string()),
        temperature: wb.temperature,
        tint: wb.tint,
        scene_referred: exposure.scene_referred,
        dng_baseline: exposure.dng_baseline,
        highlight_preservation: exposure.highlight_preservation,
    };
    let orientation = metadata
        .and_then(|m| m.exif.orientation)
        .and_then(Orientation::from_u16)
        .unwrap_or(Orientation::Normal);
    (orientation, info)
}

/// A JPEG inside a RAW file and the EXIF orientation it is shown with.
pub struct EmbeddedJpeg {
    pub offset: usize,
    pub width: usize,
    pub height: usize,
    pub orientation: u16,
}

/// Size of the baseline or progressive colour JPEG at the start of `data`. Lossless
/// JPEG (the RAW data of many cameras) and chance matches are not pictures.
fn jpeg_size(data: &[u8]) -> Option<(usize, usize)> {
    let mut at = 2;
    for _ in 0..64 {
        while data.get(at) == Some(&0xff) && data.get(at + 1) == Some(&0xff) {
            at += 1;
        }
        let head = data.get(at..at + 4)?;
        let length = u16::from_be_bytes([head[2], head[3]]) as usize;
        if head[0] != 0xff || length < 2 {
            return None;
        }
        match head[1] {
            0xc0..=0xc2 => {
                let frame = data.get(at + 4..at + 10)?;
                let (height, width) = (u16::from_be_bytes([frame[1], frame[2]]), u16::from_be_bytes([frame[3], frame[4]]));
                return (frame[0] == 8 && frame[5] == 3 && width > 0 && height > 0).then_some((width as usize, height as usize));
            }
            0xc4 | 0xdb | 0xdd | 0xe0..=0xef | 0xfe => at += 2 + length,
            _ => return None,
        }
    }
    None
}

/// The smallest picture the camera stored with at least `min_edge` pixels on its long
/// side, else the largest. Only found, not decoded: a full-size one takes over 100 MB.
pub fn embedded_jpeg(source: &RawSource, min_edge: usize) -> Option<EmbeddedJpeg> {
    let data = source.buf();
    let mut found: Vec<(usize, usize, usize)> = Vec::new();
    let mut at = 0;
    // Cameras put previews before the RAW data. Once one of a handy size is found,
    // only look a little further: reading a whole 70 MB file for each tile is slow.
    let mut end = data.len();
    while let Some(next) = data[at..end].iter().position(|&b| b == 0xff) {
        at += next;
        if data.get(at + 1) == Some(&0xd8) && data.get(at + 2) == Some(&0xff)
            && let Some((width, height)) = jpeg_size(&data[at..])
        {
            found.push((at, width, height));
            if (min_edge..=2560).contains(&width.max(height)) { end = end.min(at + (4 << 20)); }
        }
        at += 1;
    }
    // Many of one size are the tiles of a lossy DNG.
    let tile = |w: usize, h: usize| found.iter().filter(|f| (f.1, f.2) == (w, h)).count() > 3;
    let pictures = found.iter().copied().filter(|&(_, w, h)| w.max(h) >= 320 && !tile(w, h));
    let (offset, width, height) = pictures.clone().filter(|f| f.1.max(f.2) >= min_edge).min_by_key(|f| f.1 * f.2)
        .or_else(|| pictures.max_by_key(|f| f.1 * f.2))?;
    let decoder = rawler::get_decoder(source).ok()?;
    let orientation = match orientation_of(decoder.as_ref(), source) {
        Orientation::Normal => 1,
        Orientation::HorizontalFlip => 2,
        Orientation::Rotate180 => 3,
        Orientation::VerticalFlip => 4,
        Orientation::Transpose => 5,
        Orientation::Rotate90 => 6,
        Orientation::Transverse => 7,
        Orientation::Rotate270 => 8,
    };
    Some(EmbeddedJpeg { offset, width, height, orientation })
}

#[doc(hidden)]
pub mod bench {
    //! Quad Bayer quality on known pictures, for the photo-develop tool and the tests.
    use super::*;

    /// A square pattern (rawler reads 16 letters as 2 x 8).
    fn cfa(pattern: &str) -> rawler::cfa::CFA {
        let side = pattern.len().isqrt();
        rawler::cfa::CFA::try_new_with_size(pattern, side, side).expect("pattern")
    }

    /// Mosaics a linear RGB picture and reconstructs it.
    pub fn round_trip(picture: &[[f32; 3]], width: usize, height: usize, pattern: &str, noise: f32) -> Vec<[f32; 3]> {
        let cfa = cfa(pattern);
        let data = picture.iter().enumerate().map(|(i, p)| p[cfa.color_at(i / width, i % width)]).collect();
        mosaic(data, width, height, pattern, noise)
    }

    /// White balanced camera RGB of `rect` of a RAW file (in stored pixels), and the
    /// largest Quad Bayer sensitivity correction; `binned`: from the half size mosaic.
    pub fn develop(path: &std::path::Path, rect: [usize; 4], gains: bool, binned: bool) -> Result<(Vec<[f32; 3]>, f32), String> {
        let source = RawSource::new(path).map_err(|e| e.to_string())?;
        let photo = Photo::open(&source)?;
        let wb = photo.balance.ok_or("not a mosaic")?;
        let mut mosaic = Mosaic::new(&photo.raw, wb).ok_or("not a mosaic")?;
        let measured = mosaic.measure_gains();
        let largest = measured.as_ref().map_or(0.0, |g| g.largest);
        if gains {
            mosaic = mosaic.with_gains(measured);
            let views = mosaic.measure_views();
            mosaic = mosaic.with_views(views);
        }
        let [x, y, w, h] = rect;
        let mut out = vec![[0.0; 3]; w * h];
        if binned {
            let half = mosaic.quad_to_bayer().ok_or("not quad")?;
            let (ox, oy) = mosaic.quad_origin();
            let (hw, hh) = (w / 2, h / 2);
            let mut small = vec![[0.0; 3]; hw * hh];
            let p = mosaic.domain().p;
            half.demosaic(&mut Scratch::new(), Rect::new(Point::new((x - p.x - ox) / 2, (y - p.y - oy) / 2), Dim2::new(hw, hh)), &mut small);
            for (i, o) in out.iter_mut().enumerate() {
                *o = small[((i / w) / 2).min(hh - 1) * hw + ((i % w) / 2).min(hw - 1)];
            }
        } else {
            mosaic.demosaic(&mut Scratch::new(), Rect::new(Point::new(x, y), Dim2::new(w, h)), &mut out);
        }
        Ok((out, largest))
    }

    /// Turns the network on or off, to compare; false when the device cannot run it.
    pub fn network(on: bool) -> bool {
        super::hgf::ENABLED.store(on, std::sync::atomic::Ordering::Relaxed);
        super::hgf::available()
    }

    /// Turns the learned Quad Bayer step on or off, to compare.
    pub fn learned(on: bool) {
        super::quad::LEARNED.store(on, std::sync::atomic::Ordering::Relaxed);
    }

    pub fn mosaic(data: Vec<f32>, width: usize, height: usize, pattern: &str, noise: f32) -> Vec<[f32; 3]> {
        let mosaic = Mosaic::of(data, width, height, &cfa(pattern), noise).expect("pattern");
        let mut out = vec![[0.0; 3]; width * height];
        mosaic.demosaic(&mut Scratch::new(), Rect::new(Point::zero(), Dim2::new(width, height)), &mut out);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::{bench::round_trip, jpeg_size};

    #[test]
    fn finds_pictures_but_not_raw_data() {
        let jpeg = |sof: u8, bits: u8, parts: u8| {
            [&[0xff, 0xd8, 0xff, 0xdb, 0, 4, 1, 2, 0xff, sof, 0, 17, bits, 0x04, 0, 0x06, 0, parts][..], &[0; 20]].concat()
        };
        assert_eq!(jpeg_size(&jpeg(0xc0, 8, 3)), Some((1536, 1024)));
        assert_eq!(jpeg_size(&jpeg(0xc3, 14, 2)), None); // lossless RAW
        assert_eq!(jpeg_size(&jpeg(0xc0, 8, 1)), None);
        assert_eq!(jpeg_size(&[0xff, 0xd8, 0xff]), None);
    }

    const QUAD: &str = "RRGGRRGGGGBBGGBB";
    const QUAD_SHIFTED: &str = "GBBGRGGRRGGRGBBG";

    fn worst(picture: &[[f32; 3]], pattern: &str, size: usize, border: usize) -> f32 {
        let out = round_trip(picture, size, size, pattern, 0.0);
        let mut worst = 0.0f32;
        for y in border..size - border {
            for x in border..size - border {
                for c in 0..3 {
                    worst = worst.max((out[y * size + x][c] - picture[y * size + x][c]).abs());
                }
            }
        }
        worst
    }

    /// No grid on an even, coloured surface, up to the edges, at any position of the filter.
    #[test]
    fn quad_bayer_keeps_flat_colour() {
        let picture = vec![[0.5, 0.3, 0.1]; 128 * 128];
        for pattern in [QUAD, QUAD_SHIFTED] {
            let error = worst(&picture, pattern, 128, 0);
            assert!(error < 2e-3, "{pattern}: {error}");
        }
    }

    /// Smooth shading comes back; misplaced colours would show as steps.
    #[test]
    fn quad_bayer_keeps_gradients() {
        let picture: Vec<[f32; 3]> = (0..128 * 128)
            .map(|i| {
                let (x, y) = ((i % 128) as f32 / 128.0, (i / 128) as f32 / 128.0);
                [0.2 + 0.4 * x, 0.3 + 0.3 * y, 0.6 - 0.3 * x]
            })
            .collect();
        for pattern in [QUAD, QUAD_SHIFTED] {
            let error = worst(&picture, pattern, 128, 8);
            assert!(error < 0.01, "{pattern}: {error}");
        }
    }
}
