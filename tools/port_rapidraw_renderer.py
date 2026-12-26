#!/usr/bin/env python3
"""Extract the RapidRAW 1.7.3 Vulkan grading graph for the Android host."""
import argparse
import json
import re
from textwrap import indent

from rapidraw_port import NOTICE, OUT, commit, drop, read, remap, replace, section, untested, verify, write

# Padding words set by AllAdjustments::set_crs_* (see port_rapidraw_core.py).
OUTPUT, LUT_INPUT, OVERLAY = "_pad_end2", "_pad_end3", "_pad_end4"
GUIDED_INPUTS = ("t_clarity", "t_structure", "t_shadows", "t_blacks", "t_highlights", "t_whites", "t_dehaze")

LOG_INPUT = f'''
// CRS: log encodings for scene-referred LUTs. V-Log is upstream's. The gamut
// matrices are Rec.2020 D65 -> camera gamut D65 from the published primaries.
const WORKING_TO_SGAMUT3_CINE = mat3x3<f32>(SGAMUT3_CINE);
const WORKING_TO_AWG3 = mat3x3<f32>(AWG3);
fn crs_slog3(x: f32) -> f32 {{
    if (x >= 0.01125) {{ return (420.0 + log2((x + 0.01) / 0.19) * 0.30102999566 * 261.5) / 1023.0; }}
    return (x * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0;
}}
fn crs_logc3(x: f32) -> f32 {{
    if (x > 0.010591) {{ return 0.247190 * log2(5.555556 * x + 0.052272) * 0.30102999566 + 0.385537; }}
    return 5.367655 * x + 0.092809;
}}
fn crs_lut_encode(c: vec3<f32>) -> vec3<f32> {{
    if (adjustments.global.{LUT_INPUT} == 1.0) {{
        let s = WORKING_TO_SGAMUT3_CINE * c;
        return vec3<f32>(crs_slog3(s.r), crs_slog3(s.g), crs_slog3(s.b));
    }}
    if (adjustments.global.{LUT_INPUT} == 2.0) {{
        let s = WORKING_TO_AWG3 * c;
        return vec3<f32>(crs_logc3(s.r), crs_logc3(s.g), crs_logc3(s.b));
    }}
    return linear_to_vlog(WORKING_TO_SRGB * c);
}}

'''


def inverse(m):
    (a, b, c), (d, e, f), (g, h, i) = m
    det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    return [[(e*i-f*h)/det, (c*h-b*i)/det, (b*f-c*e)/det],
            [(f*g-d*i)/det, (a*i-c*g)/det, (c*d-a*f)/det],
            [(d*h-e*g)/det, (b*g-a*h)/det, (a*e-b*d)/det]]


def to_xyz(primaries, white=(0.3127, 0.3290)):
    columns = [(x / y, 1.0, (1 - x - y) / y) for x, y in primaries]
    m = [[column[row] for column in columns] for row in range(3)]
    w = (white[0] / white[1], 1.0, (1 - white[0] - white[1]) / white[1])
    scale = [sum(a * b for a, b in zip(row, w)) for row in inverse(m)]
    return [[v * s for v, s in zip(row, scale)] for row in m]


def gamut_matrix(target):
    rec2020 = to_xyz([(0.708, 0.292), (0.170, 0.797), (0.131, 0.046)])
    back = inverse(to_xyz(target))
    product = [[sum(back[r][k] * rec2020[k][c] for k in range(3)) for c in range(3)] for r in range(3)]
    return ", ".join(f"{product[r][c]:.9f}" for c in range(3) for r in range(3))


