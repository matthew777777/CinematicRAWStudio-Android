// SPDX-License-Identifier: AGPL-3.0-or-later
// Develops RAW photos as the app does: photo-develop out-dir max-edge file...
// With --quality: demosaic PSNR of known pictures (pattern, noise, pictures).
use crs_rapidraw_core::{baseline_exposure::{BaselineOptions, RawExposure}, photo::{self, Photo}, prepare, render::RapidRenderer};
use rawler::rawsource::RawSource;
use std::{path::{Path, PathBuf}, time::Instant};

fn main() -> Result<(), String> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if std::env::var_os("CRS_NO_LEARNED").is_some() { photo::bench::learned(false); }
    if args.first().is_some_and(|a| a == "--quality") { return quality(&args[1..]); }
    let [out, edge, files @ ..] = args.as_slice() else { return Err("Usage: photo-develop out-dir max-edge file...".into()) };
    let edge: usize = edge.parse().map_err(|_| "Invalid size")?;
    std::fs::create_dir_all(out).map_err(|e| e.to_string())?;
    for file in files {
        if let Err(error) = develop(Path::new(file), &PathBuf::from(out), edge) { println!("{file}: {error}"); }
    }
    Ok(())
}

/// Peak memory of this process so far in MB, as the phone's limits are tight.
fn peak() -> i64 {
    let mut usage: libc::rusage = unsafe { std::mem::zeroed() };
    unsafe { libc::getrusage(libc::RUSAGE_SELF, &mut usage) };
    usage.ru_maxrss / if cfg!(target_os = "macos") { 1 << 20 } else { 1 << 10 }
}

fn develop(file: &Path, out: &Path, edge: usize) -> Result<(), String> {
    let start = Instant::now();
    let source = RawSource::new(file).map_err(|e| e.to_string())?;
    let photo = Photo::open(&source)?;
    let opened = start.elapsed();
    let after_open = peak();
    let (width, height) = photo.size(edge);
    let mut renderer = RapidRenderer::new(width as u32, height as u32)?;
    let start = Instant::now();
    renderer.upload_photo(&photo)?;
    let developed = start.elapsed();
    let after_develop = peak();
    let defaults = include_str!("../../../../assets/rapidraw/defaults.json");
    let info = &photo.info;
    let parameters = prepare(defaults, true, info.temperature, info.tint,
        RawExposure { scene_referred: info.scene_referred, dng_baseline: info.dng_baseline, highlight_preservation: info.highlight_preservation },
        BaselineOptions { baseline_exposure: Some(0.7), compensate_highlight_preservation: true }, None)?;
    let pixels = renderer.render8(parameters, &[], None)?;
    let name = out.join(file.file_stem().unwrap_or_default()).with_extension("png");
    image::RgbaImage::from_raw(width as u32, height as u32, pixels).ok_or("size")?.save(&name).map_err(|e| e.to_string())?;
    println!("{} open {opened:?} develop {developed:?} {width}x{height}\n  {}", name.display(), serde_json::to_string(info).unwrap());
    println!("  peak memory: open {after_open} MB, develop {after_develop} MB, grade {} MB", peak());
    if let Some(jpeg) = photo::embedded_jpeg(&source, 480) { println!("  embedded JPEG {}x{} at {}, orientation {}", jpeg.width, jpeg.height, jpeg.offset, jpeg.orientation); }
    Ok(())
}

fn quality(args: &[String]) -> Result<(), String> {
    let [pattern, noise, files @ ..] = args else { return Err("--quality pattern noise pictures...".into()) };
    let noise: f32 = noise.parse().map_err(|_| "Invalid noise")?;
    let decode = |v: u8| { let v = v as f32 / 255.0; if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) } };
    let encode = |v: f32| { let v = v.clamp(0.0, 1.0); if v <= 0.0031308 { v * 12.92 } else { 1.055 * v.powf(1.0 / 2.4) - 0.055 } };
    let mut total = 0.0;
    for file in files {
        let image = image::open(file).map_err(|e| e.to_string())?.to_rgb8();
        let (w, h) = (image.width() as usize / 12 * 12, image.height() as usize / 12 * 12);
        let picture: Vec<[f32; 3]> = (0..w * h).map(|i| image.get_pixel((i % w) as u32, (i / w) as u32).0.map(decode)).collect();
        let result = photo::bench::round_trip(&picture, w, h, pattern, noise);
        let (mut sum, mut count) = (0.0f64, 0.0);
        for y in 8..h - 8 { for x in 8..w - 8 { for c in 0..3 {
            sum += ((encode(picture[y * w + x][c]) - encode(result[y * w + x][c])) as f64).powi(2); count += 1.0;
        } } }
        total += -10.0 * (sum / count).log10();
    }
    println!("{pattern} {:.2} dB over {} pictures", total / files.len() as f64, files.len());
    Ok(())
}
