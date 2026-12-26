// SPDX-License-Identifier: AGPL-3.0-or-later
// CRS source-buffer adapter for the generated compute renderer.
use std::sync::{Arc, OnceLock};
#[path="resources.rs"]
mod resources;
use crate::renderer::{GpuPipelines, GpuProcessor, GuidedCache, RenderRequest};
use crate::image_processing::AllAdjustments;

#[derive(Clone)]
pub struct GpuContext {
    pub device: Arc<wgpu::Device>,
    pub queue: Arc<wgpu::Queue>,
    pub limits: wgpu::Limits,
    pub adapter_name: String,
    pub instance: Arc<wgpu::Instance>,
    pub adapter: Arc<wgpu::Adapter>,
    pub(crate) compute: Arc<OnceLock<crate::rapid_compute::ComputePipelines>>,
    pub pipelines: Arc<OnceLock<Arc<GpuPipelines>>>,
    pub demosaic_pipelines: Arc<OnceLock<Arc<crate::dualgreen::DualGreenPipelines>>>,
    pub camera_pipeline: Arc<OnceLock<wgpu::ComputePipeline>>,
    /// The driver's compiled pipelines, kept on disk between launches (see
    /// crs_rapidraw_set_pipeline_cache_dir). None where the device has no cache.
    pub pipeline_cache: Option<Arc<wgpu::PipelineCache>>,
}

/// Where the pipeline cache lives: the app's code cache, which Android clears
/// when the app is updated (the shaders may have changed then).
static PIPELINE_CACHE_DIR: OnceLock<std::path::PathBuf> = OnceLock::new();
fn pipeline_cache_file(adapter: &wgpu::Adapter) -> Option<std::path::PathBuf> {
    Some(PIPELINE_CACHE_DIR.get()?.join(wgpu::util::pipeline_cache_key(&adapter.get_info())?))
}

/// The shared device's pipeline cache, for pipelines created on that device
/// (the generated renderer creates all of its pipelines there).
pub(crate) fn pipeline_cache() -> Option<&'static wgpu::PipelineCache> {
    SHARED_CONTEXT.get()?.as_ref().ok()?.pipeline_cache.as_deref()
}

/// Writes the cache, replacing the old file only once the new one is complete.
pub fn save_pipeline_cache() -> Result<usize, String> {
    let Some(Ok(context)) = SHARED_CONTEXT.get() else { return Ok(0) };
    let (Some(cache), Some(path)) = (context.pipeline_cache.as_ref(), pipeline_cache_file(&context.adapter)) else { return Ok(0) };
    let Some(data) = cache.get_data() else { return Ok(0) };
    let temp = path.with_extension("tmp");
    std::fs::write(&temp, &data).and_then(|_| std::fs::rename(&temp, &path)).map_err(|e| e.to_string())?;
    Ok(data.len())
}

/// wgpu error scopes are a single device-wide stack: pushes/pops from
/// concurrent sessions on the shared device must never interleave, or
/// wgpu aborts the process on a mismatched pop. Every scoped region
/// (ours and the generated encoder's nested pair) takes this lock.
static ERROR_SCOPES: std::sync::Mutex<()> = std::sync::Mutex::new(());
fn error_scope_lock() -> std::sync::MutexGuard<'static, ()> {
    ERROR_SCOPES.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Sends warnings of this library and of wgpu to the Android log; without it a
/// driver's refusal is only seen later, as an unrelated invalid texture.
/// Building with CRS_GPU_TRACE=1 also logs every GPU object as it is made.
#[cfg(target_os = "android")]
fn install_log() {
    #[link(name = "log")]
    unsafe extern "C" { fn __android_log_write(priority: i32, tag: *const std::ffi::c_char, text: *const std::ffi::c_char) -> i32; }
    struct AndroidLog;
    impl log::Log for AndroidLog {
        fn enabled(&self, metadata: &log::Metadata) -> bool {
            metadata.level() <= if metadata.target().starts_with("crs_") { log::Level::Info }
                else if matches!(option_env!("CRS_GPU_TRACE"), Some("1")) && metadata.target().starts_with("wgpu_core::device") { log::Level::Trace }
                else if metadata.target().starts_with("naga") { log::Level::Error } // it warns about every RelaxedPrecision
                else { log::Level::Warn }
        }
        fn log(&self, record: &log::Record) {
            if !self.enabled(record.metadata()) { return; }
            let priority = match record.level() { log::Level::Error => 6, log::Level::Warn => 5, log::Level::Info => 4, _ => 3 };
            if let Ok(text) = std::ffi::CString::new(format!("{}: {}", record.target(), record.args()).replace('\0', " ")) {
                unsafe { __android_log_write(priority, c"CRSGpu".as_ptr(), text.as_ptr()); }
            }
        }
        fn flush(&self) {}
    }
    if log::set_logger(&AndroidLog).is_ok() {
        log::set_max_level(if matches!(option_env!("CRS_GPU_TRACE"), Some("1")) { log::LevelFilter::Trace } else { log::LevelFilter::Info });
    }
}
#[cfg(not(target_os = "android"))]
fn install_log() {}

/// One device per process: creating an adapter/device and translating +
/// compiling every shader on each session made the first frame of every
/// editor open take seconds. Sessions share the context (and its lazily
/// compiled pipelines); per-session state stays in RapidRenderer.
static SHARED_CONTEXT: OnceLock<Result<GpuContext, String>> = OnceLock::new();
fn shared_context() -> Result<GpuContext, String> {
    SHARED_CONTEXT.get_or_init(|| {
        install_log();
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: if cfg!(target_os="android") { wgpu::Backends::VULKAN } else { wgpu::Backends::PRIMARY },
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance, ..Default::default()
        })).map_err(|e| e.to_string())?;
        let limits = adapter.limits();
        let adapter_name = format!("{} / {:?}", adapter.get_info().name, adapter.get_info().backend);
        let cacheable = adapter.features().contains(wgpu::Features::PIPELINE_CACHE);
        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("CRS RapidRAW compute"), required_limits: limits.clone(),
            required_features: if cacheable { wgpu::Features::PIPELINE_CACHE } else { wgpu::Features::empty() },
            ..Default::default()
        })).map_err(|e| e.to_string())?;
        log::info!("{adapter_name}, driver {}", adapter.get_info().driver_info);
        device.on_uncaptured_error(Arc::new(|error: wgpu::Error| log::error!("GPU error: {error}")));
        device.set_device_lost_callback(|reason, message| log::error!("GPU device lost ({reason:?}): {message}"));
        let pipeline_cache = cacheable.then(|| {
            let data = pipeline_cache_file(&adapter).and_then(|path| std::fs::read(path).ok());
            // SAFETY: the data was written by get_data on this adapter/driver (the
            // file name is its cache key), and `fallback` replaces data the driver
            // rejects (a new driver version, a damaged file) with an empty cache.
            Arc::new(unsafe { device.create_pipeline_cache(&wgpu::PipelineCacheDescriptor {
                label: Some("CRS pipeline cache"), data: data.as_deref(), fallback: true }) })
        });
        Ok(GpuContext { device: Arc::new(device), queue: Arc::new(queue), limits, adapter_name, pipeline_cache,
            instance: Arc::new(instance), adapter: Arc::new(adapter),
            compute: Arc::new(OnceLock::new()), pipelines: Arc::new(OnceLock::new()),
            demosaic_pipelines: Arc::new(OnceLock::new()), camera_pipeline: Arc::new(OnceLock::new()) })
    }).clone()
}