def mobile_shader(text):
    """Skip the guided/local-contrast maths when no control uses it, and add the CRS hooks."""
    text = replace(text, "const F_GRAIN_SHIFT: u32 = 8192u;",
                   "const F_GRAIN_SHIFT: u32 = 8192u;\nconst F_GUIDED: u32 = 16384u;")
    guided = section(text, "    let gf_source = select(", "    if (has_feature(F_DEHAZE)) {")
    body = guided
    for var in ("detail_fine", "detail_broad", "lc_log_gain"):
        body = replace(body, f"let {var} =", f"{var} =")
    body = replace(body, "let gf_i =", "gf_i =")
    body += """    clipped = sampled_base.clipped;
    tone_broad = sampled_base.tone_detail * max(detail_core(sampled_base.tone_detail, LC_BROAD_CORE), textured);
"""
    active = " || ".join(f"{name} != 0.0" for name in GUIDED_INPUTS)
    text = replace(text, guided, f"""    var gf_i = 0.0;
    var detail_fine = 0.0;
    var detail_broad = 0.0;
    var lc_log_gain = 0.0;
    var clipped = 0.0;
    var tone_broad = 0.0;
    if (has_feature(F_GUIDED) && (adjustments.global.centre != 0.0 || {active})) {{
{indent(body, "    ")}    }}

""")
    text = replace(text, "    let tone_stats = textureLoad(airlight_texture, vec2<i32>(2, 0), 0);",
                   """    var tone_stats = vec4<f32>(0.0);
    if (has_feature(F_GUIDED)) {
        tone_stats = textureLoad(airlight_texture, vec2<i32>(2, 0), 0);
    }""")
    text = replace(text, "    let tone_broad = sampled_base.tone_detail * max(detail_core(sampled_base.tone_detail, LC_BROAD_CORE), textured);\n    let toned", "    let toned")
    text = replace(text, "tone_broad, sampled_base.clipped, t_highlights", "tone_broad, clipped, t_highlights")
    text = replace(text, "    let sharpness_blurred = textureLoad(sharpness_blur_texture, id.xy, 0).rgb;", """    var sharpness_blurred = vec3<f32>(0.0);
    if (has_feature(F_SHARPEN) || has_feature(F_GRAIN)) {
        sharpness_blurred = textureLoad(sharpness_blur_texture, id.xy, 0).rgb;
    }""")
    # Retained output transforms take linear sRGB and return encoded sRGB.
    text = replace(text, "fn display_transform(c: vec3<f32>) -> vec3<f32> {", f"""fn display_transform(c: vec3<f32>) -> vec3<f32> {{
    if (adjustments.global.{OUTPUT} == 3.0) {{ return srgb_display_to_working(linear_to_srgb(c)); }}
    if (adjustments.global.{OUTPUT} == 1.0) {{ return srgb_display_to_working(crs_filament_agx(WORKING_TO_SRGB * c)); }}""")
    text = replace(text, "linear_to_vlog(WORKING_TO_SRGB * composite_rgb_linear)", "crs_lut_encode(composite_rgb_linear)")
    log_input = LOG_INPUT.replace("SGAMUT3_CINE)", gamut_matrix([(0.766, 0.275), (0.225, 0.800), (0.089, -0.087)]) + ")").replace(
        "<f32>(AWG3)", "<f32>(" + gamut_matrix([(0.6840, 0.3130), (0.2210, 0.8480), (0.0861, -0.1020)]) + ")")
    text = replace(text, "fn display_transform(c: vec3<f32>)", log_input + "fn display_transform(c: vec3<f32>)")
    return replace(text, "    if (HIGH_PRECISION_OUTPUT == 0u) {\n        let dither_amount", f"""    if (HIGH_PRECISION_OUTPUT == 0u && adjustments.global.{OVERLAY} > 0.0) {{
        let covered = get_mask_influence(u32(adjustments.global.{OVERLAY}) - 1u, absolute_coord);
        let grey = vec3<f32>(dot(final_rgb, SRGB_LUMA_COEFF));
        final_rgb = mix(final_rgb, mix(grey, vec3<f32>(1.0, 0.18, 0.16), 0.72), 0.7 * covered);
    }}

    if (HIGH_PRECISION_OUTPUT == 0u) {{
        let dither_amount""")


GROUPS = ("Common", "Light", "Pixelate", "RangeMask", "Denoise")


