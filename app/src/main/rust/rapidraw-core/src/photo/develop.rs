// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from RapidRAW (github.com/CyberTimon/RapidRAW, b9f3419) src-tauri/src/decode/develop/cpu.rs:
// highlight reconstruction, modelled on a binned copy so that a photo can be developed in pieces.
use rayon::prelude::*;

use crate::color_space::{GamutCompression, fit_gamut};
use super::smoothstep;

const FILL_SUPPORT_DIVISOR: f32 = 28.0;
const PLATEAU_SHARE: u32 = 5000;
const SAMPLE_BAND_PX: u32 = 24;
const SOFT_THRESHOLD: f32 = 0.90;
const MIN_SAMPLE_LEVEL: f32 = 0.2;
const ITERATIONS: usize = 3;
const FULL_CLIP_CHROMA: f32 = 0.35;
const HEADROOM_FADE: f32 = 0.3;
const FILL_SPREAD_START: f32 = 0.25;
const FILL_SPREAD_END: f32 = 0.6;
const FILL_STRENGTH: f32 = 0.5;
const FILL_SAMPLE_SPREAD: f32 = 0.25;
const LEVEL_BINS: usize = 2048;
const LEVEL_LOW: f32 = 0.75;
const LEVEL_HIGH: f32 = 1.25;
const PLATEAU_RATIO: f32 = 8.0;
const BLOWN: u8 = 8;
const CLIP_THRESHOLD: f32 = 0.985;
const DARK_SPAN: f32 = 8.0;

#[derive(Clone, Copy)]
pub struct Camera {
    pub wb: [f32; 3],
    pub matrix: [[f32; 3]; 3],
    pub compression: [Option<GamutCompression>; 3],
    pub clamp_limit: f32,
}

/// The level below which noise is folded into the black point (Finish::shift upstream).
pub fn shift(camera: &Camera, floor: [f32; 3]) -> f32 {
    camera
        .matrix
        .iter()
        .map(|row| {
            (0..3)
                .map(|c| (row[c] * floor[c] / camera.wb[c]).powi(2))
                .sum::<f32>()
                .sqrt()
        })
        .fold(0.0, f32::max)
}

#[derive(Clone, Copy, Default)]
struct Cell {
    weight: [f32; 3],
    offset: [f32; 3],
}

struct Grid {
    width: usize,
    height: usize,
    data: Vec<[f32; 3]>,
}

impl Grid {
    #[inline]
    fn sample(&self, x: f32, y: f32) -> [f32; 3] {
        let x = x.clamp(0.0, (self.width - 1) as f32);
        let y = y.clamp(0.0, (self.height - 1) as f32);
        let x0 = x as usize;
        let y0 = y as usize;
        let x1 = (x0 + 1).min(self.width - 1);
        let y1 = (y0 + 1).min(self.height - 1);
        let fx = x - x0 as f32;
        let fy = y - y0 as f32;
        let a = self.data[y0 * self.width + x0];
        let b = self.data[y0 * self.width + x1];
        let c = self.data[y1 * self.width + x0];
        let d = self.data[y1 * self.width + x1];
        std::array::from_fn(|i| {
            let top = a[i] + (b[i] - a[i]) * fx;
            let bottom = c[i] + (d[i] - c[i]) * fx;
            top + (bottom - top) * fy
        })
    }
}

#[inline]
fn cube_root(v: f32) -> f32 {
    v.max(0.0).cbrt()
}

#[inline]
fn opposed(roots: &[f32; 3], c: usize) -> f32 {
    let m = 0.5 * (roots[(c + 1) % 3] + roots[(c + 2) % 3]);
    m * m * m
}

pub struct Highlights {
    data: Vec<[f32; 3]>,
    width: usize,
    height: usize,
    /// Photo pixels per model pixel.
    step: f32,
    camera: Camera,
    neutral: [f32; 3],
    shift: f32,
    clips: [f32; 3],
    thresholds: [f32; 3],
    softs: [f32; 3],
    cell: usize,
    offsets: Option<Grid>,
    chroma: Option<Grid>,
}

