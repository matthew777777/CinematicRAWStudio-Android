// SPDX-License-Identifier: AGPL-3.0-or-later
// Learned demosaic on the GPU: the HGF-U network of RawLens (tools/demosaic/hgf, Apache-2.0), a small
// joint demosaic and noise reduction for Bayer, Quad Bayer (2 x 2), Nona (3 x 3) and 4 x 4 filters.
// hgf/*.wgsl hold the trained weights. Without a device that has 16-bit shader arithmetic, the
// demosaics of demosaic.rs run instead.
use super::demosaic::GRID;
use std::sync::{LazyLock, Mutex};
use wgpu::util::DeviceExt;

/// Pixels the network sees around each output pixel (10 cells of 2 x 2).
pub const MARGIN: usize = 20;
const BLOCKS: usize = 8;
const PASSES: usize = BLOCKS + 2;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Net { Bayer, BayerNoisy, Quad, Nona, Hexa }

impl Net {
    fn source(self) -> (&'static str, u64) {
        match self {
            Net::Bayer => (include_str!("hgf/bayer.wgsl"), 28),
            Net::BayerNoisy => (include_str!("hgf/bayer_noisy.wgsl"), 28),
            Net::Quad => (include_str!("hgf/quad.wgsl"), 32),
            Net::Nona => (include_str!("hgf/nona.wgsl"), 32),
            Net::Hexa => (include_str!("hgf/hexa.wgsl"), 32),
        }
    }

    /// The network of a filter with `block` x `block` same-colour squares. Bayer has two sets of
    /// weights; their quality measured against noise (38 to 39 dB on held-out photos) decides.
    pub fn of(block: usize, noise: [f32; 2]) -> Net {
        const NOISE: [f32; 5] = [0.0, 1e-5, 3e-5, 1e-4, 3e-4];
        const CLEAN: [f32; 5] = [39.24, 39.11, 38.86, 38.09, 36.52];
        const NOISY: [f32; 5] = [38.88, 38.85, 38.69, 38.28, 37.38];
        match block {
            2 => Net::Quad,
            3 => Net::Nona,
            4 => Net::Hexa,
            _ => {
                // The curves were measured with variance n x value + n / 100; compared at middle grey.
                let n = (noise[0] * 0.18 + noise[1]) / 0.19;
                let at = |db: &[f32; 5]| {
                    let x = |n: f32| (n + NOISE[1]).ln();
                    match NOISE.iter().position(|&k| k >= n) {
                        Some(0) => db[0],
                        None => db[4],
                        Some(i) => db[i - 1] + (x(n) - x(NOISE[i - 1])) / (x(NOISE[i]) - x(NOISE[i - 1])) * (db[i] - db[i - 1]),
                    }
                };
                if at(&NOISY) > at(&CLEAN) { Net::BayerNoisy } else { Net::Bayer }
            }
        }
    }
}

/// Side of the same-colour squares and the position of (0, 0) in the pattern that starts with a whole
/// red square, when the colours are a Bayer pattern of such squares.
pub fn layout(colors: &[[u8; GRID]; GRID]) -> Option<(usize, [usize; 2])> {
    (1..=4).find_map(|block| {
        let period = 2 * block;
        (0..period * period).map(|i| [i % period, i / period]).find(|&[ox, oy]| {
            (0..GRID).all(|y| (0..GRID).all(|x| colors[y][x] as usize == ((y + oy) / block) % 2 + ((x + ox) / block) % 2))
        }).map(|offset| (block, offset))
    })
}

struct Engine {
    device: wgpu::Device,
    queue: wgpu::Queue,
    bindings: wgpu::BindGroupLayout,
    layout: wgpu::PipelineLayout,
    nets: Vec<(Net, Vec<wgpu::ComputePipeline>)>,
}

static ENGINE: LazyLock<Option<Mutex<Engine>>> = LazyLock::new(|| match std::panic::catch_unwind(Engine::open) {
    Ok(Ok(engine)) => Some(Mutex::new(engine)),
    Ok(Err(error)) => { log::warn!("Learned demosaic unavailable: {error}"); None }
    Err(_) => { log::warn!("Learned demosaic unavailable: the driver failed"); None }
});
static FAILED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
/// For comparisons (bench): off = the demosaics of demosaic.rs.
pub static ENABLED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);

static REMOVAL: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(2);
/// Noise removal of the photos opened next: the noise variance told to the networks, as a multiple of the measured
/// one (1 low, 2 medium, 4 high). More is smoother and keeps less fine detail.
pub fn set_noise_removal(scale: u32) { REMOVAL.store(scale.clamp(1, 4), std::sync::atomic::Ordering::Relaxed); }
pub fn noise_removal() -> f32 { REMOVAL.load(std::sync::atomic::Ordering::Relaxed) as f32 }