def mobile_compute(text):
    """Keep only the compute groups this app dispatches and a phone-sized scratch pool."""
    enum = section(text, "pub enum Group {", "}\n")
    names = re.findall(r"^    (\w+),$", enum, re.M)
    text = replace(text, enum, "pub enum Group {\n" + "".join(f"    {n},\n" for n in GROUPS))
    table = section(text, "    const ALL: [Group; 13] = [", "    ];\n")
    text = replace(text, table, f"    const ALL: [Group; {len(GROUPS)}] = [\n" + "".join(f"        Group::{n},\n" for n in GROUPS))
    source = section(text, "    fn source(self)", "pub struct ComputePipelines")
    kept = source
    for name in set(names) - set(GROUPS):
        arm = re.search(r"^            Group::" + name + r" => \(.*?^            \),\n", kept, re.M | re.S)
        if not arm:
            raise SystemExit(f"No source arm for {name}")
        kept = kept.replace(arm[0], "")
    text = replace(text, source, kept)
    text = drop(text, "    pub fn warm(&self")
    text = drop(text, "    #[cfg(test)]\n    pub fn warm_all(&self") if "#[cfg(test)]\n    pub fn warm_all" in text else text
    # Desktop adapter queries (DXGI, Metal, raw Vulkan) are replaced by fixed phone budgets.
    start = text.index("const FALLBACK_ADAPTER_MEMORY")
    text = text[:start] + """/// Phones share memory with the system, so always take the smallest upstream budget.
pub fn memory_share(_context: &GpuContext, _share: u64, floor: u64, _ceiling: u64) -> u64 {
    floor
}
"""
    text = text.replace(section(text, "fn convert_rows_to_halves", "struct DeviceTag"), "")
    text = text[:text.index("struct DeviceTag")] + text[text.index("/// Phones share"):] + rest_of_encoder()
    for unused in ("use std::convert::Infallible;\n", "use half::slice::HalfFloatSliceExt;\n",
                   "use image::{DynamicImage, GenericImageView};\nuse rayon::prelude::*;\n"):
        text = replace(text, unused, "")
    return replace(text, "use std::sync::{Arc, Mutex, OnceLock, Weak};", "use std::sync::{Arc, Mutex, OnceLock};")


def rest_of_encoder():
    return "\n" + untested(section(read("render/gpu/compute.rs"), "impl ComputeEncoder<'_>" if "impl ComputeEncoder<'_>" in read("render/gpu/compute.rs") else "impl<'a> ComputeEncoder<'a>"))


