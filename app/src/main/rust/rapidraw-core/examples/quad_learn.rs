// BLADE style learned refinement of the Quad Bayer demosaic: per 4 x 4 position and
// local structure class (angle, strength, coherence), a linear filter over the first
// estimate and the mosaic that predicts what the estimate misses.
// quad_learn train.txt test.txt out.bin   (files list pictures, one per line)
use rayon::prelude::*;

const PATTERN: &str = "RRGGRRGGGGBBGGBB";
const R: usize = 2;
const SIDE: usize = 2 * R + 1;
const F: usize = 4 * SIDE * SIDE;
const ANGLES: usize = 8;
const STRENGTHS: usize = 3;
const COHERENCES: usize = 3;
const CLASSES: usize = ANGLES * STRENGTHS * COHERENCES;
const GROUPS: usize = CLASSES * 16;
const BORDER: usize = 12;

fn color(x: usize, y: usize) -> usize {
    let c = PATTERN.as_bytes()[(y % 4) * 4 + x % 4];
    match c { b'R' => 0, b'G' => 1, _ => 2 }
}

fn load(path: &str) -> (Vec<[f32; 3]>, usize, usize) {
    let decode = |v: u8| { let v = v as f32 / 255.0; if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) } };
    let image = image::open(path.trim()).unwrap().to_rgb8();
    let (w, h) = (image.width() as usize / 12 * 12, image.height() as usize / 12 * 12);
    ((0..w * h).map(|i| image.get_pixel((i % w) as u32, (i / w) as u32).0.map(decode)).collect(), w, h)
}

struct Prepared { truth: Vec<[f32; 3]>, est: Vec<[f32; 3]>, mosaic: Vec<f32>, w: usize, h: usize }

fn prepare(path: &str) -> Prepared { prepare_as(path, 0, 0.0, 1) }

/// Shot noise of variance `shot` x signal plus read noise of a 300th of it.
fn noisy(mosaic: &mut [f32], shot: f32, seed: u64) -> f32 {
    let mut state = seed.wrapping_mul(0x9e3779b97f4a7c15) | 1;
    let mut uniform = move || { state ^= state << 13; state ^= state >> 7; state ^= state << 17; ((state >> 11) as f64 / (1u64 << 53) as f64).max(1e-12) };
    let read = shot / 300.0;
    for v in mosaic.iter_mut() {
        let g = (-2.0 * uniform().ln()).sqrt() * (std::f64::consts::TAU * uniform()).cos();
        *v = (*v + g as f32 * (shot * v.max(0.0) + read).sqrt()).max(-0.01);
    }
    read.sqrt()
}

/// One of the 8 flips and turns of the picture: as good as a new one for training.
fn prepare_as(path: &str, transform: usize, shot: f32, seed: u64) -> Prepared {
    let (picture, pw, ph) = load(path);
    let swap = transform & 4 != 0;
    let (w, h) = if swap { (ph, pw) } else { (pw, ph) };
    let truth: Vec<[f32; 3]> = (0..w * h).map(|i| {
        let (mut x, mut y) = (i % w, i / w);
        if swap { std::mem::swap(&mut x, &mut y); }
        if transform & 1 != 0 { x = pw - 1 - x; }
        if transform & 2 != 0 { y = ph - 1 - y; }
        picture[y * pw + x]
    }).collect();
    let mut mosaic: Vec<f32> = (0..w * h).map(|i| truth[i][color(i % w, i / w)]).collect();
    let read = if shot > 0.0 { noisy(&mut mosaic, shot, seed) } else { 0.0 };
    let est = crs_rapidraw_core::photo::bench::mosaic(mosaic.clone(), w, h, PATTERN, read);
    Prepared { truth, est, mosaic, w, h }
}

/// Structure of the estimate around a pixel: (angle bin, strength, coherence).
fn structure(p: &Prepared, x: usize, y: usize) -> (usize, f32, f32) {
    let w = p.w;
    let lum = |x: usize, y: usize| { let v = p.est[y * w + x]; (0.25 * v[0] + 0.5 * v[1] + 0.25 * v[2]).max(0.0).sqrt() };
    let (mut xx, mut xy, mut yy) = (0f32, 0f32, 0f32);
    for dy in 0..SIDE { for dx in 0..SIDE {
        let (sx, sy) = (x + dx - R, y + dy - R);
        let gx = lum(sx + 1, sy) - lum(sx - 1, sy);
        let gy = lum(sx, sy + 1) - lum(sx, sy - 1);
        xx += gx * gx; xy += gx * gy; yy += gy * gy;
    } }
    let tr = xx + yy;
    let det = (xx * yy - xy * xy).max(0.0);
    let disc = (tr * tr / 4.0 - det).max(0.0).sqrt();
    let (l1, l2) = ((tr / 2.0 + disc).sqrt(), (tr / 2.0 - disc).max(0.0).sqrt());
    let angle = 0.5 * (2.0 * xy).atan2(xx - yy) + std::f32::consts::FRAC_PI_2;
    let bin = ((angle / std::f32::consts::PI * ANGLES as f32) as usize) % ANGLES;
    (bin, l1, (l1 - l2) / (l1 + l2 + 1e-6))
}

