// SPDX-License-Identifier: AGPL-3.0-or-later
// The generated modules are unchanged extracts of pinned RapidRAW host routines.
#[path = "generated/image_processing.rs"]
pub mod image_processing;
#[path = "generated/color_space.rs"]
#[allow(dead_code)] // Complete upstream module.
mod color_space;
#[path = "generated/hdr.rs"]
#[allow(dead_code)] // Complete upstream module.
pub mod hdr;
#[path = "generated/agx.rs"]
#[allow(dead_code)] // Complete upstream module.
mod agx;
#[path = "generated/white_balance.rs"]
pub mod white_balance;
#[path = "generated/baseline_exposure.rs"]
pub mod baseline_exposure;
#[path = "generated/as_shot.rs"]
pub mod as_shot;
#[path = "generated/negative_conversion.rs"]
pub mod negative_conversion;
#[path = "generated/mask_generation.rs"]
pub mod mask_generation;
#[cfg(feature = "gpu")]
#[path = "generated/renderer.rs"]
pub mod renderer;
#[cfg(feature = "gpu")]
#[path = "generated/rapid_compute.rs"]
#[allow(dead_code)] // Complete upstream module.
mod rapid_compute;
#[cfg(feature = "gpu")]
#[path = "generated/rapid_light.rs"]
mod rapid_light;
#[cfg(feature = "gpu")]
#[path = "generated/rapid_denoise.rs"]
#[allow(dead_code)] // Complete upstream module.
mod rapid_denoise;
#[cfg(feature = "gpu")]
#[path = "generated/rapid_pixelate.rs"]
mod rapid_pixelate;
#[cfg(feature = "gpu")]
#[path = "generated/range_masks.rs"]
#[allow(dead_code)] // Complete upstream module.
mod range_masks;
#[cfg(feature = "gpu")]
pub mod render;
#[cfg(feature = "gpu")]
pub mod photo;
#[cfg(feature = "gpu")]
pub mod dualgreen;
#[path = "generated/mask_raster.rs"]
pub mod mask_raster;

use image_processing::{AllAdjustments, RenderOptions, get_all_adjustments_from_json};
use as_shot::AsShot;
use baseline_exposure::{RawExposure, BaselineOptions};
use white_balance::WhiteBalance;

/// The caller resolves camera metadata and RAW development. No file I/O or legacy grade.
pub fn prepare(parameters: &str, is_raw: bool, temperature: f64, tint: f64,
               exposure: RawExposure, baseline: BaselineOptions,
               tonemapper: Option<u32>) -> Result<AllAdjustments, String> {
    prepare_for(parameters, is_raw, temperature, tint, exposure, baseline, tonemapper, Target::Srgb)
}

/// HDR delivery peak: HLG's nominal 1000 cd/m2 against RapidRAW's 203 cd/m2
/// reference white (BT.2408), so SDR white lands on HLG's 75 % signal.
pub const HLG_PEAK_NITS: f32 = 1000.0;

/// What a graded frame is for.
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Target { Srgb, Hdr, DisplayP3 }

/// `Target::Hdr`: grade for HLG delivery instead of SDR. Highlights keep up to
/// HLG_PEAK_NITS / 203 of headroom (RapidRAW's own HDR path) and the output
/// is BT.2020, BT.709-transfer encoded, 1.0 = reference white; the P010
/// delivery turns that into HLG.
pub fn prepare_for(parameters: &str, is_raw: bool, temperature: f64, tint: f64,
               exposure: RawExposure, baseline: BaselineOptions,
               tonemapper: Option<u32>, target: Target) -> Result<AllAdjustments, String> {
    let hdr = target == Target::Hdr;
    let value: serde_json::Value = serde_json::from_str(parameters).map_err(|e| e.to_string())?;
    if !value.is_object() || !temperature.is_finite() || !tint.is_finite() {
        return Err("Invalid parameters or as-shot white balance".into());
    }
    Ok(get_all_adjustments_from_json(&value, is_raw,
        AsShot { white_balance: WhiteBalance { temperature, tint }, exposure, ..AsShot::reference() },
        RenderOptions { baseline, tonemapper_override: tonemapper,
            output_space: match target {
                Target::Srgb => Default::default(),
                Target::Hdr => color_space::OutputColorSpace::Rec2020,
                Target::DisplayP3 => color_space::OutputColorSpace::DisplayP3 },
            headroom: if hdr { hdr::Headroom::from_stops((HLG_PEAK_NITS / hdr::REFERENCE_WHITE_NITS).log2()) } else { hdr::Headroom::SDR },
            ..RenderOptions::default() }))
}

