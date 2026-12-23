// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from RapidRAW (github.com/CyberTimon/RapidRAW, b9f3419) src-tauri/src/decode/demosaic.rs and demosaic/cpu.rs:
// the CPU path, developing one rectangle at a time. Quad Bayer (quad.rs) is our own.
use std::sync::LazyLock;

use glam::{Vec3, Vec4, Vec4Swizzles};
use rawler::RawImageData;
use rawler::cfa::CFALayout;
use rawler::imgop::{Dim2, Point, Rect};
use rawler::rawimage::{RawImage, RawPhotometricInterpretation};
use rayon::prelude::*;

use super::{hgf, quad, views};

const PEDESTAL_SIGMAS: f32 = 6.0;
const MIN_SHADOW_SAMPLES: u64 = 4096;
const NOISE_BINS: usize = 4096;
const NOISE_RANGE: f32 = 0.05;
const HALF_NORMAL_MEDIAN: f32 = 0.6745;
/// Colour patterns are kept on a 12 x 12 grid: a multiple of Bayer's 2, Quad Bayer's 4 and X-Trans' 6.
pub(super) const GRID: usize = 24;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Pattern {
    Bayer,
    Quad,
    XTrans,
    /// Squares of 3 x 3 and 4 x 4 pixels of one colour in a Bayer pattern.
    Nona,
    Hexa,
}

impl Pattern {
    fn period(self) -> usize {
        match self {
            Pattern::Bayer => 2,
            Pattern::Quad => 4,
            Pattern::XTrans | Pattern::Nona => 6,
            Pattern::Hexa => 8,
        }
    }

    /// Scratch planes per texel: b1 (Vec4), b2 (f32) and words (u32).
    fn planes(self) -> [usize; 3] {
        match self {
            Pattern::Bayer => [10, 1, 0],
            Pattern::Quad | Pattern::Nona | Pattern::Hexa => [0, 0, 0],
            Pattern::XTrans => [8, 8, 1],
        }
    }

    /// Side of the block averaged into one pixel by [`Mosaic::bin`].
    pub fn bin(self) -> usize {
        match self {
            Pattern::Bayer => 4,
            Pattern::Quad | Pattern::Hexa => 8,
            Pattern::Nona => 6,
            Pattern::XTrans => 3,
        }
    }
}

type Hexagons = [[[[i32; 2]; 8]; 3]; 3];

/// Samples behind one colour filter each.
pub struct Mosaic<'a> {
    data: Samples<'a>,
    stride: usize,
    domain: Rect,
    pub pattern: Pattern,
    colors: [[u8; GRID]; GRID],
    hex: Hexagons,
    solitary: [usize; 2],
    black: [f32; 4],
    scale: f32,
    wb: [f32; 3],
    pub noise: f32,
    /// Quad Bayer: the sensitivity of each pixel against the rest of its block.
    gains: Option<std::sync::Arc<quad::SubGains>>,
    /// Quad Bayer: regions whose blocks are in reversed order.
    views: Option<std::sync::Arc<views::Views>>,
    /// The network that demosaics this mosaic, with everything it needs to know.
    learned: std::sync::OnceLock<Option<Learned>>,
}

#[derive(Clone, Copy)]
struct Learned {
    net: hgf::Net,
    offset: [usize; 2],
    noise: [f32; 2],
    /// What the network is told, as a multiple of `noise` ([`hgf::set_noise_removal`]).
    removal: f32,
}

enum Samples<'a> {
    Stored(&'a RawImageData),
    Binned(Vec<f32>),
}

fn markesteijn_hexagons(colors: &[[u8; GRID]; GRID]) -> Option<(Hexagons, [usize; 2])> {
    const ORTH: [i32; 12] = [1, 0, 0, 1, -1, 0, 0, -1, 1, 0, 0, 1];
    const PATT: [[i32; 16]; 2] = [
        [0, 1, 0, -1, 2, 0, -1, 0, 1, 1, 1, -1, 0, 0, 0, 0],
        [0, 1, 0, -2, 1, 0, -2, 0, 1, 1, -2, -2, 1, -1, -1, 1],
    ];
    let color = |row: i32, col: i32| colors[row.rem_euclid(6) as usize][col.rem_euclid(6) as usize];
    let mut hex: Hexagons = Default::default();
    let mut filled = [[false; 3]; 3];
    let mut solitary = None;
    for row in 0..3 {
        for col in 0..3 {
            let g = (color(row, col) == 1) as usize;
            let mut ng = 0;
            for d in (0..10).step_by(2) {
                if color(row + ORTH[d], col + ORTH[d + 2]) == 1 {
                    ng = 0;
                } else {
                    ng += 1;
                }
                if ng == 4 {
                    solitary = Some([row as usize, col as usize]);
                }
                if ng == g + 1 {
                    for c in 0..8 {
                        let v = ORTH[d] * PATT[g][c * 2] + ORTH[d + 1] * PATT[g][c * 2 + 1];
                        let h = ORTH[d + 2] * PATT[g][c * 2] + ORTH[d + 3] * PATT[g][c * 2 + 1];
                        hex[row as usize][col as usize][c ^ ((g * 2) & d)] = [h, v];
                    }
                    filled[row as usize][col as usize] = true;
                }
            }
        }
    }
    if !filled.iter().flatten().all(|&f| f) {
        return None;
    }
    Some((hex, solitary?))
}

pub(super) fn mosaic_domain(raw_image: &RawImage) -> Option<Rect> {
    active_domain(raw_image, 64)
}

pub(super) fn active_domain(raw_image: &RawImage, min_size: usize) -> Option<Rect> {
    let domain = raw_image
        .active_area
        .unwrap_or(Rect::new(Point::zero(), raw_image.dim()));
    (domain.p.x + domain.d.w <= raw_image.width
        && domain.p.y + domain.d.h <= raw_image.height
        && domain.d.w >= min_size
        && domain.d.h >= min_size)
        .then_some(domain)
}

pub(super) fn black_levels(raw_image: &RawImage) -> Option<[f32; 4]> {
    let black = &raw_image.blacklevel;
    if black.cpp != 1 || black.delta_h.iter().chain(&black.delta_v).any(|d| d.n != 0) {
        return None;
    }
    let area = Rect::new(Point::zero(), raw_image.dim());
    let levels: [f32; 4] = std::array::from_fn(|i| black.level(i / 2, i % 2, 0, area));
    (0..2 * black.height)
        .all(|row| {
            (0..2 * black.width)
                .all(|col| black.level(row, col, 0, area) == levels[(row & 1) * 2 + (col & 1)])
        })
        .then_some(levels)
}

pub(super) fn white_level(raw_image: &RawImage) -> f32 {
    raw_image
        .whitelevel
        .0
        .first()
        .copied()
        .unwrap_or(u16::MAX as u32) as f32
}