fn features(p: &Prepared, x: usize, y: usize, out: &mut [f64; F]) {
    let w = p.w;
    let mut k = 0;
    for dy in 0..SIDE { for dx in 0..SIDE {
        let i = (y + dy - R) * w + x + dx - R;
        let e = p.est[i];
        out[k] = e[0] as f64; out[k + 1] = e[1] as f64; out[k + 2] = e[2] as f64; out[k + 3] = p.mosaic[i] as f64;
        k += 4;
    } }
}

struct Model { strength: [f32; STRENGTHS - 1], coherence: [f32; COHERENCES - 1], filters: Vec<[[f32; F]; 3]> }

impl Model {
    fn group(&self, p: &Prepared, x: usize, y: usize) -> usize {
        let (a, s, c) = structure(p, x, y);
        let s = self.strength.iter().filter(|&&t| s > t).count();
        let c = self.coherence.iter().filter(|&&t| c > t).count();
        ((a * STRENGTHS + s) * COHERENCES + c) * 16 + (y % 4) * 4 + x % 4
    }
}

fn psnr(truth: &[[f32; 3]], out: &[[f32; 3]], w: usize, h: usize) -> f64 {
    let encode = |v: f32| { let v = v.clamp(0.0, 1.0); if v <= 0.0031308 { v * 12.92 } else { 1.055 * v.powf(1.0 / 2.4) - 0.055 } };
    let (mut sum, mut n) = (0f64, 0f64);
    for y in 8..h - 8 { for x in 8..w - 8 { for c in 0..3 {
        sum += ((encode(truth[y * w + x][c]) - encode(out[y * w + x][c])) as f64).powi(2); n += 1.0;
    } } }
    -10.0 * (sum / n).log10()
}

fn solve(mut a: Vec<f64>, mut b: Vec<f64>, n: usize) -> Vec<f64> {
    // Cholesky of the symmetric positive definite a, then two triangular solves.
    for j in 0..n {
        let mut d = a[j * n + j];
        for k in 0..j { d -= a[j * n + k] * a[j * n + k]; }
        let d = d.max(1e-12).sqrt();
        a[j * n + j] = d;
        for i in j + 1..n {
            let mut s = a[i * n + j];
            for k in 0..j { s -= a[i * n + k] * a[j * n + k]; }
            a[i * n + j] = s / d;
        }
    }
    for i in 0..n { let mut s = b[i]; for k in 0..i { s -= a[i * n + k] * b[k]; } b[i] = s / a[i * n + i]; }
    for i in (0..n).rev() { let mut s = b[i]; for k in i + 1..n { s -= a[k * n + i] * b[k]; } b[i] = s / a[i * n + i]; }
    b
}