/// C ABI: write one packed AllAdjustments block; return negative error or byte length.
/// Parameter JSON must already pass the versioned schema gate. Camera metadata
/// is supplied explicitly so the CRAW adapter cannot silently use a guessed IDT.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_prepare(
    json: *const u8, length: usize, temperature: f64, tint: f64,
    is_raw: u32, scene_referred: u32, dng_baseline: f32, highlight_preservation: f32,
    baseline_enabled: u32, baseline_amount: f32, compensate_highlights: u32,
    tonemapper: i32, hdr: u32, output: *mut u8, capacity: usize,
) -> isize {
    let size = std::mem::size_of::<AllAdjustments>();
    if json.is_null() || output.is_null() || capacity < size { return -1; }
    let Ok(text) = std::str::from_utf8(unsafe { std::slice::from_raw_parts(json, length) }) else { return -2; };
    let result = prepare_for(text, is_raw != 0, temperature, tint,
        RawExposure { scene_referred: scene_referred != 0, dng_baseline: dng_baseline.is_finite().then_some(dng_baseline), highlight_preservation },
        BaselineOptions { baseline_exposure: (baseline_enabled != 0).then_some(baseline_amount),
                          compensate_highlight_preservation: compensate_highlights != 0 },
        (tonemapper >= 0).then_some(tonemapper as u32),
        match hdr { 0 => Target::Srgb, 1 => Target::Hdr, _ => Target::DisplayP3 });
    let Ok(block) = result else { return -3; };
    let bytes = bytemuck::bytes_of(&block);
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), output, bytes.len()); }
    size as isize
}

#[unsafe(no_mangle)]
pub extern "C" fn crs_rapidraw_parameter_size() -> usize { std::mem::size_of::<AllAdjustments>() }

/// `mode` packs the CRS selectors: bits 0-7 output transform, 8-15 LUT input
/// encoding, 16-23 previewed mask layer + 1 (0 = no overlay).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_set_output(output: *mut u8, length: usize, mode: u32) -> i32 {
    if output.is_null() || length != std::mem::size_of::<AllAdjustments>() { return -1; }
    let bytes=unsafe { std::slice::from_raw_parts_mut(output,length) };
    let mut block=bytemuck::pod_read_unaligned::<AllAdjustments>(bytes);
    if block.set_crs_output(mode & 0xff).is_err()
        || block.set_crs_lut_input((mode >> 8) & 0xff).is_err()
        || block.set_crs_overlay(((mode >> 16) & 0xff).checked_sub(1)).is_err() {return -2;}
    bytes.copy_from_slice(bytemuck::bytes_of(&block));
    0
}

