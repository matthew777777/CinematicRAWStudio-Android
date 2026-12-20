// SPDX-License-Identifier: AGPL-3.0-or-later
// Direct demosaic for Quad Bayer (4 x 4) mosaics, at the sensor's full resolution.
//
// 1. Every row and column of a Quad Bayer mosaic runs A A B B, so the missing one
//    of green / not green is predicted along each axis by a 13 tap filter. The taps
//    are a least-squares fit on half of the Kodak images (a little noise added) whose
//    own-colour taps sum to 0 and other-colour taps to 1, so flat areas stay exact.
// 2. The two colour differences are blended by how little each varies along its axis.
// 3. Red and blue follow green by residual interpolation: a local linear fit to
//    green, plus the smoothed misfit at the measured pixels.
// 4. Green is refined the same way from red and blue, and red and blue once more.
// 5. A learned correction (BLADE: Getreuer et al., "BLADE: Filter Learning for General
//    Purpose Computational Photography", 2018): per position in the 4 x 4 period and
//    local structure (edge angle, strength, coherence) a linear filter over the estimate
//    and the mosaic, fitted by least squares to what steps 1-4 miss on pictures.
use super::demosaic::GRID;
use std::sync::LazyLock;
use std::sync::atomic::{AtomicBool, Ordering};

/// Pixels needed around a tile: 10 for green and 10 for each of the three fits.
pub const MARGIN: usize = 40;
/// For the first pixel of a pair; mirrored for the second.
const TAPS: [f32; 13] = [
    0.0210, 0.0874, -0.0862, -0.0847, 0.0477, 0.5267, 0.3734, -0.0354, 0.1143, 0.1070, -0.0862,
    -0.0809, 0.0960,
];
const FLAT: f32 = 1e-4;
const WINDOW: usize = 3;
const FIT: usize = 3;
const FIT_FLOOR: f32 = 1e-5;
const FIT_SHOT: f32 = 1e-4;
const SMOOTH: usize = 4;
const SMOOTH_SIGMA: f32 = 1.2;
/// How far refined green replaces the first estimate, and the read noise that halves it.
const REFINE: f32 = 0.5;
const REFINE_NOISE: f32 = 0.004;

/// Whether the colours are 2 x 2 blocks of a Bayer pattern, at any phase.
pub fn is_quad(colors: &[[u8; GRID]; GRID]) -> bool {
    let at = |x: usize, y: usize| colors[y % GRID][x % GRID];
    let (ox, oy) = block_phase(colors, 0, 0);
    let blocks = (0..8).all(|y| {
        (0..8).all(|x| at(ox + x, oy + y) == at(ox + x / 2 * 2, oy + y / 2 * 2))
    });
    let [a, b, c, d] = [at(ox, oy), at(ox + 2, oy), at(ox, oy + 2), at(ox + 2, oy + 2)];
    blocks && ((a == 1 && d == 1 && b != 1 && c != 1) || (b == 1 && c == 1 && a != 1 && d != 1))
}

/// Offset of the first whole 2 x 2 block at or after `x`, `y`.
pub fn block_phase(colors: &[[u8; GRID]; GRID], x: usize, y: usize) -> (usize, usize) {
    let at = |x: usize, y: usize| colors[y % GRID][x % GRID];
    (
        (at(x, y) != at(x + 1, y)) as usize,
        (at(x, y) != at(x, y + 1)) as usize,
    )
}

#[derive(Default)]
pub struct Planes {
    red: Vec<f32>,
    green: Vec<f32>,
    blue: Vec<f32>,
    /// Which samples are red, green, blue: 0 or 1.
    masks: [Vec<f32>; 3],
    a: Vec<f32>,
    b: Vec<f32>,
    c: Vec<f32>,
    d: Vec<f32>,
    fit: Fit,
}

#[derive(Default)]
struct Fit {
    sums: [Vec<f32>; 5],
    input: Vec<f32>,
    pass: Vec<f32>,
    tentative: Vec<f32>,
}

/// Sums over (2 r + 1)^2 pixels; the outermost r pixels only see part of the window.
fn boxed(src: &[f32], pass: &mut [f32], out: &mut [f32], w: usize, h: usize, r: usize) {
    for (src, out) in src.chunks_exact(w).zip(pass.chunks_exact_mut(w)).take(h) {
        out.fill(0.0);
        for k in 0..=2 * r {
            for (out, v) in out[r..w - r].iter_mut().zip(&src[k..]) {
                *out += v;
            }
        }
    }
    vertical(pass, out, w, h, &[1.0; 16][..2 * r + 1]);
}