impl Mosaic<'static> {
    /// A mosaic of black-subtracted samples, 1.0 = white, white balanced already.
    pub fn of(data: Vec<f32>, width: usize, height: usize, cfa: &rawler::cfa::CFA, noise: f32) -> Option<Self> {
        let colors: [[u8; GRID]; GRID] = std::array::from_fn(|y| std::array::from_fn(|x| cfa.color_at(y, x) as u8));
        let (pattern, (hex, solitary)) = match cfa.width {
            2 => (Pattern::Bayer, Default::default()),
            4 if quad::is_quad(&colors) => (Pattern::Quad, Default::default()),
            6 if matches!(hgf::layout(&colors), Some((3, _))) => (Pattern::Nona, Default::default()),
            6 => (Pattern::XTrans, markesteijn_hexagons(&colors)?),
            8 if matches!(hgf::layout(&colors), Some((4, _))) => (Pattern::Hexa, Default::default()),
            _ => return None,
        };
        (data.len() == width * height).then(|| Self {
            data: Samples::Binned(data),
            stride: width,
            domain: Rect::new(Point::zero(), Dim2::new(width, height)),
            pattern, colors, hex, solitary, black: [0.0; 4], scale: 1.0, wb: [1.0; 3], noise, gains: None, views: None, learned: Default::default(),
        })
    }
}

impl<'a> Mosaic<'a> {
    pub fn new(raw_image: &'a RawImage, wb: [f32; 3]) -> Option<Self> {
        let RawPhotometricInterpretation::Cfa(config) = &raw_image.photometric else {
            return None;
        };
        let len = match &raw_image.data {
            RawImageData::Integer(data) => data.len(),
            RawImageData::Float(data) => data.len(),
        };
        if raw_image.cpp != 1
            || config.layout != CFALayout::Rectangular
            || len < raw_image.width * raw_image.height
            || wb.iter().any(|c| !c.is_finite() || *c <= 0.0)
        {
            return None;
        }
        let pattern = match (config.cfa.width, config.cfa.height) {
            (2, 2) => Pattern::Bayer,
            (4, 4) => Pattern::Quad,
            (6, 6) => Pattern::XTrans,
            (8, 8) => Pattern::Hexa,
            _ => return None,
        };
        let colors: [[u8; GRID]; GRID] =
            std::array::from_fn(|y| std::array::from_fn(|x| config.cfa.color_at(y, x) as u8));
        // 3 x 3 and 4 x 4 squares have no demosaic but the learned one.
        let pattern = match (pattern, hgf::layout(&colors)) {
            (Pattern::XTrans | Pattern::Hexa, Some((block, _))) if !hgf::available() || block < 3 => return None,
            (Pattern::XTrans, Some(_)) => Pattern::Nona,
            (Pattern::Hexa, None) => return None,
            (pattern, _) => pattern,
        };
        let counts = [0u8, 1, 2].map(|c| colors.iter().flatten().filter(|&&v| v == c).count());
        if colors.iter().flatten().any(|&c| c > 2) || counts.contains(&0) {
            return None;
        }
        let (hex, solitary) = match pattern {
            Pattern::Bayer => Default::default(),
            Pattern::Quad if quad::is_quad(&colors) => Default::default(),
            Pattern::Quad => return None,
            Pattern::Nona | Pattern::Hexa => Default::default(),
            Pattern::XTrans if counts == [128, 320, 128] => markesteijn_hexagons(&colors)?,
            Pattern::XTrans => return None,
        };

        let domain = mosaic_domain(raw_image)?;
        let black = black_levels(raw_image)?;
        let white = white_level(raw_image);

        let mut mosaic = Self {
            data: Samples::Stored(&raw_image.data),
            stride: raw_image.width,
            domain,
            pattern,
            colors,
            hex,
            solitary,
            black,
            scale: 1.0 / (white - black[0]).max(1.0),
            wb,
            noise: 0.0,
            gains: None,
            views: None,
            learned: Default::default(),
        };
        mosaic.noise = mosaic.read_noise();
        Some(mosaic)
    }