pub fn available() -> bool {
    use std::sync::atomic::Ordering::Relaxed;
    ENABLED.load(Relaxed) && !FAILED.load(Relaxed) && ENGINE.is_some()
}

/// Linear RGB of a `w` x `h` (even) piece of white balanced, black subtracted mosaic whose first pixel is at the even
/// position `offset` of the pattern ([`layout`]). Noise: variance = a x value + b per colour. Pixels nearer than
/// [`MARGIN`] to an edge are less exact. None when the device fails; it is not tried again.
pub fn run(net: Net, mosaic: &[f32], w: usize, h: usize, offset: [usize; 2], a: [f32; 3], b: [f32; 3]) -> Option<Vec<[f32; 4]>> {
    if !available() { return None; }
    let mut engine = ENGINE.as_ref()?.lock().unwrap_or_else(|e| e.into_inner());
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| engine.run(net, mosaic, w, h, offset, a, b))) {
        Ok(Ok(rgb)) => Some(rgb),
        failure => {
            log::warn!("Learned demosaic failed: {}", match failure { Ok(Err(e)) => e, _ => "the driver panicked".into() });
            FAILED.store(true, std::sync::atomic::Ordering::Relaxed);
            None
        }
    }
}

impl Engine {
    fn open() -> Result<Self, String> {
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN | wgpu::Backends::METAL, ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance, ..Default::default()
        })).map_err(|e| e.to_string())?;
        if !adapter.features().contains(wgpu::Features::SHADER_F16) { return Err("no 16-bit shader arithmetic".into()); }
        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("Learned demosaic"), required_limits: adapter.limits(), required_features: wgpu::Features::SHADER_F16, ..Default::default()
        })).map_err(|e| e.to_string())?;
        // The default handler ends the app; failures here fall back to the other demosaics.
        device.on_uncaptured_error(std::sync::Arc::new(|error: wgpu::Error| {
            log::warn!("Learned demosaic: {error}");
            FAILED.store(true, std::sync::atomic::Ordering::Relaxed);
        }));
        let entries: Vec<_> = (0..5).map(|binding| wgpu::BindGroupLayoutEntry {
            binding, visibility: wgpu::ShaderStages::COMPUTE, count: None,
            ty: wgpu::BindingType::Buffer {
                ty: if binding == 0 { wgpu::BufferBindingType::Uniform } else { wgpu::BufferBindingType::Storage { read_only: binding < 3 } },
                has_dynamic_offset: false, min_binding_size: None,
            },
        }).collect();
        let bindings = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor { label: None, entries: &entries });
        let layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor { label: None, bind_group_layouts: &[Some(&bindings)], ..Default::default() });
        Ok(Self { device, queue, bindings, layout, nets: Vec::new() })
    }

    fn pipelines(&mut self, net: Net) -> usize {
        if let Some(i) = self.nets.iter().position(|n| n.0 == net) { return i; }
        let module = self.device.create_shader_module(wgpu::ShaderModuleDescriptor { label: Some("HGF-U"), source: wgpu::ShaderSource::Wgsl(net.source().0.into()) });
        let make = |entry: &str| self.device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some(entry), layout: Some(&self.layout), module: &module, entry_point: Some(entry), compilation_options: Default::default(), cache: None,
        });
        let mut made = vec![make("head")];
        made.extend((0..BLOCKS).map(|k| make(&format!("block{k}"))));
        made.push(make("tail"));
        self.nets.push((net, made));
        self.nets.len() - 1
    }

    #[allow(clippy::too_many_arguments)]
    fn run(&mut self, net: Net, mosaic: &[f32], w: usize, h: usize, offset: [usize; 2], a: [f32; 3], b: [f32; 3]) -> Result<Vec<[f32; 4]>, String> {
        if w % 2 != 0 || h % 2 != 0 || w < 4 || h < 4 || mosaic.len() != w * h || offset.iter().any(|o| o % 2 != 0) { return Err("invalid piece".into()); }
        let index = self.pipelines(net);
        let (device, pipelines) = (&self.device, &self.nets[index].1);
        let (cw, ch) = (w / 2, h / 2);
        let mut uniform = [0u32; 12];
        uniform[..4].copy_from_slice(&[cw as u32, ch as u32, offset[0] as u32, offset[1] as u32]);
        for c in 0..3 { uniform[4 + c] = a[c].to_bits(); uniform[8 + c] = b[c].to_bits(); }
        let filled = |contents: &[u8], usage| device.create_buffer_init(&wgpu::util::BufferInitDescriptor { label: None, contents, usage });
        let empty = |size: u64, usage| device.create_buffer(&wgpu::BufferDescriptor { label: None, size, usage, mapped_at_creation: false });
        use wgpu::BufferUsages as U;
        let uniform = filled(bytemuck::cast_slice(&uniform), U::UNIFORM);
        let input = filled(bytemuck::cast_slice(mosaic), U::STORAGE);
        let bytes = (w * h * 16) as u64;
        let features = [(); 2].map(|()| empty((cw * ch) as u64 * net.source().1 * 2, U::STORAGE));
        let (rgb, read) = (empty(bytes, U::STORAGE | U::COPY_SRC), empty(bytes, U::MAP_READ | U::COPY_DST));
        let mut encoder = device.create_command_encoder(&Default::default());
        let groups = [0, 1].map(|k: usize| device.create_bind_group(&wgpu::BindGroupDescriptor { label: None, layout: &self.bindings, entries: &[
            wgpu::BindGroupEntry { binding: 0, resource: uniform.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 1, resource: input.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 2, resource: features[1 - k].as_entire_binding() },
            wgpu::BindGroupEntry { binding: 3, resource: features[k].as_entire_binding() },
            wgpu::BindGroupEntry { binding: 4, resource: rgb.as_entire_binding() },
        ] }));
        debug_assert_eq!(pipelines.len(), PASSES);
        for (k, pipeline) in pipelines.iter().enumerate() {
            let mut pass = encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(pipeline);
            pass.set_bind_group(0, &groups[k % 2], &[]);
            pass.dispatch_workgroups(cw.div_ceil(8) as u32, ch.div_ceil(8) as u32, 1);
        }
        encoder.copy_buffer_to_buffer(&rgb, 0, &read, 0, bytes);
        self.queue.submit(Some(encoder.finish()));
        let (send, receive) = std::sync::mpsc::channel();
        read.slice(..).map_async(wgpu::MapMode::Read, move |result| { let _ = send.send(result); });
        device.poll(wgpu::PollType::wait_indefinitely()).map_err(|e| e.to_string())?;
        receive.recv().map_err(|e| e.to_string())?.map_err(|e| e.to_string())?;
        if FAILED.load(std::sync::atomic::Ordering::Relaxed) { return Err("device error".into()); }
        let out = bytemuck::cast_slice::<u8, [f32; 4]>(&read.slice(..).get_mapped_range()).to_vec();
        Ok(out)
    }
}

