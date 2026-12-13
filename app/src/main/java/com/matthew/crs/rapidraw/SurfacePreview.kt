// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

/** Prototype flag: present playback frames through a SurfaceView (wgpu
 *  swapchain) instead of Bitmap readback. Enabled per launch with
 *  `--ez crs_surface true`; paused/still rendering always uses Bitmaps. */
object SurfacePreview {
    @Volatile var enabled = false
}