    /// Averages every same-colour 2 x 2 block of a Quad Bayer mosaic: the plain
    /// Bayer mosaic of half the size that the sensor itself bins to.
    pub fn quad_to_bayer(&self) -> Option<Mosaic<'static>> {
        if self.pattern != Pattern::Quad {
            return None;
        }
        let Rect { p, d } = self.domain;
        let (ox, oy) = quad::block_phase(&self.colors, p.x, p.y);
        let (x0, y0) = (p.x + ox, p.y + oy);
        let (width, height) = ((p.x + d.w - x0) / 2, (p.y + d.h - y0) / 2);
        if width < 64 || height < 64 {
            return None;
        }
        let mut data = vec![0.0f32; width * height];
        data.par_chunks_exact_mut(width).enumerate().for_each(|(y, row)| {
            for (x, out) in row.iter_mut().enumerate() {
                let mut sum = 0.0;
                for (sx, sy) in [(0, 0), (1, 0), (0, 1), (1, 1)] {
                    let (ax, ay) = (x0 + 2 * x + sx, y0 + 2 * y + sy);
                    let gain = self.gains.as_ref().map_or(1.0, |g| g.at(ax - p.x, ay - p.y));
                    sum += (self.sample(ay * self.stride + ax) - self.black[(ay & 1) * 2 + (ax & 1)]) * gain;
                }
                *out = 0.25 * self.scale * sum;
            }
        });
        Some(Mosaic {
            data: Samples::Binned(data),
            stride: width,
            domain: Rect::new(Point::zero(), Dim2::new(width, height)),
            pattern: Pattern::Bayer,
            colors: std::array::from_fn(|y| {
                std::array::from_fn(|x| self.colors[(y0 + 2 * y) % GRID][(x0 + 2 * x) % GRID])
            }),
            hex: Default::default(),
            solitary: [0; 2],
            black: [0.0; 4],
            scale: 1.0,
            wb: self.wb,
            noise: self.noise * 0.5,
            gains: None,
            views: None,
            learned: Default::default(),
        })
    }

    /// Quad Bayer, 3 x 3 and 4 x 4: how much light each pixel collects against the rest of its block.
    pub(super) fn measure_gains(&self) -> Option<std::sync::Arc<quad::SubGains>> {
        let Rect { p, d } = self.domain;
        if !matches!(self.pattern, Pattern::Quad | Pattern::Nona | Pattern::Hexa) {
            return None;
        }
        let colors = std::array::from_fn(|y| std::array::from_fn(|x| self.colors[(y + p.y) % GRID][(x + p.x) % GRID]));
        let sample = |x: usize, y: usize| {
            let (ax, ay) = (p.x + x, p.y + y);
            (self.sample(ay * self.stride + ax) - self.black[(ay & 1) * 2 + (ax & 1)]) * self.scale
        };
        quad::SubGains::measure(&sample, d.w, d.h, &colors).map(std::sync::Arc::new)
    }

    /// Quad Bayer with a shared lens per block: where defocus reversed the pixels. After [`Self::with_gains`].
    pub(super) fn measure_views(&self) -> Option<std::sync::Arc<views::Views>> {
        if self.pattern != Pattern::Quad { return None; }
        let Learned { offset, noise, .. } = self.learned()?;
        let Rect { p, d } = self.domain;
        let first = [(p.x + offset[0]) % 2, (p.y + offset[1]) % 2];
        let color = |x: usize, y: usize| self.colors[(p.y + y) % GRID][(p.x + x) % GRID] as usize;
        let level = |x: usize, y: usize| {
            let v = self.level(p.x + x, p.y + y);
            let raw = (self.sample((p.y + y) * self.stride + p.x + x) - self.black[((p.y + y) & 1) * 2 + ((p.x + x) & 1)]) * self.scale;
            (raw < 0.998).then(|| v * self.wb[color(x, y)])
        };
        let found = views::Views::measure(&level, d.w, d.h, first, color(first[0], first[1]) == 1, [noise[0] * self.wb[1], noise[1] * sq(self.wb[1])]);
        if let Some(found) = &found { log::info!("Quad Bayer: {:.0} % of the picture in reversed order", found.share() * 100.0); }
        found.map(std::sync::Arc::new)
    }

    pub(super) fn with_views(mut self, views: Option<std::sync::Arc<views::Views>>) -> Self {
        self.views = views;
        self
    }

    pub(super) fn with_gains(mut self, gains: Option<std::sync::Arc<quad::SubGains>>) -> Self {
        self.gains = gains;
        self
    }

    /// First sample of the [`Self::quad_to_bayer`] mosaic, relative to the domain.
    pub fn quad_origin(&self) -> (usize, usize) {
        quad::block_phase(&self.colors, self.domain.p.x, self.domain.p.y)
    }

    fn read_noise(&self) -> f32 {
        let Rect { p, d } = self.domain;
        let unit = NOISE_BINS as f32 / NOISE_RANGE;
        let hist = (p.y..p.y + d.h)
            .into_par_iter()
            .filter(|y| y & 2 == 0)
            .fold(
                || vec![0u64; NOISE_BINS],
                |mut hist, y| {
                    let line = y * self.stride;
                    let black = &self.black[(y & 1) * 2..(y & 1) * 2 + 2];
                    for x in p.x..p.x + d.w {
                        let below = (black[x & 1] - self.sample(line + x)) * self.scale;
                        if below > 0.0 {
                            hist[((below * unit) as usize).min(NOISE_BINS - 1)] += 1;
                        }
                    }
                    hist
                },
            )
            .reduce(
                || vec![0u64; NOISE_BINS],
                |mut a, b| {
                    a.iter_mut().zip(b).for_each(|(a, b)| *a += b);
                    a
                },
            );
        let total: u64 = hist.iter().sum();
        if total < MIN_SHADOW_SAMPLES {
            return 0.0;
        }
        let mut seen = 0;
        let median = hist
            .iter()
            .position(|&n| {
                seen += n;
                2 * seen >= total
            })
            .unwrap_or(0);
        (median as f32 + 0.5) / unit / HALF_NORMAL_MEDIAN
    }

    pub fn floor(&self) -> [f32; 3] {
        let [r, g, b, _] = self.lift();
        [r, g, b]
    }

    fn lift(&self) -> [f32; 4] {
        let pedestal = PEDESTAL_SIGMAS * self.noise;
        [
            pedestal * self.wb[0],
            pedestal * self.wb[1],
            pedestal * self.wb[2],
            pedestal,
        ]
    }

    #[inline]
    fn sample(&self, i: usize) -> f32 {
        match &self.data {
            Samples::Stored(RawImageData::Integer(data)) => data[i] as f32,
            Samples::Stored(RawImageData::Float(data)) => data[i],
            Samples::Binned(data) => data[i],
        }
    }

    pub fn domain(&self) -> Rect {
        self.domain
    }

    pub fn bin(&self) -> (Vec<[f32; 3]>, Dim2) {
        let size = self.pattern.bin();
        let align = |start: usize, solitary: usize| match self.pattern {
            Pattern::Bayer | Pattern::Quad | Pattern::Nona | Pattern::Hexa => start,
            Pattern::XTrans => start + (solitary + 2 + 3 - start % 3) % 3,
        };
        let x0 = align(self.domain.p.x, self.solitary[1]);
        let y0 = align(self.domain.p.y, self.solitary[0]);
        let width = (self.domain.p.x + self.domain.d.w - x0) / size;
        let height = (self.domain.p.y + self.domain.d.h - y0) / size;

        let gain: [[(usize, f32, f32); GRID]; GRID] = std::array::from_fn(|y| {
            std::array::from_fn(|x| {
                let c = self.colors[y][x] as usize;
                (
                    c,
                    self.black[(y & 1) * 2 + (x & 1)],
                    self.scale * self.wb[c],
                )
            })
        });
        let mut counts = [0f32; 3];
        for y in 0..size {
            for x in 0..size {
                counts[gain[(y0 + y) % GRID][(x0 + x) % GRID].0] += 1.0;
            }
        }
        let norm = counts.map(|n| 1.0 / n);

        let mut out = vec![[0.0f32; 3]; width * height];
        out.par_chunks_exact_mut(width)
            .enumerate()
            .for_each(|(by, row)| {
                let top = y0 + by * size;
                for (bx, px) in row.iter_mut().enumerate() {
                    let left = x0 + bx * size;
                    let mut sum = [0.0f32; 3];
                    for y in top..top + size {
                        let line = y * self.stride;
                        let lut = &gain[y % GRID];
                        for x in left..left + size {
                            let (c, black, mul) = lut[x % GRID];
                            sum[c] += (self.sample(line + x) - black) * mul;
                        }
                    }
                    *px = std::array::from_fn(|c| sum[c] * norm[c]);
                }
            });
        (out, Dim2::new(width, height))
    }

}

const EPS: f32 = 1e-5;
const EPSSQ: f32 = 1e-10;
const CARDINAL_FLAT: f32 = EPS + 1e-4;
const CARDINAL_EDGE: f32 = EPS + 1e-3;
const DEBIAS: [f32; 7] = [1.0, 6.0, 15.0, 20.0, 15.0, 6.0, 1.0];
const DEBIAS_NORM: f32 = 1.0 / 64.0;
const DEBIAS_LIMIT: f32 = 0.04;
const RB_EPS: f32 = 1e-5;
const RB_SHOT: f32 = 1e-4;
const RB_SIGMA: f32 = 1.5;
const RB_TINY: f32 = 1e-20;
const RB_RADIUS: usize = 4;
const RB_AREA: f32 = 81.0;

const STATE: usize = 0;
const STATS: usize = 2;
const COEF: usize = 6;
const CRIT: usize = 9;
const EDGES: usize = STATS;
const SMOOTH: usize = COEF;
const TENTATIVE: usize = STATE;
const REFINED: usize = 1;

const DIAGONALS: [[isize; 2]; 4] = [[1, 0], [0, 1], [1, 1], [-1, 1]];

static GAUSS: LazyLock<([f32; 11], f32)> = LazyLock::new(|| {
    let kernel = std::array::from_fn(|s| (-0.5 * sq((s as f32 - 5.0) / RB_SIGMA)).exp());
    (kernel, kernel.iter().sum())
});

type Stage = (fn(&mut Tile, [usize; 2]), [usize; 2]);
type Output = (fn(&Tile, usize) -> [f32; 3], [usize; 2]);

const BAYER: (&[Stage], Output) = (
    &[
        (Tile::rcd_vh, [4, 4]),
        (Tile::rcd_green, [4, 4]),
        (Tile::rcd_debias_h, [3, 0]),
        (Tile::rcd_debias_v, [0, 3]),
        (Tile::rb_prepare, [2, 2]),
        (Tile::rb_stats, [RB_RADIUS, 0]),
        (Tile::rb_coef, [0, RB_RADIUS]),
        (Tile::rb_average, [RB_RADIUS, 0]),
        (Tile::rb_tentative, [0, RB_RADIUS]),
        (Tile::rb_residual, [1, 1]),
        (Tile::rb_edges, [1, 1]),
        (Tile::rb_smooth, [5, 0]),
    ],
    (Tile::rb_out, [0, 5]),
);