/// Whether noise reduction can run on this GPU. The Adreno driver of the
/// Snapdragon 8 Elite refuses one of its pipelines, and wgpu then treats the
/// device as lost: every later render on it fails. So the pipelines are first
/// built on a device of their own, once per driver; the verdict is kept beside
/// the pipeline cache, which an app update clears. A check that never finished
/// (the driver ended the app) counts as refused.
static DENOISE: OnceLock<Result<(), String>> = OnceLock::new();
pub(crate) fn denoise_supported() -> bool { denoise_status().is_ok() }
fn denoise_status() -> &'static Result<(), String> {
    DENOISE.get_or_init(|| {
        let context = shared_context()?;
        log::info!("checking whether the driver takes noise reduction");
        let file = pipeline_cache_file(&context.adapter).map(|path| path.with_extension("denoise"));
        if let Some(path) = &file {
            match std::fs::read_to_string(path).as_deref() {
                Ok("ok") => return Ok(()),
                Ok("checking") => return Err("The GPU driver stopped while preparing noise reduction".into()),
                Ok(reason) => return Err(reason.to_string()),
                Err(_) => { let _ = std::fs::write(path, "checking"); }
            }
        }
        let refused: Vec<String> = denoise_check(&context).into_iter()
            .filter_map(|(name, result)| result.err().map(|e| format!("{name}: {}", e.lines().next().unwrap_or("")))).collect();
        let result = if refused.is_empty() { Ok(()) } else { Err(format!("the GPU driver refused {}", refused.join("; "))) };
        if let Some(path) = &file { let _ = std::fs::write(path, result.as_ref().err().map_or("ok", String::as_str)); }
        result
    })
}
/// Noise reduction's pipelines, each built on a new device of their own.
fn denoise_check(context: &GpuContext) -> Vec<(&'static str, Result<(), String>)> {
    use crate::rapid_compute::{ComputePipelines, Group};
    let made = pollster::block_on(context.adapter.request_device(&wgpu::DeviceDescriptor {
        label: Some("CRS noise reduction check"), required_limits: context.limits.clone(), ..Default::default()
    }));
    let (device, _queue) = match made { Ok(made) => made, Err(e) => return vec![("device", Err(e.to_string()))] };
    // The Adreno driver's refusal arrives as a lost device, outside any error scope.
    let caught = Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let on_error = Arc::clone(&caught);
    device.on_uncaptured_error(Arc::new(move |error: wgpu::Error| on_error.lock().unwrap_or_else(|e| e.into_inner()).push(error.to_string())));
    let on_lost = Arc::clone(&caught);
    device.set_device_lost_callback(move |reason, message| on_lost.lock().unwrap_or_else(|e| e.into_inner()).push(format!("device lost ({reason:?}): {message}")));
    let drain = || { let mut caught = caught.lock().unwrap_or_else(|e| e.into_inner()); (!caught.is_empty()).then(|| caught.drain(..).collect::<Vec<_>>().join("; ")) };
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| ComputePipelines::check(&device, Group::Denoise, &drain)))
        .unwrap_or_else(|_| vec![("check", Err("panicked".into()))])
}

/// Why noise reduction is off on this GPU, once known; empty while it works or is not yet checked.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_denoise_problem(output: *mut u8, capacity: usize) -> usize {
    let Some(Err(reason)) = DENOISE.get() else { return 0 };
    let length = reason.len().min(capacity);
    if !output.is_null() { unsafe { std::ptr::copy_nonoverlapping(reason.as_ptr(), output, length); } }
    length
}

/// A panic must not cross into Java: there it would end the app. It becomes an error instead.
fn guarded<T>(failed: T, call: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(call)).unwrap_or_else(|panic| {
        let reason = panic.downcast_ref::<String>().cloned().or_else(|| panic.downcast_ref::<&str>().map(|s| s.to_string())).unwrap_or_default();
        fail(format!("The GPU stopped working ({}). Restart the app; if it happens again, undo the last change.",
            reason.lines().next().unwrap_or("unknown reason")));
        failed
    })
}
pub struct GpuImageEntry {
    pub id: u64,
    pub texture: wgpu::Texture,
    pub texture_view: wgpu::TextureView,
    pub is_raw: u32,
    pub guided: GuidedCache,
    pub width: u32,
    pub height: u32,
    /// Frame scale relative to the full source, for noise levels.
    pub scale: f32,
    /// Video: use fixed tone statistics so grades do not flicker between frames.
    pub footage: bool,
    /// Frames of one clip share a noise estimate.
    pub noise_key: u64,
}
#[derive(Debug, Clone)]
pub struct Lut { pub size: u32, pub data: Vec<f32> }

pub struct RapidRenderer {
    pub adapter_name: String,
    context: GpuContext,
    processor: GpuProcessor,
    input: Option<GpuImageEntry>,
    next_id: u64,
    noise_key: u64,
    width: u32,
    height: u32,
    camera_source: Option<wgpu::Texture>,
    demosaic: Option<crate::dualgreen::DualGreenPipeline>,
    resources: resources::RenderResources,
    delivery: std::sync::Mutex<Option<crate::delivery::P010Delivery>>,
    surface: std::sync::Mutex<Option<SurfaceState>>,
}

/// Android ANativeWindow presentation state (prototype, behind a UI flag).
/// The window reference is owned here: attach takes the caller's +1 ref from
/// ANativeWindow_fromSurface, detach/drop releases it after the surface is gone.
pub struct SurfaceState {
    surface: wgpu::Surface<'static>,
    config: wgpu::SurfaceConfiguration,
    desired: (u32, u32),
    // Created lazily on the render thread (shader compile must not stall the UI thread).
    pipeline: Option<wgpu::RenderPipeline>,
    bind_layout: Option<wgpu::BindGroupLayout>,
    uniforms: Option<wgpu::Buffer>,
    lut: Option<wgpu::Texture>,
    lut_sampler: Option<wgpu::Sampler>,
    lut_mode: u32,
    swap_rb: bool,
    linearize: bool,
    window: *mut std::ffi::c_void,
}
// The raw window pointer is only ever touched under the surface mutex.
unsafe impl Send for SurfaceState {}

#[cfg(target_os = "android")]
#[link(name = "android")]
unsafe extern "C" { fn ANativeWindow_release(window: *mut std::ffi::c_void); }

fn release_window(window: *mut std::ffi::c_void) {
    #[cfg(target_os = "android")]
    unsafe { ANativeWindow_release(window) }
    #[cfg(not(target_os = "android"))]
    { let _ = window; }
}

const BLIT_SHADER: &str = r#"
struct Uniforms { fit: vec4<f32>, flags: vec4<f32>, row0: vec4<f32>, row1: vec4<f32> }
@group(0) @binding(0) var src: texture_2d<f32>;
@group(0) @binding(1) var<uniform> u: Uniforms;
@group(0) @binding(2) var lut_sampler: sampler;
@group(0) @binding(3) var lut: texture_3d<f32>;
struct VOut { @builtin(position) pos: vec4<f32>, @location(0) uv: vec2<f32> }
@vertex fn vs(@builtin(vertex_index) i: u32) -> VOut {
    var v = vec2<f32>(-1.0, -1.0);
    if (i == 1u) { v = vec2<f32>(3.0, -1.0); }
    if (i == 2u) { v = vec2<f32>(-1.0, 3.0); }
    var o: VOut;
    o.pos = vec4<f32>(v, 0.0, 1.0);
    o.uv = vec2<f32>(v.x * 0.5 + 0.5, 0.5 - v.y * 0.5);
    return o;
}
fn lin(c: f32) -> f32 {
    return select(c / 12.92, pow((c + 0.055) / 1.055, 2.4), c > 0.04045);
}
fn blit_enc(c: f32) -> f32 {
    return select(c * 12.92, pow(max(c, 0.0), 1.0 / 2.4) * 1.055 - 0.055, c > 0.0031308);
}
@fragment fn fs(in: VOut) -> @location(0) vec4<f32> {
    let uv = (in.uv - u.fit.xy) / u.fit.zw;
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) { return vec4<f32>(0.0, 0.0, 0.0, 1.0); }
    // Framed picture -> graded source (crop / straighten / turn; identity when unframed).
    let st = vec2<f32>(dot(u.row0.xyz, vec3<f32>(uv, 1.0)), dot(u.row1.xyz, vec3<f32>(uv, 1.0)));
    if (st.x < 0.0 || st.x > 1.0 || st.y < 0.0 || st.y > 1.0) { return vec4<f32>(0.0, 0.0, 0.0, 1.0); }
    let dims = textureDimensions(src);
    let c = textureLoad(src, min(vec2<i32>(st * vec2<f32>(dims)), vec2<i32>(dims) - 1), 0);
    var col = c.rgb;
    if (u.flags.z > 0.5) {
        // Output transform (AgX or ACES 2.0) via the preview LUT baked with
        // the exact math: input is sRGB-encoded linear graded color in
        // working primaries (pad 3 passthrough); recover linear sRGB, sample
        // the cube-law-domain [0,16] LUT (already encoded output).
        let enc = CRS_WORKING_TO_SRGB * c.rgb;
        let linear_srgb = vec3<f32>(lin(enc.r), lin(enc.g), lin(enc.b));
        let uv3 = pow(clamp(linear_srgb / 16.0, vec3<f32>(0.0), vec3<f32>(1.0)), vec3<f32>(1.0 / 3.0));
        col = textureSample(lut, lut_sampler, uv3).rgb;
    } else if (u.flags.y > 0.5) { col = vec3<f32>(lin(col.r), lin(col.g), lin(col.b)); }
    if (u.flags.x > 0.5) { col = vec3<f32>(col.b, col.g, col.r); }
    return vec4<f32>(col, c.a);
}
"#;

