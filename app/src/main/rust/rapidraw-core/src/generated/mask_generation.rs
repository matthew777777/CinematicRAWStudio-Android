// Generated from RapidRAW 1.7.3 masks/generation.rs, AGPL-3.0-or-later. Do not edit.
use serde_json::Value;
pub use crate::mask_raster::{MaskContent, generate_mask_bitmap, generate_sub_mask_bitmap};

#[derive(serde::Serialize, serde::Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(crate = "serde")]
#[serde(rename_all = "camelCase")]
pub enum SubMaskMode {
    Additive,
    Subtractive,
    Intersect,
}

#[derive(serde::Serialize, serde::Deserialize, Debug, Clone)]
#[serde(crate = "serde")]
#[serde(rename_all = "camelCase")]
pub struct SubMask {
    pub id: String,
    #[serde(rename = "type")]
    pub mask_type: String,
    pub visible: bool,
    #[serde(default)]
    pub invert: bool,
    #[serde(default = "default_opacity")]
    pub opacity: f32,
    pub mode: SubMaskMode,
    pub parameters: Value,
}

fn default_opacity() -> f32 {
    100.0
}

#[derive(serde::Serialize, serde::Deserialize, Debug, Clone)]
#[serde(crate = "serde")]
#[serde(rename_all = "camelCase")]
pub struct MaskDefinition {
    pub id: String,
    pub name: String,
    pub visible: bool,
    pub invert: bool,
    #[serde(default = "default_opacity")]
    pub opacity: f32,
    pub adjustments: Value,
    pub sub_masks: Vec<SubMask>,
}

impl MaskDefinition {
    pub fn requires_warped_image(&self) -> bool {
        self.sub_masks
            .iter()
            .any(|sm| matches!(sm.mask_type.as_str(), "color" | "luminance" | "match-brush"))
    }

    pub fn analyses_warped_image(&self) -> bool {
        self.sub_masks
            .iter()
            .any(|sm| sm.mask_type == "match-brush")
    }

    pub fn follows_content(&self) -> bool {
        self.sub_masks
            .iter()
            .any(|sm| sm.visible && follows_content(&sm.mask_type))
    }
}

fn follows_content(mask_type: &str) -> bool {
    matches!(mask_type, "color" | "luminance" | "match-brush") || mask_type.starts_with("ai-")
}

#[derive(Clone, Copy, Debug)]
pub struct MaskSpace {
    pub size: (u32, u32),
    pub scale: f32,
    pub crop_offset: (f32, f32),
}

