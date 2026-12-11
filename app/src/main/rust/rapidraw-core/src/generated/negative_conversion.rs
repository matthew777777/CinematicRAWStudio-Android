// Generated from RapidRAW 1.7.3 adjustments/negative_conversion.rs, AGPL-3.0-or-later. Do not edit.
use crate::image_processing::is_effect_enabled;
use serde_json::Value;
pub fn is_enabled(adjustments: &Value) -> bool {
    is_effect_enabled(
        adjustments,
        "negativeConversion",
        "negativeConversionEnabled",
    )
}