fn blit_shader_source() -> String {
    let m = crate::color_space::working_to_srgb();
    format!("{}\nconst CRS_WORKING_TO_SRGB: mat3x3<f32> = mat3x3<f32>(vec3<f32>({:.9},{:.9},{:.9}), vec3<f32>({:.9},{:.9},{:.9}), vec3<f32>({:.9},{:.9},{:.9}));\n{}",
        include_str!("generated/output_transforms.wgsl"),
        m.x_axis.x, m.x_axis.y, m.x_axis.z, m.y_axis.x, m.y_axis.y, m.y_axis.z, m.z_axis.x, m.z_axis.y, m.z_axis.z,
        BLIT_SHADER)
}

fn make_blit(context: &GpuContext, format: wgpu::TextureFormat) -> (wgpu::RenderPipeline, wgpu::BindGroupLayout, wgpu::Buffer) {
    let device = &context.device;
    let module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
        label: Some("Surface blit"), source: wgpu::ShaderSource::Wgsl(blit_shader_source().into()) });
    let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
        label: Some("Surface blit layout"),
        entries: &[
            wgpu::BindGroupLayoutEntry { binding: 0, visibility: wgpu::ShaderStages::FRAGMENT,
                ty: wgpu::BindingType::Texture { sample_type: wgpu::TextureSampleType::Float { filterable: false }, view_dimension: wgpu::TextureViewDimension::D2, multisampled: false }, count: None },
            wgpu::BindGroupLayoutEntry { binding: 1, visibility: wgpu::ShaderStages::FRAGMENT,
                ty: wgpu::BindingType::Buffer { ty: wgpu::BufferBindingType::Uniform, has_dynamic_offset: false, min_binding_size: None }, count: None },
            wgpu::BindGroupLayoutEntry { binding: 2, visibility: wgpu::ShaderStages::FRAGMENT,
                ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering), count: None },
            wgpu::BindGroupLayoutEntry { binding: 3, visibility: wgpu::ShaderStages::FRAGMENT,
                ty: wgpu::BindingType::Texture { sample_type: wgpu::TextureSampleType::Float { filterable: true }, view_dimension: wgpu::TextureViewDimension::D3, multisampled: false }, count: None },
        ]});
    let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
        label: Some("Surface blit pipeline layout"), bind_group_layouts: &[Some(&layout)], immediate_size: 0 });
    let pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
        label: Some("Surface blit"), layout: Some(&pipeline_layout),
        vertex: wgpu::VertexState { module: &module, entry_point: Some("vs"), compilation_options: Default::default(), buffers: &[] },
        primitive: wgpu::PrimitiveState { topology: wgpu::PrimitiveTopology::TriangleList, ..Default::default() },
        depth_stencil: None, multisample: wgpu::MultisampleState::default(),
        fragment: Some(wgpu::FragmentState { module: &module, entry_point: Some("fs"), compilation_options: Default::default(),
            targets: &[Some(wgpu::ColorTargetState { format, blend: None, write_mask: wgpu::ColorWrites::ALL })] }),
        multiview_mask: None, cache: pipeline_cache() });
    let uniforms = device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("Surface blit uniforms"), size: 64, usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST, mapped_at_creation: false });
    (pipeline, layout, uniforms)
}

/// Bakes an exact output transform (`crs_aces2` / `crs_filament_agx`) into a
/// 33^3 preview LUT (cube-law domain over linear sRGB [0,16]) with one small
/// dispatch. Surface playback samples this instead of evaluating the full
/// transform per pixel; paused/export paths keep the exact in-shader math.
fn generate_transform_lut(context: &GpuContext, function: &str) -> wgpu::Texture {
    let device = &context.device;
    let texture = device.create_texture(&wgpu::TextureDescriptor {
        label: Some("ACES preview LUT"),
        size: wgpu::Extent3d { width: 33, height: 33, depth_or_array_layers: 33 },
        mip_level_count: 1, sample_count: 1, dimension: wgpu::TextureDimension::D3,
        format: wgpu::TextureFormat::Rgba16Float,
        usage: wgpu::TextureUsages::STORAGE_BINDING | wgpu::TextureUsages::TEXTURE_BINDING, view_formats: &[] });
    let source = format!("{}\n@group(0) @binding(0) var out_lut: texture_storage_3d<rgba16float, write>;\n@compute @workgroup_size(4, 4, 4)\nfn gen(@builtin(global_invocation_id) id: vec3<u32>) {{\n    if (id.x > 32u || id.y > 32u || id.z > 32u) {{ return; }}\n    let u = vec3<f32>(id) / 32.0;\n    let linear_srgb = u * u * u * 16.0;\n    let c = {}(linear_srgb);\n    textureStore(out_lut, vec3<i32>(id), vec4<f32>(c, 1.0));\n}}\n",
        include_str!("generated/output_transforms.wgsl"), function);
    let module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
        label: Some("ACES LUT generation"), source: wgpu::ShaderSource::Wgsl(source.into()) });
    let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
        label: Some("ACES LUT layout"),
        entries: &[wgpu::BindGroupLayoutEntry { binding: 0, visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::StorageTexture { access: wgpu::StorageTextureAccess::WriteOnly, format: wgpu::TextureFormat::Rgba16Float, view_dimension: wgpu::TextureViewDimension::D3 }, count: None }] });
    let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
        label: Some("ACES LUT pipeline layout"), bind_group_layouts: &[Some(&layout)], immediate_size: 0 });
    let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
        label: Some("ACES LUT generation"), layout: Some(&pipeline_layout), module: &module,
        entry_point: Some("gen"), compilation_options: Default::default(), cache: pipeline_cache() });
    let view = texture.create_view(&Default::default());
    let group = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("ACES LUT bindings"), layout: &layout,
        entries: &[wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(&view) }] });
    let mut encoder = device.create_command_encoder(&Default::default());
    { let mut pass = encoder.begin_compute_pass(&Default::default()); pass.set_pipeline(&pipeline); pass.set_bind_group(0, &group, &[]); pass.dispatch_workgroups(9, 9, 9); }
    context.queue.submit(Some(encoder.finish()));
    texture
}

impl RapidRenderer {
    pub fn new(width: u32, height: u32) -> Result<Self, String> {
        let context=shared_context()?;
        if width==0 || height==0 || width>context.limits.max_texture_dimension_2d || height>context.limits.max_texture_dimension_2d {
            return Err("Source dimensions exceed GPU limits".into());
        }
        let adapter_name=context.adapter_name.clone();
        let _error_scopes=error_scope_lock();
        let scope=context.device.push_error_scope(wgpu::ErrorFilter::Validation);
        if context.pipelines.get().is_none() { log::info!("building the grading pipelines"); }
        let processor=GpuProcessor::new(context.clone(),width,height)?;
        if let Some(error)=pollster::block_on(scope.pop()) {return Err(error.to_string());}
        Ok(Self { adapter_name,context,processor,input:None,next_id:1,noise_key:0,width,height,camera_source:None,demosaic:None,resources:Default::default(),delivery:std::sync::Mutex::new(None),surface:std::sync::Mutex::new(None) })
    }

