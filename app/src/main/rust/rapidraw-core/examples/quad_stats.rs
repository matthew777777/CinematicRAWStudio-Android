// Quad Bayer statistics of a DNG: sub-pixel gains, green balance and how much
// detail the sub-pixels carry. cargo run --release --features gpu --example quad_stats -- file.dng
use rawler::{RawImageData, decoders::RawDecodeParams, dng::opcodes::OpcodeStage, rawsource::RawSource};

fn main() {
    for file in std::env::args().skip(1) {
        let source = RawSource::new(std::path::Path::new(&file)).unwrap();
        let decoder = rawler::get_decoder(&source).unwrap();
        let mut raw = decoder.raw_image(&source, &RawDecodeParams::default(), false).unwrap();
        let gains = std::env::var("NOGAIN").is_err();
        raw.apply_opcode_list(OpcodeStage::List1).ok();
        raw.apply_scaling().unwrap();
        if gains { raw.apply_opcode_list(OpcodeStage::List2).unwrap(); }
        let (w, h) = (raw.width, raw.height);
        let RawImageData::Float(d) = &raw.data else { panic!() };
        println!("{file}: {w}x{h} gainmaps {gains}");
        // colour of (x, y): 0 r 1 g 2 b.  BBGG / BBGG / GGRR / GGRR
        let color = |x: usize, y: usize| match ((y % 4) / 2, (x % 4) / 2) { (0, 0) => 2, (1, 1) => 0, _ => 1 };
        let at = |x: usize, y: usize| d[y * w + x];
        let mean = |x: usize, y: usize| (at(x, y) + at(x + 1, y) + at(x, y + 1) + at(x + 1, y + 1)) / 4.0;
        // block kinds: 0 B (0,0), 1 G (2,0), 2 G (0,2), 3 R (2,2)
        let regions = 3;
        let mut sub = vec![[[0f64; 4]; 4]; regions * regions + 1];
        let mut count = vec![[0f64; 4]; regions * regions + 1];
        let mut green = vec![(0f64, 0f64); regions * regions + 1];
        let (mut sxy, mut sxx, mut syy) = ([0f64; 4], [0f64; 4], [0f64; 4]);
        let mut corr = [0f64; 3];
        for by in (8..h - 12).step_by(2) {
            for bx in (8..w - 12).step_by(2) {
                let kind = (bx / 2 % 2) + 2 * (by / 2 % 2);
                let m = mean(bx, by) as f64;
                let (l, r, u, dn) = (mean(bx - 4, by) as f64, mean(bx + 4, by) as f64, mean(bx, by - 4) as f64, mean(bx, by + 4) as f64);
                if !(0.02..0.7).contains(&m) || [l, r, u, dn].iter().any(|v| !(0.005..0.9).contains(v)) { continue; }
                let flat = [l, r, u, dn].iter().all(|v| (v - m).abs() < 0.01 * m);
                let region = (by * regions / h) * regions + bx * regions / w;
                if flat {
                    let s = [at(bx, by), at(bx + 1, by), at(bx, by + 1), at(bx + 1, by + 1)].map(|v| v as f64);
                    for k in 0..4 {
                        for g in [region, regions * regions] { sub[g][kind][k] += s[k] / m; count[g][kind] += 1.0 / 4.0; }
                    }
                    let dev = s.map(|v| v - m);
                    corr[0] += dev[0] * dev[1]; corr[1] += dev[0] * dev[2]; corr[2] += dev[0] * dev[0];
                    if kind == 1 && color(bx + 2, by + 2) == 1 {
                        // the other green block is diagonal: (bx-2, by+2)
                        let o = mean(bx - 2, by + 2) as f64;
                        for g in [region, regions * regions] { green[g].0 += m / o; green[g].1 += 1.0; }
                    }
                } else {
                    // detail: right minus left column against the block gradient per pixel
                    let gx = (r - l) / 8.0;
                    let dlr = ((at(bx + 1, by) + at(bx + 1, by + 1) - at(bx, by) - at(bx, by + 1)) / 2.0) as f64;
                    let gy = (dn - u) / 8.0;
                    let dud = ((at(bx, by + 1) + at(bx + 1, by + 1) - at(bx, by) - at(bx + 1, by)) / 2.0) as f64;
                    if gx.abs() > 0.004 { sxy[0] += dlr * gx; sxx[0] += gx * gx; syy[0] += dlr * dlr; }
                    if gy.abs() > 0.004 { sxy[1] += dud * gy; sxx[1] += gy * gy; syy[1] += dud * dud; }
                }
            }
        }
        let names = ["B", "G top", "G left", "R"];
        for (g, (sub, count)) in sub.iter().zip(&count).enumerate() {
            let label = if g == regions * regions { "all".to_string() } else { format!("r{}{}", g / regions, g % regions) };
            let mut line = format!("{label:>4}");
            for k in 0..4 {
                let c = count[k].max(1.0);
                line += &format!("  {} {:.3} {:.3} {:.3} {:.3}", names[k], sub[k][0] / c, sub[k][1] / c, sub[k][2] / c, sub[k][3] / c);
            }
            line += &format!("  Gt/Gl {:.4} (n {})", green[g].0 / green[g].1.max(1.0), count[0] as u64);
            println!("{line}");
        }
        println!("noise corr within block: horiz {:.3} vert {:.3} (independent: -0.333)", corr[0] / corr[2], corr[1] / corr[2]);
        println!("sub-pixel detail slope: x {:.3} (r {:.3})  y {:.3} (r {:.3})  (1: pixel-level detail, 0: shared lens)",
            sxy[0] / sxx[0], sxy[0] / (sxx[0] * syy[0]).sqrt(), sxy[1] / sxx[1], sxy[1] / (sxx[1] * syy[1]).sqrt());
    }
}