/// Brightest scene value of a video source (1 = SDR white), as upstream's
/// `AsShot::source_peak`: the SDR roll-off keeps highlights up to it.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_set_source_peak(output: *mut u8, length: usize, peak: f32) -> i32 {
    if output.is_null() || length != std::mem::size_of::<AllAdjustments>() || !peak.is_finite() || peak < 1.0 { return -1; }
    let bytes=unsafe { std::slice::from_raw_parts_mut(output,length) };
    let mut block=bytemuck::pod_read_unaligned::<AllAdjustments>(bytes);
    block.global.source_peak = peak;
    bytes.copy_from_slice(bytemuck::bytes_of(&block));
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    fn defaults() -> serde_json::Value {
        serde_json::from_str(include_str!("../../../assets/rapidraw/defaults.json")).unwrap()
    }
    fn run(value: &serde_json::Value) -> AllAdjustments {
        prepare(&value.to_string(), true, 6504.0, 0.0, RawExposure::default(), BaselineOptions::default(), None).unwrap()
    }
    #[test] fn hdr_preparation_targets_bt2020_with_hlg_headroom() {
        let v = defaults();
        let sdr = run(&v);
        let hdr = prepare_for(&v.to_string(), true, 6504.0, 0.0, RawExposure::default(), BaselineOptions::default(), None, Target::Hdr).unwrap();
        assert_eq!(sdr.global.hdr_headroom, 1.0);
        assert!((hdr.global.hdr_headroom - HLG_PEAK_NITS / hdr::REFERENCE_WHITE_NITS).abs() < 1e-3);
        // The BT.709 transfer of the Rec.2020 output (x = 0.45 power) instead of sRGB's.
        assert!((hdr.global.output_transfer[0] - 0.45).abs() < 1e-6, "{:?}", hdr.global.output_transfer);
    }
    #[test] fn source_peak_is_set_and_validated() {
        let mut bytes = bytemuck::bytes_of(&run(&defaults())).to_vec();
        let mut set = |peak: f32| unsafe { crs_rapidraw_set_source_peak(bytes.as_mut_ptr(), bytes.len(), peak) };
        assert_eq!(set(f32::NAN), -1);
        assert_eq!(set(16.0), 0);
        assert_eq!(bytemuck::pod_read_unaligned::<AllAdjustments>(&bytes).global.source_peak, 16.0);
    }
    #[test] fn upstream_exposure_units_and_bypass_are_preserved() {
        let mut v = defaults(); v["exposure"] = 2.0.into();
        assert_eq!(run(&v).global.exposure.to_bits(), 2.5f32.to_bits());
        v["activeTools"]["basic"] = false.into();
        assert_eq!(run(&v).global.exposure, 0.0);
    }
    #[test] fn baseline_metadata_is_separate_from_user_exposure() {
        let v = defaults();
        let result = prepare(&v.to_string(), true, 6504.0, 0.0,
            RawExposure { scene_referred: true, dng_baseline: Some(0.5), highlight_preservation: 0.25 },
            BaselineOptions { baseline_exposure: Some(1.0), compensate_highlight_preservation: true }, None).unwrap();
        assert_eq!(result.global.exposure, 0.75);
    }
    #[test] fn wheels_and_calibration_use_upstream_divisors() {
        let mut v = defaults(); v["colorGrading"]["shadows"]["saturation"] = 50.into();
        v["colorGrading"]["balance"] = (-80).into();
        v["colorCalibration"]["redHue"] = 100.into();
        let result = run(&v);
        let tint = result.global.color_grading_shadows;
        assert!((tint.tint_a.hypot(tint.tint_b) - 0.05).abs() < 1e-6);
        assert_eq!(result.global.color_grading_balance, -0.4);
        assert_eq!(result.global.color_calibration.red_hue, 0.25);
    }
    #[test] fn kelvin_white_balance_is_absolute() {
        let gain = |kelvin: Option<f64>, as_shot: f64| {
            let mut v = defaults();
            if let Some(k) = kelvin { v["whiteBalance"] = serde_json::json!({"temperature": k, "tint": 0.0}); }
            let p = prepare(&v.to_string(), true, as_shot, 0.0, RawExposure::default(), BaselineOptions::default(), None).unwrap();
            bytemuck::bytes_of(&p).to_vec()
        };
        assert_eq!(gain(Some(5000.0), 5000.0), gain(None, 5000.0));
        assert_ne!(gain(Some(3200.0), 5000.0), gain(None, 5000.0));
    }
    #[test] fn white_balance_is_identity_at_as_shot_and_changes_with_shift() {
        let mut v = defaults(); let neutral = run(&v);
        assert_eq!(neutral.global.wb_log_gain_l, 0.0);
        assert_eq!(neutral.global.wb_log_gain_m, 0.0);
        v["temperature"] = 25.into(); let shifted = run(&v);
        assert_ne!(shifted.global.wb_log_gain_l, neutral.global.wb_log_gain_l);
        assert!(shifted.global.wb_log_gain_l.is_finite());
    }
    #[test] fn masks_filter_visibility_and_keep_local_exposure_units() {
        let mut v = defaults();
        v["masks"] = serde_json::json!([
            {"id":"a","name":"hidden","visible":false,"invert":false,"adjustments":{"exposure":4},"subMasks":[{"id":"s","type":"all","visible":true,"mode":"additive","parameters":{}}]},
            {"id":"b","name":"visible","visible":true,"invert":false,"adjustments":{"exposure":1.2},"subMasks":[{"id":"s","type":"all","visible":true,"mode":"additive","parameters":{}}]}
        ]);
        let result=run(&v);
        assert_eq!(result.mask_count,1);
        assert_eq!(result.mask_adjustments[0].exposure,1.5);
    }
    #[test] fn packed_layout_matches_shader_storage_offsets() {
        assert_eq!(std::mem::size_of::<image_processing::Point>(),16);
        assert_eq!(std::mem::size_of::<image_processing::GpuMat3>(),48);
        assert_eq!(std::mem::size_of::<image_processing::MaskAdjustments>(),1360);
        let block=run(&defaults());
        assert_eq!(bytemuck::bytes_of(&block).len(),crs_rapidraw_parameter_size());
    }
    /// XYZ->camera matrix (flat row-major) of a synthetic camera whose primaries
    /// are scaled by non-unit gains, so neither the matrix nor the neutral is identity.
    fn synthetic_xyz_to_camera(primaries: [(f64, f64); 3], gains: [f64; 3]) -> Vec<f32> {
        use glam::DMat3;
        let columns: Vec<glam::DVec3> = primaries.iter().map(|&(x, y)| glam::DVec3::new(x / y, 1.0, (1.0 - x - y) / y)).collect();
        let primaries = DMat3::from_cols(columns[0], columns[1], columns[2]);
        let camera_to_xyz = primaries * DMat3::from_diagonal(glam::DVec3::from_array(gains));
        let xyz_to_camera = camera_to_xyz.inverse().to_cols_array();
        let mut flat = Vec::with_capacity(9);
        for row in 0..3 { for col in 0..3 { flat.push(xyz_to_camera[col * 3 + row] as f32); } }
        flat
    }
    fn camera_neutral_of(xyz_to_camera: &[f32], white_xy: (f64, f64)) -> [f32; 3] {
        let white = [white_xy.0 / white_xy.1, 1.0, (1.0 - white_xy.0 - white_xy.1) / white_xy.1];
        let mut neutral = [0.0f32; 3];
        for row in 0..3 {
            neutral[row] = (0..3).map(|c| xyz_to_camera[row * 3 + c] as f64 * white[c]).sum::<f64>() as f32;
        }
        let green = neutral[1];
        neutral.map(|v| v / green)
    }
    fn apply_columns(columns: &[[f32; 3]], value: [f32; 3]) -> [f32; 3] {
        let mut out = [0.0f32; 3];
        for channel in 0..3 { for row in 0..3 { out[row] += columns[channel][row] * value[channel]; } }
        out
    }
    #[test] fn camera_calibration_maps_neutral_to_working_white() {
        use crate::white_balance::{camera_to_working, WhiteBalance};
        // A daylight neutral through its own D65 matrix must come back neutral,
        // and the estimated illuminant must be D65. Identity-matrix fixtures
        // cannot catch a transposed packing; this non-identity case can.
        let d65 = synthetic_xyz_to_camera([(0.66, 0.31), (0.29, 0.62), (0.145, 0.055)], [0.92, 1.18, 0.71]);
        let neutral = camera_neutral_of(&d65, (0.3127, 0.3290));
        let wb = WhiteBalance::from_camera_neutral(&d65, &neutral).expect("D65 neutral must resolve");
        let reference = WhiteBalance::reference();
        assert!((wb.temperature - reference.temperature).abs() < 40.0, "temperature {} vs reference {}", wb.temperature, reference.temperature);
        assert!((wb.tint - reference.tint).abs() < 1.0, "tint {} vs reference {}", wb.tint, reference.tint);
        let columns = camera_to_working(&d65, &neutral).expect("camera calibration must resolve");
        let working = apply_columns(&columns, neutral);
        let peak = working.iter().copied().fold(0.0f32, f32::max);
        assert!(working.iter().all(|v| (v / peak - 1.0).abs() < 0.002), "neutral mapped to {working:?}");
        // Tungsten neutral through the dual-illuminant solver with both matrices.
        let a = synthetic_xyz_to_camera([(0.68, 0.30), (0.31, 0.60), (0.155, 0.05)], [0.85, 1.22, 0.66]);
        let tungsten = camera_neutral_of(&a, (0.4476, 0.4074));
        let (wb_a, matrix_a) = WhiteBalance::from_dual_illuminant_camera_neutral(&a, &d65, &tungsten).expect("dual illuminant must resolve");
        let tungsten_wb = WhiteBalance::from_xy(0.4476, 0.4074);
        assert!((wb_a.temperature - tungsten_wb.temperature).abs() < 80.0, "temperature {} vs tungsten {}", wb_a.temperature, tungsten_wb.temperature);
        assert!((wb_a.tint - tungsten_wb.tint).abs() < 2.0, "tint {} vs tungsten {}", wb_a.tint, tungsten_wb.tint);
        let columns_a = camera_to_working(&matrix_a, &tungsten).expect("camera calibration must resolve");
        let working_a = apply_columns(&columns_a, tungsten);
        let peak_a = working_a.iter().copied().fold(0.0f32, f32::max);
        assert!(working_a.iter().all(|v| (v / peak_a - 1.0).abs() < 0.002), "tungsten neutral mapped to {working_a:?}");
        // Regression case from a recorded PhotonCamera take: with its real
        // matrix, the unity-neutral fallback maps white to [0.33, 1.02, 0.23]
        // (green cast); the recorded neutral must map to neutral.
        let recorded: [f32; 9] = [0.60156, -0.08594, -0.125, -0.59375, 1.59375, -0.02344, -0.16406, 0.375, 0.35156];
        let recorded_neutral = [0.51855, 1.0, 0.39551];
        let columns_r = camera_to_working(&recorded, &recorded_neutral).expect("recorded calibration must resolve");
        let working_r = apply_columns(&columns_r, recorded_neutral);
        let peak_r = working_r.iter().copied().fold(0.0f32, f32::max);
        assert!(working_r.iter().all(|v| (v / peak_r - 1.0).abs() < 0.002), "recorded neutral mapped to {working_r:?}");
    }
    #[test] fn ffi_rejects_invalid_input_and_small_output() {
        let mut out=[0u8;16];
        let rc=unsafe { crs_rapidraw_prepare(b"{}".as_ptr(),2,6504.0,0.0,1,0,0.0,0.0,0,0.0,0,-1,0,out.as_mut_ptr(),out.len()) };
        assert_eq!(rc,-1);
        assert!(prepare("not json",true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None).is_err());
    }
}

#[cfg(feature="gpu")]
#[path="generated/lut_parsers.rs"]
pub mod lut_parsers;

#[cfg(feature="gpu")]
pub mod delivery;

#[cfg(all(test, feature = "gpu"))]
mod shader_dump;
