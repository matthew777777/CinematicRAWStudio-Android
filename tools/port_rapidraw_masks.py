#!/usr/bin/env python3
"""Extract RapidRAW's shape rasterizers and GPU colour/luminance range masks.

AI masks, the CPU range path and geometry re-anchoring are not used on Android:
the video range path evaluates each frame on the GPU instead.
"""
import argparse

from rapidraw_port import NOTICE, drop, read, remap, replace, section, untested, verify, write

DISPATCH = '''
#[derive(Clone, Copy, Default)]
pub struct MaskContent;

fn generate_all_bitmap(width: u32, height: u32) -> GrayImage {
    GrayImage::from_pixel(width, height, Luma([255]))
}

/// Sub-mask types this build can draw. `color` and `luminance` go through `range_masks`.
pub const SHAPES: [&str; 7] = ["radial", "linear", "rectangle", "pen", "brush", "flow", "all"];
pub const RANGES: [&str; 2] = ["color", "luminance"];

pub fn generate_sub_mask_bitmap(
    sub_mask: &SubMask,
    width: u32,
    height: u32,
    scale: f32,
    crop_offset: (f32, f32),
    _content: MaskContent,
) -> Option<GrayImage> {
    if !sub_mask.visible {
        return None;
    }
    let draw = match sub_mask.mask_type.as_str() {
        "radial" => generate_radial_bitmap,
        "linear" => generate_linear_bitmap,
        "rectangle" => generate_rectangle_bitmap,
        "pen" => generate_pen_bitmap,
        "brush" => generate_brush_bitmap,
        "flow" => generate_flow_bitmap,
        "all" => return Some(generate_all_bitmap(width, height)),
        _ => return None,
    };
    Some(draw(&sub_mask.parameters, width, height, scale, crop_offset))
}

'''


def module(name, text):
    return f"pub mod {name} {{\n{text.strip()}\n}}\n\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    verify()
    generation = read("masks/generation.rs")
    definitions = section(generation, "#[derive(serde::Serialize", "#[derive(Clone, Copy, Default)]\npub struct MaskContent")
    definitions = ("use serde_json::Value;\n"
                   "pub use crate::mask_raster::{MaskContent, generate_mask_bitmap, generate_sub_mask_bitmap};\n\n"
                   + definitions)
    parametric = section(read("masks/parametric.rs"), "use crate::masks::morphology", "pub fn generate_color_bitmap")
    parametric = drop(parametric, "fn reference_pixel(")
    for line in ("use crate::masks::morphology::{apply_grow_and_feather, for_each_mask_row};\n",
                 "use crate::masks::source::MaskSource;\n", "use image::GrayImage;\n", "use std::f32::consts::PI;\n"):
        parametric = replace(parametric, line, "")
    raster = ("use crate::mask_generation::{MaskDefinition, SubMask, SubMaskMode};\n"
              "use image::{GrayImage, Luma};\nuse rayon::prelude::*;\n"
              "use shapes::{generate_brush_bitmap, generate_flow_bitmap, generate_linear_bitmap, "
              "generate_pen_bitmap, generate_radial_bitmap, generate_rectangle_bitmap};\n"
              + DISPATCH
              + section(generation, "pub fn generate_mask_bitmap", "#[derive(serde::Deserialize)]\npub struct MaskFrame")
              + module("morphology", remap(untested(read("masks/morphology.rs"))))
              + module("shapes", remap(untested(read("masks/shapes.rs"))))
              + module("parametric", remap(parametric)))
    # CRAW sources are scene-linear; upstream samples display-encoded video. Apply
    # RapidRAW's own default raw tone first so tolerances keep their meaning.
    shader = replace(read("shaders/range_mask.wgsl"),
                     "    let linear = srgb_to_linear(max(working, vec3<f32>(0.0)));\n",
                     "    let encoded = pow(linear_to_srgb(working), vec3<f32>(1.0 / 1.1));\n"
                     "    let contrast = encoded * encoded * (3.0 - 2.0 * encoded);\n"
                     "    let linear = srgb_to_linear(mix(encoded, contrast, 0.75));\n")
    files = {
        "mask_generation.rs": NOTICE.format(source="masks/generation.rs") + definitions,
        "mask_raster.rs": NOTICE.format(source="masks/generation.rs, shapes.rs, morphology.rs, parametric.rs") + raster,
        "range_masks.rs": NOTICE.format(source="video/engine/range_masks.rs")
            + remap(untested(read("video/engine/range_masks.rs"))),
        "shaders/range_mask.wgsl": shader,
    }
    write(files, args.check)


if __name__ == "__main__":
    main()