const MARKESTEIJN: (&[Stage], Output) = (
    &[
        (Tile::xt_minmax, [2, 2]),
        (Tile::xt_green, [3, 3]),
        (|tile, reach| tile.xt_solitary(reach, 0), [2, 2]),
        (|tile, reach| tile.xt_redblue(reach, 0), [3, 3]),
        (|tile, reach| tile.xt_greens(reach, 0), [2, 2]),
        (|tile, reach| tile.xt_recalc(reach, 0), [2, 2]),
        (|tile, reach| tile.xt_commit(reach, 0), [0, 0]),
        (|tile, reach| tile.xt_solitary(reach, 4), [2, 2]),
        (|tile, reach| tile.xt_redblue(reach, 4), [3, 3]),
        (|tile, reach| tile.xt_greens(reach, 4), [2, 2]),
        (|tile, reach| tile.xt_recalc(reach, 4), [2, 2]),
        (|tile, reach| tile.xt_commit(reach, 4), [0, 0]),
        (|tile, reach| tile.xt_solitary(reach, 4), [2, 2]),
        (|tile, reach| tile.xt_redblue(reach, 4), [3, 3]),
        (|tile, reach| tile.xt_greens(reach, 4), [2, 2]),
        (Tile::xt_drv, [1, 1]),
        (Tile::xt_homo, [1, 1]),
    ],
    (Tile::xt_out, [2, 2]),
);

fn cardinal_eps(grad: f32) -> f32 {
    let u = ((grad - CARDINAL_FLAT) / (CARDINAL_EDGE - CARDINAL_FLAT)).clamp(0.0, 1.0);
    EPS * (1.0 - u * u * (3.0 - 2.0 * u))
}

fn sq(v: f32) -> f32 {
    v * v
}

fn shifted(i: usize, offset: isize) -> usize {
    i.wrapping_add_signed(offset)
}

fn region(w: usize, h: usize, [rx, ry]: [usize; 2]) -> impl Iterator<Item = (usize, usize, usize)> {
    (ry..h - ry).flat_map(move |y| (rx..w - rx).map(move |x| (x, y, y * w + x)))
}

fn fold(v: isize, lo: usize, len: usize, period: isize) -> usize {
    let (lo, hi) = (lo as isize, (lo + len) as isize);
    let mut r = v;
    if v < lo {
        r = 2 * lo - v;
        r -= (r - v).rem_euclid(period);
        if r < lo {
            r += period;
        }
    } else if v >= hi {
        r = 2 * (hi - 1) - v;
        r += (v - r).rem_euclid(period);
        if r >= hi {
            r -= period;
        }
    }
    r.clamp(lo, hi - 1) as usize
}

fn window<const N: usize>(b1: &[Vec4], n: usize, plane: usize, i: usize, step: usize) -> [Vec4; N] {
    let mut sums = [Vec4::ZERO; N];
    for q in (i - RB_RADIUS * step..=i + RB_RADIUS * step).step_by(step) {
        for (k, sum) in sums.iter_mut().enumerate() {
            *sum += b1[(plane + k) * n + q];
        }
    }
    sums
}

fn color_coef(s0: Vec4, s1: Vec4) -> ([f32; 2], [f32; 3]) {
    let n = s0.x.max(1e-12);
    let mg = s0.y / n;
    let mx = s0.z / n;
    let a = (s1.y / n - mg * mx) / (s0.w / n - mg * mg + RB_EPS + RB_SHOT * mg);
    let b = mx - a * mg;
    let a2 = s1.z / (s1.w + RB_EPS + RB_SHOT * 20.0 * s0.y);
    let b2 = mx - a2 * mg;
    let e = (s1.x - 2.0 * a2 * s1.y - 2.0 * b2 * s0.z
        + a2 * a2 * s0.w
        + 2.0 * a2 * b2 * s0.y
        + b2 * b2 * s0.x)
        / n;
    let wt = 1.0 / e.max(1e-10);
    ([a, b], [wt * a2, wt * b2, wt])
}

fn yuv(c: Vec4) -> Vec3 {
    let y = 0.2627 * c.x + 0.6780 * c.y + 0.0593 * c.z;
    Vec3::new(y, (c.z - y) * 0.56433, (c.x - y) * 0.67815)
}

struct Tile {
    pattern: Pattern,
    w: usize,
    h: usize,
    n: usize,
    phase: [usize; 2],
    solitary: [usize; 2],
    hex: [[[isize; 8]; 3]; 3],
    tint: Vec<u8>,
    cfa: Vec<f32>,
    b0: Vec<[f32; 2]>,
    b1: Vec<Vec4>,
    b2: Vec<f32>,
    words: Vec<u32>,
    quad: quad::Planes,
}

impl Tile {
    fn new(pattern: Pattern, texels: usize) -> Self {
        let [b1, b2, words] = pattern.planes();
        Self {
            pattern,
            w: 0,
            h: 0,
            n: 0,
            phase: [0; 2],
            solitary: [0; 2],
            hex: Default::default(),
            tint: vec![0; texels],
            cfa: vec![0.0; texels],
            b0: vec![[0.0; 2]; texels],
            b1: vec![Vec4::ZERO; texels * b1],
            b2: vec![0.0; texels * b2],
            words: vec![0; texels * words],
            quad: Default::default(),
        }
    }

    fn load(&mut self, mosaic: &Mosaic, origin: [isize; 2], w: usize, h: usize) {
        self.w = w;
        self.h = h;
        self.n = w * h;
        self.phase = origin.map(|o| o.rem_euclid(GRID as isize) as usize);
        self.solitary = [
            (origin[0] - mosaic.solitary[1] as isize).rem_euclid(3) as usize,
            (origin[1] - mosaic.solitary[0] as isize).rem_euclid(3) as usize,
        ];
        self.hex = mosaic
            .hex
            .map(|row| row.map(|site| site.map(|[dx, dy]| dy as isize * w as isize + dx as isize)));

        let period = mosaic.pattern.period() as isize;
        let domain = mosaic.domain;
        let pedestal = mosaic.lift()[3];
        let columns: Vec<usize> = (0..w)
            .map(|x| fold(origin[0] + x as isize, domain.p.x, domain.d.w, period))
            .collect();
        for y in 0..h {
            let ay = fold(origin[1] + y as isize, domain.p.y, domain.d.h, period);
            let line = ay * mosaic.stride;
            let colors = &mosaic.colors[(self.phase[1] + y) % GRID];
            for (x, &ax) in columns.iter().enumerate() {
                let color = colors[(self.phase[0] + x) % GRID];
                let black = mosaic.black[(ay & 1) * 2 + (ax & 1)];
                let gain = mosaic.gains.as_ref().map_or(1.0, |g| g.at(ax - domain.p.x, ay - domain.p.y));
                self.tint[y * w + x] = color;
                self.cfa[y * w + x] =
                    ((mosaic.sample(line + ax) - black) * mosaic.scale * gain + pedestal).max(0.0)
                        * mosaic.wb[color as usize];
            }
        }
    }

