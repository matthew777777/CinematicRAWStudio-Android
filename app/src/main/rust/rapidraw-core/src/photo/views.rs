// SPDX-License-Identifier: AGPL-3.0-or-later
// Quad Bayer sensors whose 2 x 2 same-colour pixels share one lens: away from focus the four pixels see shifted views,
// and past the point where the shift cancels the spacing they are in reversed order; a demosaic then draws a dotted
// pattern on every edge there. Such regions are found on the picture itself and their blocks read turned around.
// Score = correlation of the step measured inside a block with the step a plain sensor would show, which the block
// means around it predict: about +.55 on a plain sensor, about -.55 reversed. Flat areas and fine patterns that fool
// the prediction stay as they are. Same method as RawLens app/src/main/cpp/hgfu/views.h (Apache-2.0).
use rayon::prelude::*;

/// [red or blue, green][row distance 0..2][column distance 1..2], a least-squares fit on photos; odd along the step.
const SLOPE: [[[f32; 2]; 3]; 2] = [[[0.2997, 0.0512], [0.0169, -0.1396], [0.0040, 0.0564]], [[0.1764, -0.0292], [0.2479, -0.0149], [-0.0900, 0.0010]]];
const TILE: usize = 16;
const LIMIT: f32 = 0.1;
const CLIPPED: f32 = 1e6;

pub struct Views { cols: usize, rows: usize, score: Vec<f32>, first: [usize; 2], blocks: [usize; 2] }

#[derive(Clone, Copy, Default)]
struct Sum { n: f64, level: f64, ds: f64, ss: f64, dd: f64 }

struct Means { mean: Vec<f32>, dx: Vec<f32>, dy: Vec<f32>, top: Vec<bool> }

impl Views {
    /// `level(x, y)`: linear, white balanced, black subtracted sample, None = clipped. `first`: the first whole block;
    /// `green`: whether it is green. `noise`: variance = a x value + b. None when no part of the picture is reversed.
    pub fn measure(level: &(dyn Fn(usize, usize) -> Option<f32> + Sync), w: usize, h: usize, first: [usize; 2], green: bool, noise: [f32; 2]) -> Option<Self> {
        let (bw, bh) = ((w - first[0]) / 2, (h - first[1]) / 2);
        if bw < 8 || bh < 8 { return None; }
        let (cols, rows) = ((bw / TILE).max(1), (bh / TILE).max(1));
        let load = |by: isize| {
            let by = if by < 0 { -by } else if by >= bh as isize { 2 * bh as isize - 2 - by } else { by } as usize; // mirrored: keeps the colours
            let mut out = Means { mean: Vec::with_capacity(bw), dx: Vec::with_capacity(bw), dy: Vec::with_capacity(bw), top: Vec::with_capacity(bw) };
            for x in 0..bw {
                let at = |i: usize, j: usize| level(first[0] + 2 * x + i, first[1] + 2 * by + j).unwrap_or(CLIPPED);
                let (p, q, r, s) = (at(0, 0), at(1, 0), at(0, 1), at(1, 1));
                let top = p.max(q).max(r).max(s) >= CLIPPED;
                out.top.push(top);
                out.mean.push(if top { 0.0 } else { 0.25 * (p + q + r + s) });
                out.dx.push(0.5 * (q + s - p - r));
                out.dy.push(0.5 * (r + s - p - q));
            }
            out
        };
        let sums: Vec<Sum> = (0..rows).into_par_iter().flat_map_iter(|row| {
            let mut sums = vec![Sum::default(); cols];
            let (from, to) = (row * TILE, if row + 1 == rows { bh } else { (row + 1) * TILE });
            let mut ring: std::collections::VecDeque<Means> = (from as isize - 2..from as isize + 2).map(load).collect();
            for by in from..to {
                ring.push_back(load(by as isize + 2));
                let t: [&Means; 5] = std::array::from_fn(|i| &ring[i]);
                for x in 2..bw - 2 {
                    if t.iter().any(|t| t.top[x - 2..=x + 2].contains(&true)) { continue; }
                    let c = &SLOPE[((x + by) % 2 == 0) as usize ^ !green as usize];
                    let m = |dy: isize, dx: isize| t[(2 + dy) as usize].mean[(x as isize + dx) as usize];
                    let (mut sx, mut sy) = (0.0, 0.0);
                    for (i, c) in c.iter().enumerate() {
                        for (j, c) in c.iter().enumerate() {
                            let (i, j) = (i as isize, j as isize + 1);
                            sx += 0.5 * c * (m(-i, j) - m(-i, -j) + m(i, j) - m(i, -j));
                            sy += 0.5 * c * (m(j, -i) - m(-j, -i) + m(j, i) - m(-j, i));
                        }
                    }
                    let (dx, dy, s) = (t[2].dx[x], t[2].dy[x], &mut sums[(x / TILE).min(cols - 1)]);
                    s.n += 1.0;
                    s.level += m(0, 0) as f64;
                    s.ds += (dx * sx + dy * sy) as f64;
                    s.ss += (sx * sx + sy * sy) as f64;
                    s.dd += (dx * dx + dy * dy) as f64;
                }
                ring.pop_front();
            }
            sums
        }).collect();
        // Noise of the prediction in variances of a block mean, both kinds of block together.
        let power: f32 = SLOPE.iter().flat_map(|t| t.iter().enumerate()).map(|(r, c)| (c[0] * c[0] + c[1] * c[1]) * if r > 0 { 0.5 } else { 1.0 }).sum();
        let [mut ds, mut ss, mut dd, mut own]: [Vec<f32>; 4] = Default::default();
        for s in &sums {
            let level = if s.n > 0.0 { (s.level / s.n).max(0.0) } else { 0.0 };
            let weight = 1.0 / (level + 1e-3);
            ds.push((weight * s.ds) as f32);
            ss.push((weight * s.ss) as f32);
            dd.push((weight * s.dd) as f32);
            own.push((weight * 2.0 * s.n * (noise[0] as f64 * level + noise[1] as f64)) as f32);
        }
        for v in [&mut ds, &mut ss, &mut dd, &mut own] { smooth(v, cols, rows); }
        // Noise only hides the relation: its share comes out of both energies, at most three quarters of them.
        let score: Vec<f32> = (0..sums.len()).map(|i| {
            let (predicted, measured) = ((ss[i] - own[i] * power / 8.0).max(0.25 * ss[i]), (dd[i] - own[i]).max(0.25 * dd[i]));
            ds[i] / (predicted * measured + 1e-20).sqrt()
        }).collect();
        score.iter().any(|&s| s < -LIMIT).then_some(Self { cols, rows, score, first, blocks: [bw, bh] })
    }

