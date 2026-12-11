// Generated from RapidRAW 1.7.3 decode/as_shot.rs, AGPL-3.0-or-later. Do not edit.
use crate::baseline_exposure::RawExposure;
use crate::white_balance::WhiteBalance;
use serde::{Deserialize, Serialize};
#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
pub struct AsShot {
    pub white_balance: WhiteBalance,
    pub exposure: RawExposure,
    pub source_peak: f32,
}

impl AsShot {
    pub fn reference() -> Self {
        Self {
            white_balance: WhiteBalance::reference(),
            exposure: RawExposure::default(),
            source_peak: 1.0,
        }
    }
}