fn main() {
    // Trained on what steps 1-4 give, not on an earlier model's output.
    crs_rapidraw_core::photo::bench::learned(false);
    let a: Vec<String> = std::env::args().skip(1).collect();
    let list = |f: &str| std::fs::read_to_string(f).unwrap().lines().filter(|l| !l.trim().is_empty()).map(String::from).collect::<Vec<_>>();
    let files = list(&a[0]);
    let transforms: usize = std::env::var("transforms").ok().and_then(|v| v.parse().ok()).unwrap_or(8);
    let jobs: Vec<(String, usize)> = files.iter().flat_map(|f| (0..transforms).map(move |t| (f.clone(), t))).collect();
    let train: Vec<Prepared> = files.par_iter().take(8).map(|f| prepare(f)).collect();
    let test_shot: f32 = std::env::var("testnoise").ok().and_then(|v| v.parse().ok()).unwrap_or(0.0);
    let test: Vec<Prepared> = list(&a[1]).par_iter().enumerate().map(|(k, f)| prepare_as(f, 0, test_shot, 1000 + k as u64)).collect();
    let train_shot: f32 = std::env::var("noise").ok().and_then(|v| v.parse().ok()).unwrap_or(0.0);
    // Class thresholds at the thirds of the training distribution.
    let mut strengths = Vec::new();
    let mut coherences = Vec::new();
    for p in &train {
        for y in (BORDER..p.h - BORDER).step_by(7) { for x in (BORDER..p.w - BORDER).step_by(7) {
            let (_, s, c) = structure(p, x, y);
            strengths.push(s); coherences.push(c);
        } }
    }
    strengths.sort_by(f32::total_cmp);
    coherences.sort_by(f32::total_cmp);
    let q = |v: &[f32], f: f32| v[(v.len() as f32 * f) as usize];
    let mut model = Model {
        strength: [q(&strengths, 0.4), q(&strengths, 0.75)],
        coherence: [q(&coherences, 0.33), q(&coherences, 0.66)],
        filters: vec![[[0.0; F]; 3]; GROUPS],
    };
    println!("strength {:?} coherence {:?}", model.strength, model.coherence);
    // Normal equations per group, weighted like the error after the sRGB curve.
    let zero = || (vec![0f64; GROUPS * F * F], vec![0f64; GROUPS * F * 3], vec![0f64; GROUPS]);
    let (ata, atb, count) = jobs.par_iter().fold(zero, |(mut ata, mut atb, mut count), (file, t)| {
        let seed = file.len() as u64 * 131 + file.bytes().map(|b| b as u64).sum::<u64>() * 8 + *t as u64;
        // Half the pictures clean, the rest up to the given noise.
        let shot = if t % 2 == 0 { 0.0 } else { train_shot * ((seed % 97) as f32 / 96.0) };
        let p = &prepare_as(file, *t, shot, seed);
        let mut f = [0f64; F];
        for y in BORDER..p.h - BORDER { for x in BORDER..p.w - BORDER {
            let g = model.group(p, x, y);
            features(p, x, y, &mut f);
            let i = y * p.w + x;
            let lum = (p.truth[i][0] + 2.0 * p.truth[i][1] + p.truth[i][2]) / 4.0;
            let weight = ((lum + 0.01) as f64).powf(-1.17);
            let block = &mut ata[g * F * F..(g + 1) * F * F];
            for r in 0..F { let wr = weight * f[r]; for c in r..F { block[r * F + c] += wr * f[c]; } }
            for c in 0..3 {
                let target = (p.truth[i][c] - p.est[i][c]) as f64;
                for r in 0..F { atb[(g * 3 + c) * F + r] += weight * f[r] * target; }
            }
            count[g] += 1.0;
        } }
        (ata, atb, count)
    }).reduce(zero, |(mut a, mut b, mut n), (a2, b2, n2)| {
        a.iter_mut().zip(a2).for_each(|(x, y)| *x += y);
        b.iter_mut().zip(b2).for_each(|(x, y)| *x += y);
        n.iter_mut().zip(n2).for_each(|(x, y)| *x += y);
        (a, b, n)
    });
    let ridge: f64 = std::env::var("ridge").ok().and_then(|v| v.parse().ok()).unwrap_or(1e-3);
    model.filters = (0..GROUPS).into_par_iter().map(|g| {
        let mut m = ata[g * F * F..(g + 1) * F * F].to_vec();
        let trace: f64 = (0..F).map(|i| m[i * F + i]).sum::<f64>() / F as f64;
        for r in 0..F { for c in 0..r { m[r * F + c] = m[c * F + r]; } m[r * F + r] += ridge * trace + 1e-12; }
        std::array::from_fn(|c| {
            let x = solve(m.clone(), atb[(g * 3 + c) * F..(g * 3 + c + 1) * F].to_vec(), F);
            std::array::from_fn(|k| x[k] as f32)
        })
    }).collect();
    println!("samples per group: min {} median {}", count.iter().cloned().fold(f64::MAX, f64::min), { let mut c = count.clone(); c.sort_by(f64::total_cmp); c[GROUPS / 2] });
    let (mut before, mut after) = (0.0, 0.0);
    for p in &test {
        let mut out = p.est.clone();
        let mut f = [0f64; F];
        for y in BORDER..p.h - BORDER { for x in BORDER..p.w - BORDER {
            let g = model.group(p, x, y);
            features(p, x, y, &mut f);
            for c in 0..3 {
                let d: f64 = model.filters[g][c].iter().zip(&f).map(|(a, b)| *a as f64 * b).sum();
                out[y * p.w + x][c] = (p.est[y * p.w + x][c] as f64 + d).max(0.0) as f32;
            }
        } }
        let (b, a2) = (psnr(&p.truth, &p.est, p.w, p.h), psnr(&p.truth, &out, p.w, p.h));
        before += b; after += a2;
        if std::env::var("verbose").is_ok() { println!("  {b:.2} -> {a2:.2}"); }
    }
    println!("test: {:.2} dB -> {:.2} dB over {} pictures", before / test.len() as f64, after / test.len() as f64, test.len());
    if let Some(out) = a.get(2) {
        let mut bytes = Vec::new();
        for v in model.strength.iter().chain(&model.coherence) { bytes.extend(v.to_le_bytes()); }
        for g in &model.filters { for c in g { for v in c { bytes.extend(v.to_le_bytes()); } } }
        std::fs::write(out, bytes).unwrap();
    }
}