ADAPTER = '''
// CRS adapter: run the upstream graph without its Tauri/window layer.
impl GuidedCache {
    fn covering(&self, needs: GuidedNeeds) -> Option<Arc<GuidedTextures>> {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            .filter(|(built, _)| built.covers(needs)).map(|(_, textures)| Arc::clone(textures))
    }
}
/// Tone base, haze and scene statistics of one source frame, built on first use.
#[derive(Clone, Default)]
pub struct GuidedCache(Arc<std::sync::Mutex<Option<(GuidedNeeds, Arc<GuidedTextures>)>>>);

pub fn read_rgba8(device: &wgpu::Device, queue: &wgpu::Queue, texture: &wgpu::Texture, width: u32, height: u32) -> Result<Vec<u8>, String> {
    read_texture_data_roi(device, queue, texture, wgpu::Origin3d::ZERO, wgpu::Extent3d { width, height, depth_or_array_layers: 1 }, 4)
}
pub fn read_rgba16(device: &wgpu::Device, queue: &wgpu::Queue, texture: &wgpu::Texture, width: u32, height: u32) -> Result<Vec<u16>, String> {
    read_rgba16_at(device, queue, texture, wgpu::Origin3d::ZERO, width, height)
}
pub fn read_rgba16_at(device: &wgpu::Device, queue: &wgpu::Queue, texture: &wgpu::Texture, origin: wgpu::Origin3d, width: u32, height: u32) -> Result<Vec<u16>, String> {
    let bytes = read_texture_data_roi(device, queue, texture, origin, wgpu::Extent3d { width, height, depth_or_array_layers: 1 }, 8)?;
    Ok(bytes.chunks_exact(2).map(|b| u16::from_ne_bytes([b[0], b[1]])).collect())
}

/// Per-frame colour/luminance masks and the frame they were last drawn for.
pub type RangePass<'a> = &'a dyn Fn(&GpuImageEntry, &wgpu::TextureView) -> Result<(), String>;

impl GpuProcessor {
    fn guided_for(&self, input: &GpuImageEntry, needs: GuidedNeeds) -> Arc<GuidedTextures> {
        if let Some(textures) = input.guided.covering(needs) {
            return textures;
        }
        let textures = Arc::new(self.build_guided_coeffs(
            &input.texture_view, input.width, input.height, input.is_raw, input.footage, needs,
        ));
        *input.guided.0.lock().unwrap_or_else(|e| e.into_inner()) = Some((needs, Arc::clone(&textures)));
        textures
    }

    /// Upstream order: range masks, denoise, pixelate, then the grading pass.
    fn run_configured(
        &self,
        input: &GpuImageEntry,
        request: RenderRequest,
        ranges: Option<RangePass>,
        display: bool,
        precision: RenderOutputPrecision,
    ) -> Result<RenderedPixels, String> {
        let mask = self.mask_view(request.mask_bitmaps, input.width, input.height, request.mask_cache_key);
        if let Some(pass) = ranges {
            pass(input, &mask)?;
        }
        let denoised = self.denoised(input, &request, &mask)?;
        // Denoising keeps the source frame's statistics, as upstream does.
        if denoised.is_some() && shader_features(&request.adjustments) & F_GUIDED != 0 {
            self.guided_for(input, guided_needs(&request.adjustments));
        }
        let source = denoised.as_deref().unwrap_or(input);
        let pixelated = self.pixelated(source, &request, &mask)?;
        let source = pixelated.as_deref().unwrap_or(source);
        self.run(source, &mask, request, display, precision).map(|result| result.0)
    }

    pub fn render_frame_gpu(&self, input: &GpuImageEntry, request: RenderRequest, ranges: Option<RangePass>) -> Result<Arc<DisplayTextures>, String> {
        self.run_configured(input, request, ranges, true, RenderOutputPrecision::EightBit)?;
        Ok(self.display_textures(wgpu::TextureFormat::Rgba8Unorm))
    }
    /// Half-float frame for P010 delivery; never rounded through 8 bits.
    pub fn render_frame16_gpu(&self, input: &GpuImageEntry, request: RenderRequest, ranges: Option<RangePass>) -> Result<Arc<DisplayTextures>, String> {
        self.run_configured(input, request, ranges, true, RenderOutputPrecision::Float)?;
        Ok(self.display_textures(wgpu::TextureFormat::Rgba16Float))
    }
    pub fn render_frame16(&self, input: &GpuImageEntry, request: RenderRequest, ranges: Option<RangePass>) -> Result<Vec<u16>, String> {
        match self.run_configured(input, request, ranges, false, RenderOutputPrecision::Float)? {
            RenderedPixels::U16(values) => Ok(values),
            _ => Err("Unexpected pixel precision".into()),
        }
    }
}
'''


