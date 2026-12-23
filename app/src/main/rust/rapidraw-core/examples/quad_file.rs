// SPDX-License-Identifier: AGPL-3.0-or-later
// A piece of a RAW file with and without the network: quad_file file.dng out.png x y size [x y ...]
use crs_rapidraw_core::photo::bench;
fn main() {
    let args: Vec<String> = std::env::args().collect();
    let path = std::path::Path::new(&args[1]);
    let size: usize = args[5].parse().unwrap();
    let spots: Vec<[usize; 2]> = std::iter::once([&args[3], &args[4]]).chain(args[6..].chunks_exact(2).map(|c| [&c[0], &c[1]])).map(|p| p.map(|v| v.parse().unwrap())).collect();
    let mut sheet = image::RgbImage::new(2 * size as u32, (size * spots.len()) as u32);
    for (row, [x, y]) in spots.into_iter().enumerate() {
        let mut scale = 0.0;
        for (column, on) in [false, true].into_iter().enumerate() {
            bench::network(on);
            let start = std::time::Instant::now();
            let (rgb, largest) = bench::develop(path, [x, y, size, size], true, false).unwrap();
            println!("{x},{y} network {on}: {:?} with opening, gains up to {largest:.3}", start.elapsed());
            if column == 0 { let mut v: Vec<f32> = rgb.iter().map(|p| p[1]).collect(); v.sort_by(f32::total_cmp); scale = 0.85 / v[v.len() * 98 / 100].max(1e-4); }
            for (i, p) in rgb.iter().enumerate() {
                sheet.put_pixel((column * size + i % size) as u32, (row * size + i / size) as u32, image::Rgb(p.map(|v| ((v * scale).clamp(0.0, 1.0).powf(1.0 / 2.2) * 255.0) as u8)));
            }
        }
    }
    sheet.save(&args[2]).unwrap();
}
