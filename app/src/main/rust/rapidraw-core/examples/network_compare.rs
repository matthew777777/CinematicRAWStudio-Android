// SPDX-License-Identifier: AGPL-3.0-or-later
// The learned demosaic against the others on known pictures: network_compare picture.png ...
use crs_rapidraw_core::photo::bench;
const BAYER: &str = "RGGB";
const QUAD: &str = "RRGGRRGGGGBBGGBB";
fn squares(n: usize) -> String {
    (0..4 * n * n).map(|i| ['R', 'G', 'B'][(i / (2 * n) / n) % 2 + (i % (2 * n) / n) % 2]).collect()
}
fn main() {
    let decode = |v: u8| { let v = v as f32 / 255.0; if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) } };
    let encode = |v: f32| { let v = v.clamp(0.0, 1.0); if v <= 0.0031308 { 12.92 * v } else { 1.055 * v.powf(1.0 / 2.4) - 0.055 } };
    println!("network runs: {}", bench::network(true));
    let pictures: Vec<_> = std::env::args().skip(1).map(|path| image::open(path).unwrap().to_rgb8()).collect();
    for (name, pattern) in [("Bayer", BAYER.into()), ("Bayer GRBG", "GRBG".into()), ("Quad", QUAD.into()), ("Quad shifted", "GBBGRGGRRGGRGBBG".to_string()), ("Nona", squares(3)), ("4x4", squares(4))] {
        let side = pattern.len().isqrt();
        for shot in [0.0f32, 1e-3] {
            let mut sums = [0.0f64; 2];
            for picture in &pictures {
                let (w, h) = (picture.width() as usize / 24 * 24, picture.height() as usize / 24 * 24);
                let truth: Vec<[f32; 3]> = (0..w * h).map(|i| picture.get_pixel((i % w) as u32, (i / w) as u32).0.map(decode)).collect();
                let mut state = 88172645463325252u64;
                let mut uniform = || { state ^= state << 13; state ^= state >> 7; state ^= state << 17; ((state >> 11) as f64 / (1u64 << 53) as f64).max(1e-12) };
                let data: Vec<f32> = truth.iter().enumerate().map(|(i, p)| {
                    let v = p[match pattern.as_bytes()[i / w % side * side + i % w % side] { b'R' => 0, b'G' => 1, _ => 2 }];
                    v + (shot * v + shot * 0.01).sqrt() * ((-2.0 * uniform().ln()).sqrt() * (std::f64::consts::TAU * uniform()).cos()) as f32
                }).collect();
                for (k, on) in [false, true].into_iter().enumerate() {
                    bench::network(on);
                    if !on && side > 4 { continue; }
                    let out = bench::mosaic(data.clone(), w, h, &pattern, (shot * 0.01).sqrt());
                    let mut e = 0.0f64; let mut n = 0.0;
                    for y in 12..h - 12 { for x in 12..w - 12 { for c in 0..3 { let d = encode(out[y * w + x][c]) - encode(truth[y * w + x][c]); e += (d * d) as f64; n += 1.0; } } }
                    sums[k] += -10.0 * (e / n).log10() / pictures.len() as f64;
                }
            }
            println!("{name:13} noise {shot:<6} before {:6.2} dB   network {:6.2} dB", sums[0], sums[1]);
        }
    }
}