impl Highlights {
    /// Frees the pixels the model was made from: only its grids are sampled from here on.
    pub fn without_pixels(mut self) -> Self {
        self.data = Vec::new();
        self
    }

    /// The white balanced camera RGB the model was made from, and its row length.
    pub fn model(&self) -> (&[[f32; 3]], usize) {
        (&self.data, self.width)
    }

    /// `data`: white balanced camera RGB, one pixel for every `step` x `step` photo pixels.
    pub fn new(data: Vec<[f32; 3]>, width: usize, height: usize, step: f32, camera: Camera, shift: f32) -> Self {
        let neutral = camera.wb.map(|c| 1.0 / c);
        let levels = clip_levels(
            &data,
            neutral,
            (width * height / PLATEAU_SHARE as usize).max(64),
        );
        let clips: [f32; 3] = std::array::from_fn(|c| camera.wb[c] * levels[c]);
        let cell = (width.max(height) / 1024).clamp(1, 8);
        let mut highlights = Self {
            data,
            width,
            height,
            step,
            camera,
            neutral,
            shift,
            clips,
            thresholds: clips.map(|c| c * CLIP_THRESHOLD),
            softs: clips.map(|c| c * SOFT_THRESHOLD),
            cell,
            offsets: None,
            chroma: None,
        };

        let gw = width.div_ceil(cell);
        let gh = height.div_ceil(cell);
        let mut cells = vec![0u8; gw * gh];
        cells
            .par_chunks_exact_mut(gw)
            .enumerate()
            .for_each(|(gy, row)| {
                for y in gy * cell..((gy + 1) * cell).min(height) {
                    for (x, p) in highlights.data[y * width..(y + 1) * width].iter().enumerate() {
                        let blown = if highlights.full_blend(*p) > 0.0 {
                            BLOWN
                        } else {
                            0
                        };
                        row[x / cell] |= highlights.mask_bits(*p) | blown;
                    }
                }
            });
        if cells.par_iter().all(|&bits| bits & 7 == 0) {
            return highlights;
        }
        let band = dilate(&cells, gw, gh, (SAMPLE_BAND_PX as usize).div_ceil(cell));

        let lo = clips.map(|c| c * MIN_SAMPLE_LEVEL);
        let base = highlights.gather(&band, gw, 7, |target, channels, x, y| {
            let p = highlights.data[y * width + x];
            let in_range = |c: usize| p[c] > lo[c] && p[c] < highlights.thresholds[c];
            let mut usable = channels & (0..3).fold(0, |bits, c| bits | (in_range(c) as u8) << c);
            if usable != 0 {
                usable &= !highlights.near_mask(x, y);
            }
            if usable == 0 {
                return;
            }
            let roots = p.map(cube_root);
            for c in (0..3).filter(|c| usable & (1 << c) != 0) {
                let level = p[c] * (1.0 / clips[c]);
                let w = level * level;
                target.weight[c] += w;
                target.offset[c] += w * (p[c] - opposed(&roots, c));
            }
        });
        highlights.offsets = Some(push_pull(base, gw, gh, 0.25 * (cell * cell) as f32));

        if cells.par_iter().any(|&bits| bits & BLOWN != 0) {
            let base = highlights.gather(&band, gw, BLOWN, |target, _, x, y| {
                let observed = highlights.data[y * width + x];
                if highlights.mask_bits(observed).count_ones() != 1 || highlights.near_blown(x, y) {
                    return;
                }
                let p = highlights.rebuild(highlights.cell_coord(x), highlights.cell_coord(y), observed);
                if p.iter().any(|&v| v <= 0.0) {
                    return;
                }
                let rg = (p[0] / p[1]).ln();
                let bg = (p[2] / p[1]).ln();
                let spread = (rg.max(bg).max(0.0) - rg.min(bg).min(0.0)) / FILL_SAMPLE_SPREAD;
                let w = 1.0 / (1.0 + spread * spread);
                target.weight[0] += w;
                target.weight[1] += w;
                target.offset[0] += w * rg;
                target.offset[1] += w * bg;
            });
            let support = width.max(height) as f32 / FILL_SUPPORT_DIVISOR;
            highlights.chroma = Some(push_pull(base, gw, gh, 0.5 * support * support));
        }
        highlights
    }