    fn rcd_vh(&mut self, reach: [usize; 2]) {
        let Self { w, h, cfa, b0, .. } = self;
        let w = *w;
        let hpf = |i: usize, s: usize| {
            sq(cfa[i - 3 * s] - cfa[i - s] - cfa[i + s] + cfa[i + 3 * s]
                - 3.0 * (cfa[i - 2 * s] + cfa[i + 2 * s])
                + 6.0 * cfa[i])
        };
        for (_, _, i) in region(w, *h, reach) {
            let v = EPSSQ.max(hpf(i - w, w) + hpf(i, w) + hpf(i + w, w));
            let hz = EPSSQ.max(hpf(i - 1, 1) + hpf(i, 1) + hpf(i + 1, 1));
            let lowpass = cfa[i]
                + 0.5 * (cfa[i - w] + cfa[i + w] + cfa[i - 1] + cfa[i + 1])
                + 0.25 * (cfa[i - w - 1] + cfa[i - w + 1] + cfa[i + w - 1] + cfa[i + w + 1]);
            b0[i] = [v / (v + hz), lowpass];
        }
    }

    fn rcd_green(&mut self, reach: [usize; 2]) {
        let Self {
            w,
            h,
            tint,
            cfa,
            b0,
            b2,
            ..
        } = self;
        let row = *w as isize;
        for (_, _, i) in region(*w, *h, reach) {
            let c0 = cfa[i];
            if tint[i] == 1 {
                b2[i] = c0;
                continue;
            }
            let mos = |o: isize| cfa[shifted(i, o)];
            let vh = |o: isize| b0[shifted(i, o)][0];
            let lowpass = |o: isize| b0[shifted(i, o)][1];
            let grad = |o: isize| {
                EPS + (mos(o) - mos(-o)).abs()
                    + (c0 - mos(2 * o)).abs()
                    + (mos(o) - mos(3 * o)).abs()
                    + (mos(2 * o) - mos(4 * o)).abs()
            };
            let (north, south, west, east) = (grad(-row), grad(row), grad(-1), grad(1));
            let l = lowpass(0);
            let num = l + l + cardinal_eps(north.max(south).max(west.max(east)));
            let est = |o: isize| mos(o) * num / (EPS + l + lowpass(2 * o));
            let v_est = (south * est(-row) + north * est(row)) / (north + south);
            let h_est = (west * est(1) + east * est(-1)) / (east + west);
            let center = vh(0);
            let around = 0.25 * (vh(-row - 1) + vh(-row + 1) + vh(row - 1) + vh(row + 1));
            let disc = if (0.5 - center).abs() < (0.5 - around).abs() {
                around
            } else {
                center
            }
            .clamp(0.0, 1.0);
            b2[i] = v_est * (1.0 - disc) + h_est * disc;
        }
    }

    fn rcd_debias_h(&mut self, reach: [usize; 2]) {
        let Self {
            w, h, tint, b0, b2, ..
        } = self;
        for (_, _, i) in region(*w, *h, reach) {
            let mut sums = [0.0f32; 2];
            for (k, weight) in DEBIAS.iter().enumerate() {
                let q = i + k - 3;
                let g = b2[q];
                sums[0] += weight * if tint[q] == 1 { -g } else { g };
                sums[1] += weight * g;
            }
            b0[i] = sums.map(|sum| sum * DEBIAS_NORM);
        }
    }

    fn rcd_debias_v(&mut self, reach: [usize; 2]) {
        let Self {
            w, h, tint, b0, b2, ..
        } = self;
        let w = *w;
        for (_, _, i) in region(w, *h, reach) {
            if tint[i] == 1 {
                continue;
            }
            let mut sums = [0.0f32; 2];
            for (k, weight) in DEBIAS.iter().enumerate() {
                let [modulated, level] = b0[i + k * w - 3 * w];
                sums[0] += weight * modulated;
                sums[1] += weight * level;
            }
            let limit = DEBIAS_LIMIT * sums[1] * DEBIAS_NORM;
            b2[i] -= (2.0 * sums[0] * DEBIAS_NORM).max(-limit).min(limit);
        }
    }

    fn rb_prepare(&mut self, reach: [usize; 2]) {
        let Self {
            w,
            h,
            n,
            tint,
            cfa,
            b1,
            b2,
            ..
        } = self;
        let (w, n) = (*w, *n);
        for (_, _, i) in region(w, *h, reach) {
            let mut state = [Vec4::ZERO; 2];
            if tint[i] != 1 {
                let laplacian = |plane: &[f32]| {
                    4.0 * plane[i]
                        - plane[i - 2]
                        - plane[i + 2]
                        - plane[i - 2 * w]
                        - plane[i + 2 * w]
                };
                let (g, x) = (b2[i], cfa[i]);
                let (lg, lx) = (laplacian(b2), laplacian(cfa));
                state = [
                    Vec4::new(1.0, g, x, g * g),
                    Vec4::new(x * x, g * x, lg * lx, lg * lg),
                ];
            }
            b1[STATE * n + i] = state[0];
            b1[(STATE + 1) * n + i] = state[1];
        }
    }

    fn rb_stats(&mut self, reach: [usize; 2]) {
        let Self {
            w, h, n, tint, b1, ..
        } = self;
        let n = *n;
        for (_, _, i) in region(*w, *h, reach) {
            let mut sums = [Vec4::ZERO; 4];
            for q in i - RB_RADIUS..=i + RB_RADIUS {
                let slot = if tint[q] == 0 { 0 } else { 2 };
                sums[slot] += b1[STATE * n + q];
                sums[slot + 1] += b1[(STATE + 1) * n + q];
            }
            for (k, sum) in sums.into_iter().enumerate() {
                b1[(STATS + k) * n + i] = sum;
            }
        }
    }

    fn rb_coef(&mut self, reach: [usize; 2]) {
        let Self { w, h, n, b1, .. } = self;
        let (w, n) = (*w, *n);
        for (_, _, i) in region(w, *h, reach) {
            let [m0, m1, m2, m3] = window(b1, n, STATS, i, w);
            let (r_ri, r_ml) = color_coef(m0 / RB_AREA, m1 / RB_AREA);
            let (b_ri, b_ml) = color_coef(m2 / RB_AREA, m3 / RB_AREA);
            b1[COEF * n + i] = Vec4::new(r_ri[0], r_ri[1], b_ri[0], b_ri[1]);
            b1[(COEF + 1) * n + i] = Vec4::new(r_ml[0], r_ml[1], r_ml[2], b_ml[0]);
            b1[(COEF + 2) * n + i] = Vec4::new(b_ml[1], b_ml[2], 0.0, 0.0);
        }
    }

    fn rb_average(&mut self, reach: [usize; 2]) {
        let Self { w, h, n, b1, .. } = self;
        let n = *n;
        for (_, _, i) in region(*w, *h, reach) {
            let sums: [Vec4; 3] = window(b1, n, COEF, i, 1);
            for (k, sum) in sums.into_iter().enumerate() {
                b1[(STATS + k) * n + i] = sum;
            }
        }
    }