fn vertical(src: &[f32], out: &mut [f32], w: usize, h: usize, kernel: &[f32]) {
    let r = kernel.len() / 2;
    for (y, out) in out.chunks_exact_mut(w).take(h).enumerate() {
        out.fill(0.0);
        for (k, weight) in kernel.iter().enumerate() {
            let Some(row) = (y + k).checked_sub(r).filter(|&row| row < h) else {
                continue;
            };
            for (out, v) in out.iter_mut().zip(&src[row * w..]) {
                *out += weight * v;
            }
        }
    }
}

fn smoothed(src: &[f32], pass: &mut [f32], out: &mut [f32], w: usize, h: usize, kernel: &[f32]) {
    let r = kernel.len() / 2;
    for (src, out) in src.chunks_exact(w).zip(pass.chunks_exact_mut(w)).take(h) {
        out.fill(0.0);
        for (k, weight) in kernel.iter().enumerate() {
            for (out, v) in out[r..w - r].iter_mut().zip(&src[k..]) {
                *out += weight * v;
            }
        }
    }
    vertical(pass, out, w, h, kernel);
}

impl Fit {
    /// `out`: the samples of `cfa` selected by `mask`, spread to every pixel along `guide`.
    fn run(&mut self, cfa: &[f32], mask: &[f32], guide: &[f32], out: &mut [f32], w: usize, h: usize) {
        let n = w * h;
        let Self { sums, input, pass, tentative } = self;
        let products: [fn(f32, f32) -> f32; 5] =
            [|_, _| 1.0, |g, _| g, |_, v| v, |g, _| g * g, |g, v| g * v];
        for (sum, product) in sums.iter_mut().zip(products) {
            for i in 0..n {
                input[i] = mask[i] * product(guide[i], cfa[i]);
            }
            boxed(&input[..n], pass, sum, w, h, FIT);
        }
        // Slope and offset of each window, then their mean over the windows covering a pixel.
        {
            let [count, g, v, gg, gv] = sums;
            for i in 0..n {
                let norm = 1.0 / count[i].max(1e-6);
                let (mg, mv) = (g[i] * norm, v[i] * norm);
                let slope = (gv[i] * norm - mg * mv)
                    / ((gg[i] * norm - mg * mg).max(0.0) + FIT_FLOOR + FIT_SHOT * mg.max(0.0));
                g[i] = slope;
                v[i] = mv - slope * mg;
            }
        }
        let side = (2 * FIT + 1) as f32;
        let area = 1.0 / (side * side);
        let [count, slope, offset, spread, shift] = sums;
        boxed(&slope[..n], pass, spread, w, h, FIT);
        boxed(&offset[..n], pass, shift, w, h, FIT);
        for i in 0..n {
            tentative[i] = (spread[i] * guide[i] + shift[i]) * area;
            input[i] = mask[i] * (cfa[i] - tentative[i]);
        }
        let mut kernel = [0.0f32; 2 * SMOOTH + 1];
        for (k, weight) in kernel.iter_mut().enumerate() {
            *weight = (-0.5 * ((k as f32 - SMOOTH as f32) / SMOOTH_SIGMA).powi(2)).exp();
        }
        smoothed(&input[..n], pass, slope, w, h, &kernel);
        smoothed(&mask[..n], pass, count, w, h, &kernel);
        for i in 0..n {
            let spread = tentative[i] + slope[i] / count[i].max(1e-6);
            out[i] = mask[i] * cfa[i] + (1.0 - mask[i]) * spread;
        }
    }
}