    fn gather(
        &self,
        band: &[u8],
        gw: usize,
        bits: u8,
        sample: impl Fn(&mut Cell, u8, usize, usize) + Sync,
    ) -> Vec<Cell> {
        let cell = self.cell;
        let mut base = vec![Cell::default(); band.len()];
        base.par_chunks_exact_mut(gw)
            .zip(band.par_chunks_exact(gw))
            .enumerate()
            .for_each(|(gy, (cells, band_row))| {
                for (gx, (target, &channels)) in cells.iter_mut().zip(band_row).enumerate() {
                    if channels & bits == 0 {
                        continue;
                    }
                    for y in gy * cell..((gy + 1) * cell).min(self.height) {
                        for x in gx * cell..((gx + 1) * cell).min(self.width) {
                            sample(target, channels, x, y);
                        }
                    }
                }
            });
        base
    }

    #[inline]
    fn mask_bits(&self, p: [f32; 3]) -> u8 {
        (0..3).fold(0, |bits, c| {
            bits | ((p[c] >= self.thresholds[c]) as u8) << c
        })
    }

    #[inline]
    fn blends(&self, p: [f32; 3]) -> [f32; 3] {
        std::array::from_fn(|c| smoothstep(self.softs[c], self.thresholds[c], p[c]))
    }

    #[inline]
    fn full_blend(&self, p: [f32; 3]) -> f32 {
        if (0..3).any(|c| p[c] <= self.softs[c]) {
            return 0.0;
        }
        let blend = self.blends(p);
        blend[0].min(blend[1]).min(blend[2])
    }

