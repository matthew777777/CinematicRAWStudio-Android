#!/usr/bin/env python3
"""Extract RapidRAW's parameter preparation and colour maths into the standalone core.

Arithmetic is upstream's. Adapters only resolve metadata, drop ICC profile
encoding (moxcms) and add the CRS output/LUT/overlay selectors.
"""
import argparse
import json

from rapidraw_port import NOTICE, commit, drop, read, remap, replace, section, untested, verify, write

SELECTORS = '''
// CRS adapters in padding words that upstream leaves at zero. Zero is upstream.
impl AllAdjustments {
    /// 0 RapidRAW, 1 Filament AgX, 2 ACES 2.0, 3 linear passthrough (surface blit applies 1/2).
    pub fn set_crs_output(&mut self, mode: u32) -> Result<(), &'static str> {
        if mode > 3 { return Err("Unknown CRS output transform"); }
        self.global._pad_end2 = mode as f32;
        Ok(())
    }
    pub fn crs_output(&self) -> u32 { self.global._pad_end2 as u32 }
    /// Log encoding fed to a scene-referred LUT: 0 V-Log (upstream), 1 S-Log3, 2 LogC3.
    pub fn set_crs_lut_input(&mut self, mode: u32) -> Result<(), &'static str> {
        if mode > 2 { return Err("Unknown LUT input encoding"); }
        self.global._pad_end3 = mode as f32;
        Ok(())
    }
    /// Tint one visible mask in the preview; `None` renders the plain picture.
    pub fn set_crs_overlay(&mut self, layer: Option<u32>) -> Result<(), &'static str> {
        if layer.is_some_and(|l| l >= self.mask_count) { return Err("Unknown mask overlay layer"); }
        self.global._pad_end4 = layer.map_or(0.0, |l| l as f32 + 1.0);
        Ok(())
    }
}
'''


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    verify()

    uniforms = untested(section(read("render/uniforms.rs"), "use crate::decode"))
    uniforms = "\n".join(line for line in uniforms.splitlines() if not line.startswith(
        ("use crate::render::adjustment_utils", "use crate::render::options"))) + "\n"
    options = section(read("render/options.rs"), "#[derive(Clone, Copy, Debug, Default, PartialEq)]",
                      "pub fn resolve_render_options")
    adjustments = untested(section(read("render/adjustment_utils.rs"), "fn uses_baseline_exposure"))
    host = remap("use crate::decode::baseline_exposure::BaselineOptions;\n"
                 "use crate::render::color_space::OutputColorSpace;\nuse crate::render::hdr::Headroom;\n"
                 'use serde_json::{Value, json};\nconst BASELINE_EXPOSURE_KEY: &str = "baselineExposure";\n'
                 + uniforms + options + adjustments) + SELECTORS

    color = untested(read("render/color_space.rs"))
    color = color.replace(section(color, "use moxcms::{", "use serde::"), "")
    color = replace(color, "    icc: Vec<u8>,\n", "")
    color = color.replace(section(color, "        icc: working_profile()", "    }\n});"), "")
    for item in ("fn tone_curve(self)", "fn color_profile(", "pub fn working_profile()",
                 "pub fn working_icc_profile()", "pub fn profile(self)", "pub fn profile_with_curve(",
                 "fn name(self)", "pub fn icc_profile(self)"):
        color = drop(color, item)
    color = color.replace(section(color, "    const ALL: [Self; 5]", "    pub fn rgb(self)"), "")

    baseline = section(read("decode/baseline_exposure.rs"),
                       "#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize)]\npub struct RawExposure",
                       "impl BaselineOptions")
    as_shot = section(read("decode/as_shot.rs"),
                      "#[derive(Clone, Copy, Debug, Serialize, Deserialize)]\npub struct AsShot", "fn as_shot_cache")
    negative = section(read("adjustments/negative_conversion.rs"), "pub fn is_enabled", "pub fn effective_is_raw")
    serde = "use serde::{Deserialize, Serialize};\n"
    files = {
        "image_processing.rs": NOTICE.format(source="render/uniforms.rs, options.rs, adjustment_utils.rs") + host,
        "color_space.rs": NOTICE.format(source="render/color_space.rs") + remap(color),
        "hdr.rs": NOTICE.format(source="render/hdr.rs") + remap(untested(read("render/hdr.rs"))),
        "agx.rs": NOTICE.format(source="render/agx.rs") + remap(untested(read("render/agx.rs"))),
        "white_balance.rs": NOTICE.format(source="decode/white_balance.rs")
            + remap(untested(read("decode/white_balance.rs"))),
        "baseline_exposure.rs": NOTICE.format(source="decode/baseline_exposure.rs") + serde + baseline,
        "as_shot.rs": NOTICE.format(source="decode/as_shot.rs")
            + "use crate::baseline_exposure::RawExposure;\nuse crate::white_balance::WhiteBalance;\n" + serde + as_shot,
        "negative_conversion.rs": NOTICE.format(source="adjustments/negative_conversion.rs")
            + "use crate::image_processing::is_effect_enabled;\nuse serde_json::Value;\n" + negative,
        "shaders/color.wgsl": read("shaders/color.wgsl"),
        "../source-map.json": json.dumps(dict(commit=commit(), upstream=[
            "render/uniforms.rs", "render/options.rs", "render/adjustment_utils.rs", "render/color_space.rs",
            "render/hdr.rs", "render/agx.rs", "decode/white_balance.rs", "decode/baseline_exposure.rs",
            "decode/as_shot.rs", "adjustments/negative_conversion.rs"],
            adapters="Metadata is supplied by the caller; ICC profile encoding removed; CRS selectors use padding words."),
            indent=2) + "\n",
    }
    write(files, args.check)


if __name__ == "__main__":
    main()