    /// Accept scene-linear working-space RGBA16F, not uncalibrated camera RGB.
    /// Updating a source frame invalidates source-dependent guided/blur results.
    /// These upload/readback adapters are for bring-up; GPU texture entry avoids
    /// readback and is exposed separately by the generated processor.
    pub fn upload(&mut self,rgba16f:&[u16],is_raw:u32)->Result<(),String> {
        self.resources.reset_source();
        let expected=self.width as usize*self.height as usize*4;
        if rgba16f.len()!=expected {return Err("RGBA16F source length mismatch".into());}
        let texture=match self.input.take() {
            Some(previous) if previous.width==self.width&&previous.height==self.height=>previous.texture,
            Some(_)=>self.context.device.create_texture(&wgpu::TextureDescriptor {
                label:Some("RapidRAW source"),size:wgpu::Extent3d{width:self.width,height:self.height,depth_or_array_layers:1},
                mip_level_count:1,sample_count:1,dimension:wgpu::TextureDimension::D2,format:wgpu::TextureFormat::Rgba16Float,
                usage:wgpu::TextureUsages::TEXTURE_BINDING|wgpu::TextureUsages::COPY_DST|wgpu::TextureUsages::COPY_SRC|wgpu::TextureUsages::STORAGE_BINDING,view_formats:&[]}),
            None=>self.context.device.create_texture(&wgpu::TextureDescriptor {
                label:Some("RapidRAW linear source"),
                size:wgpu::Extent3d{width:self.width,height:self.height,depth_or_array_layers:1},
                mip_level_count:1,sample_count:1,dimension:wgpu::TextureDimension::D2,
                format:wgpu::TextureFormat::Rgba16Float,
                usage:wgpu::TextureUsages::TEXTURE_BINDING|wgpu::TextureUsages::COPY_DST|wgpu::TextureUsages::COPY_SRC|wgpu::TextureUsages::STORAGE_BINDING,view_formats:&[]
            })
        };
        self.context.queue.write_texture(texture.as_image_copy(),bytemuck::cast_slice(rgba16f),
            wgpu::TexelCopyBufferLayout{offset:0,bytes_per_row:Some(self.width*8),rows_per_image:Some(self.height)},
            wgpu::Extent3d{width:self.width,height:self.height,depth_or_array_layers:1});
        let view=texture.create_view(&Default::default());
        self.input=Some(GpuImageEntry{id:self.next_id,texture,texture_view:view,
            is_raw,guided:GuidedCache::default(),width:self.width,height:self.height,
            scale:1.0/self.resources.source_scale,footage:true,noise_key:self.noise_key});
        self.next_id=self.next_id.checked_add(1).ok_or("Source identity overflow")?;
        Ok(())
    }

    /// Develops a RAW photo at this renderer's size, piece by piece into the source texture.
    pub fn upload_photo(&mut self,photo:&crate::photo::Photo)->Result<(),String> {
        self.resources.reset_source();
        let size=wgpu::Extent3d{width:self.width,height:self.height,depth_or_array_layers:1};
        let texture=self.input.take().map(|previous|previous.texture).unwrap_or_else(||self.context.device.create_texture(&wgpu::TextureDescriptor {
            label:Some("RapidRAW photo"),size,mip_level_count:1,sample_count:1,dimension:wgpu::TextureDimension::D2,format:wgpu::TextureFormat::Rgba16Float,
            usage:wgpu::TextureUsages::TEXTURE_BINDING|wgpu::TextureUsages::COPY_DST|wgpu::TextureUsages::COPY_SRC|wgpu::TextureUsages::STORAGE_BINDING,view_formats:&[]}));
        // Written pieces wait in staging memory until the queue runs: run it every 8 MB.
        const STAGED:usize=8<<20;
        let (context,mut staged)=(&self.context,0usize);
        let flush=||context.device.poll(wgpu::PollType::Wait{submission_index:Some(context.queue.submit([])),timeout:Some(std::time::Duration::from_secs(60))}).map(|_|()).map_err(|e|e.to_string());
        photo.develop(self.width as usize,self.height as usize,|x,y,w,h,words| {
            context.queue.write_texture(wgpu::TexelCopyTextureInfo{texture:&texture,mip_level:0,
                origin:wgpu::Origin3d{x:x as u32,y:y as u32,z:0},aspect:wgpu::TextureAspect::All},bytemuck::cast_slice(words),
                wgpu::TexelCopyBufferLayout{offset:0,bytes_per_row:Some(w as u32*8),rows_per_image:Some(h as u32)},
                wgpu::Extent3d{width:w as u32,height:h as u32,depth_or_array_layers:1});
            staged+=words.len()*2;
            if staged>=STAGED {staged=0;flush()?;}
            Ok(())
        })?;
        flush()?;
        let view=texture.create_view(&Default::default());
        // Not footage: tone statistics and noise are measured on this picture.
        self.input=Some(GpuImageEntry{id:self.next_id,texture,texture_view:view,
            is_raw:1,guided:GuidedCache::default(),width:self.width,height:self.height,
            scale:1.0/self.resources.source_scale,footage:false,noise_key:self.next_id});
        self.next_id=self.next_id.checked_add(1).ok_or("Source identity overflow")?;
        Ok(())
    }