    fn near(&self, x: usize, y: usize) -> impl Iterator<Item = [f32; 3]> + '_ {
        let rows = y.saturating_sub(2)..=(y + 2).min(self.height - 1);
        let columns = x.saturating_sub(2)..=(x + 2).min(self.width - 1);
        rows.flat_map(move |y| self.data[y * self.width..][columns.clone()].iter().copied())
    }

    fn near_mask(&self, x: usize, y: usize) -> u8 {
        self.near(x, y).fold(0, |bits, p| bits | self.mask_bits(p))
    }

    fn near_blown(&self, x: usize, y: usize) -> bool {
        self.near(x, y).any(|p| self.full_blend(p) > 0.0)
    }

    #[inline]
    fn cell_coord(&self, v: usize) -> f32 {
        (v as f32 + 0.5) / self.cell as f32 - 0.5
    }

    fn rebuild(&self, x: f32, y: f32, observed: [f32; 3]) -> [f32; 3] {
        let Some(offsets) = &self.offsets else {
            return observed;
        };
        if (0..3).all(|c| observed[c] <= self.softs[c]) {
            return observed;
        }
        let blend = self.blends(observed);
        let offset = offsets.sample(x, y);
        let mut pixel = observed;
        let mut roots = observed.map(cube_root);
        for iteration in 0..ITERATIONS {
            for c in 0..3 {
                if blend[c] > 0.0 {
                    let rebuilt = observed[c].max(opposed(&roots, c) + offset[c]);
                    pixel[c] = observed[c] + (rebuilt - observed[c]) * blend[c];
                }
            }
            if iteration + 1 < ITERATIONS {
                for c in 0..3 {
                    if blend[c] > 0.0 {
                        roots[c] = cube_root(pixel[c]);
                    }
                }
            }
        }

        let bits = self.mask_bits(observed);
        let headroom = (0..3)
            .filter(|&c| bits & (1 << c) == 0)
            .map(|c| 1.0 - observed[c] / self.clips[c])
            .fold(0.0f32, f32::max);
        let keep =
            FULL_CLIP_CHROMA + (1.0 - FULL_CLIP_CHROMA) * smoothstep(0.0, HEADROOM_FADE, headroom);
        let mean = (pixel[0] + pixel[1] + pixel[2]) / 3.0;
        for c in 0..3 {
            if blend[c] > 0.0 {
                let faded = observed[c].max(mean + (pixel[c] - mean) * keep);
                pixel[c] = observed[c] + (faded - observed[c]) * blend[c];
            }
        }
        pixel
    }

    fn refill(&self, x: f32, y: f32, observed: [f32; 3], rebuilt: [f32; 3]) -> [f32; 3] {
        let Some(chroma) = &self.chroma else {
            return rebuilt;
        };
        let full = self.full_blend(observed);
        if full <= 0.0 {
            return rebuilt;
        }
        let [rg, bg, _] = chroma.sample(x, y);
        let spread = rg.max(bg).max(0.0) - rg.min(bg).min(0.0);
        let strength =
            FILL_STRENGTH * (1.0 - smoothstep(FILL_SPREAD_START, FILL_SPREAD_END, spread));
        let tint = [(rg * strength).exp(), 1.0, (bg * strength).exp()];
        let brightness = (rebuilt[0] + rebuilt[1] + rebuilt[2]) / (tint[0] + tint[1] + tint[2]);
        let scale = (0..3)
            .map(|c| observed[c] / tint[c])
            .fold(brightness, f32::max);
        std::array::from_fn(|c| rebuilt[c] + (scale * tint[c] - rebuilt[c]) * full)
    }

    #[inline]
    fn photo_coord(&self, v: usize) -> f32 {
        (v as f32 + 0.5) / (self.step * self.cell as f32) - 0.5
    }

    /// Scene-linear working-space colour of the photo pixel at `x`, `y`.
    #[inline]
    pub fn developed(&self, x: usize, y: usize, observed: [f32; 3]) -> [f32; 3] {
        let (x, y) = (self.photo_coord(x), self.photo_coord(y));
        let p = self.refill(x, y, observed, self.rebuild(x, y, observed));
        let camera: [f32; 3] = std::array::from_fn(|c| p[c] * self.neutral[c]);
        let rgb = self
            .camera
            .matrix
            .map(|row| row[0] * camera[0] + row[1] * camera[1] + row[2] * camera[2]);
        let s = lift(rgb, self.shift);
        fit_gamut(rgb.map(|v| v + s), &self.camera.compression)
            .map(|v| (v - s).min(self.camera.clamp_limit))
    }
}

fn clip_levels(data: &[[f32; 3]], scale: [f32; 3], min_count: usize) -> [f32; 3] {
    let bins_per_unit = LEVEL_BINS as f32 / (LEVEL_HIGH - LEVEL_LOW);
    let histogram = data
        .par_chunks(1 << 16)
        .fold(
            || vec![[0u32; 3]; LEVEL_BINS],
            |mut histogram, pixels| {
                for p in pixels {
                    for c in 0..3 {
                        let bin = (p[c] * scale[c] - LEVEL_LOW) * bins_per_unit;
                        if bin >= 0.0 && bin < LEVEL_BINS as f32 {
                            histogram[bin as usize][c] += 1;
                        }
                    }
                }
                histogram
            },
        )
        .reduce(
            || vec![[0u32; 3]; LEVEL_BINS],
            |mut a, b| {
                for (x, y) in a.iter_mut().zip(&b) {
                    for c in 0..3 {
                        x[c] += y[c];
                    }
                }
                a
            },
        );

    let plateaus: [Option<f32>; 3] = std::array::from_fn(|c| {
        let counts: Vec<u32> = histogram.iter().map(|bin| bin[c]).collect();
        let (peak, &count) = counts.iter().enumerate().max_by_key(|&(_, &n)| n)?;
        if (count as usize) < min_count || peak < 80 {
            return None;
        }
        let mut below = counts[peak - 80..peak - 20].to_vec();
        below.sort_unstable();
        let baseline = below[below.len() / 2] as f32;
        let above: u32 = counts[(peak + 4).min(LEVEL_BINS)..].iter().sum();
        (count as f32 >= PLATEAU_RATIO * (baseline + 1.0) && above < count)
            .then(|| LEVEL_LOW + (peak as f32 + 0.5) / bins_per_unit)
    });

    let fallback = plateaus
        .iter()
        .flatten()
        .copied()
        .reduce(f32::min)
        .unwrap_or(1.0);
    plateaus.map(|level| level.unwrap_or(fallback))
}