    fn rb_tentative(&mut self, reach: [usize; 2]) {
        let Self {
            w, h, n, b1, b2, ..
        } = self;
        let (w, n) = (*w, *n);
        for (_, _, i) in region(w, *h, reach) {
            let [s0, s1, s2] = window(b1, n, STATS, i, w);
            let g = b2[i];
            b1[TENTATIVE * n + i] = Vec4::new(
                (s0.x * g + s0.y) / RB_AREA,
                (s1.x * g + s1.y) / s1.z,
                (s0.z * g + s0.w) / RB_AREA,
                (s1.w * g + s2.x) / s2.y,
            );
        }
    }

    fn rb_residual(&mut self, reach: [usize; 2]) {
        let Self {
            w,
            h,
            n,
            tint,
            cfa,
            b1,
            b2,
            ..
        } = self;
        let n = *n;
        let row = *w as isize;
        for (_, _, i) in region(*w, *h, reach) {
            let mut resid = Vec4::ZERO;
            let mut base = [0.0f32; 2];
            for dy in -1..=1isize {
                for dx in -1..=1isize {
                    let q = shifted(i, dy * row + dx);
                    let color = tint[q];
                    if color == 1 {
                        continue;
                    }
                    let k = match (dx == 0, dy == 0) {
                        (true, true) => 1.0,
                        (false, false) => 0.25,
                        _ => 0.5,
                    };
                    let c = cfa[q];
                    let t = b1[TENTATIVE * n + q];
                    if color == 0 {
                        resid += k * Vec4::new(c - t.x, c - t.y, 0.0, 0.0);
                        base[0] += k * (c - b2[q]);
                    } else {
                        resid += k * Vec4::new(0.0, 0.0, c - t.z, c - t.w);
                        base[1] += k * (c - b2[q]);
                    }
                }
            }
            let t = b1[TENTATIVE * n + i];
            let [red, blue] = base.map(|b| b2[i] + b);
            b1[REFINED * n + i] = t + resid;
            b1[CRIT * n + i] = t - Vec4::new(red, red, blue, blue);
        }
    }

    fn rb_edges(&mut self, reach: [usize; 2]) {
        let Self { w, h, n, b1, .. } = self;
        let (w, n) = (*w, *n);
        for (_, _, i) in region(w, *h, reach) {
            let c = CRIT * n + i;
            let d = b1[c];
            let gx = (b1[c + 1] - b1[c - 1]).abs();
            let gy = (b1[c + w] - b1[c - w]).abs();
            b1[EDGES * n + i] = d * d * (gx + gy) * 0.5;
        }
    }

    fn rb_smooth(&mut self, reach: [usize; 2]) {
        let Self { w, h, n, b1, .. } = self;
        let n = *n;
        let (kernel, total) = &*GAUSS;
        for (_, _, i) in region(*w, *h, reach) {
            let mut acc = Vec4::ZERO;
            for (s, k) in kernel.iter().enumerate() {
                acc += *k * b1[EDGES * n + i + s - 5];
            }
            b1[SMOOTH * n + i] = acc / *total;
        }
    }

    fn rb_out(&self, i: usize) -> [f32; 3] {
        let (kernel, total) = &*GAUSS;
        let mut acc = Vec4::ZERO;
        for (s, k) in kernel.iter().enumerate() {
            acc += *k * self.b1[SMOOTH * self.n + i + s * self.w - 5 * self.w];
        }
        let wt = 1.0 / (acc / *total + RB_TINY);
        let x = self.b1[REFINED * self.n + i] * wt;
        let mut r = (x.x + x.y) / (wt.x + wt.y);
        let mut b = (x.z + x.w) / (wt.z + wt.w);
        match self.tint[i] {
            0 => r = self.cfa[i],
            2 => b = self.cfa[i],
            _ => {}
        }
        [r, self.b2[i], b].map(|v| v.max(0.0))
    }

    fn xt_minmax(&mut self, reach: [usize; 2]) {
        let Self {
            w,
            h,
            phase,
            hex,
            tint,
            cfa,
            b0,
            ..
        } = self;
        for (x, y, i) in region(*w, *h, reach) {
            if tint[i] == 1 {
                continue;
            }
            let site = &hex[(phase[1] + y) % 3][(phase[0] + x) % 3];
            let mut range = [f32::MAX, 0.0f32];
            for offset in &site[..6] {
                let v = cfa[shifted(i, *offset)];
                range = [range[0].min(v), range[1].max(v)];
            }
            b0[i] = range;
        }
    }

    fn xt_green(&mut self, reach: [usize; 2]) {
        let Self {
            w,
            h,
            n,
            phase,
            solitary,
            hex,
            tint,
            cfa,
            b0,
            b1,
            ..
        } = self;
        let n = *n;
        for (x, y, i) in region(*w, *h, reach) {
            let f = tint[i] as usize;
            let v = cfa[i];
            let mut init = Vec4::ZERO;
            init[f] = v;
            for d in 0..4 {
                b1[d * n + i] = init;
            }
            if f == 1 {
                continue;
            }
            let pick = |o: isize| cfa[shifted(i, o)];
            let [h0, h1, h2, h3, h4, h5, ..] = hex[(phase[1] + y) % 3][(phase[0] + x) % 3];
            let est = [
                (174.0 * (pick(h1) + pick(h0)) - 46.0 * (pick(2 * h1) + pick(2 * h0))) / 256.0,
                (223.0 * pick(h3) + 33.0 * pick(h2) + 92.0 * (v - pick(-h2))) / 256.0,
                (164.0 * pick(h4)
                    + 92.0 * pick(-2 * h4)
                    + 33.0 * (2.0 * v - pick(3 * h4) - pick(-3 * h4)))
                    / 256.0,
                (164.0 * pick(h5)
                    + 92.0 * pick(-2 * h5)
                    + 33.0 * (2.0 * v - pick(3 * h5) - pick(-3 * h5)))
                    / 256.0,
            ];
            let [lo, hi] = b0[i];
            let swap = ((solitary[1] + y) % 3 == 0) as usize;
            for (k, value) in est.into_iter().enumerate() {
                b1[(k ^ swap) * n + i].y = value.max(lo).min(hi);
            }
        }
    }

    fn xt_solitary(&mut self, reach: [usize; 2], base: usize) {
        let Self {
            w,
            h,
            n,
            solitary,
            tint,
            b1,
            ..
        } = self;
        let (w, n) = (*w, *n);
        for (x, y, i) in region(w, *h, reach) {
            if (solitary[1] + y) % 3 != 0 || (solitary[0] + x) % 3 != 0 {
                continue;
            }
            for k in 0..4 {
                let s = (base + k) * n + i;
                let axis = |unit: usize| {
                    let g0 = b1[s].y;
                    let mut out = Vec3::ZERO;
                    for o in [unit, 2 * unit] {
                        let c = tint[i + o] as usize;
                        let (plus, minus) = (b1[s + o], b1[s - o]);
                        let g = 2.0 * g0 - plus.y - minus.y;
                        out[c >> 1] = (g + plus[c] + minus[c]) * 0.5;
                        out.z += sq(plus.y - minus.y - plus[c] + minus[c]) + sq(g);
                    }
                    out
                };
                let rb = match k {
                    0 => axis(1),
                    1 => axis(w),
                    _ => {
                        let (horizontal, vertical) = (axis(1), axis(w));
                        if horizontal.z < vertical.z {
                            horizontal
                        } else {
                            vertical
                        }
                    }
                };
                b1[s].x = rb.x;
                b1[s].z = rb.y;
            }
        }
    }