    /// Camera-linear -> RapidRAW's calibrated scene-linear working space.
    /// Matrix/WB derivation uses the unchanged upstream dual-illuminant routines.
    pub fn upload_camera(&mut self, words:&[u16],matrix_a:&[f32],matrix_d65:&[f32],neutral:&[f32]) -> Result<crate::white_balance::WhiteBalance,String> {
        self.calibrate_camera(Some(words),matrix_a,matrix_d65,neutral)
    }
    pub fn upload_bayer(&mut self, words:&[u16],channels:[i32;4],levels:[f32;4],white:f32,matrix_a:&[f32],matrix_d65:&[f32],neutral:&[f32]) -> Result<crate::white_balance::WhiteBalance,String> {
        let _error_scopes=error_scope_lock();
        let scope=self.context.device.push_error_scope(wgpu::ErrorFilter::Validation);
        if self.demosaic.is_none() { self.demosaic=Some(crate::dualgreen::DualGreenPipeline::new(&self.context,self.width,self.height)?); }
        if self.camera_source.is_none() {
            self.camera_source=Some(self.context.device.create_texture(&wgpu::TextureDescriptor {
                label:Some("Camera-linear source"),size:wgpu::Extent3d {width:self.width,height:self.height,depth_or_array_layers:1},
                mip_level_count:1,sample_count:1,dimension:wgpu::TextureDimension::D2,format:wgpu::TextureFormat::Rgba16Float,
                usage:wgpu::TextureUsages::TEXTURE_BINDING|wgpu::TextureUsages::STORAGE_BINDING|wgpu::TextureUsages::COPY_DST|wgpu::TextureUsages::COPY_SRC,view_formats:&[] }));
        }
        self.demosaic.as_ref().unwrap().run(&self.context,words,channels,levels,white,self.camera_source.as_ref().unwrap())?;
        let result=self.calibrate_camera(None,matrix_a,matrix_d65,neutral);
        if let Some(error)=pollster::block_on(scope.pop()) { return Err(error.to_string()); }
        result
    }
    fn calibrate_camera(&mut self, words:Option<&[u16]>,matrix_a:&[f32],matrix_d65:&[f32],neutral:&[f32]) -> Result<crate::white_balance::WhiteBalance,String> {
        use crate::white_balance::{WhiteBalance,camera_to_working};
        use wgpu::util::DeviceExt;
        if matrix_a.len()!=9||matrix_d65.len()!=9||neutral.len()!=3||
            matrix_a.iter().chain(matrix_d65).chain(neutral).any(|v|!v.is_finite())||neutral.iter().any(|v|*v<=0.0) {
            return Err("Invalid camera calibration".into());
        }
        let (wb,matrix)=WhiteBalance::from_dual_illuminant_camera_neutral(matrix_a,matrix_d65,neutral).ok_or("Cannot resolve camera white balance")?;
        let columns=camera_to_working(&matrix,neutral).ok_or("Cannot resolve camera-to-working-space matrix")?;
        if words.is_some_and(|v|v.len()!=self.width as usize*self.height as usize*4){return Err("Camera source length mismatch".into());}
        let device=&self.context.device;let queue=&self.context.queue;
        let make=|label:&'static str,usage|device.create_texture(&wgpu::TextureDescriptor{
            label:Some(label),size:wgpu::Extent3d{width:self.width,height:self.height,depth_or_array_layers:1},
            mip_level_count:1,sample_count:1,dimension:wgpu::TextureDimension::D2,format:wgpu::TextureFormat::Rgba16Float,usage,view_formats:&[]});
        let camera=self.camera_source.take().unwrap_or_else(||make("Camera source",wgpu::TextureUsages::TEXTURE_BINDING|wgpu::TextureUsages::COPY_DST));
        self.resources.reset_source();
        if self.input.as_ref().is_some_and(|i|i.width!=self.width||i.height!=self.height) {self.processor=GpuProcessor::new(self.context.clone(),self.width,self.height)?;}
        let linear=self.input.take().filter(|entry|entry.width==self.width&&entry.height==self.height).map(|entry|entry.texture).unwrap_or_else(||make("RapidRAW calibrated source",wgpu::TextureUsages::TEXTURE_BINDING|wgpu::TextureUsages::STORAGE_BINDING|wgpu::TextureUsages::COPY_DST|wgpu::TextureUsages::COPY_SRC));
        if let Some(words)=words { queue.write_texture(camera.as_image_copy(),bytemuck::cast_slice(words),wgpu::TexelCopyBufferLayout{
            offset:0,bytes_per_row:Some(self.width*8),rows_per_image:Some(self.height)},
            wgpu::Extent3d{width:self.width,height:self.height,depth_or_array_layers:1}); }
        let mut packed=Vec::new();for column in columns {packed.extend(column);packed.push(0.0f32);}
        let params=device.create_buffer_init(&wgpu::util::BufferInitDescriptor{label:Some("Camera calibration"),contents:bytemuck::cast_slice(&packed),usage:wgpu::BufferUsages::UNIFORM});
        let pipeline=self.context.camera_pipeline.get_or_init(||{
            let shader=device.create_shader_module(wgpu::ShaderModuleDescriptor{label:Some("Camera working-space adapter"),source:wgpu::ShaderSource::Wgsl(r#"
struct Camera { matrix: mat3x3<f32> }
@group(0) @binding(0) var camera: texture_2d<f32>;
@group(0) @binding(1) var linear: texture_storage_2d<rgba16float,write>;
@group(0) @binding(2) var<uniform> calibration: Camera;
@compute @workgroup_size(8,8)
fn main(@builtin(global_invocation_id) id:vec3<u32>) {
    let dims=textureDimensions(linear);
    if(id.x>=dims.x||id.y>=dims.y){return;}
    let value=textureLoad(camera,id.xy,0);
    textureStore(linear,id.xy,vec4<f32>(calibration.matrix*value.rgb,value.a));
}
"#.into())});
            device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor{label:Some("Camera working-space adapter"),layout:None,module:&shader,entry_point:Some("main"),compilation_options:Default::default(),cache:pipeline_cache()})
        });
        let camera_view=camera.create_view(&Default::default());let view=linear.create_view(&Default::default());
        let bindings=device.create_bind_group(&wgpu::BindGroupDescriptor{label:Some("Camera calibration bindings"),layout:&pipeline.get_bind_group_layout(0),entries:&[
            wgpu::BindGroupEntry{binding:0,resource:wgpu::BindingResource::TextureView(&camera_view)},
            wgpu::BindGroupEntry{binding:1,resource:wgpu::BindingResource::TextureView(&view)},
            wgpu::BindGroupEntry{binding:2,resource:params.as_entire_binding()}]});
        let mut encoder=device.create_command_encoder(&Default::default());
        {let mut pass=encoder.begin_compute_pass(&Default::default());pass.set_pipeline(pipeline);pass.set_bind_group(0,&bindings,&[]);pass.dispatch_workgroups(self.width.div_ceil(8),self.height.div_ceil(8),1);}
        queue.submit(Some(encoder.finish()));
        self.input=Some(GpuImageEntry{id:self.next_id,texture:linear,texture_view:view,
            is_raw:1,guided:GuidedCache::default(),width:self.width,height:self.height,
            scale:1.0/self.resources.source_scale,footage:true,noise_key:self.noise_key});
        self.camera_source=Some(camera);self.next_id=self.next_id.checked_add(1).ok_or("Source identity overflow")?;
        Ok(wb)
    }

    /// Colour and luminance masks read the current frame, so they run on every render.
    fn range_pass<'a>(&'a self)->Option<Box<dyn Fn(&GpuImageEntry,&wgpu::TextureView)->Result<(),String>+'a>> {
        self.resources.ranges.as_ref().map(|ranges|Box::new(move |input:&GpuImageEntry,mask:&wgpu::TextureView|
            ranges.encode(&self.context,&input.texture_view,mask)) as Box<dyn Fn(&GpuImageEntry,&wgpu::TextureView)->Result<(),String>+'a>)
    }
    /// Mean mask colour around a pixel, in the 0-255 units of `range_mask.wgsl`.
    /// Storing it keeps a colour mask on its subject while the picture moves.
    pub fn pick(&self,x:u32,y:u32)->Result<[f32;3],String> {
        const SIDE:u32=5;
        use crate::color_space::{fit_gamut,srgb_decode,srgb_encode,working_to_srgb};
        let input=self.input.as_ref().ok_or("No source frame")?;
        if x>=self.width||y>=self.height||self.width<SIDE||self.height<SIDE {return Err("Picked point is outside the picture".into());}
        let origin=wgpu::Origin3d {x:(x.max(SIDE/2)-SIDE/2).min(self.width-SIDE),y:(y.max(SIDE/2)-SIDE/2).min(self.height-SIDE),z:0};
        let words=crate::renderer::read_rgba16_at(&self.context.device,&self.context.queue,&input.texture,origin,SIDE,SIDE)?;
        let mut linear=[0f32;3];
        for pixel in words.chunks_exact(4) {for c in 0..3 {linear[c]+=half::f16::from_bits(pixel[c]).to_f32().max(0.0)/(SIDE*SIDE) as f32;}}
        let toned=linear.map(|v|{let e=srgb_encode(v.clamp(0.0,1.0)).powf(1.0/1.1);srgb_decode(e+(e*e*(3.0-2.0*e)-e)*0.75)});
        let srgb=fit_gamut((working_to_srgb()*glam::Vec3::from_array(toned)).to_array(),&[None;3]);
        Ok(srgb.map(|v|(srgb_encode(v.clamp(0.0,1.0))*255.0+0.5).floor()))
    }
    pub fn camera_words(&self)->Result<Vec<u16>,String> {
        let camera=self.camera_source.as_ref().ok_or("No camera frame")?;
        crate::renderer::read_rgba16(&self.context.device,&self.context.queue,camera,self.width,self.height)
    }
    pub fn render8(&self,parameters:AllAdjustments,masks:&[image::GrayImage],lut:Option<Arc<Lut>>)->Result<Vec<u8>,String> {
        if parameters.mask_count as usize!=masks.len() {return Err("Mask bitmaps must match packed parameters".into());}
        if parameters.global.has_lut!=0 && lut.is_none() {return Err("Selected LUT resource is missing".into());}
        if masks.iter().any(|m|m.width()!=self.output_size().0||m.height()!=self.output_size().1){return Err("Mask dimensions differ from source".into());}
        if let Some(lut)=&lut {
            let expected=(lut.size as usize).checked_pow(3).and_then(|v|v.checked_mul(3)).ok_or("LUT size overflow")?;
            if lut.size<2||lut.data.len()!=expected||lut.data.iter().any(|v|!v.is_finite()){return Err("Invalid LUT resource".into());}
        }
        let input=self.input.as_ref().ok_or("No source frame uploaded")?;
        let _error_scopes=error_scope_lock();
        let scope=self.context.device.push_error_scope(wgpu::ErrorFilter::Validation);
        let result=self.processor.render_frame_gpu(input,RenderRequest{adjustments:parameters,mask_bitmaps:masks,
            mask_cache_key:Some(self.resources.mask_revision),lut,roi:None,hsl_probe:false},self.range_pass().as_deref()).and_then(|frame|
                crate::renderer::read_rgba8(&self.context.device,&self.context.queue,&frame.working_texture,self.width,self.height));
        if let Some(error)=pollster::block_on(scope.pop()) {return Err(error.to_string());}
        result
    }
    pub fn render_configured8(&self,parameters:AllAdjustments)->Result<Vec<u8>,String> { self.render8(parameters,&self.resources.masks,self.resources.lut.clone()) }

    /// Attach an Android ANativeWindow (ownership of one reference transfers
    /// here on success). Replaces any previous surface.
    pub fn attach_surface(&self, window: *mut std::ffi::c_void) -> Result<(), String> {
        if window.is_null() { return Err("Invalid surface window".into()); }
        let _error_scopes = error_scope_lock();
        // Drop any existing surface FIRST: creating a second VkSurface for a
        // window still in use aborts inside wgpu-hal (rotation recreates the
        // SurfaceView surface while the old one may not be detached yet).
        let mut guard = self.surface.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(old) = guard.take() { drop(old.surface); release_window(old.window); }
        let surface = unsafe { self.context.instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
            raw_display_handle: Some(wgpu::rwh::RawDisplayHandle::Android(wgpu::rwh::AndroidDisplayHandle::new())),
            raw_window_handle: wgpu::rwh::RawWindowHandle::AndroidNdk(
                wgpu::rwh::AndroidNdkWindowHandle::new(std::ptr::NonNull::new(window).ok_or("Invalid surface window")?)),
        }) }.map_err(|e| e.to_string())?;
        let caps = surface.get_capabilities(&self.context.adapter);
        let format = [wgpu::TextureFormat::Bgra8Unorm, wgpu::TextureFormat::Rgba8Unorm,
                wgpu::TextureFormat::Bgra8UnormSrgb, wgpu::TextureFormat::Rgba8UnormSrgb]
            .into_iter().find(|f| caps.formats.contains(f))
            .or_else(|| caps.formats.first().copied()).ok_or("Surface has no formats")?;
        let swap_rb = matches!(format, wgpu::TextureFormat::Bgra8Unorm | wgpu::TextureFormat::Bgra8UnormSrgb);
        let linearize = matches!(format, wgpu::TextureFormat::Bgra8UnormSrgb | wgpu::TextureFormat::Rgba8UnormSrgb);
        let present_mode = if caps.present_modes.contains(&wgpu::PresentMode::Mailbox) {
            wgpu::PresentMode::Mailbox
        } else { *caps.present_modes.first().ok_or("Surface has no present modes")? };
        let config = wgpu::SurfaceConfiguration { usage: wgpu::TextureUsages::RENDER_ATTACHMENT, format,
            width: 1, height: 1, desired_maximum_frame_latency: 2, present_mode,
            alpha_mode: wgpu::CompositeAlphaMode::Auto, view_formats: vec![] };
        log::info!("preview surface attached: {format:?}, {present_mode:?}");
        *guard = Some(SurfaceState { surface, config, desired: (0, 0), pipeline: None, bind_layout: None, uniforms: None, lut: None, lut_sampler: None, lut_mode: 0, swap_rb, linearize, window });
        Ok(())
    }
    pub fn detach_surface(&self) {
        let old = self.surface.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).take();
        if let Some(old) = old { drop(old.surface); release_window(old.window); }
    }
    pub fn set_surface_size(&self, width: u32, height: u32) {
        if width == 0 || height == 0 { return; }
        if let Some(state) = self.surface.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).as_mut() {
            state.desired = (width, height);
        }
    }
    /// Grade and present directly to the attached surface (no readback).
    /// Ok(false) means no usable surface right now; callers fall back to Bitmaps.
    /// `framing`: the 2x3 framed->source map and the framed width / height (as for P010).
    pub fn render_surface(&self, parameters: AllAdjustments, framing: &[f32; 7], mode: u32) -> Result<bool, String> {
        if framing.iter().any(|v| !v.is_finite()) || framing[6] <= 0.0 { return Err("Invalid framing".into()); }
        let _error_scopes = error_scope_lock();
        let scope = self.context.device.push_error_scope(wgpu::ErrorFilter::Validation);
        let result = self.render_surface_inner(parameters, framing, mode);
        if let Some(error) = pollster::block_on(scope.pop()) { return Err(error.to_string()); }
        result
    }
    fn render_surface_inner(&self, parameters: AllAdjustments, framing: &[f32; 7], mode: u32) -> Result<bool, String> {
        let mut guard = self.surface.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let Some(state) = guard.as_mut() else { return Ok(false) };
        if state.desired.0 == 0 || state.desired.1 == 0 { return Ok(false); }
        if state.desired != (state.config.width, state.config.height) {
            state.config.width = state.desired.0; state.config.height = state.desired.1;
            state.surface.configure(&self.context.device, &state.config);
        }
        // AgX (pad 1) and ACES 2.0 (pad 2) are deferred to the blit: the main
        // kernel outputs linear via pad 3 passthrough, avoiding both
        // transforms' register pressure. Paused/Bitmap/export paths keep the
        // exact in-shader transform (pad 0/1/2 unchanged there).
        let mut parameters = parameters;
        let blit_mode = match mode {
            1 | 2 => { parameters.set_crs_output(3)?; mode as f32 }
            _ => 0.0f32,
        };
        if state.pipeline.is_none() {
            let (pipeline, bind_layout, uniforms) = make_blit(&self.context, state.config.format);
            state.pipeline = Some(pipeline); state.bind_layout = Some(bind_layout); state.uniforms = Some(uniforms);
            state.lut_sampler = Some(self.context.device.create_sampler(&wgpu::SamplerDescriptor {
                label: Some("transform LUT sampler"), mag_filter: wgpu::FilterMode::Linear, min_filter: wgpu::FilterMode::Linear,
                address_mode_u: wgpu::AddressMode::ClampToEdge, address_mode_v: wgpu::AddressMode::ClampToEdge,
                address_mode_w: wgpu::AddressMode::ClampToEdge, ..Default::default() }));
        }
        // (Re)bake the preview LUT when the output mode changes. Mode 0
        // (RapidRAW) never samples it, but the bind group still needs a texture.
        let want_mode = if mode == 1 { 1 } else { 2 };
        if state.lut.is_none() || (mode == 1 || mode == 2) && state.lut_mode != want_mode {
            let function = if want_mode == 1 { "crs_filament_agx" } else { "crs_aces2" };
            log::info!("baking the preview table of {function}");
            state.lut = Some(generate_transform_lut(&self.context, function));
            state.lut_mode = want_mode;
        }
        let input = self.input.as_ref().ok_or("No source frame")?;
        let frame = self.processor.render_frame_gpu(input, RenderRequest { adjustments: parameters,
            mask_bitmaps: &self.resources.masks, mask_cache_key: Some(self.resources.mask_revision),
            lut: self.resources.lut.clone(), roi: None, hsl_probe: false }, self.range_pass().as_deref())?;
        // Acquire with brief retries: a Timeout here just means the previous
        // present has not reached vsync yet — waiting a few ms for the next
        // slot is far cheaper than the caller's Bitmap fallback render.
        let mut acquired = None;
        for _ in 0..10 {
            match state.surface.get_current_texture() {
                wgpu::CurrentSurfaceTexture::Success(texture) | wgpu::CurrentSurfaceTexture::Suboptimal(texture) => { acquired = Some(texture); break }
                wgpu::CurrentSurfaceTexture::Outdated | wgpu::CurrentSurfaceTexture::Lost => {
                    state.surface.configure(&self.context.device, &state.config);
                }
                wgpu::CurrentSurfaceTexture::Timeout => std::thread::sleep(std::time::Duration::from_millis(2)),
                _ => return Ok(false),
            }
        }
        let Some(acquired) = acquired else { return Ok(false) };
        let src_aspect = framing[6];
        let dst_aspect = state.config.width as f32 / state.config.height as f32;
        let (fit_w, fit_h) = if src_aspect > dst_aspect { (1.0f32, dst_aspect / src_aspect) } else { (src_aspect / dst_aspect, 1.0f32) };
        let uniforms: [f32; 16] = [(1.0 - fit_w) / 2.0, (1.0 - fit_h) / 2.0, fit_w, fit_h,
            if state.swap_rb { 1.0 } else { 0.0 }, if state.linearize { 1.0 } else { 0.0 }, blit_mode, 0.0,
            framing[0], framing[1], framing[2], 0.0, framing[3], framing[4], framing[5], 0.0];
        let blit_uniforms = state.uniforms.as_ref().expect("blit uniforms");
        self.context.queue.write_buffer(blit_uniforms, 0, bytemuck::cast_slice(&uniforms));
        let view = acquired.texture.create_view(&Default::default());
        let src_view = frame.working_texture.create_view(&Default::default());
        let lut_view = state.lut.as_ref().expect("ACES LUT").create_view(&Default::default());
        let group = self.context.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Surface blit bindings"), layout: state.bind_layout.as_ref().expect("blit layout"),
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(&src_view) },
                wgpu::BindGroupEntry { binding: 1, resource: blit_uniforms.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: wgpu::BindingResource::Sampler(state.lut_sampler.as_ref().expect("LUT sampler")) },
                wgpu::BindGroupEntry { binding: 3, resource: wgpu::BindingResource::TextureView(&lut_view) },
            ]});
        let mut encoder = self.context.device.create_command_encoder(&Default::default());
        {
            let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("Surface blit"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view, resolve_target: None, depth_slice: None,
                    ops: wgpu::Operations { load: wgpu::LoadOp::Clear(wgpu::Color::BLACK), store: wgpu::StoreOp::Store },
                })],
                depth_stencil_attachment: None, timestamp_writes: None, occlusion_query_set: None, multiview_mask: None,
            });
            pass.set_pipeline(state.pipeline.as_ref().expect("blit pipeline"));
            pass.set_bind_group(0, &group, &[]);
            pass.draw(0..3, 0..1);
        }
        self.context.queue.submit(Some(encoder.finish()));
        acquired.present();
        Ok(true)
    }
    pub fn render16_gpu_words(&self,parameters:AllAdjustments)->Result<Vec<u16>,String> {
        // No outer scope of its own, but the generated encoder pushes scopes
        // internally; keep those off other threads' scope stacks.
        let _error_scopes=error_scope_lock();
        let input=self.input.as_ref().ok_or("No source frame")?;
        let frame=self.processor.render_frame16_gpu(input,RenderRequest {adjustments:parameters,mask_bitmaps:&self.resources.masks,
            mask_cache_key:Some(self.resources.mask_revision),lut:self.resources.lut.clone(),roi:None,hsl_probe:false},self.range_pass().as_deref())?;
        crate::renderer::read_rgba16(&self.context.device,&self.context.queue,&frame.working_texture,self.width,self.height)
    }
    pub fn render_p010(&self,parameters:AllAdjustments,width:u32,height:u32,framing:&[f32;8])->Result<Vec<u8>,String> {
        let _error_scopes=error_scope_lock();
        let scope=self.context.device.push_error_scope(wgpu::ErrorFilter::Validation);
        let input=self.input.as_ref().ok_or("No source frame")?;
        let frame=self.processor.render_frame16_gpu(input,RenderRequest {adjustments:parameters,mask_bitmaps:&self.resources.masks,
            mask_cache_key:Some(self.resources.mask_revision),lut:self.resources.lut.clone(),roi:None,hsl_probe:false},self.range_pass().as_deref())?;
        let mut delivery=self.delivery.lock().map_err(|e|e.to_string())?;
        if delivery.as_ref().is_none_or(|d|d.width!=width||d.height!=height) { *delivery=Some(crate::delivery::P010Delivery::new(&self.context,self.width,self.height,width,height)?); }
        let view=frame.working_texture.create_view(&Default::default());
        let result=delivery.as_ref().unwrap().run(&self.context,&view,framing);
        if let Some(error)=pollster::block_on(scope.pop()) {return Err(error.to_string());}
        result
    }
    pub fn render16(&self, parameters: AllAdjustments) -> Result<Vec<u16>, String> {
        if parameters.mask_count as usize!=self.resources.masks.len() || (parameters.global.has_lut!=0 && self.resources.lut.is_none()) {
            return Err("Export resource bindings are missing".into());
        }
        let input = self.input.as_ref().ok_or("No source frame uploaded")?;
        let _error_scopes=error_scope_lock();
        let scope = self.context.device.push_error_scope(wgpu::ErrorFilter::Validation);
        let result = self.processor.render_frame16(input, RenderRequest { adjustments: parameters,
            mask_bitmaps: &self.resources.masks, mask_cache_key: Some(self.resources.mask_revision), lut: self.resources.lut.clone(), roi: None, hsl_probe: false },
            self.range_pass().as_deref());
        if let Some(error) = pollster::block_on(scope.pop()) { return Err(error.to_string()); }
        result
    }

}