impl Planes {
    /// `cfa`: white balanced samples, `tint`: their colours (0, 1, 2).
    pub fn run(&mut self, cfa: &[f32], tint: &[u8], w: usize, h: usize, noise: f32) {
        let n = w * h;
        if self.green.len() < n {
            let Fit { sums, input, pass, tentative } = &mut self.fit;
            for plane in [&mut self.red, &mut self.green, &mut self.blue, &mut self.a, &mut self.b,
                &mut self.c, &mut self.d, input, pass, tentative]
                .into_iter().chain(&mut self.masks).chain(sums)
            {
                *plane = vec![0.0; n];
            }
        }
        for (c, mask) in self.masks.iter_mut().enumerate() {
            for (m, &t) in mask.iter_mut().zip(tint) {
                *m = (t as usize == c) as u8 as f32;
            }
        }
        self.first_green(cfa, w, h);
        let Self { red, green, blue, masks: [is_red, is_green, is_blue], a, b, fit, .. } = self;
        fit.run(cfa, is_red, green, red, w, h);
        fit.run(cfa, is_blue, green, blue, w, h);
        fit.run(cfa, is_green, red, a, w, h);
        fit.run(cfa, is_green, blue, b, w, h);
        let mix = REFINE / (1.0 + (noise / REFINE_NOISE).powi(2));
        for i in 0..n {
            let refined = is_red[i] * a[i] + is_blue[i] * b[i];
            green[i] += (1.0 - is_green[i]) * mix * (refined - green[i]);
        }
        fit.run(cfa, is_red, green, red, w, h);
        fit.run(cfa, is_blue, green, blue, w, h);
        if LEARNED.load(Ordering::Relaxed) && let Some(model) = MODEL.as_ref() {
            self.refine(model, cfa, tint, w, h);
        }
    }

    fn refine(&mut self, model: &Model, cfa: &[f32], tint: &[u8], w: usize, h: usize) {
        let n = w * h;
        // The model's positions are those of RRGG / RRGG / GGBB / GGBB; every Quad Bayer is a shift of it.
        let canonical = |x: usize, y: usize| match ((y % 4) / 2, (x % 4) / 2) { (0, 0) => 0, (1, 1) => 2, _ => 1 };
        let Some((sx, sy)) = (0..16).map(|k| (k % 4, k / 4)).find(|&(sx, sy)| {
            (0..16).all(|p| tint[(p / 4) * w + p % 4] as usize == canonical(p % 4 + sx, p / 4 + sy))
        }) else {
            return;
        };
        let Self { red, green, blue, a, b, c, d, fit, .. } = self;
        let Fit { sums: [xx, xy, yy, ..], input, pass, tentative: lum } = fit;
        // As trained: on the estimate as it is put out, without negative values.
        for plane in [&mut *red, &mut *green, &mut *blue] {
            plane[..n].iter_mut().for_each(|v| *v = v.max(0.0));
        }
        for i in 0..n {
            lum[i] = (0.25 * red[i] + 0.5 * green[i] + 0.25 * blue[i]).sqrt();
        }
        // Structure tensor of the estimate's brightness over 5 x 5 pixels.
        for (plane, product) in [(&mut *xx, 0), (&mut *xy, 1), (&mut *yy, 2)] {
            input[..n].fill(0.0);
            for i in w + 1..n - w - 1 {
                let (gx, gy) = (lum[i + 1] - lum[i - 1], lum[i + w] - lum[i - w]);
                input[i] = match product { 0 => gx * gx, 1 => gx * gy, _ => gy * gy };
            }
            boxed(&input[..n], pass, plane, w, h, REFINE_R);
        }
        let reach = REFINE_R + 1;
        for y in reach..h - reach {
            for x in reach..w - reach {
                let i = y * w + x;
                let (txx, txy, tyy) = (xx[i], xy[i], yy[i]);
                let trace = txx + tyy;
                let det = (txx * tyy - txy * txy).max(0.0);
                let disc = (trace * trace / 4.0 - det).max(0.0).sqrt();
                let (l1, l2) = ((trace / 2.0 + disc).sqrt(), (trace / 2.0 - disc).max(0.0).sqrt());
                let angle = 0.5 * (2.0 * txy).atan2(txx - tyy) + std::f32::consts::FRAC_PI_2;
                let bin = ((angle / std::f32::consts::PI * ANGLES as f32) as usize) % ANGLES;
                let coherence = (l1 - l2) / (l1 + l2 + 1e-6);
                let strength = model.strength.iter().filter(|&&t| l1 > t).count();
                let coherence = model.coherence.iter().filter(|&&t| coherence > t).count();
                let position = ((y + sy) % 4) * 4 + (x + sx) % 4;
                let filters = &model.filters[((bin * STRENGTHS + strength) * COHERENCES + coherence) * 16 + position];
                let mut taps = [0.0f32; FEATURES];
                for (r, row) in (y - REFINE_R..=y + REFINE_R).enumerate() {
                    let start = row * w + x - REFINE_R;
                    for (k, j) in (start..start + REFINE_SIDE).enumerate() {
                        let t = (r * REFINE_SIDE + k) * 4;
                        taps[t..t + 4].copy_from_slice(&[red[j], green[j], blue[j], cfa[j]]);
                    }
                }
                let dot = |f: &[f32; FEATURES]| {
                    let mut lanes = [0.0f32; 4];
                    for (f, t) in f.chunks_exact(4).zip(taps.chunks_exact(4)) {
                        for l in 0..4 { lanes[l] += f[l] * t[l]; }
                    }
                    lanes.iter().sum::<f32>()
                };
                let sum = [dot(&filters[0]), dot(&filters[1]), dot(&filters[2])];
                (a[i], b[i], c[i]) = (sum[0], sum[1], sum[2]);
            }
        }
        for y in reach..h - reach {
            for i in y * w + reach..y * w + w - reach {
                red[i] += a[i];
                green[i] += b[i];
                blue[i] += c[i];
            }
        }
        let _ = d;
    }