    fn xt_redblue(&mut self, reach: [usize; 2], base: usize) {
        let Self {
            w,
            h,
            n,
            solitary,
            tint,
            b1,
            ..
        } = self;
        let (w, n) = (*w, *n);
        for (_, y, i) in region(w, *h, reach) {
            let own = tint[i] as usize;
            if own == 1 {
                continue;
            }
            let f = 2 - own;
            let vertical = (solitary[1] + y) % 3 != 0;
            let (close, far) = if vertical { (w, 3) } else { (1, 3 * w) };
            for k in 0..4 {
                let s = (base + k) * n + i;
                let g0 = b1[s].y;
                let slope = |o: usize| (g0 - b1[s + o].y).abs() + (g0 - b1[s - o].y).abs();
                let use_close = k > 1
                    || (if vertical { k } else { k ^ 1 }) & 1 != 0
                    || slope(close) < 2.0 * slope(far);
                let o = if use_close { close } else { far };
                let (plus, minus) = (b1[s + o], b1[s - o]);
                b1[s][f] = (plus[f] + minus[f] + 2.0 * g0 - plus.y - minus.y) * 0.5;
            }
        }
    }

    fn xt_greens(&mut self, reach: [usize; 2], base: usize) {
        let Self {
            w,
            h,
            n,
            phase,
            solitary,
            hex,
            tint,
            b1,
            ..
        } = self;
        let n = *n;
        for (x, y, i) in region(*w, *h, reach) {
            if tint[i] != 1 || (solitary[1] + y) % 3 == 0 || (solitary[0] + x) % 3 == 0 {
                continue;
            }
            let site = &hex[(phase[1] + y) % 3][(phase[0] + x) % 3];
            for k in 0..4 {
                let s = (base + k) * n + i;
                let (a, b) = (site[2 * k], site[2 * k + 1]);
                let g0 = b1[s].y;
                let (ca, cb) = (b1[shifted(s, a)], b1[shifted(s, b)]);
                let (red, blue) = if a + b != 0 {
                    let g = 3.0 * g0 - 2.0 * ca.y - cb.y;
                    ((g + 2.0 * ca.x + cb.x) / 3.0, (g + 2.0 * ca.z + cb.z) / 3.0)
                } else {
                    let g = 2.0 * g0 - ca.y - cb.y;
                    ((g + ca.x + cb.x) * 0.5, (g + ca.z + cb.z) * 0.5)
                };
                b1[s].x = red;
                b1[s].z = blue;
            }
        }
    }

    fn xt_recalc(&mut self, reach: [usize; 2], src: usize) {
        let Self {
            w,
            h,
            n,
            phase,
            solitary,
            hex,
            tint,
            b0,
            b1,
            b2,
            ..
        } = self;
        let n = *n;
        for (x, y, i) in region(*w, *h, reach) {
            let own = tint[i] as usize;
            if own == 1 {
                continue;
            }
            for k in 0..4 {
                b2[k * n + i] = b1[(src + k) * n + i].y;
            }
            let site = &hex[(phase[1] + y) % 3][(phase[0] + x) % 3];
            let [lo, hi] = b0[i];
            let swap = ((solitary[1] + y) % 3 == 0) as usize;
            for (k, a) in site[3..6].iter().enumerate() {
                let t = (k + 1) ^ swap;
                let s = (src + t) * n + i;
                let (far, near, here) = (b1[shifted(s, -2 * a)], b1[shifted(s, *a)], b1[s]);
                let value = far.y + 2.0 * near.y - far[own] - 2.0 * near[own] + 3.0 * here[own];
                b2[t * n + i] = (value / 3.0).max(lo).min(hi);
            }
        }
    }

    fn xt_commit(&mut self, reach: [usize; 2], src: usize) {
        let Self {
            w,
            h,
            n,
            tint,
            b1,
            b2,
            ..
        } = self;
        let n = *n;
        for (_, _, i) in region(*w, *h, reach) {
            for k in 0..4 {
                let mut value = b1[(src + k) * n + i];
                if tint[i] != 1 {
                    value.y = b2[k * n + i];
                }
                b1[(4 + k) * n + i] = value;
            }
        }
    }

    fn xt_drv(&mut self, reach: [usize; 2]) {
        let Self {
            w, h, n, b1, b2, ..
        } = self;
        let n = *n;
        let row = *w as isize;
        for (_, _, i) in region(*w, *h, reach) {
            for d in 0..8 {
                let [dx, dy] = DIAGONALS[d & 3];
                let o = dy * row + dx;
                let s = d * n + i;
                let t = 2.0 * yuv(b1[s]) - yuv(b1[shifted(s, o)]) - yuv(b1[shifted(s, -o)]);
                b2[s] = t.dot(t);
            }
        }
    }

    fn xt_homo(&mut self, reach: [usize; 2]) {
        let Self {
            w, h, n, b2, words, ..
        } = self;
        let (w, n) = (*w, *n);
        for (_, _, i) in region(w, *h, reach) {
            let threshold = 8.0 * (0..8).map(|d| b2[d * n + i]).fold(f32::MAX, f32::min);
            let mut packed = 0u32;
            for d in 0..8 {
                let s = d * n + i;
                let mut count = 0u32;
                for q in [s - w, s, s + w] {
                    count += b2[q - 1..=q + 1]
                        .iter()
                        .filter(|&&v| v <= threshold)
                        .count() as u32;
                }
                packed |= count << (4 * d);
            }
            words[i] = packed;
        }
    }

    fn xt_out(&self, i: usize) -> [f32; 3] {
        let (mut even, mut odd) = (0u32, 0u32);
        for row in (i - 2 * self.w..=i + 2 * self.w).step_by(self.w) {
            for word in &self.words[row - 2..=row + 2] {
                even += word & 0x0f0f0f0f;
                odd += (word >> 4) & 0x0f0f0f0f;
            }
        }
        let mut votes: [u32; 8] = std::array::from_fn(|d| {
            ((if d & 1 == 1 { odd } else { even }) >> (8 * (d >> 1))) & 0xff
        });
        let mut top = votes.into_iter().max().unwrap_or(0);
        top -= top >> 3;
        for d in 0..4 {
            if votes[d] < votes[d + 4] {
                votes[d] = 0;
            } else if votes[d] > votes[d + 4] {
                votes[d + 4] = 0;
            }
        }
        let mut sum = Vec3::ZERO;
        let mut count = 0.0f32;
        for (d, vote) in votes.into_iter().enumerate() {
            if vote >= top {
                sum += self.b1[d * self.n + i].xyz();
                count += 1.0;
            }
        }
        (sum / count.max(1.0)).max(Vec3::ZERO).to_array()
    }
}

/// Scratch memory of one worker.
pub struct Scratch(Option<Tile>);

impl Scratch {
    pub const fn new() -> Self {
        Self(None)
    }
}