    /// Share of the picture in reversed order, for the log.
    pub fn share(&self) -> f32 {
        self.score.iter().filter(|&&s| s < -LIMIT).count() as f32 / self.score.len() as f32
    }

    /// Where the sample that belongs at (x, y) was measured.
    pub fn source(&self, x: usize, y: usize) -> (usize, usize) {
        let [fx, fy] = self.first;
        if x < fx || y < fy { return (x, y); }
        let (bx, by) = ((x - fx) / 2, (y - fy) / 2);
        if bx >= self.blocks[0] || by >= self.blocks[1] { return (x, y); }
        let at = |b: usize, n: usize| {
            let f = ((b as f32 + 0.5) / TILE as f32 - 0.5).clamp(0.0, (n - 1) as f32);
            let i = (f as usize).min(n.saturating_sub(2));
            (i, (i + 1).min(n - 1), f - i as f32)
        };
        let ((x0, x1, tx), (y0, y1, ty)) = (at(bx, self.cols), at(by, self.rows));
        let row = |r: usize| { let (a, b) = (self.score[r * self.cols + x0], self.score[r * self.cols + x1]); a + (b - a) * tx };
        let (a, b) = (row(y0), row(y1));
        if a + (b - a) * ty >= -LIMIT { return (x, y); }
        (2 * (fx + 2 * bx) + 1 - x, 2 * (fy + 2 * by) + 1 - y)
    }
}

/// Twice [1 2 1] / 4 in both directions, borders repeated.
fn smooth(v: &mut Vec<f32>, cols: usize, rows: usize) {
    for _ in 0..2 {
        for down in [false, true] {
            *v = (0..v.len()).map(|i| {
                let (x, y) = (i % cols, i / cols);
                let (p, q) = if down { (y.saturating_sub(1) * cols + x, (y + 1).min(rows - 1) * cols + x) } else { (y * cols + x.saturating_sub(1), y * cols + (x + 1).min(cols - 1)) };
                0.25 * v[p] + 0.5 * v[i] + 0.25 * v[q]
            }).collect();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Smooth random texture, read by blocks whose pixels are `step` apart.
    fn picture(step: f32, first: [usize; 2]) -> impl Fn(usize, usize) -> Option<f32> + Sync {
        move |x, y| {
            let place = |v: usize, first: usize| { let b = (v + 2 - first) / 2; let c = (2 * b + first) as f32 - 1.5; c + ((v + first) % 2) as f32 * step - 0.5 * step };
            let (u, v) = (place(x, first[0]), place(y, first[1]));
            Some(0.4 + 0.1 * (0.31 * u + 0.17 * v).sin() + 0.1 * (0.23 * v - 0.11 * u).sin() + 0.05 * (0.6 * u + 0.45 * v).sin())
        }
    }

    #[test]
    fn plain_sensors_stay_untouched() {
        for first in [[0, 0], [1, 0], [1, 1]] {
            assert!(Views::measure(&picture(1.0, first), 401, 301, first, false, [0.0; 2]).is_none());
        }
    }

    #[test]
    fn reversed_blocks_are_turned() {
        for first in [[0, 0], [1, 0], [0, 1]] {
            let views = Views::measure(&picture(-1.0, first), 401, 301, first, true, [0.0; 2]).expect("reversed");
            assert_eq!(views.share(), 1.0);
            let (seen, truth) = (picture(-1.0, first), picture(1.0, first));
            for y in first[1]..300 / 2 * 2 {
                for x in first[0]..400 / 2 * 2 {
                    let (sx, sy) = views.source(x, y);
                    assert!((seen(sx, sy).unwrap() - truth(x, y).unwrap()).abs() < 1e-3, "{first:?} {x},{y}");
                }
            }
        }
    }
}