    #[inline]
    pub fn pixel(&self, i: usize) -> [f32; 3] {
        [self.red[i], self.green[i], self.blue[i]].map(|v| v.max(0.0))
    }

    fn first_green(&mut self, cfa: &[f32], w: usize, h: usize) {
        let n = w * h;
        let Self { green, masks: [_, is_green, _], a, b, c, d, fit, .. } = self;
        let mirrored: [f32; 13] = std::array::from_fn(|k| TAPS[12 - k]);
        // Green minus other colour along x (a) and y (b).
        a[..n].fill(0.0);
        b[..n].fill(0.0);
        // The pair phase is the same on every row, and on every column.
        let second = |i: usize, step: usize| is_green[i] == is_green[i - step];
        for y in 6..h - 6 {
            let row = y * w;
            for x in 6..w - 6 {
                let i = row + x;
                let taps = if second(i, 1) { &mirrored } else { &TAPS };
                let other: f32 = taps.iter().zip(&cfa[i - 6..i + 7]).map(|(t, v)| t * v).sum();
                a[i] = (other - cfa[i]) * (1.0 - 2.0 * is_green[i]);
            }
            let taps = if second(row + 6, w) { &mirrored } else { &TAPS };
            let out = &mut b[row..row + w];
            for (k, tap) in taps.iter().enumerate() {
                for (out, v) in out.iter_mut().zip(&cfa[(y + k - 6) * w..]) {
                    *out += tap * v;
                }
            }
            for x in 0..w {
                out[x] = (out[x] - cfa[row + x]) * (1.0 - 2.0 * is_green[row + x]);
            }
        }
        // Variation of each along its axis, relative to the brightness.
        boxed(cfa, &mut fit.pass, &mut fit.input, w, h, 2);
        c[..n].fill(0.0);
        d[..n].fill(0.0);
        for i in w..n - w {
            let level = 1.0 / (fit.input[i] * 0.04 + 0.01);
            c[i] = (a[i + 1] - a[i - 1]).abs() * level;
            d[i] = (b[i + w] - b[i - w]).abs() * level;
        }
        let [across, down, ..] = &mut fit.sums;
        boxed(&c[..n], &mut fit.pass, across, w, h, WINDOW);
        boxed(&d[..n], &mut fit.pass, down, w, h, WINDOW);
        let side = (2 * WINDOW + 1) as f32;
        let area = 1.0 / (side * side);
        for i in 0..n {
            let (across, down) = (across[i] * area + FLAT, down[i] * area + FLAT);
            // Weights across^-4 and down^-4, without the overflow.
            let ratio = (across / down).powi(4);
            let blend = 1.0 / (1.0 + ratio);
            let difference = a[i] * blend + b[i] * (1.0 - blend);
            green[i] = (cfa[i] + (1.0 - is_green[i]) * difference).max(0.0);
        }
    }
}

/// Whether step 5 runs: off only to compare.
pub static LEARNED: AtomicBool = AtomicBool::new(true);
const REFINE_R: usize = 2;
const REFINE_SIDE: usize = 2 * REFINE_R + 1;
const FEATURES: usize = 4 * REFINE_SIDE * REFINE_SIDE;
const ANGLES: usize = 8;
const STRENGTHS: usize = 3;
const COHERENCES: usize = 3;
const GROUPS: usize = ANGLES * STRENGTHS * COHERENCES * 16;

