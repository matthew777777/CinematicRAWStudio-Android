// Develops a crop of a Quad Bayer DNG for close comparison:
// quad_crop file x y w h out.png [nogains] [binned]; brightness set by `gain` env (default auto).
fn main() {
    let a: Vec<String> = std::env::args().skip(1).collect();
    let n = |i: usize| a[i].parse::<usize>().unwrap();
    let (gains, binned) = (!a.iter().any(|s| s == "nogains"), a.iter().any(|s| s == "binned"));
    let (w, h) = (n(3), n(4));
    crs_rapidraw_core::photo::bench::learned(!a.iter().any(|s| s == "nolearned"));
    let (rgb, largest) = crs_rapidraw_core::photo::bench::develop(std::path::Path::new(&a[0]), [n(1), n(2), w, h], gains, binned).unwrap();
    let mut lum: Vec<f32> = rgb.iter().map(|p| p[1]).collect();
    lum.sort_by(f32::total_cmp);
    let k: f32 = std::env::var("gain").ok().and_then(|g| g.parse().ok()).unwrap_or(0.8 / lum[lum.len() * 99 / 100].max(1e-4));
    let img = image::RgbImage::from_fn(w as u32, h as u32, |x, y| {
        let p = rgb[y as usize * w + x as usize];
        image::Rgb(p.map(|v| ((v * k).clamp(0.0, 1.0).powf(1.0 / 2.2) * 255.0) as u8))
    });
    img.save(&a[5]).unwrap();
    // Periodic pattern left: spread of the 16 means of the 4 x 4 positions, per channel, in % of the mean.
    let grid: Vec<String> = (0..3).map(|c| {
        let mut sums = [0f64; 16];
        let mut all = 0f64;
        for y in 0..h { for x in 0..w { let v = rgb[y * w + x][c] as f64; sums[(y % 4) * 4 + x % 4] += v; all += v; } }
        let mean = all / 16.0;
        let var = sums.iter().map(|s| (s - mean).powi(2)).sum::<f64>() / 16.0;
        format!("{:.2}", 100.0 * var.sqrt() / mean)
    }).collect();
    println!("{} gain {k:.2} largest correction {largest:.3} grid% {}", a[5], grid.join(" "));
}