impl Mosaic<'_> {
    fn learned(&self) -> Option<Learned> {
        if !hgf::available() {
            return None;
        }
        *self.learned.get_or_init(|| {
            let (block, offset) = hgf::layout(&self.colors)?;
            let Rect { p, d } = self.domain;
            let start = [p.x, p.y].map(|v| v % (2 * block));
            let shifted = [(offset[0] + start[0]) % (2 * block), (offset[1] + start[1]) % (2 * block)];
            let sample = |x: usize, y: usize| self.level(p.x + x, p.y + y);
            let noise = hgf::measure_noise(sample, d.w, d.h, block, shifted);
            let removal = hgf::noise_removal();
            let green = [noise[0] * self.wb[1] * removal, noise[1] * sq(self.wb[1]) * removal];
            let net = hgf::Net::of(block, green);
            log::info!("Learned demosaic {net:?}, noise {noise:?} x{removal}");
            Some(Learned { net, offset, noise, removal })
        })
    }

    /// Black subtracted sample, 1.0 = white, without the white balance.
    fn level(&self, ax: usize, ay: usize) -> f32 {
        let gain = self.gains.as_ref().map_or(1.0, |g| g.at(ax - self.domain.p.x, ay - self.domain.p.y));
        (self.sample(ay * self.stride + ax) - self.black[(ay & 1) * 2 + (ax & 1)]) * self.scale * gain
    }

    /// Whether [`Self::demosaic`] runs on the GPU, where larger tiles waste less.
    pub fn is_learned(&self) -> bool {
        self.learned().is_some()
    }

    /// The network's answer for `rect`; false when there is none.
    fn demosaic_learned(&self, rect: Rect, out: &mut [[f32; 3]]) -> bool {
        let Some(Learned { net, offset, noise, removal }) = self.learned() else {
            return false;
        };
        let period = self.pattern.period() as isize;
        // Whole cells: the piece starts on an even position of the pattern.
        let start = |p: usize, o: usize| {
            let first = p as isize - hgf::MARGIN as isize;
            first - (first + o as isize).rem_euclid(2)
        };
        let origin = [start(rect.p.x, offset[0]), start(rect.p.y, offset[1])];
        let (left, top) = ((rect.p.x as isize - origin[0]) as usize, (rect.p.y as isize - origin[1]) as usize);
        let w = (left + rect.d.w + hgf::MARGIN).next_multiple_of(2);
        let h = (top + rect.d.h + hgf::MARGIN).next_multiple_of(2);
        let columns: Vec<usize> =
            (0..w).map(|x| fold(origin[0] + x as isize, self.domain.p.x, self.domain.d.w, period)).collect();
        let mut piece = Vec::with_capacity(w * h);
        for y in 0..h {
            let ay = fold(origin[1] + y as isize, self.domain.p.y, self.domain.d.h, period);
            let level = |ax: usize| match &self.views {
                Some(views) => { let Point { x, y } = self.domain.p; let (sx, sy) = views.source(ax - x, ay - y); self.level(x + sx, y + sy) }
                None => self.level(ax, ay),
            };
            piece.extend(columns.iter().map(|&ax| level(ax) * self.wb[self.colors[ay % GRID][ax % GRID] as usize]));
        }
        let position = [0, 1].map(|i| (origin[i] + offset[i] as isize).rem_euclid(period) as usize);
        let a = self.wb.map(|g| noise[0] * g * removal);
        let b = self.wb.map(|g| noise[1] * g * g * removal);
        let Some(rgb) = hgf::run(net, &piece, w, h, position, a, b) else {
            return false;
        };
        for (y, row) in out.chunks_exact_mut(rect.d.w).enumerate() {
            for (out, p) in row.iter_mut().zip(&rgb[(top + y) * w + left..]) {
                *out = [p[0], p[1], p[2]];
            }
        }
        true
    }

    /// Only after a GPU failure in the middle of a photo without a demosaic of its own: colour means.
    fn demosaic_plain(&self, rect: Rect, out: &mut [[f32; 3]]) {
        let period = self.pattern.period() as isize;
        let reach = period / 2;
        for (i, out) in out.iter_mut().enumerate() {
            let (x, y) = ((rect.p.x + i % rect.d.w) as isize, (rect.p.y + i / rect.d.w) as isize);
            let mut sum = [[0.0f32; 2]; 3];
            for dy in -reach..=reach {
                for dx in -reach..=reach {
                    let ax = fold(x + dx, self.domain.p.x, self.domain.d.w, period);
                    let ay = fold(y + dy, self.domain.p.y, self.domain.d.h, period);
                    let c = self.colors[ay % GRID][ax % GRID] as usize;
                    sum[c][0] += self.level(ax, ay) * self.wb[c];
                    sum[c][1] += 1.0;
                }
            }
            *out = sum.map(|[s, n]| s / n.max(1.0));
        }
    }

    /// White balanced camera RGB of `rect` (in stored pixels, inside the domain).
    pub fn demosaic(&self, scratch: &mut Scratch, rect: Rect, out: &mut [[f32; 3]]) {
        if self.demosaic_learned(rect, out) {
            return;
        }
        if matches!(self.pattern, Pattern::Nona | Pattern::Hexa) {
            return self.demosaic_plain(rect, out);
        }
        let margin = match self.pattern {
            Pattern::Quad => [quad::MARGIN; 2],
            Pattern::Bayer => margin(&BAYER),
            Pattern::XTrans => margin(&MARKESTEIJN),
            Pattern::Nona | Pattern::Hexa => unreachable!(),
        };
        let (w, h) = (rect.d.w + 2 * margin[0], rect.d.h + 2 * margin[1]);
        if scratch.0.as_ref().is_none_or(|tile| tile.tint.len() < w * h || tile.pattern != self.pattern) {
            scratch.0 = Some(Tile::new(self.pattern, w * h));
        }
        let tile = scratch.0.as_mut().unwrap();
        let origin = [rect.p.x as isize - margin[0] as isize, rect.p.y as isize - margin[1] as isize];
        tile.load(self, origin, w, h);
        let lift = self.lift();
        let mut emit = |pixel: &dyn Fn(usize) -> [f32; 3]| {
            for (y, row) in out.chunks_exact_mut(rect.d.w).enumerate() {
                let start = (margin[1] + y) * w + margin[0];
                for (x, out) in row.iter_mut().enumerate() {
                    let rgb = pixel(start + x);
                    *out = std::array::from_fn(|c| rgb[c] - lift[c]);
                }
            }
        };
        let (stages, (output, _)) = match self.pattern {
            Pattern::Quad => {
                let n = w * h;
                let Tile { quad, cfa, tint, .. } = tile;
                quad.run(&cfa[..n], &tint[..n], w, h, self.noise);
                emit(&|i| quad.pixel(i));
                return;
            }
            Pattern::Bayer => BAYER,
            Pattern::XTrans => MARKESTEIJN,
            Pattern::Nona | Pattern::Hexa => unreachable!(),
        };
        let mut reach = [0; 2];
        for (stage, radius) in stages {
            reach = [reach[0] + radius[0], reach[1] + radius[1]];
            stage(tile, reach);
        }
        emit(&|i| output(tile, i));
    }
}

fn margin((stages, (_, last)): &(&[Stage], Output)) -> [usize; 2] {
    stages.iter().fold(*last, |sum, (_, radius)| [sum[0] + radius[0], sum[1] + radius[1]])
}