/// Trained by examples/quad_learn.rs: class thresholds, then per group the filters for red, green, blue.
struct Model {
    strength: [f32; STRENGTHS - 1],
    coherence: [f32; COHERENCES - 1],
    filters: Vec<[[f32; FEATURES]; 3]>,
}

static MODEL: LazyLock<Option<Model>> = LazyLock::new(|| {
    let bytes = include_bytes!("quad_refine.bin");
    let floats: Vec<f32> = bytes.chunks_exact(4).map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]])).collect();
    let head = STRENGTHS - 1 + COHERENCES - 1;
    if floats.len() != head + GROUPS * 3 * FEATURES {
        log::warn!("Quad Bayer refinement has the wrong size");
        return None;
    }
    let filters = floats[head..]
        .chunks_exact(3 * FEATURES)
        .map(|g| std::array::from_fn(|c| std::array::from_fn(|k| g[c * FEATURES + k])))
        .collect();
    Some(Model { strength: [floats[0], floats[1]], coherence: [floats[2], floats[3]], filters })
});

/// Cells across the picture the sensitivities are measured in and looked up by.
const CELLS: usize = 64;
/// Terms of the cubic surface fitted to each pixel's sensitivity.
const TERMS: usize = 10;
/// Blocks whose neighbours of the same colour differ by more than this are not flat.
const FLAT_BLOCK: f32 = 0.015;
/// Pull towards no correction, as if this many blocks per term measured exactly 1.
const RIDGE: f64 = 2000.0;
/// Fewer flat blocks than this and the picture is too busy to measure itself.
const MIN_FLAT: f64 = 20_000.0;

/// How much light each pixel of the 4 x 4 period collects compared with the other
/// three of its 2 x 2 block, and the two green blocks compared with each other.
/// Off the optical axis the four pixels under one colour filter see the lens at
/// different angles: up to 5 % apart, which a full size demosaic turns into a maze.
/// Measured on the picture itself: in flat areas the four should read the same.
pub struct SubGains {
    cell: usize,
    cols: usize,
    rows: usize,
    /// Multipliers per cell, indexed by (y & 3) * 4 + (x & 3) of the sensor.
    table: Vec<[f32; 16]>,
    /// Largest correction, for the log.
    pub largest: f32,
}

impl SubGains {
    #[inline]
    pub fn at(&self, x: usize, y: usize) -> f32 {
        let (cx, cy) = ((x / self.cell).min(self.cols - 1), (y / self.cell).min(self.rows - 1));
        self.table[cy * self.cols + cx][(y & 3) * 4 + (x & 3)]
    }

    fn terms(u: f64, v: f64) -> [f64; TERMS] {
        [1.0, u, v, u * u, u * v, v * v, u * u * u, u * u * v, u * v * v, v * v * v]
    }