def processor_source():
    text = read("render/gpu/processor.rs")
    body = section(text, "#[derive(Clone, Copy, Debug)]\npub struct Roi", "pub type ReadbackPool")
    body += section(text, "struct HighPrecisionTile", "pub struct MotionBlurred")
    body += section(text, "pub enum RenderedPixels", "pub const GPU_IMAGE_CACHE_PIXELS")
    body += section(text, "impl GpuProcessor {", "    pub fn motion_blurred")
    body += section(text, "    fn noise_profile(", "    fn main_pipeline_for")
    body += section(text, "    fn main_pipeline_for", "    #[cfg(test)]\n    pub(crate) fn warm_all_shaders")
    body += section(text, "    fn high_precision_pipeline(", "impl DisplayTextures {")
    body += section(text, "pub struct DisplayTextures {")
    body = re.sub(r"^.*(?:motion_blur:|motion_cache:|motion_grain:|readback_pool:|edited_frame_ready:).*\n", "", body, flags=re.M)
    body = replace(body, "        crate::render::gpu::fallback::gpu_started(context.backend);\n", "")
    body = replace(body, "pub const GPU_IMAGE_CACHE_ENTRIES: usize = 3;", "pub const GPU_IMAGE_CACHE_ENTRIES: usize = 2;")
    # The source frame is shared by entries derived from it; guided data is built lazily.
    denoised, pixelated = section(body, "    pub fn denoised(", "    pub fn pixelated("), section(body, "    pub fn pixelated(", "    fn main_pipeline_for")
    entry = re.compile(r"            gf_coeffs_view: .*\n            tone_base_view: .*\n            haze_view: .*\n            airlight_view: .*\n")
    extras = re.compile(r"            needs: input\.needs,\n|            transform_key: input\.transform_key,\n|            source_identity: input\.source_identity,\n")
    new = entry.sub("            guided: input.guided.clone(),\n", denoised)
    new = replace(new, "        if !profile.usable() && !input.footage {", "        if !profile.usable() {")
    new = replace(new, "            crate::render::gpu::compute::encode(&self.context, |enc| match profile.usable() {\n                true => denoise.encode(",
                  "            crate::render::gpu::compute::encode(&self.context, |enc| denoise.encode(")
    new = replace(new, "                    &profile,\n                ),\n                false => crate::effects::denoise::opaque(enc, &input.texture_view, size),\n            })?;",
                  "                    &profile,\n                ))?;")
    # A paused frame is graded many times, so keep its result although it is footage.
    new = replace(new, "            .filter(|_| !input.footage)\n", "")
    body = replace(body, denoised, extras.sub("", new))
    new = entry.sub("            guided: Default::default(),\n", pixelated)
    new = new.replace(section(new, "        let guided = self.build_guided_coeffs(", "        let entry = Arc::new("), "")
    new = replace(new, "            .filter(|_| !input.footage)\n", "")
    body = replace(body, pixelated, extras.sub("", new))
    body = replace(body, "            true => crate::video::hash_of((input.noise_key, input.width, input.height)),", "            true => input.noise_key,")
    body = replace(body, "        let gf_coeffs_view = &input.gf_coeffs_view;\n        let tone_base_view = &input.tone_base_view;\n        let haze_view = &input.haze_view;\n        let airlight_view = &input.airlight_view;\n", """        let features = shader_features(&request.adjustments);
        let guided = (features & F_GUIDED != 0)
            .then(|| self.guided_for(input, guided_needs(&request.adjustments)));
        let dummy = &self.pipelines.dummy_blur_view;
        let gf_coeffs_view = guided.as_ref().map_or(dummy, |textures| &textures.coeffs);
        let tone_base_view = guided.as_ref().map_or(dummy, |textures| &textures.tone_base);
        let haze_view = guided.as_ref().map_or(dummy, |textures| &textures.haze);
        let airlight_view = guided.as_ref().map_or(dummy, |textures| &textures.airlight);
""")
    body = replace(body, "self.main_pipeline_for(output_precision, shader_features(&request.adjustments))", "self.main_pipeline_for(output_precision, features)")
    return body.replace(" || self.context.shares_one_gl_context()", "")


def pipeline_source():
    text = untested(section(read("render/gpu/pipelines.rs"), "pub struct HighPrecisionPipeline"))
    text = text.replace(section(text, "#[cfg(test)]\npub const SHADER_FEATURES", "const F_HSL"), "")
    text = replace(text, "const F_GRAIN_SHIFT: u32 = 8192;", "const F_GRAIN_SHIFT: u32 = 8192;\n\nconst F_GUIDED: u32 = 16384;")
    features = section(text, "pub fn shader_features", "pub fn output_shader_source")
    lazy = "\n        || ".join(f"any(g.{k}, |m| m.{k})" for k in
        ("contrast", "clarity", "structure", "dehaze", "sharpness", "shadows", "blacks", "highlights", "whites"))
    return replace(text, features, replace(features, "    features\n}", f"""    set(F_GUIDED, g.centré != 0.0
        || {lazy});
    features
}}"""))