/// Noise of a mosaic, variance = a x value + b with 1.0 = white, from the picture itself: the diagonal
/// detail of four neighbours of one colour, which smooth areas do not have. `sample(x, y)` is black
/// subtracted; `offset` as in [`layout`].
pub fn measure_noise(sample: impl Fn(usize, usize) -> f32 + Sync, w: usize, h: usize, block: usize, offset: [usize; 2]) -> [f32; 2] {
    use rayon::prelude::*;
    let period = 2 * block;
    // Four neighbours: inside a square, or the same place in four Bayer periods.
    let (inner, apart) = match block { 1 => (0, 2), 4 => (1, 1), _ => (0, 1) };
    let side = 32 * block.max(2);
    let step = (((w / side) * (h / side)) as f64 / 1500.0).sqrt().max(1.0) as usize;
    let corners: Vec<(usize, usize)> = (0..h / side).step_by(step).flat_map(|y| (0..w / side).step_by(step).map(move |x| (x * side, y * side))).collect();
    let mut tiles: Vec<[f32; 2]> = corners.par_iter().flat_map_iter(|&(left, top)| {
        let sample = &sample;
        (0..4).filter_map(move |c| {
            let first = |start: usize, o: usize, half: usize| start + (half * block + period - (start + o) % period) % period;
            let (mut level, mut detail) = (0.0f64, Vec::with_capacity(1024));
            for y in (first(top, offset[1], c / 2)..top + side).step_by(period) {
                for x in (first(left, offset[0], c % 2)..left + side).step_by(period) {
                    let (x, y) = (x + inner, y + inner);
                    if x + apart >= w || y + apart >= h { continue; }
                    let v = [sample(x, y), sample(x + apart, y), sample(x, y + apart), sample(x + apart, y + apart)];
                    if v.iter().any(|&v| v >= 0.998) { return None; }
                    level += v.iter().sum::<f32>() as f64 * 0.25;
                    detail.push(0.5 * (v[0] - v[1] - v[2] + v[3]));
                }
            }
            if detail.len() < 64 { return None; }
            let level = (level / detail.len() as f64) as f32;
            let median = |v: &mut Vec<f32>| { let i = v.len() / 2; *v.select_nth_unstable_by(i, f32::total_cmp).1 };
            let middle = median(&mut detail);
            detail.iter_mut().for_each(|v| *v = (*v - middle).abs());
            let sigma = 1.4826 * median(&mut detail);
            Some([level.max(0.0), sigma * sigma])
        }).collect::<Vec<_>>()
    }).collect();
    if tiles.len() < 32 { return [0.0; 2]; }
    tiles.sort_by(|a, b| a[0].total_cmp(&b[0]));
    // Texture only adds: the 30th percentile of each of 16 brightness bins is flat ground (1.07: its bias).
    let [mut sw, mut sx, mut sy, mut sxx, mut sxy] = [0.0f64; 5];
    for bin in 0..16 {
        let part = &tiles[bin * tiles.len() / 16..(bin + 1) * tiles.len() / 16];
        let x = part.iter().map(|t| t[0] as f64).sum::<f64>() / part.len() as f64;
        let mut v: Vec<f32> = part.iter().map(|t| t[1]).collect();
        let i = v.len() * 3 / 10;
        let y = 1.07 * *v.select_nth_unstable_by(i, f32::total_cmp).1 as f64;
        let weight = 1.0 / (y * y).max(1e-16);
        sw += weight; sx += weight * x; sy += weight * y; sxx += weight * x * x; sxy += weight * x * y;
    }
    let det = sw * sxx - sx * sx;
    let a = if det > 1e-12 * sw * sxx { (sw * sxy - sx * sy) / det } else { 0.0 };
    let b = (sy - a * sx) / sw;
    match (a, b) {
        (a, _) if a < 0.0 => [0.0, (sy / sw) as f32],
        (_, b) if b < 0.0 => [(sxy / sxx.max(1e-30)).max(0.0) as f32, 0.0],
        _ => [a as f32, b as f32],
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn colors(block: usize, ox: usize, oy: usize) -> [[u8; GRID]; GRID] {
        std::array::from_fn(|y| std::array::from_fn(|x| (((y + oy) / block) % 2 + ((x + ox) / block) % 2) as u8))
    }

    #[test]
    fn layouts_are_recognised_at_every_offset() {
        for block in 1..=4 {
            for oy in 0..2 * block {
                for ox in 0..2 * block {
                    assert_eq!(layout(&colors(block, ox, oy)), Some((block, [ox, oy])));
                }
            }
        }
        // X-Trans is no pattern of squares.
        let xtrans = ["GBGGRG", "RGRBGB", "GBGGRG", "GRGGBG", "BGBRGR", "GRGGBG"];
        let of = |c: u8| match c { b'R' => 0, b'G' => 1, _ => 2 };
        assert_eq!(layout(&std::array::from_fn(|y| std::array::from_fn(|x| of(xtrans[y % 6].as_bytes()[x % 6])))), None);
    }

    #[test]
    fn noise_is_measured_from_the_picture() {
        let (w, h) = (1536usize, 1024usize);
        for block in 1..=4 {
            let mut state = 88172645463325252u64;
            let mut uniform = || { state ^= state << 13; state ^= state >> 7; state ^= state << 17; ((state >> 11) as f64 / (1u64 << 53) as f64).max(1e-12) };
            let (a, b) = (1e-3f32, 1e-5f32);
            let data: Vec<f32> = (0..w * h).map(|i| {
                let v = 0.05 + 0.7 * (i % w) as f32 / w as f32;
                v + (a * v + b).sqrt() * ((-2.0 * uniform().ln()).sqrt() * (std::f64::consts::TAU * uniform()).cos()) as f32
            }).collect();
            let [ma, mb] = measure_noise(|x, y| data[y * w + x], w, h, block, [0, 0]);
            for v in [0.1f32, 0.3, 0.6] {
                let ratio = (ma * v + mb) / (a * v + b);
                assert!((0.8..1.25).contains(&ratio), "{block}: {ratio} at {v}");
            }
        }
    }

    #[test]
    fn noise_picks_the_bayer_network() {
        assert_eq!(Net::of(1, [0.0, 0.0]), Net::Bayer);
        assert_eq!(Net::of(1, [1e-3, 1e-5]), Net::BayerNoisy);
        assert_eq!(Net::of(4, [0.0, 0.0]), Net::Hexa);
    }

    /// Flat colour in, flat colour out, and no seam between pieces. Skipped without a suitable GPU.
    #[test]
    fn flat_colour_stays_flat() {
        if !available() { return; }
        let truth = [0.2f32, 0.4, 0.3];
        for (net, block) in [(Net::Bayer, 1), (Net::BayerNoisy, 1), (Net::Quad, 2), (Net::Nona, 3), (Net::Hexa, 4)] {
            let (w, h) = (96, 96);
            let data: Vec<f32> = (0..w * h).map(|i| truth[(i / w / block) % 2 + (i % w / block) % 2]).collect();
            let rgb = run(net, &data, w, h, [0, 0], [0.0; 3], [0.0; 3]).expect("the device ran before");
            for y in MARGIN..h - MARGIN {
                for x in MARGIN..w - MARGIN {
                    for c in 0..3 {
                        assert!((rgb[y * w + x][c] / truth[c] - 1.0).abs() < 0.05, "{net:?} {x},{y}: {:?}", rgb[y * w + x]);
                    }
                }
            }
        }
    }
}