    /// `sample(x, y)`: black subtracted, 1 = white, not white balanced, in sensor coordinates.
    pub fn measure(
        sample: &(dyn Fn(usize, usize) -> f32 + Sync),
        width: usize,
        height: usize,
        colors: &[[u8; GRID]; GRID],
    ) -> Option<Self> {
        use rayon::prelude::*;
        let at = |x: usize, y: usize| colors[y % GRID][x % GRID];
        // Which of the two green blocks of the period a column belongs to.
        let (ox, _) = block_phase(colors, 0, 0);
        let half_of = move |x: usize| ((x + 4 - ox) & 3) >> 1;
        let cell = (width / CELLS).clamp(16, 256) / 4 * 4;
        let (cols, rows) = (width.div_ceil(cell), height.div_ceil(cell));
        // Per cell: sums of the ratio to the block mean for the 16 positions, how
        // many blocks, and the log ratio of the green blocks (sum, count).
        #[derive(Clone, Copy, Default)]
        struct Cell { ratio: [f64; 16], blocks: [f64; 16], green: f64, greens: f64 }
        // Blocks start at (bx0 + 2 i, by0 + 2 j); their means are worked out once per band of rows.
        let (bx0, by0) = ((at(0, 0) != at(1, 0)) as usize, (at(0, 0) != at(0, 1)) as usize);
        let (bw, bh) = ((width - bx0) / 2, (height - by0) / 2);
        let cells: Vec<Cell> = (0..rows)
            .into_par_iter()
            .flat_map_iter(|cy| {
                let mut line = vec![Cell::default(); cols];
                let block_row = |y: usize| y.saturating_sub(by0).div_ceil(2).min(bh);
                let (first, last) = (block_row(cy * cell).max(4), block_row((cy + 1) * cell).min(bh.saturating_sub(4)));
                if first >= last || bw < 12 {
                    return line;
                }
                let base = first - 2;
                let mut means = vec![0.0f32; (last + 2 - base) * bw];
                for (k, row) in means.chunks_exact_mut(bw).enumerate() {
                    let y = by0 + 2 * (base + k);
                    for (i, m) in row.iter_mut().enumerate() {
                        let x = bx0 + 2 * i;
                        *m = 0.25 * (sample(x, y) + sample(x + 1, y) + sample(x, y + 1) + sample(x + 1, y + 1));
                    }
                }
                let mean = |i: usize, j: usize| means[(j - base) * bw + i];
                for j in first..last {
                    let y = by0 + 2 * j;
                    for i in 4..bw - 4 {
                        let x = bx0 + 2 * i;
                        let m = mean(i, j);
                        if !(0.02..0.6).contains(&m) { continue; }
                        let around = [mean(i - 2, j), mean(i + 2, j), mean(i, j - 2), mean(i, j + 2)];
                        if around.iter().any(|v| (v - m).abs() > FLAT_BLOCK * m) { continue; }
                        let s = [sample(x, y), sample(x + 1, y), sample(x, y + 1), sample(x + 1, y + 1)];
                        if s.iter().any(|v| (v / m - 1.0).abs() > 0.2 || *v > 0.9) { continue; }
                        let cell = &mut line[(x / cell).min(cols - 1)];
                        for (k, v) in s.iter().enumerate() {
                            let p = ((y + k / 2) & 3) * 4 + ((x + k % 2) & 3);
                            cell.ratio[p] += (v / m) as f64;
                            cell.blocks[p] += 1.0;
                        }
                        // Green blocks of a Quad Bayer touch diagonally; compare each with the one down-left.
                        if at(x, y) == 1 && at(x - 2, y + 2) == 1 {
                            let other = mean(i - 1, j + 1);
                            if (other - m).abs() < FLAT_BLOCK * m {
                                cell.green += ((m / other) as f64).ln() * if half_of(x) == 0 { 1.0 } else { -1.0 };
                                cell.greens += 1.0;
                            }
                        }
                    }
                }
                line
            })
            .collect();
        let flat: f64 = cells.iter().map(|c| c.blocks.iter().sum::<f64>() / 4.0).sum();
        if flat < MIN_FLAT {
            return None;
        }
        // One cubic surface per position (and for the green balance), fitted by weighted
        // least squares to the cell means, pulled towards no correction where unmeasured.
        let place = |i: usize| {
            let (cx, cy) = (i % cols, i / cols);
            (((cx as f64 + 0.5) * cell as f64 / width as f64) * 2.0 - 1.0, ((cy as f64 + 0.5) * cell as f64 / height as f64) * 2.0 - 1.0)
        };
        let fit = |weight: &dyn Fn(&Cell) -> f64, target: &dyn Fn(&Cell) -> f64| -> [f64; TERMS] {
            let mut a = [[0.0f64; TERMS]; TERMS];
            let mut b = [0.0f64; TERMS];
            for (i, cell) in cells.iter().enumerate() {
                let w = weight(cell);
                if w <= 0.0 { continue; }
                let (u, v) = place(i);
                let t = Self::terms(u, v);
                let y = target(cell);
                for r in 0..TERMS {
                    b[r] += w * t[r] * y;
                    for c in 0..TERMS { a[r][c] += w * t[r] * t[c]; }
                }
            }
            for (r, row) in a.iter_mut().enumerate() { row[r] += RIDGE; }
            solve(a, b)
        };
        let surfaces: Vec<[f64; TERMS]> = (0..16)
            .map(|p| fit(&|c| c.blocks[p], &|c| c.ratio[p] / c.blocks[p].max(1.0) - 1.0))
            .collect();
        let green = fit(&|c| c.greens, &|c| c.green / c.greens.max(1.0));
        let mut largest = 0.0f32;
        let table = (0..cols * rows)
            .map(|i| {
                let (u, v) = place(i);
                let t = Self::terms(u, v);
                let value = |s: &[f64; TERMS]| s.iter().zip(&t).map(|(a, b)| a * b).sum::<f64>();
                let mut gains = [1.0f32; 16];
                // Half the green difference to each green block, the opposite way.
                let half = 0.5 * value(&green);
                for p in 0..16 {
                    let (x, y) = (p % 4, p / 4);
                    let mut g = 1.0 / (1.0 + value(&surfaces[p])).clamp(0.8, 1.25);
                    if colors[y][x] == 1 {
                        g *= (-half * if half_of(x) == 0 { 1.0 } else { -1.0 }).exp();
                    }
                    gains[p] = g as f32;
                    largest = largest.max((g as f32 - 1.0).abs());
                }
                gains
            })
            .collect();
        Some(Self { cell, cols, rows, table, largest })
    }
}