DENOISE_CHECK = r'''    /// CRS: builds each pipeline of `group` alone on `device` and reports each one.
    /// A refused pipeline may show as an error in a scope, or only as an uncaptured
    /// error or a lost device: `drain` returns what those handlers caught since the last call.
    /// Some phone drivers lose the whole device on a refusal, so this runs on a device of its own.
    pub fn check(device: &wgpu::Device, group: Group, drain: &dyn Fn() -> Option<String>) -> Vec<(&'static str, Result<(), String>)> {
        let scoped = |make: &dyn Fn()| -> Result<(), String> {
            let out_of_memory = device.push_error_scope(wgpu::ErrorFilter::OutOfMemory);
            let internal = device.push_error_scope(wgpu::ErrorFilter::Internal);
            let invalid = device.push_error_scope(wgpu::ErrorFilter::Validation);
            make();
            let invalid = pollster::block_on(invalid.pop());
            let internal = pollster::block_on(internal.pop());
            let scoped = invalid.or(internal).or(pollster::block_on(out_of_memory.pop())).map(|e| e.to_string());
            match scoped.or_else(drain) { Some(error) => Err(error), None => Ok(()) }
        };
        let pipelines = Self::new(device);
        let (source, entries) = group.source();
        let shader = std::cell::OnceCell::new();
        if let Err(error) = scoped(&|| {
            let _ = shader.set(device.create_shader_module(wgpu::ShaderModuleDescriptor {
                label: Some("Compute Shader"),
                source: wgpu::ShaderSource::Wgsl(
                    with_shader_prelude(&format!("{}\n{}", source, COMMON_SOURCE)).into(),
                ),
            }));
        }) {
            return vec![("shader", Err(error))];
        }
        entries.iter().map(|&name| (name, scoped(&|| {
            let _ = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some(name),
                layout: Some(&pipelines.layout),
                module: shader.get().unwrap(),
                entry_point: Some(name),
                compilation_options: wgpu::PipelineCompilationOptions {
                    zero_initialize_workgroup_memory: !matches!(group, Group::Denoise),
                    ..Default::default()
                },
                cache: None,
            });
        }))).collect()
    }

'''
DENOISE_GATE = ('        let profile = self.noise_profile(input)?;\n', "        // CRS: a driver that refuses noise reduction's pipelines loses the device; then it is left out.\n        if !crate::render::denoise_supported() {\n            return Ok(None);\n        }\n        let profile = self.noise_profile(input)?;\n")

