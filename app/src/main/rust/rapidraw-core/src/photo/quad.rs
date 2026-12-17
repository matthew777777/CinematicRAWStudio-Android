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
use super::demosaic::GRID;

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