/// Gaussian elimination with partial pivoting.
fn solve<const N: usize>(mut a: [[f64; N]; N], mut b: [f64; N]) -> [f64; N] {
    for col in 0..N {
        let pivot = (col..N).max_by(|&i, &j| a[i][col].abs().total_cmp(&a[j][col].abs())).unwrap_or(col);
        a.swap(col, pivot);
        b.swap(col, pivot);
        if a[col][col].abs() < 1e-12 { continue; }
        for row in col + 1..N {
            let f = a[row][col] / a[col][col];
            for k in col..N { a[row][k] -= f * a[col][k]; }
            b[row] -= f * b[col];
        }
    }
    let mut x = [0.0; N];
    for row in (0..N).rev() {
        let s: f64 = (row + 1..N).map(|k| a[row][k] * x[k]).sum();
        x[row] = if a[row][row].abs() < 1e-12 { 0.0 } else { (b[row] - s) / a[row][row] };
    }
    x
}

#[cfg(test)]
mod tests {
    use super::*;

    /// BBGG / BBGG / GGRR / GGRR, as the vivo V2454A stores it.
    fn colors() -> [[u8; GRID]; GRID] {
        std::array::from_fn(|y| std::array::from_fn(|x| match ((y % 4) / 2, (x % 4) / 2) { (0, 0) => 2, (1, 1) => 0, _ => 1 }))
    }

    /// Mismatch growing towards the corners, like a lens seen at an angle.
    fn mismatch(x: usize, y: usize, w: usize, h: usize) -> f32 {
        let (u, v) = (2.0 * x as f32 / w as f32 - 1.0, 2.0 * y as f32 / h as f32 - 1.0);
        let sign = [1.0, -1.0, -1.0, 1.0][(y & 1) * 2 + (x & 1)];
        1.0 + 0.05 * sign * u * v
    }

    fn picture(x: usize, y: usize, w: usize, _h: usize) -> f32 {
        // Gentle shading with a few hard edges that must not count as flat.
        let base = 0.2 + 0.1 * (x as f32 / w as f32) + if (x / 97 + y / 89) % 7 == 0 { 0.3 } else { 0.0 };
        base * [0.6, 1.0, 0.8][colors()[y % GRID][x % GRID] as usize]
    }

    #[test]
    fn measures_and_undoes_sub_pixel_mismatch() {
        let (w, h) = (2048, 1536);
        let sample = |x: usize, y: usize| picture(x, y, w, h) * mismatch(x, y, w, h);
        let gains = SubGains::measure(&sample, w, h, &colors()).expect("flat enough");
        let mut worst = 0.0f32;
        for y in (64..h - 64).step_by(37) {
            for x in (64..w - 64).step_by(41) {
                worst = worst.max((gains.at(x, y) * mismatch(x, y, w, h) - 1.0).abs());
            }
        }
        assert!(worst < 0.006, "left {worst}");
    }

    #[test]
    fn leaves_matched_pixels_alone() {
        let (w, h) = (1024, 768);
        let sample = |x: usize, y: usize| picture(x, y, w, h);
        let gains = SubGains::measure(&sample, w, h, &colors()).expect("flat enough");
        assert!(gains.largest < 0.002, "{}", gains.largest);
    }
}