# ACES 2.0 is a shader of its own. With every look in one shader the Adreno driver of
# the Snapdragon 8 Elite (Android 16) cannot link it and the device is lost, whichever
# look is chosen; without ACES the shader also compiles about five times faster.
ACES = [
    ("pub fn output_shader_source(precision: RenderOutputPrecision) -> String {\n",
     """/// CRS: the grading shader with ACES 2.0 as its only output transform.
fn aces_shader_source(source: &str) -> String {
    let transform = "fn display_transform(c: vec3<f32>) -> vec3<f32> {";
    assert!(source.contains(transform));
    format!(
        "{}\\n{transform} return srgb_display_to_working(crs_aces2(WORKING_TO_SRGB * c)); }}\\n",
        source.replace(transform, "fn crs_other_transforms(c: vec3<f32>) -> vec3<f32> {")
    )
}

pub fn output_shader_source(precision: RenderOutputPrecision, aces: bool) -> String {
"""),
    ("    match precision {\n        RenderOutputPrecision::EightBit => source,\n",
     "    let source = if aces { aces_shader_source(&source) } else { source };\n    match precision {\n        RenderOutputPrecision::EightBit => source,\n"),
    ("output_shader_source(RenderOutputPrecision::EightBit).into()", "output_shader_source(RenderOutputPrecision::EightBit, false).into()"),
    ("output_shader_source(precision).into()", "output_shader_source(precision, false).into()"),
    ("    pub specialized_pipelines: SpecializedPipelines,\n",
     "    pub specialized_pipelines: SpecializedPipelines,\n    /// CRS: the ACES 2.0 shader, compiled when that look is first rendered.\n"
     "    pub aces_pipelines: std::sync::Mutex<HashMap<RenderOutputPrecision, (wgpu::ComputePipeline, wgpu::ShaderModule)>>,\n"),
    ("            specialized_pipelines: Arc::new(std::sync::Mutex::new(HashMap::new())),\n",
     "            specialized_pipelines: Arc::new(std::sync::Mutex::new(HashMap::new())),\n            aces_pipelines: Default::default(),\n"),
    ("""    fn main_pipeline_for(
        &self,
        precision: RenderOutputPrecision,
        features: u32,
    )""", """    fn aces_pipeline(
        &self,
        precision: RenderOutputPrecision,
        layout: &wgpu::PipelineLayout,
    ) -> (wgpu::ComputePipeline, wgpu::ShaderModule) {
        let mut pipelines = self
            .pipelines
            .aces_pipelines
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        pipelines
            .entry(precision)
            .or_insert_with(|| {
                log::info!("building the ACES 2.0 pipeline, {precision:?}");
                let device = &self.context.device;
                let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
                    label: Some("ACES 2.0 Image Processing Shader"),
                    source: wgpu::ShaderSource::Wgsl(output_shader_source(precision, true).into()),
                });
                let high = [("HIGH_PRECISION_OUTPUT", 1.0)];
                let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                    label: Some("ACES 2.0 Compute Pipeline"),
                    layout: Some(layout),
                    module: &shader,
                    entry_point: Some("main"),
                    compilation_options: wgpu::PipelineCompilationOptions {
                        constants: if precision.is_high() { &high } else { &[] },
                        ..Default::default()
                    },
                    cache: crate::render::pipeline_cache(),
                });
                (pipeline, shader)
            })
            .clone()
    }

    fn main_pipeline_for(
        &self,
        precision: RenderOutputPrecision,
        features: u32,
        aces: bool,
    )"""),
    ("""        if features == ALL_SHADER_FEATURES {
            return generic.clone();
        }

        let key = (precision, features);
""", """        let aces_variant = aces.then(|| self.aces_pipeline(precision, layout));
        let (generic, shader) = aces_variant
            .as_ref()
            .map_or((generic, shader), |(pipeline, shader)| (pipeline, shader));
        if features == ALL_SHADER_FEATURES {
            return generic.clone();
        }

        // The features use the low bits only.
        let key = (precision, features | (aces as u32) << 31);
"""),
    ("self.main_pipeline_for(output_precision, features)",
     f"self.main_pipeline_for(\n                output_precision,\n                features,\n                request.adjustments.crs_output() == 2,\n            )"),
]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    verify()
    header = NOTICE.format(source="render/gpu/pipelines.rs, processor.rs") + """use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use image::{ImageBuffer, Luma};
use wgpu::util::{DeviceExt, TextureDataOrder};
use crate::agx::agx;
use crate::color_space::with_shader_prelude;
use crate::image_processing::{AllAdjustments, HslColor, MAX_MASKS, MaskAdjustments};
use crate::render::{GpuContext, GpuImageEntry, Lut};

"""
    compute = untested(read("render/gpu/compute.rs"))
    files = {
        "renderer.rs": header + remap(pipeline_source() + processor_source()) + ADAPTER,
        "rapid_compute.rs": NOTICE.format(source="render/gpu/compute.rs") + remap(mobile_compute(compute)),
        "rapid_light.rs": NOTICE.format(source="effects/light.rs") + remap(untested(read("effects/light.rs"))),
        "rapid_denoise.rs": NOTICE.format(source="effects/denoise.rs") + remap(untested(read("effects/denoise.rs"))),
        "rapid_pixelate.rs": NOTICE.format(source="effects/pixelate.rs") + remap(untested(read("effects/pixelate.rs"))),
    }
    # Pipelines compile through the shared device's disk cache (render.rs), so a
    # relaunch reuses the driver's work instead of compiling every shader again.
    for name in ("renderer.rs", "rapid_compute.rs"):
        assert "cache: None," in files[name], name
        files[name] = files[name].replace("cache: None,", "cache: crate::render::pipeline_cache(),")
    # The Snapdragon 8 Elite driver refuses dn_hard4/dn_wiener4 and loses the device: render.rs checks the pipelines on a device of its own first.
    files["rapid_compute.rs"] = replace(files["rapid_compute.rs"], "    fn compiled(\n", DENOISE_CHECK + "    fn compiled(\n")
    files["renderer.rs"] = replace(files["renderer.rs"], DENOISE_GATE[0], DENOISE_GATE[1])
    for old, new in ACES:
        files["renderer.rs"] = replace(files["renderer.rs"], old, new)
    for name in ("guided", "blur", "lut", "compute_common", "light_effects", "denoise", "pixelate"):
        files[f"shaders/{name}.wgsl"] = read(f"shaders/{name}.wgsl")
    files["shaders/shader.wgsl"] = (OUT / "output_transforms.wgsl").read_text() + "\n" + mobile_shader(read("shaders/shader.wgsl"))
    files["../renderer-source-map.json"] = json.dumps(dict(commit=commit(), upstream=[
        "render/gpu/processor.rs", "render/gpu/pipelines.rs", "render/gpu/compute.rs", "effects/light.rs",
        "effects/denoise.rs", "effects/pixelate.rs", "shaders"]), indent=2) + "\n"
    write(files, args.check)


if __name__ == "__main__":
    main()