fn dilate(mask: &[u8], width: usize, height: usize, radius: usize) -> Vec<u8> {
    let mut out = vec![0u8; mask.len()];
    out.par_chunks_exact_mut(width).enumerate().for_each_init(
        || vec![0u8; width],
        |vertical, (y, row)| {
            vertical.fill(0);
            for yy in y.saturating_sub(radius)..=(y + radius).min(height - 1) {
                for (v, &m) in vertical.iter_mut().zip(&mask[yy * width..(yy + 1) * width]) {
                    *v |= m;
                }
            }
            for (x, o) in row.iter_mut().enumerate() {
                let x0 = x.saturating_sub(radius);
                let x1 = (x + radius).min(width - 1);
                *o = vertical[x0..=x1].iter().fold(0, |acc, &m| acc | m);
            }
        },
    );
    out
}

fn push_pull(base: Vec<Cell>, width: usize, height: usize, full_weight: f32) -> Grid {
    let mut levels = vec![(base, width, height)];
    loop {
        let (prev, pw, ph) = levels.last().unwrap();
        let (pw, ph) = (*pw, *ph);
        if pw == 1 && ph == 1 {
            break;
        }
        let nw = pw.div_ceil(2);
        let nh = ph.div_ceil(2);
        let mut next = vec![Cell::default(); nw * nh];
        next.par_chunks_exact_mut(nw)
            .enumerate()
            .for_each(|(y, row)| {
                for (x, out) in row.iter_mut().enumerate() {
                    for yy in (2 * y)..(2 * y + 2).min(ph) {
                        for xx in (2 * x)..(2 * x + 2).min(pw) {
                            let c = &prev[yy * pw + xx];
                            for i in 0..3 {
                                out.weight[i] += c.weight[i];
                                out.offset[i] += c.offset[i];
                            }
                        }
                    }
                }
            });
        levels.push((next, nw, nh));
    }

    let top = &levels.last().unwrap().0[0];
    let mut filled = Grid {
        width: 1,
        height: 1,
        data: vec![std::array::from_fn(|i| {
            if top.weight[i] > 0.0 {
                top.offset[i] / top.weight[i]
            } else {
                0.0
            }
        })],
    };

    for (cells, w, h) in levels.iter().rev().skip(1) {
        let (w, h) = (*w, *h);
        let scale_x = filled.width as f32 / w as f32;
        let scale_y = filled.height as f32 / h as f32;
        let mut next = vec![[0.0f32; 3]; w * h];
        next.par_chunks_exact_mut(w)
            .enumerate()
            .for_each(|(y, row)| {
                let sy = (y as f32 + 0.5) * scale_y - 0.5;
                for (x, out) in row.iter_mut().enumerate() {
                    let sx = (x as f32 + 0.5) * scale_x - 0.5;
                    let coarse = filled.sample(sx, sy);
                    let c = &cells[y * w + x];
                    for i in 0..3 {
                        out[i] = if c.weight[i] > 0.0 {
                            let alpha = (c.weight[i] / full_weight).min(1.0);
                            coarse[i] + (c.offset[i] / c.weight[i] - coarse[i]) * alpha
                        } else {
                            coarse[i]
                        };
                    }
                }
            });
        filled = Grid {
            width: w,
            height: h,
            data: next,
        };
    }
    filled
}

fn darkness(rgb: &[f32], shift: f32) -> f32 {
    let t = rgb[0].max(rgb[1]).max(rgb[2]).max(0.0) / shift.max(1e-20);
    let x = (1.0 - t * t / DARK_SPAN).max(0.0);
    let x2 = x * x;
    x2 * x2 * x2 * x2
}

fn lift(rgb: [f32; 3], shift: f32) -> f32 {
    shift * darkness(&rgb, shift)
}