thread_local! {static LAST_ERROR:std::cell::RefCell<String>=const {std::cell::RefCell::new(String::new())};}
pub(crate) fn fail(error:String)->i32 {
    log::warn!("{error}");
    LAST_ERROR.with(|slot|*slot.borrow_mut()=error);-1}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_last_error(output:*mut u8,capacity:usize)->usize {
    LAST_ERROR.with(|slot|{let error=slot.borrow();let length=error.len().min(capacity);
        if !output.is_null(){unsafe{std::ptr::copy_nonoverlapping(error.as_ptr(),output,length);}}
        length})
}
/// Sets the pipeline cache folder; only the first call counts, and only before the first renderer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_set_pipeline_cache_dir(path:*const u8,length:usize) {
    if path.is_null() { return; }
    let bytes=unsafe{std::slice::from_raw_parts(path,length)};
    if let Ok(dir)=std::str::from_utf8(bytes) { let _=PIPELINE_CACHE_DIR.set(std::path::PathBuf::from(dir)); }
}
/// Bytes written, 0 when there is nothing to save, -1 on a write error.
#[unsafe(no_mangle)]
pub extern "C" fn crs_rapidraw_save_pipeline_cache()->i64 {
    match save_pipeline_cache() { Ok(n)=>n as i64, Err(error)=>{fail(error);-1} }
}
#[unsafe(no_mangle)]
pub extern "C" fn crs_rapidraw_renderer_new(width:u32,height:u32)->*mut RapidRenderer {
    match RapidRenderer::new(width,height) {Ok(value)=>Box::into_raw(Box::new(value)),Err(error)=>{fail(error);std::ptr::null_mut()}}
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_renderer_free(renderer:*mut RapidRenderer) {
    if !renderer.is_null(){drop(unsafe{Box::from_raw(renderer)});}
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_upload(renderer:*mut RapidRenderer,words:*const u16,length:usize,is_raw:u32)->i32 { guarded(-1, || {
    if renderer.is_null()||words.is_null()||(words as usize)%2!=0{return fail("Invalid source buffer".into());}
    match unsafe{&mut *renderer}.upload(unsafe{std::slice::from_raw_parts(words,length)},is_raw) {Ok(())=>0,Err(error)=>fail(error)}
}) }
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_upload_camera(renderer:*mut RapidRenderer,words:*const u16,length:usize,a:*const f32,d65:*const f32,neutral:*const f32,white_balance:*mut f64)->i32 { guarded(-1, || {
    if renderer.is_null()||words.is_null()||a.is_null()||d65.is_null()||neutral.is_null()||white_balance.is_null() {return fail("Invalid calibration buffer".into());}
    let result=unsafe{&mut *renderer}.upload_camera(unsafe{std::slice::from_raw_parts(words,length)},
        unsafe{std::slice::from_raw_parts(a,9)},unsafe{std::slice::from_raw_parts(d65,9)},unsafe{std::slice::from_raw_parts(neutral,3)});
    match result {Ok(wb)=>{unsafe{*white_balance=wb.temperature;*white_balance.add(1)=wb.tint;}0},Err(error)=>fail(error)}
}) }
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_render8(renderer:*const RapidRenderer,parameters:*const u8,length:usize,output:*mut u8,capacity:usize)->i32 { guarded(-1, || {
    if renderer.is_null()||parameters.is_null()||output.is_null()||length!=std::mem::size_of::<AllAdjustments>() {
        return fail("Invalid render buffers".into());
    }
    let renderer=unsafe{&*renderer};
    if capacity<renderer.output_size().0 as usize*renderer.output_size().1 as usize*4{return fail("Output buffer too small".into());}
    let packed=bytemuck::pod_read_unaligned(unsafe{std::slice::from_raw_parts(parameters,length)});
    match renderer.render8(packed,&renderer.resources.masks,renderer.resources.lut.clone()) {
        Ok(bytes)=>{unsafe{std::ptr::copy_nonoverlapping(bytes.as_ptr(),output,bytes.len());}0},
        Err(error)=>fail(error)
    }
}) }

/// RGBA16F output from the upstream high-precision pipeline, never RGBA8.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_render16(renderer: *const RapidRenderer, parameters: *const u8,
    length: usize, output: *mut u16, capacity: usize) -> i32 { guarded(-1, || {
    if renderer.is_null() || parameters.is_null() || output.is_null() || (output as usize)%2 != 0
        || length != std::mem::size_of::<AllAdjustments>() { return fail("Invalid export buffers".into()); }
    let renderer = unsafe { &*renderer };
    if capacity < renderer.output_size().0 as usize * renderer.output_size().1 as usize * 4 { return fail("Export buffer too small".into()); }
    let packed = bytemuck::pod_read_unaligned(unsafe { std::slice::from_raw_parts(parameters,length) });
    match renderer.render16(packed) {
        Ok(words) => { unsafe { std::ptr::copy_nonoverlapping(words.as_ptr(),output,words.len()); } 0 },
        Err(error) => fail(error)
    }
}) }

/// A graded frame handed to the caller without another copy: RGBA16F, display encoded.
pub struct Graded { words:Vec<u16> }
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_graded_new(renderer:*const RapidRenderer,parameters:*const u8,length:usize,size:*mut u32)->*mut Graded { guarded(std::ptr::null_mut(), || {
    if renderer.is_null()||parameters.is_null()||size.is_null()||length!=std::mem::size_of::<AllAdjustments>() {fail("Invalid export buffers".into());return std::ptr::null_mut();}
    let renderer=unsafe{&*renderer};
    let packed=bytemuck::pod_read_unaligned(unsafe{std::slice::from_raw_parts(parameters,length)});
    match renderer.render16(packed) {
        Ok(words)=>{let(w,h)=renderer.output_size();unsafe{*size=w;*size.add(1)=h;}Box::into_raw(Box::new(Graded{words}))}
        Err(error)=>{fail(error);std::ptr::null_mut()}
    }
}) }
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_graded_words(graded:*const Graded)->*const u16 { unsafe{&*graded}.words.as_ptr() }
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_graded_free(graded:*mut Graded) { if !graded.is_null(){drop(unsafe{Box::from_raw(graded)});} }

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_upload_bayer(renderer:*mut RapidRenderer,words:*const u16,length:usize,channels:*const i32,levels:*const f32,white:f32,a:*const f32,d65:*const f32,neutral:*const f32,white_balance:*mut f64)->i32 { guarded(-1, || {
    if renderer.is_null()||words.is_null()||channels.is_null()||levels.is_null()||a.is_null()||d65.is_null()||neutral.is_null()||white_balance.is_null() {return fail("Invalid Bayer input buffer".into());}
    let result=unsafe{&mut *renderer}.upload_bayer(unsafe{std::slice::from_raw_parts(words,length)},unsafe{std::ptr::read_unaligned(channels.cast::<[i32;4]>())},unsafe{std::ptr::read_unaligned(levels.cast::<[f32;4]>())},white,
        unsafe{std::slice::from_raw_parts(a,9)},unsafe{std::slice::from_raw_parts(d65,9)},unsafe{std::slice::from_raw_parts(neutral,3)});
    match result {Ok(wb)=>{unsafe{*white_balance=wb.temperature;*white_balance.add(1)=wb.tint;}0},Err(error)=>fail(error)}
}) }

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_pick(renderer:*const RapidRenderer,x:u32,y:u32,rgb:*mut f32)->i32 { guarded(-1, || {
    if renderer.is_null()||rgb.is_null() {return fail("Invalid pick buffers".into());}
    match unsafe{&*renderer}.pick(x,y) {Ok(value)=>{unsafe{std::ptr::copy_nonoverlapping(value.as_ptr(),rgb,3);}0},Err(error)=>fail(error)}
}) }

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_configure(renderer:*mut RapidRenderer,json:*const u8,length:usize,scale:f32,is_raw:u32,dimensions:*mut u32)->i32 { guarded(-1, || {
    if renderer.is_null()||json.is_null()||dimensions.is_null(){return fail("Invalid resource configuration buffers".into());}
    let Ok(text)=std::str::from_utf8(unsafe{std::slice::from_raw_parts(json,length)}) else{return fail("Invalid resource UTF-8".into());};
    let renderer=unsafe{&mut *renderer};
    match renderer.configure(text,scale,is_raw!=0) {Ok(())=>{let(w,h)=renderer.output_size();unsafe{*dimensions=w;*dimensions.add(1)=h;}0},Err(error)=>fail(error)}
}) }

/// Takes ownership of one ANativeWindow reference on success (released on
/// detach); on failure the caller keeps ownership and must release it.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_attach_surface(renderer:*mut RapidRenderer,window:*mut std::ffi::c_void)->i32 {
    if renderer.is_null()||window.is_null() {return fail("Invalid surface window".into());}
    match unsafe{&*renderer}.attach_surface(window) {Ok(())=>1,Err(error)=>fail(error)}
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_detach_surface(renderer:*mut RapidRenderer) {
    if !renderer.is_null() { unsafe{&*renderer}.detach_surface(); }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_set_surface_size(renderer:*mut RapidRenderer,width:u32,height:u32) {
    if !renderer.is_null() { unsafe{&*renderer}.set_surface_size(width,height); }
}
/// 1 = presented, 0 = no usable surface now (fall back to Bitmap), -1 = error.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_render_surface(renderer:*const RapidRenderer,parameters:*const u8,length:usize,framing:*const f32,mode:u32)->i32 { guarded(-1, || {
    if renderer.is_null()||parameters.is_null()||framing.is_null()||length!=std::mem::size_of::<AllAdjustments>() {return fail("Invalid surface render buffers".into());}
    let parameters=bytemuck::pod_read_unaligned(unsafe{std::slice::from_raw_parts(parameters,length)});
    let framing:[f32;7]=unsafe{std::ptr::read_unaligned(framing as *const [f32;7])};
    match unsafe{&*renderer}.render_surface(parameters,&framing,mode) {Ok(true)=>1,Ok(false)=>0,Err(error)=>fail(error)}
}) }

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_rapidraw_render_p010(renderer:*const RapidRenderer,parameters:*const u8,length:usize,width:u32,height:u32,framing:*const f32,output:*mut u8,capacity:usize)->i32 { guarded(-1, || {
    if renderer.is_null()||parameters.is_null()||output.is_null()||framing.is_null()||length!=std::mem::size_of::<AllAdjustments>() {return fail("Invalid P010 render buffers".into());}
    let framing:[f32;8]=unsafe{std::ptr::read_unaligned(framing as *const [f32;8])};
    let Some(required)=(width as usize).checked_mul(height as usize).and_then(|n|n.checked_mul(3)) else {return fail("P010 output size overflow".into());};
    if capacity<required {return fail("P010 buffer too small".into());}
    let parameters=bytemuck::pod_read_unaligned(unsafe{std::slice::from_raw_parts(parameters,length)});
    match unsafe{&*renderer}.render_p010(parameters,width,height,&framing) {Ok(bytes)=>{unsafe{std::ptr::copy_nonoverlapping(bytes.as_ptr(),output,bytes.len());}0},Err(error)=>fail(error)}
}) }
