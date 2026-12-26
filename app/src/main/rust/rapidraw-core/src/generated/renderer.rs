// Generated from RapidRAW 1.7.3 render/gpu/pipelines.rs, processor.rs, AGPL-3.0-or-later. Do not edit.
use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use image::{ImageBuffer, Luma};
use wgpu::util::{DeviceExt, TextureDataOrder};
use crate::agx::agx;
use crate::color_space::with_shader_prelude;
use crate::image_processing::{AllAdjustments, HslColor, MAX_MASKS, MaskAdjustments};
use crate::render::{GpuContext, GpuImageEntry, Lut};

pub struct HighPrecisionPipeline {
    pub bgl: wgpu::BindGroupLayout,
    pub pipeline: wgpu::ComputePipeline,
    pub shader: wgpu::ShaderModule,
    pub layout: wgpu::PipelineLayout,
}

type SpecializedPipelines =
    Arc<std::sync::Mutex<HashMap<(RenderOutputPrecision, u32), Option<wgpu::ComputePipeline>>>>;

pub const ALL_SHADER_FEATURES: u32 = u32::MAX;
const F_HSL: u32 = 2;

const F_MASKS: u32 = 4;

const F_SHARPEN: u32 = 8;

const F_DEHAZE: u32 = 16;

const F_GLOW_HALATION_FLARE: u32 = 32;

const F_GRAIN: u32 = 64;

const F_VIGNETTE: u32 = 128;

const F_LUT: u32 = 256;

const F_CA: u32 = 512;

const F_AGX: u32 = 1024;

const F_MONOCHROME: u32 = 2048;

const F_FRAME_VIEW: u32 = 4096;

const F_GRAIN_SHIFT: u32 = 8192;

const F_GUIDED: u32 = 16384;

pub fn guided_needs(adjustments: &AllAdjustments) -> GuidedNeeds {
    let features = shader_features(adjustments);
    GuidedNeeds {
        sharpen: features & F_SHARPEN != 0,
        dehaze: features & F_DEHAZE != 0,
    }
}

pub fn shader_features(adjustments: &AllAdjustments) -> u32 {
    let g = &adjustments.global;
    let masks = &adjustments.mask_adjustments[..(adjustments.mask_count as usize).min(MAX_MASKS)];
    let any = |global: f32, pick: fn(&MaskAdjustments) -> f32| {
        global != 0.0 || masks.iter().any(|m| pick(m) != 0.0)
    };
    let hsl_nonzero = |hsl: &[HslColor; 8]| {
        bytemuck::cast_slice::<_, f32>(hsl)
            .iter()
            .any(|&v| v != 0.0)
    };

    let mut features = 0;
    let mut set = |flag: u32, on: bool| {
        if on {
            features |= flag;
        }
    };
    set(
        F_HSL,
        hsl_nonzero(&g.hsl) || masks.iter().any(|m| hsl_nonzero(&m.hsl)),
    );
    set(F_MASKS, adjustments.mask_count > 0);
    set(F_SHARPEN, any(g.sharpness, |m| m.sharpness));
    set(F_DEHAZE, any(g.dehaze, |m| m.dehaze));
    set(
        F_GLOW_HALATION_FLARE,
        any(g.glow_amount, |m| m.glow_amount)
            || any(g.halation_amount, |m| m.halation_amount)
            || any(g.flare_amount, |m| m.flare_amount),
    );
    set(F_GRAIN, g.grain_amount > 0.0);
    set(F_VIGNETTE, g.vignette_amount != 0.0);
    set(F_LUT, g.has_lut == 1);
    set(
        F_CA,
        g.chromatic_aberration_red_cyan != 0.0 || g.chromatic_aberration_blue_yellow != 0.0,
    );
    set(F_AGX, g.tonemapper_mode == 1);
    set(F_MONOCHROME, g.monochrome.enabled == 1);
    set(
        F_FRAME_VIEW,
        g.frame_view[0][3] != 0.0 && (g.vignette_amount != 0.0 || g.centré != 0.0),
    );
    set(
        F_GRAIN_SHIFT,
        g.grain_amount > 0.0 && (g.grain_shift_x != 0.0 || g.grain_shift_y != 0.0),
    );
    set(F_GUIDED, g.centré != 0.0
        || any(g.contrast, |m| m.contrast)
        || any(g.clarity, |m| m.clarity)
        || any(g.structure, |m| m.structure)
        || any(g.dehaze, |m| m.dehaze)
        || any(g.sharpness, |m| m.sharpness)
        || any(g.shadows, |m| m.shadows)
        || any(g.blacks, |m| m.blacks)
        || any(g.highlights, |m| m.highlights)
        || any(g.whites, |m| m.whites));
    features
}

/// CRS: the grading shader with ACES 2.0 as its only output transform.
fn aces_shader_source(source: &str) -> String {
    let transform = "fn display_transform(c: vec3<f32>) -> vec3<f32> {";
    assert!(source.contains(transform));
    format!(
        "{}\n{transform} return srgb_display_to_working(crs_aces2(WORKING_TO_SRGB * c)); }}\n",
        source.replace(transform, "fn crs_other_transforms(c: vec3<f32>) -> vec3<f32> {")
    )
}

pub fn output_shader_source(precision: RenderOutputPrecision, aces: bool) -> String {
    let source = with_shader_prelude(&format!(
        "{}{}{}\n{}",
        agx().shader_constants(),
        crate::hdr::shader_constants(),
        include_str!("shaders/shader.wgsl"),
        include_str!("shaders/lut.wgsl")
    ));
    let source = if aces { aces_shader_source(&source) } else { source };
    match precision {
        RenderOutputPrecision::EightBit => source,
        RenderOutputPrecision::SixteenBit => source
            .replace("rgba8unorm, write>", "rgba16uint, write>")
            .replace(
                "textureStore(output_texture, coords, color);",
                "textureStore(output_texture, coords, vec4<u32>(round(saturate(color) * 65535.0)));",
            ),
        RenderOutputPrecision::Float => source.replace("rgba8unorm, write>", "rgba16float, write>"),
    }
}

pub struct GpuPipelines {
    pub blur_bgl: wgpu::BindGroupLayout,
    pub h_blur_pipeline: wgpu::ComputePipeline,
    pub v_blur_pipeline: wgpu::ComputePipeline,
    pub h_blur_direct_pipeline: wgpu::ComputePipeline,
    pub v_blur_direct_pipeline: wgpu::ComputePipeline,

    pub light_sampler: wgpu::Sampler,

    pub gf_bgl: wgpu::BindGroupLayout,
    pub gf_downsample_pipeline: wgpu::ComputePipeline,
    pub gf_box_down_pipeline: wgpu::ComputePipeline,
    pub gf_blur_h_pipeline: wgpu::ComputePipeline,
    pub gf_blur_v_pipeline: wgpu::ComputePipeline,
    pub gf_coeffs_pipeline: wgpu::ComputePipeline,
    pub sh_level_pipeline: wgpu::ComputePipeline,
    pub sh_band_pipeline: wgpu::ComputePipeline,
    pub tb_bilateral_pipeline: wgpu::ComputePipeline,
    pub tb_refine_pipeline: wgpu::ComputePipeline,
    pub tb_decimate_pipeline: wgpu::ComputePipeline,
    pub tb_fit_pipeline: wgpu::ComputePipeline,
    pub tb_merge_pipeline: wgpu::ComputePipeline,
    pub tb_pack_pipeline: wgpu::ComputePipeline,
    pub tb_tone_pipeline: wgpu::ComputePipeline,
    pub tb_peak_pipeline: wgpu::ComputePipeline,
    pub tb_clip_pipeline: wgpu::ComputePipeline,
    pub tb_stamp_pipeline: wgpu::ComputePipeline,
    pub hz_downsample_pipeline: wgpu::ComputePipeline,
    pub hz_airlight_pipeline: wgpu::ComputePipeline,
    pub hz_min_h_pipeline: wgpu::ComputePipeline,
    pub hz_min_v_pipeline: wgpu::ComputePipeline,
    pub hz_max_h_pipeline: wgpu::ComputePipeline,
    pub hz_max_v_pipeline: wgpu::ComputePipeline,
    pub hz_coeffs_pipeline: wgpu::ComputePipeline,

    pub main_bgl: wgpu::BindGroupLayout,
    pub main_pipeline: wgpu::ComputePipeline,
    pub main_shader_module: wgpu::ShaderModule,
    pub main_pipeline_layout: wgpu::PipelineLayout,
    pub specialized_pipelines: SpecializedPipelines,
    /// CRS: the ACES 2.0 shader, compiled when that look is first rendered.
    pub aces_pipelines: std::sync::Mutex<HashMap<RenderOutputPrecision, (wgpu::ComputePipeline, wgpu::ShaderModule)>>,
    pub main_bgl_entries: Vec<wgpu::BindGroupLayoutEntry>,
    pub sixteen_bit_pipeline: std::sync::OnceLock<HighPrecisionPipeline>,
    pub float_pipeline: std::sync::OnceLock<HighPrecisionPipeline>,
    pub hsl_probe_pipeline: std::sync::OnceLock<wgpu::ComputePipeline>,
    pub dummy_blur_view: wgpu::TextureView,
    pub dummy_lut_view: wgpu::TextureView,
    pub lut_sampler: wgpu::Sampler,
    pub dummy_mask_view: wgpu::TextureView,
}

impl GpuPipelines {
    pub fn new(device: &wgpu::Device) -> Self {
        const MAX_MASK_BINDINGS: u32 = 1;

        let blur_shader_module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Blur Shader"),
            source: wgpu::ShaderSource::Wgsl(include_str!("shaders/blur.wgsl").into()),
        });

        let blur_bgl = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("Blur BGL"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::COMPUTE,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: false },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::COMPUTE,
                    ty: wgpu::BindingType::StorageTexture {
                        access: wgpu::StorageTextureAccess::WriteOnly,
                        format: wgpu::TextureFormat::Rgba16Float,
                        view_dimension: wgpu::TextureViewDimension::D2,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 2,
                    visibility: wgpu::ShaderStages::COMPUTE,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
            ],
        });

        let blur_pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("Blur Pipeline Layout"),
            bind_group_layouts: &[Some(&blur_bgl)],
            immediate_size: 0,
        });

        let h_blur_pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Horizontal Blur Pipeline"),
            layout: Some(&blur_pipeline_layout),
            module: &blur_shader_module,
            entry_point: Some("horizontal_blur"),
            compilation_options: Default::default(),
            cache: crate::render::pipeline_cache(),
        });

        let v_blur_pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Vertical Blur Pipeline"),
            layout: Some(&blur_pipeline_layout),
            module: &blur_shader_module,
            entry_point: Some("vertical_blur"),
            compilation_options: Default::default(),
            cache: crate::render::pipeline_cache(),
        });

        let h_blur_direct_pipeline =
            device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some("Horizontal Direct Blur Pipeline"),
                layout: Some(&blur_pipeline_layout),
                module: &blur_shader_module,
                entry_point: Some("horizontal_blur_direct"),
                compilation_options: Default::default(),
                cache: crate::render::pipeline_cache(),
            });

        let v_blur_direct_pipeline =
            device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some("Vertical Direct Blur Pipeline"),
                layout: Some(&blur_pipeline_layout),
                module: &blur_shader_module,
                entry_point: Some("vertical_blur_direct"),
                compilation_options: Default::default(),
                cache: crate::render::pipeline_cache(),
            });

        let light_sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("Light Sampler"),
            address_mode_u: wgpu::AddressMode::ClampToEdge,
            address_mode_v: wgpu::AddressMode::ClampToEdge,
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            ..Default::default()
        });

        let gf_shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Guided Filter Shader"),
            source: wgpu::ShaderSource::Wgsl(
                with_shader_prelude(include_str!("shaders/guided.wgsl")).into(),
            ),
        });

        let gf_texture_entry = |binding: u32| wgpu::BindGroupLayoutEntry {
            binding,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: false },
                view_dimension: wgpu::TextureViewDimension::D2,
                multisampled: false,
            },
            count: None,
        };

        let gf_bgl = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("Guided Filter BGL"),
            entries: &[
                gf_texture_entry(0),
                gf_texture_entry(1),
                wgpu::BindGroupLayoutEntry {
                    binding: 2,
                    visibility: wgpu::ShaderStages::COMPUTE,
                    ty: wgpu::BindingType::StorageTexture {
                        access: wgpu::StorageTextureAccess::WriteOnly,
                        format: wgpu::TextureFormat::Rgba32Float,
                        view_dimension: wgpu::TextureViewDimension::D2,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 3,
                    visibility: wgpu::ShaderStages::COMPUTE,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
            ],
        });

        let gf_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("Guided Filter Pipeline Layout"),
            bind_group_layouts: &[Some(&gf_bgl)],
            immediate_size: 0,
        });

        let gf_pipeline = |entry: &'static str| {
            device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some(entry),
                layout: Some(&gf_layout),
                module: &gf_shader,
                entry_point: Some(entry),
                compilation_options: Default::default(),
                cache: crate::render::pipeline_cache(),
            })
        };

        let gf_downsample_pipeline = gf_pipeline("gf_downsample");
        let gf_box_down_pipeline = gf_pipeline("gf_box_down");
        let gf_blur_h_pipeline = gf_pipeline("gf_blur_h");
        let gf_blur_v_pipeline = gf_pipeline("gf_blur_v");
        let gf_coeffs_pipeline = gf_pipeline("gf_coeffs");
        let sh_level_pipeline = gf_pipeline("sh_level");
        let sh_band_pipeline = gf_pipeline("sh_band");
        let hz_downsample_pipeline = gf_pipeline("hz_downsample");
        let hz_airlight_pipeline = gf_pipeline("hz_airlight");
        let hz_min_h_pipeline = gf_pipeline("hz_min_h");
        let hz_min_v_pipeline = gf_pipeline("hz_min_v");
        let hz_max_h_pipeline = gf_pipeline("hz_max_h");
        let hz_max_v_pipeline = gf_pipeline("hz_max_v");
        let hz_coeffs_pipeline = gf_pipeline("hz_coeffs");
        let tb_bilateral_pipeline = gf_pipeline("tb_bilateral");
        let tb_refine_pipeline = gf_pipeline("tb_refine");
        let tb_decimate_pipeline = gf_pipeline("tb_decimate");
        let tb_fit_pipeline = gf_pipeline("tb_fit");
        let tb_merge_pipeline = gf_pipeline("tb_merge");
        let tb_pack_pipeline = gf_pipeline("tb_pack");
        let tb_tone_pipeline = gf_pipeline("tb_tone");
        let tb_peak_pipeline = gf_pipeline("tb_peak");
        let tb_clip_pipeline = gf_pipeline("tb_clip");
        let tb_stamp_pipeline = gf_pipeline("tb_stamp");

        let shader_module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Image Processing Shader"),
            source: wgpu::ShaderSource::Wgsl(
                output_shader_source(RenderOutputPrecision::EightBit, false).into(),
            ),
        });

        let mut bind_group_layout_entries = vec![
            wgpu::BindGroupLayoutEntry {
                binding: 0,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Texture {
                    sample_type: wgpu::TextureSampleType::Float { filterable: false },
                    view_dimension: wgpu::TextureViewDimension::D2,
                    multisampled: false,
                },
                count: None,
            },
            wgpu::BindGroupLayoutEntry {
                binding: 1,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::StorageTexture {
                    access: wgpu::StorageTextureAccess::WriteOnly,
                    format: wgpu::TextureFormat::Rgba8Unorm,
                    view_dimension: wgpu::TextureViewDimension::D2,
                },
                count: None,
            },
            wgpu::BindGroupLayoutEntry {
                binding: 2,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Storage { read_only: true },
                    has_dynamic_offset: false,
                    min_binding_size: None,
                },
                count: None,
            },
        ];

        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 3,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: false },
                view_dimension: wgpu::TextureViewDimension::D2Array,
                multisampled: false,
            },
            count: None,
        });

        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 3 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: false },
                view_dimension: wgpu::TextureViewDimension::D3,
                multisampled: false,
            },
            count: None,
        });
        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 4 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::NonFiltering),
            count: None,
        });

        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 5 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: false },
                view_dimension: wgpu::TextureViewDimension::D2,
                multisampled: false,
            },
            count: None,
        });
        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 8 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: true },
                view_dimension: wgpu::TextureViewDimension::D2,
                multisampled: false,
            },
            count: None,
        });

        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 9 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: true },
                view_dimension: wgpu::TextureViewDimension::D2,
                multisampled: false,
            },
            count: None,
        });
        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 10 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
            count: None,
        });

        bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
            binding: 11 + MAX_MASK_BINDINGS,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Texture {
                sample_type: wgpu::TextureSampleType::Float { filterable: false },
                view_dimension: wgpu::TextureViewDimension::D2,
                multisampled: false,
            },
            count: None,
        });

        for binding in 12..15 {
            bind_group_layout_entries.push(wgpu::BindGroupLayoutEntry {
                binding: binding + MAX_MASK_BINDINGS,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Texture {
                    sample_type: wgpu::TextureSampleType::Float { filterable: false },
                    view_dimension: wgpu::TextureViewDimension::D2,
                    multisampled: false,
                },
                count: None,
            });
        }

        let main_bgl = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("Main BGL"),
            entries: &bind_group_layout_entries,
        });

        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("Pipeline Layout"),
            bind_group_layouts: &[Some(&main_bgl)],
            immediate_size: 0,
        });

        let main_shader_module = shader_module.clone();
        let main_pipeline_layout = pipeline_layout.clone();
        let main_pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Compute Pipeline"),
            layout: Some(&pipeline_layout),
            module: &shader_module,
            entry_point: Some("main"),
            compilation_options: Default::default(),
            cache: crate::render::pipeline_cache(),
        });

        let dummy_texture_desc = wgpu::TextureDescriptor {
            label: Some("Dummy Texture"),
            size: wgpu::Extent3d {
                width: 1,
                height: 1,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba16Float,
            usage: wgpu::TextureUsages::TEXTURE_BINDING,
            view_formats: &[],
        };
        let dummy_blur_texture = device.create_texture(&dummy_texture_desc);
        let dummy_blur_view = dummy_blur_texture.create_view(&Default::default());

        let dummy_lut_texture = device.create_texture(&wgpu::TextureDescriptor {
            dimension: wgpu::TextureDimension::D3,
            ..dummy_texture_desc
        });
        let dummy_lut_view = dummy_lut_texture.create_view(&Default::default());
        let lut_sampler = device.create_sampler(&wgpu::SamplerDescriptor::default());
        let dummy_mask_view = device
            .create_texture(&wgpu::TextureDescriptor {
                label: Some("Dummy Mask Texture Array"),
                size: wgpu::Extent3d {
                    width: 1,
                    height: 1,
                    depth_or_array_layers: 2,
                },
                format: wgpu::TextureFormat::R8Unorm,
                ..dummy_texture_desc
            })
            .create_view(&wgpu::TextureViewDescriptor {
                dimension: Some(wgpu::TextureViewDimension::D2Array),
                ..Default::default()
            });

        Self {
            blur_bgl,
            h_blur_pipeline,
            v_blur_pipeline,
            h_blur_direct_pipeline,
            v_blur_direct_pipeline,
            light_sampler,
            gf_bgl,
            gf_downsample_pipeline,
            gf_box_down_pipeline,
            gf_blur_h_pipeline,
            gf_blur_v_pipeline,
            gf_coeffs_pipeline,
            sh_level_pipeline,
            sh_band_pipeline,
            tb_bilateral_pipeline,
            tb_refine_pipeline,
            tb_decimate_pipeline,
            tb_fit_pipeline,
            tb_merge_pipeline,
            tb_pack_pipeline,
            tb_tone_pipeline,
            tb_peak_pipeline,
            tb_clip_pipeline,
            tb_stamp_pipeline,
            hz_downsample_pipeline,
            hz_airlight_pipeline,
            hz_min_h_pipeline,
            hz_min_v_pipeline,
            hz_max_h_pipeline,
            hz_max_v_pipeline,
            hz_coeffs_pipeline,
            main_bgl,
            main_pipeline,
            main_shader_module,
            main_pipeline_layout,
            specialized_pipelines: Arc::new(std::sync::Mutex::new(HashMap::new())),
            aces_pipelines: Default::default(),
            main_bgl_entries: bind_group_layout_entries,
            sixteen_bit_pipeline: std::sync::OnceLock::new(),
            float_pipeline: std::sync::OnceLock::new(),
            hsl_probe_pipeline: std::sync::OnceLock::new(),
            dummy_blur_view,
            dummy_lut_view,
            lut_sampler,
            dummy_mask_view,
        }
    }
}
#[derive(Clone, Copy, Debug)]
pub struct Roi {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum RenderOutputPrecision {
    #[default]
    EightBit,
    SixteenBit,
    Float,
}

impl RenderOutputPrecision {
    pub fn is_high(self) -> bool {
        self != Self::EightBit
    }

    pub fn texture_format(self) -> wgpu::TextureFormat {
        match self {
            Self::EightBit => wgpu::TextureFormat::Rgba8Unorm,
            Self::SixteenBit => wgpu::TextureFormat::Rgba16Uint,
            Self::Float => wgpu::TextureFormat::Rgba16Float,
        }
    }
}

pub struct RenderRequest<'a> {
    pub adjustments: AllAdjustments,
    pub mask_bitmaps: &'a [ImageBuffer<Luma<u8>, Vec<u8>>],
    pub mask_cache_key: Option<u64>,
    pub lut: Option<Arc<Lut>>,
    pub roi: Option<Roi>,
    pub hsl_probe: bool,
}

fn read_texture_data_roi(
    device: &wgpu::Device,
    queue: &wgpu::Queue,
    texture: &wgpu::Texture,
    origin: wgpu::Origin3d,
    size: wgpu::Extent3d,
    bytes_per_pixel: u32,
) -> Result<Vec<u8>, String> {
    let unpadded_bytes_per_row = (bytes_per_pixel * size.width) as usize;
    read_texture_rows(
        device,
        queue,
        texture,
        origin,
        size,
        bytes_per_pixel,
        |mapped, padded_bytes_per_row| {
            if padded_bytes_per_row == unpadded_bytes_per_row {
                mapped.to_vec()
            } else {
                let mut unpadded_data =
                    Vec::with_capacity(unpadded_bytes_per_row * size.height as usize);
                for chunk in mapped.chunks(padded_bytes_per_row) {
                    unpadded_data.extend_from_slice(&chunk[..unpadded_bytes_per_row]);
                }
                unpadded_data
            }
        },
    )
}

pub(crate) fn read_buffer<T>(
    context: &GpuContext,
    buffer: &wgpu::Buffer,
    consume: impl FnOnce(&[u8]) -> T,
) -> Result<T, String> {
    let (tx, rx) = std::sync::mpsc::channel();
    buffer
        .slice(..)
        .map_async(wgpu::MapMode::Read, move |result| {
            let _ = tx.send(result);
        });
    context
        .device
        .poll(wgpu::PollType::Wait {
            submission_index: None,
            timeout: Some(std::time::Duration::from_secs(10)),
        })
        .map_err(|e| e.to_string())?;
    rx.recv()
        .map_err(|e| e.to_string())?
        .map_err(|e| e.to_string())?;
    let data = consume(&buffer.slice(..).get_mapped_range());
    buffer.unmap();
    Ok(data)
}

pub(crate) fn read_texture_rows<T>(
    device: &wgpu::Device,
    queue: &wgpu::Queue,
    texture: &wgpu::Texture,
    origin: wgpu::Origin3d,
    size: wgpu::Extent3d,
    bytes_per_pixel: u32,
    consume: impl FnOnce(&[u8], usize) -> T,
) -> Result<T, String> {
    let unpadded_bytes_per_row = bytes_per_pixel * size.width;
    let align = wgpu::COPY_BYTES_PER_ROW_ALIGNMENT;
    let padded_bytes_per_row = (unpadded_bytes_per_row + align - 1) & !(align - 1);
    let output_buffer_size = (padded_bytes_per_row * size.height) as u64;

    let output_buffer = device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("Readback Buffer"),
        size: output_buffer_size,
        usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
        mapped_at_creation: false,
    });

    let mut encoder =
        device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: None });
    encoder.copy_texture_to_buffer(
        wgpu::TexelCopyTextureInfo {
            texture,
            mip_level: 0,
            origin,
            aspect: wgpu::TextureAspect::All,
        },
        wgpu::TexelCopyBufferInfo {
            buffer: &output_buffer,
            layout: wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(padded_bytes_per_row),
                rows_per_image: Some(size.height),
            },
        },
        size,
    );

    queue.submit(Some(encoder.finish()));
    let buffer_slice = output_buffer.slice(..);
    let (tx, rx) = std::sync::mpsc::channel();
    buffer_slice.map_async(wgpu::MapMode::Read, move |result| {
        let _ = tx.send(result);
    });
    device
        .poll(wgpu::PollType::Wait {
            submission_index: None,
            timeout: Some(std::time::Duration::from_secs(60)),
        })
        .map_err(|e| format!("Failed while polling mapped GPU buffer: {}", e))?;
    let map_result = rx
        .recv()
        .map_err(|e| format!("Failed receiving GPU map result: {}", e))?;
    map_result.map_err(|e| e.to_string())?;

    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mapped = buffer_slice.get_mapped_range();
        let data = consume(&mapped, padded_bytes_per_row as usize);
        drop(mapped);
        output_buffer.unmap();
        data
    }))
    .map_err(|_| "GPU device was lost while reading back the image".to_string())
}

#[repr(C)]
#[derive(Debug, Copy, Clone, PartialEq, bytemuck::Pod, bytemuck::Zeroable)]
struct BlurParams {
    radius: u32,
    tile_offset_x: u32,
    tile_offset_y: u32,
    input_width: u32,
    input_height: u32,
    _pad1: u32,
    _pad2: u32,
    _pad3: u32,
}

pub static NEXT_GPU_IMAGE_ID: AtomicU64 = AtomicU64::new(1);

const BLUR_H_GROUP_WIDTH: u32 = 256;
const BLUR_V_GROUP_SIZE: (u32, u32) = (8, 64);
const DIRECT_BLUR_MAX_RADIUS: u32 = 8;

const GF_SHORT_EDGE: u32 = 1080;
const GF_COARSE_DIV: u32 = 4;
const TB_FINE_DIV: u32 = 2;
const TB_FINE_RADIUS: f32 = 8.0;
const TB_FINE_RANGE: f32 = 0.3;
const TB_FINE_ITERATIONS: usize = 3;
const TB_BROAD_DIV: u32 = 8;
const TB_BROAD_RADIUS: f32 = 64.0;
const TB_CLIP_RADIUS: f32 = 48.0;
const GF_TONAL_RADIUS: f32 = 10.0;
const GF_TONAL_EPS: f32 = 0.25;
const HZ_DIV: u32 = 2;
const HZ_PATCH_RADIUS: f32 = 12.0;
const HZ_GF_RADIUS: f32 = 48.0;
const HZ_GF_EPS: f32 = 1.0e-3;

#[derive(Clone, Copy, PartialEq, Eq)]
pub struct GuidedNeeds {
    pub sharpen: bool,
    pub dehaze: bool,
}

impl GuidedNeeds {
    pub const ALL: Self = Self {
        sharpen: true,
        dehaze: true,
    };

    pub fn covers(self, other: Self) -> bool {
        (self.sharpen || !other.sharpen) && (self.dehaze || !other.dehaze)
    }
}

pub struct GuidedTextures {
    pub coeffs: wgpu::TextureView,
    pub tone_base: wgpu::TextureView,
    pub haze: wgpu::TextureView,
    pub airlight: wgpu::TextureView,
}

#[repr(C)]
#[derive(Debug, Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct GfParams {
    radius: u32,
    is_raw: u32,
    eps: f32,
    footage: u32,
}

pub struct GpuProcessor {
    context: GpuContext,
    pipelines: Arc<GpuPipelines>,
    blur_params_buffer: wgpu::Buffer,
    light_cache: std::sync::Mutex<
        Option<(
            crate::rapid_light::LightJob,
            Arc<crate::rapid_light::LightMaps>,
        )>,
    >,

    high_precision_tile: std::sync::Mutex<Option<Arc<HighPrecisionTile>>>,
    tile_output_size: wgpu::Extent3d,
    adjustments_buffer: wgpu::Buffer,
    mask_cache: std::sync::Mutex<Option<MaskCache>>,
    pixelate_cache: std::sync::Mutex<Vec<(u64, Arc<GpuImageEntry>)>>,
    denoise_cache: std::sync::Mutex<Vec<(u64, Arc<GpuImageEntry>)>>,
    noise_profiles: std::sync::Mutex<Vec<(u64, Arc<crate::rapid_denoise::NoiseProfile>)>>,
    ping_pong_view: wgpu::TextureView,
    sharpness_blur_view: wgpu::TextureView,
    blur_source: std::sync::Mutex<Option<(u64, BlurParams)>>,
    guided_scratch:
        std::sync::Mutex<std::collections::HashMap<(&'static str, u32, u32), wgpu::TextureView>>,

    pub tile_output_texture: wgpu::Texture,
    pub tile_output_texture_view: wgpu::TextureView,
    full_image_size: wgpu::Extent3d,
    display_textures: std::sync::Mutex<Option<Arc<DisplayTextures>>>,
}

struct HighPrecisionTile {
    texture: wgpu::Texture,
    view: wgpu::TextureView,
}

struct MaskCache {
    width: u32,
    height: u32,
    layers: u32,
    key: u64,
    texture: wgpu::Texture,
    view: wgpu::TextureView,
}

pub enum RenderedPixels {
    U8(Vec<u8>),
    U16(Vec<u16>),
}

pub const GPU_IMAGE_CACHE_ENTRIES: usize = 2;
impl GpuProcessor {
    pub fn new(context: GpuContext, max_width: u32, max_height: u32) -> Result<Self, String> {
        let device = &context.device;
        let pipelines = Arc::clone(
            context
                .pipelines
                .get_or_init(|| Arc::new(GpuPipelines::new(device))),
        );

        let blur_params_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Blur Params Buffer"),
            size: std::mem::size_of::<BlurParams>() as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        let adjustments_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Adjustments Buffer"),
            size: std::mem::size_of::<AllAdjustments>() as u64,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        const TILE_SIZE: u32 = 2048;
        const TILE_OVERLAP: u32 = 128;

        let clamped_tile_width = max_width.min(TILE_SIZE + TILE_OVERLAP * 2);
        let clamped_tile_height = max_height.min(TILE_SIZE + TILE_OVERLAP * 2);

        let clamped_tile_size = wgpu::Extent3d {
            width: clamped_tile_width,
            height: clamped_tile_height,
            depth_or_array_layers: 1,
        };

        let full_image_size = wgpu::Extent3d {
            width: max_width,
            height: max_height,
            depth_or_array_layers: 1,
        };

        let reusable_texture_desc = wgpu::TextureDescriptor {
            label: None,
            size: clamped_tile_size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba16Float,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::STORAGE_BINDING,
            view_formats: &[],
        };

        let ping_pong_texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Ping Pong Texture"),
            ..reusable_texture_desc
        });
        let ping_pong_view = ping_pong_texture.create_view(&Default::default());

        let sharpness_blur_texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Sharpness Blur Texture"),
            ..reusable_texture_desc
        });
        let sharpness_blur_view = sharpness_blur_texture.create_view(&Default::default());

        let tile_output_texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Tile Output Texture"),
            size: clamped_tile_size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
        });
        let tile_output_texture_view = tile_output_texture.create_view(&Default::default());

        Ok(Self {
            context,
            pipelines,
            blur_params_buffer,
            light_cache: std::sync::Mutex::new(None),
            high_precision_tile: std::sync::Mutex::new(None),
            tile_output_size: clamped_tile_size,
            adjustments_buffer,
            mask_cache: std::sync::Mutex::new(None),
            pixelate_cache: std::sync::Mutex::new(Vec::new()),
            denoise_cache: std::sync::Mutex::new(Vec::new()),
            noise_profiles: std::sync::Mutex::new(Vec::new()),
            ping_pong_view,
            sharpness_blur_view,
            blur_source: std::sync::Mutex::new(None),
            guided_scratch: std::sync::Mutex::new(std::collections::HashMap::new()),
            tile_output_texture,
            tile_output_texture_view,
            full_image_size,
            display_textures: std::sync::Mutex::new(None),
        })
    }

    pub fn build_guided_coeffs(
        &self,
        input_view: &wgpu::TextureView,
        width: u32,
        height: u32,
        is_raw: u32,
        footage: bool,
        needs: GuidedNeeds,
    ) -> GuidedTextures {
        let device = &self.context.device;
        let queue = &self.context.queue;

        let short = width.min(height).max(1);
        let k = (GF_SHORT_EDGE as f32 / short as f32).min(1.0);
        let lw = ((width as f32 * k).round() as u32).max(1);
        let lh = ((height as f32 * k).round() as u32).max(1);
        let low_short = lw.min(lh) as f32;
        let tonal = needs.sharpen || needs.dehaze;
        let (hw, hh) = match needs.dehaze {
            true => (lw.div_ceil(HZ_DIV).max(1), lh.div_ceil(HZ_DIV).max(1)),
            false => (1, 1),
        };
        let hcw = hw.div_ceil(GF_COARSE_DIV).max(1);
        let hch = hh.div_ceil(GF_COARSE_DIV).max(1);

        let make_view = |label: &'static str, w: u32, h: u32| {
            device
                .create_texture(&wgpu::TextureDescriptor {
                    label: Some(label),
                    size: wgpu::Extent3d {
                        width: w,
                        height: h,
                        depth_or_array_layers: 1,
                    },
                    mip_level_count: 1,
                    sample_count: 1,
                    dimension: wgpu::TextureDimension::D2,
                    format: wgpu::TextureFormat::Rgba32Float,
                    usage: wgpu::TextureUsages::TEXTURE_BINDING
                        | wgpu::TextureUsages::STORAGE_BINDING,
                    view_formats: &[],
                })
                .create_view(&Default::default())
        };

        let make_params = |base_radius: f32, eps: f32, div: f32| {
            let radius = (base_radius * low_short / 1080.0 / div).ceil().max(1.0) as u32;
            device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("Guided Filter Params"),
                contents: bytemuck::bytes_of(&GfParams {
                    radius,
                    is_raw,
                    eps,
                    footage: footage as u32,
                }),
                usage: wgpu::BufferUsages::UNIFORM,
            })
        };

        let mut scratch = self
            .guided_scratch
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if !scratch.contains_key(&("GF Ping Pong", lw, lh)) {
            scratch.clear();
        }
        let mut reuse = |label: &'static str, w: u32, h: u32| {
            scratch
                .entry((label, w, h))
                .or_insert_with(|| make_view(label, w, h))
                .clone()
        };

        let moments = make_view("GF Moments", lw, lh);
        let tmp = reuse("GF Ping Pong", lw, lh);
        let blurred = match (tonal, needs.sharpen) {
            (false, _) => make_view("GF Blurred", 1, 1),
            (true, false) => make_view("GF Blurred", lw, lh),
            (true, true) => reuse("GF Blurred", lw, lh),
        };
        let ab = match needs.sharpen {
            true => make_view("GF Coeffs", lw, lh),
            false => reuse("GF Coeffs", lw, lh),
        };
        let tw = lw.div_ceil(TB_FINE_DIV).max(1);
        let th = lh.div_ceil(TB_FINE_DIV).max(1);
        let bw = lw.div_ceil(TB_BROAD_DIV).max(1);
        let bh = lh.div_ceil(TB_BROAD_DIV).max(1);
        let tb_luma = reuse("Tone Base Luma", tw, th);
        let mut tb_ping = reuse("Tone Base Ping", tw, th);
        let mut tb_pong = reuse("Tone Base Pong", tw, th);
        let tb_coarse = reuse("Tone Base Coarse", bw, bh);
        let tb_wide = reuse("Tone Base Wide", bw, bh);
        let tb_fit = reuse("Tone Base Fit", bw, bh);
        let hz_a = reuse("Haze Ping", hw, hh);
        let hz_b = reuse("Haze Pong", hw, hh);
        let hz_coarse = reuse("Haze Coarse", hcw, hch);
        drop(scratch);
        let haze = make_view("Haze Coeffs", hw, hh);
        let airlight = make_view("Haze Airlight", 3, 1);

        let params_tonal = make_params(GF_TONAL_RADIUS, GF_TONAL_EPS, 1.0);
        let params_tb_fine = make_params(TB_FINE_RADIUS, TB_FINE_RANGE, TB_FINE_DIV as f32);
        let params_tb_broad = make_params(TB_BROAD_RADIUS, 0.0, TB_BROAD_DIV as f32);
        let params_tb_clip = make_params(TB_CLIP_RADIUS, 0.0, TB_BROAD_DIV as f32);
        let params_hz_patch = make_params(HZ_PATCH_RADIUS, HZ_GF_EPS, HZ_DIV as f32);
        let params_hz_gf = make_params(HZ_GF_RADIUS, HZ_GF_EPS, HZ_DIV as f32);

        let mut encoder = device.create_command_encoder(&Default::default());

        let mut pass = |pipeline: &wgpu::ComputePipeline,
                        src_a: &wgpu::TextureView,
                        src_b: &wgpu::TextureView,
                        dst: &wgpu::TextureView,
                        params: &wgpu::Buffer,
                        (w, h): (u32, u32)| {
            let bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("Guided Filter BG"),
                layout: &self.pipelines.gf_bgl,
                entries: &[
                    wgpu::BindGroupEntry {
                        binding: 0,
                        resource: wgpu::BindingResource::TextureView(src_a),
                    },
                    wgpu::BindGroupEntry {
                        binding: 1,
                        resource: wgpu::BindingResource::TextureView(src_b),
                    },
                    wgpu::BindGroupEntry {
                        binding: 2,
                        resource: wgpu::BindingResource::TextureView(dst),
                    },
                    wgpu::BindGroupEntry {
                        binding: 3,
                        resource: params.as_entire_binding(),
                    },
                ],
            });
            let mut cpass = encoder.begin_compute_pass(&Default::default());
            cpass.set_pipeline(pipeline);
            cpass.set_bind_group(0, &bind_group, &[]);
            cpass.dispatch_workgroups(w.div_ceil(8), h.div_ceil(8), 1);
        };
        let fine = (lw, lh);
        let half = (hw, hh);

        pass(
            &self.pipelines.gf_downsample_pipeline,
            input_view,
            input_view,
            &moments,
            &params_tonal,
            fine,
        );
        if tonal {
            pass(
                &self.pipelines.gf_blur_h_pipeline,
                &moments,
                &moments,
                &tmp,
                &params_tonal,
                fine,
            );
            pass(
                &self.pipelines.gf_blur_v_pipeline,
                &tmp,
                &tmp,
                &blurred,
                &params_tonal,
                fine,
            );
            pass(
                &self.pipelines.gf_coeffs_pipeline,
                &blurred,
                &blurred,
                &ab,
                &params_tonal,
                fine,
            );
            pass(
                &self.pipelines.gf_blur_h_pipeline,
                &ab,
                &ab,
                &tmp,
                &params_tonal,
                fine,
            );
            pass(
                &self.pipelines.gf_blur_v_pipeline,
                &tmp,
                &tmp,
                &blurred,
                &params_tonal,
                fine,
            );
        }

        if needs.dehaze {
            pass(
                &self.pipelines.hz_downsample_pipeline,
                input_view,
                input_view,
                &hz_a,
                &params_hz_patch,
                half,
            );
            pass(
                &self.pipelines.gf_box_down_pipeline,
                &hz_a,
                &hz_a,
                &hz_coarse,
                &params_hz_patch,
                (hcw, hch),
            );
            pass(
                &self.pipelines.hz_airlight_pipeline,
                &hz_coarse,
                &hz_coarse,
                &airlight,
                &params_hz_patch,
                (1, 1),
            );
            pass(
                &self.pipelines.hz_min_h_pipeline,
                &hz_a,
                &airlight,
                &hz_b,
                &params_hz_patch,
                half,
            );
            pass(
                &self.pipelines.hz_min_v_pipeline,
                &hz_b,
                &hz_b,
                &hz_a,
                &params_hz_patch,
                half,
            );
            pass(
                &self.pipelines.hz_max_h_pipeline,
                &hz_a,
                &hz_a,
                &hz_b,
                &params_hz_patch,
                half,
            );
            pass(
                &self.pipelines.hz_max_v_pipeline,
                &hz_b,
                &hz_b,
                &hz_a,
                &params_hz_patch,
                half,
            );
            pass(
                &self.pipelines.gf_blur_h_pipeline,
                &hz_a,
                &hz_a,
                &hz_b,
                &params_hz_gf,
                half,
            );
            pass(
                &self.pipelines.gf_blur_v_pipeline,
                &hz_b,
                &hz_b,
                &hz_a,
                &params_hz_gf,
                half,
            );
            pass(
                &self.pipelines.hz_coeffs_pipeline,
                &hz_a,
                &hz_a,
                &hz_b,
                &params_hz_gf,
                half,
            );
            pass(
                &self.pipelines.gf_blur_h_pipeline,
                &hz_b,
                &hz_b,
                &hz_a,
                &params_hz_gf,
                half,
            );
            pass(
                &self.pipelines.gf_blur_v_pipeline,
                &hz_a,
                &hz_a,
                &haze,
                &params_hz_gf,
                half,
            );
        }

        pass(
            &self.pipelines.gf_box_down_pipeline,
            &moments,
            &moments,
            &tb_luma,
            &params_tb_fine,
            (tw, th),
        );
        pass(
            &self.pipelines.gf_blur_h_pipeline,
            &tb_luma,
            &tb_luma,
            &tb_ping,
            &params_tb_fine,
            (tw, th),
        );
        pass(
            &self.pipelines.gf_blur_v_pipeline,
            &tb_ping,
            &tb_ping,
            &tb_pong,
            &params_tb_fine,
            (tw, th),
        );
        for _ in 0..TB_FINE_ITERATIONS {
            pass(
                &self.pipelines.tb_bilateral_pipeline,
                &tb_luma,
                &tb_pong,
                &tb_ping,
                &params_tb_fine,
                (tw, th),
            );
            std::mem::swap(&mut tb_ping, &mut tb_pong);
        }
        pass(
            &self.pipelines.tb_refine_pipeline,
            &tb_pong,
            &moments,
            &tmp,
            &params_tb_fine,
            fine,
        );
        pass(
            &self.pipelines.tb_decimate_pipeline,
            &tmp,
            &tmp,
            &tb_coarse,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_box_down_pipeline,
            &tmp,
            &tmp,
            &tb_wide,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_blur_h_pipeline,
            &tb_wide,
            &tb_wide,
            &tb_fit,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_blur_v_pipeline,
            &tb_fit,
            &tb_fit,
            &tb_wide,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.tb_fit_pipeline,
            &tb_wide,
            &tb_wide,
            &tb_fit,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_blur_h_pipeline,
            &tb_fit,
            &tb_fit,
            &tb_wide,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_blur_v_pipeline,
            &tb_wide,
            &tb_wide,
            &tb_fit,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.tb_merge_pipeline,
            &tb_fit,
            &tb_coarse,
            &tb_wide,
            &params_tb_broad,
            (bw, bh),
        );
        pass(
            &self.pipelines.tb_pack_pipeline,
            &tb_wide,
            &tmp,
            &ab,
            &params_tb_broad,
            fine,
        );
        pass(
            &self.pipelines.tb_tone_pipeline,
            &tb_fit,
            &ab,
            &tmp,
            &params_tb_broad,
            fine,
        );
        pass(
            &self.pipelines.tb_peak_pipeline,
            &tb_coarse,
            &tb_coarse,
            &airlight,
            &params_tb_broad,
            (1, 1),
        );
        pass(
            &self.pipelines.tb_clip_pipeline,
            &tb_coarse,
            &airlight,
            &tb_wide,
            &params_tb_clip,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_blur_h_pipeline,
            &tb_wide,
            &tb_wide,
            &tb_fit,
            &params_tb_clip,
            (bw, bh),
        );
        pass(
            &self.pipelines.gf_blur_v_pipeline,
            &tb_fit,
            &tb_fit,
            &tb_wide,
            &params_tb_clip,
            (bw, bh),
        );
        pass(
            &self.pipelines.tb_stamp_pipeline,
            &tmp,
            &tb_wide,
            &moments,
            &params_tb_broad,
            fine,
        );
        if needs.sharpen {
            pass(
                &self.pipelines.sh_level_pipeline,
                input_view,
                input_view,
                &tmp,
                &params_tonal,
                fine,
            );
            pass(
                &self.pipelines.sh_band_pipeline,
                &tmp,
                &blurred,
                &ab,
                &params_tonal,
                fine,
            );
        }

        queue.submit(Some(encoder.finish()));
        GuidedTextures {
            coeffs: if needs.sharpen { ab } else { blurred },
            tone_base: moments,
            haze,
            airlight,
        }
    }

    pub fn mask_view(
        &self,
        mask_bitmaps: &[ImageBuffer<Luma<u8>, Vec<u8>>],
        width: u32,
        height: u32,
        cache_key: Option<u64>,
    ) -> wgpu::TextureView {
        if mask_bitmaps.is_empty() {
            return self.pipelines.dummy_mask_view.clone();
        }

        let device = &self.context.device;
        let queue = &self.context.queue;
        let layers = mask_bitmaps.len().clamp(2, MAX_MASKS) as u32;
        let buffer_size = (width as usize) * (height as usize) * (layers as usize);

        let mut cache = self.mask_cache.lock().unwrap_or_else(|e| e.into_inner());
        if let (Some(c), Some(key)) = (cache.as_ref(), cache_key)
            && c.width == width
            && c.height == height
            && c.layers == layers
            && c.key == key
        {
            return c.view.clone();
        }

        let mut data = Vec::with_capacity(buffer_size);
        for mask_bitmap in mask_bitmaps.iter().take(MAX_MASKS) {
            data.extend_from_slice(mask_bitmap.as_raw());
        }
        data.resize(buffer_size, 0);

        let size = wgpu::Extent3d {
            width,
            height,
            depth_or_array_layers: layers,
        };
        let reusable = cache_key.and_then(|_| {
            cache
                .take()
                .filter(|c| c.width == width && c.height == height && c.layers == layers)
        });
        let texture = match reusable {
            Some(c) => {
                queue.write_texture(
                    c.texture.as_image_copy(),
                    &data,
                    wgpu::TexelCopyBufferLayout {
                        offset: 0,
                        bytes_per_row: Some(width),
                        rows_per_image: Some(height),
                    },
                    size,
                );
                c.texture
            }
            None => device.create_texture_with_data(
                queue,
                &wgpu::TextureDescriptor {
                    label: Some("Full Mask Texture Array"),
                    size,
                    mip_level_count: 1,
                    sample_count: 1,
                    dimension: wgpu::TextureDimension::D2,
                    format: wgpu::TextureFormat::R8Unorm,
                    usage: wgpu::TextureUsages::TEXTURE_BINDING
                        | wgpu::TextureUsages::COPY_DST
                        | wgpu::TextureUsages::COPY_SRC,
                    view_formats: &[],
                },
                TextureDataOrder::MipMajor,
                &data,
            ),
        };
        let view = texture.create_view(&wgpu::TextureViewDescriptor {
            dimension: Some(wgpu::TextureViewDimension::D2Array),
            ..Default::default()
        });
        if let Some(key) = cache_key {
            *cache = Some(MaskCache {
                width,
                height,
                layers,
                key,
                texture,
                view: view.clone(),
            });
        }
        view
    }

    fn noise_profile(
        &self,
        input: &GpuImageEntry,
    ) -> Result<Arc<crate::rapid_denoise::NoiseProfile>, String> {
        let key = match input.footage {
            true => input.noise_key,
            false => input.id,
        };
        let mut profiles = self
            .noise_profiles
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some((_, profile)) = profiles.iter().find(|(k, _)| *k == key) {
            return Ok(Arc::clone(profile));
        }
        let profile = Arc::new(crate::rapid_denoise::estimate(
            &self.context,
            &input.texture_view,
            (input.width, input.height),
            input.is_raw == 1,
        )?);
        if profiles.len() >= GPU_IMAGE_CACHE_ENTRIES {
            profiles.remove(0);
        }
        profiles.push((key, Arc::clone(&profile)));
        Ok(profile)
    }

    pub fn denoised(
        &self,
        input: &GpuImageEntry,
        request: &RenderRequest,
        mask_view: &wgpu::TextureView,
    ) -> Result<Option<Arc<GpuImageEntry>>, String> {
        let layers =
            (request.mask_bitmaps.len() as u32).min(mask_view.texture().depth_or_array_layers());
        let Some(denoise) = crate::rapid_denoise::Denoise::new(&request.adjustments, layers)
        else {
            return Ok(None);
        };
        let mask_key = match denoise.masked() {
            true => request.mask_cache_key,
            false => Some(0),
        };
        let key = mask_key
            .map(|mask_key| denoise.cache_key(input.id, mask_key));
        let mut cache = self.denoise_cache.lock().unwrap_or_else(|e| e.into_inner());
        if let Some((_, entry)) = key.and_then(|key| cache.iter().find(|(k, _)| *k == key)) {
            return Ok(Some(Arc::clone(entry)));
        }
        // CRS: a driver that refuses noise reduction's pipelines loses the device; then it is left out.
        if !crate::render::denoise_supported() {
            return Ok(None);
        }
        let profile = self.noise_profile(input)?;
        if !profile.usable() {
            return Ok(None);
        }
        let size = (input.width, input.height);
        let output =
            crate::rapid_compute::encode(&self.context, |enc| denoise.encode(
                    enc,
                    &input.texture_view,
                    size,
                    input.scale,
                    input.is_raw == 1,
                    mask_view,
                    &profile,
                ))?;
        let entry = Arc::new(GpuImageEntry {
            id: NEXT_GPU_IMAGE_ID.fetch_add(1, Ordering::Relaxed),
            texture: output.texture.clone(),
            texture_view: output.view.clone(),
            guided: input.guided.clone(),
            is_raw: input.is_raw,
            footage: input.footage,
            width: input.width,
            height: input.height,
            scale: input.scale,
            noise_key: input.noise_key,
        });
        if let Some(key) = key {
            if cache.len() >= GPU_IMAGE_CACHE_ENTRIES {
                cache.remove(0);
            }
            cache.push((key, Arc::clone(&entry)));
        }
        Ok(Some(entry))
    }

    pub fn pixelated(
        &self,
        input: &GpuImageEntry,
        request: &RenderRequest,
        mask_view: &wgpu::TextureView,
    ) -> Result<Option<Arc<GpuImageEntry>>, String> {
        let layers =
            (request.mask_bitmaps.len() as u32).min(mask_view.texture().depth_or_array_layers());
        let size = (input.width, input.height);
        let Some(pixelation) =
            crate::rapid_pixelate::Pixelation::new(&request.adjustments, size, layers)
        else {
            return Ok(None);
        };
        let key = request
            .mask_cache_key
            .map(|mask_key| pixelation.cache_key(input.id, mask_key));
        let mut cache = self
            .pixelate_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some((_, entry)) = key.and_then(|key| cache.iter().find(|(k, _)| *k == key)) {
            return Ok(Some(Arc::clone(entry)));
        }
        let output = crate::rapid_compute::encode(&self.context, |enc| {
            pixelation.encode(enc, &input.texture_view, size, mask_view)
        })?;
        let entry = Arc::new(GpuImageEntry {
            id: NEXT_GPU_IMAGE_ID.fetch_add(1, Ordering::Relaxed),
            texture: output.texture.clone(),
            texture_view: output.view.clone(),
            guided: Default::default(),
            is_raw: input.is_raw,
            footage: input.footage,
            width: input.width,
            height: input.height,
            scale: input.scale,
            noise_key: input.noise_key,
        });
        if let Some(key) = key {
            if cache.len() >= GPU_IMAGE_CACHE_ENTRIES {
                cache.remove(0);
            }
            cache.push((key, Arc::clone(&entry)));
        }
        Ok(Some(entry))
    }

    fn aces_pipeline(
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
    ) -> wgpu::ComputePipeline {
        let (generic, shader, layout) = if precision.is_high() {
            let hp = self.high_precision_pipeline(precision);
            (&hp.pipeline, &hp.shader, &hp.layout)
        } else {
            (
                &self.pipelines.main_pipeline,
                &self.pipelines.main_shader_module,
                &self.pipelines.main_pipeline_layout,
            )
        };
        let aces_variant = aces.then(|| self.aces_pipeline(precision, layout));
        let (generic, shader) = aces_variant
            .as_ref()
            .map_or((generic, shader), |(pipeline, shader)| (pipeline, shader));
        if features == ALL_SHADER_FEATURES {
            return generic.clone();
        }

        // The features use the low bits only.
        let key = (precision, features | (aces as u32) << 31);
        let mut pipelines = self
            .pipelines
            .specialized_pipelines
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        match pipelines.get(&key) {
            Some(Some(pipeline)) => return pipeline.clone(),
            Some(None) => return generic.clone(),
            None => {}
        }
        pipelines.insert(key, None);
        drop(pipelines);

        let device = self.context.device.clone();
        let shader = shader.clone();
        let layout = layout.clone();
        let specialized_pipelines = Arc::clone(&self.pipelines.specialized_pipelines);
        std::thread::spawn(move || {
            let mut constants = vec![("FEATURES", features as f64)];
            if precision.is_high() {
                constants.push(("HIGH_PRECISION_OUTPUT", 1.0));
            }
            let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some("Specialized Compute Pipeline"),
                layout: Some(&layout),
                module: &shader,
                entry_point: Some("main"),
                compilation_options: wgpu::PipelineCompilationOptions {
                    constants: &constants,
                    ..Default::default()
                },
                cache: crate::render::pipeline_cache(),
            });
            specialized_pipelines
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(key, Some(pipeline));
        });
        generic.clone()
    }

    pub fn display_textures(&self, format: wgpu::TextureFormat) -> Arc<DisplayTextures> {
        let mut textures = self
            .display_textures
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some(existing) = textures.as_ref().filter(|t| t.format == format) {
            return Arc::clone(existing);
        }
        let descriptor = |label| wgpu::TextureDescriptor {
            label: Some(label),
            size: self.full_image_size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            usage: wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::COPY_DST
                | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
        };
        let device = &self.context.device;
        let working_texture = device.create_texture(&descriptor("Working Output Texture"));
        let output_texture = device.create_texture(&descriptor("Full Output Texture"));
        let output_texture_view = output_texture.create_view(&Default::default());
        let created = Arc::new(DisplayTextures {
            format,
            working_texture,
            output_texture,
            output_texture_view,
        });
        *textures = Some(Arc::clone(&created));
        created
    }

    fn high_precision_pipeline(&self, precision: RenderOutputPrecision) -> &HighPrecisionPipeline {
        let slot = if precision == RenderOutputPrecision::SixteenBit {
            &self.pipelines.sixteen_bit_pipeline
        } else {
            &self.pipelines.float_pipeline
        };
        slot.get_or_init(|| {
            let device = &self.context.device;
            let mut entries = self.pipelines.main_bgl_entries.clone();
            entries[1].ty = wgpu::BindingType::StorageTexture {
                access: wgpu::StorageTextureAccess::WriteOnly,
                format: precision.texture_format(),
                view_dimension: wgpu::TextureViewDimension::D2,
            };
            let bgl = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
                label: Some("High Precision Main BGL"),
                entries: &entries,
            });
            let layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
                label: Some("High Precision Pipeline Layout"),
                bind_group_layouts: &[Some(&bgl)],
                immediate_size: 0,
            });
            let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
                label: Some("High Precision Image Processing Shader"),
                source: wgpu::ShaderSource::Wgsl(output_shader_source(precision, false).into()),
            });
            let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some("High Precision Compute Pipeline"),
                layout: Some(&layout),
                module: &shader,
                entry_point: Some("main"),
                compilation_options: wgpu::PipelineCompilationOptions {
                    constants: &[("HIGH_PRECISION_OUTPUT", 1.0)],
                    ..Default::default()
                },
                cache: crate::render::pipeline_cache(),
            });
            HighPrecisionPipeline {
                bgl,
                pipeline,
                shader,
                layout,
            }
        })
    }

    fn hsl_probe_pipeline(&self) -> &wgpu::ComputePipeline {
        self.pipelines.hsl_probe_pipeline.get_or_init(|| {
            self.context
                .device
                .create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                    label: Some("HSL Probe Pipeline"),
                    layout: Some(&self.pipelines.main_pipeline_layout),
                    module: &self.pipelines.main_shader_module,
                    entry_point: Some("main"),
                    compilation_options: wgpu::PipelineCompilationOptions {
                        constants: &[("HSL_PROBE", 1.0)],
                        ..Default::default()
                    },
                    cache: crate::render::pipeline_cache(),
                })
        })
    }

    fn high_precision_tile(&self, format: wgpu::TextureFormat) -> Arc<HighPrecisionTile> {
        let mut tile = self
            .high_precision_tile
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some(existing) = tile.as_ref().filter(|t| t.texture.format() == format) {
            return Arc::clone(existing);
        }
        *tile = None;
        let texture = self
            .context
            .device
            .create_texture(&wgpu::TextureDescriptor {
                label: Some("High Precision Tile Output Texture"),
                size: self.tile_output_size,
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format,
                usage: wgpu::TextureUsages::TEXTURE_BINDING
                    | wgpu::TextureUsages::STORAGE_BINDING
                    | wgpu::TextureUsages::COPY_SRC,
                view_formats: &[],
            });
        let view = texture.create_view(&Default::default());
        let created = Arc::new(HighPrecisionTile { texture, view });
        *tile = Some(Arc::clone(&created));
        created
    }

    fn light_maps(
        &self,
        input: &GpuImageEntry,
        job: crate::rapid_light::LightJob,
    ) -> Result<Arc<crate::rapid_light::LightMaps>, String> {
        let mut cache = self.light_cache.lock().unwrap_or_else(|e| e.into_inner());
        if let Some((key, maps)) = cache.as_ref()
            && *key == job
        {
            return Ok(Arc::clone(maps));
        }
        *cache = None;
        let maps = Arc::new(crate::rapid_light::render(
            &self.context,
            &input.texture_view,
            (input.width, input.height),
            &job,
        )?);
        *cache = Some((job, Arc::clone(&maps)));
        Ok(maps)
    }

    pub fn run(
        &self,
        input: &GpuImageEntry,
        mask_texture_view: &wgpu::TextureView,
        mut request: RenderRequest,
        output_to_display: bool,
        output_precision: RenderOutputPrecision,
    ) -> Result<(RenderedPixels, u32, u32, u32, u32), String> {
        if request.lut.is_none() {
            request.adjustments.global.has_lut = 0;
        }
        request.adjustments.global.texel_scale = input.scale;
        let input_texture_view = &input.texture_view;
        let features = shader_features(&request.adjustments);
        let guided = (features & F_GUIDED != 0)
            .then(|| self.guided_for(input, guided_needs(&request.adjustments)));
        let dummy = &self.pipelines.dummy_blur_view;
        let gf_coeffs_view = guided.as_ref().map_or(dummy, |textures| &textures.coeffs);
        let tone_base_view = guided.as_ref().map_or(dummy, |textures| &textures.tone_base);
        let haze_view = guided.as_ref().map_or(dummy, |textures| &textures.haze);
        let airlight_view = guided.as_ref().map_or(dummy, |textures| &textures.airlight);
        let (width, height) = (input.width, input.height);
        let device = &self.context.device;
        let queue = &self.context.queue;
        let scale = (width.min(height) as f32) / 1080.0;
        const MAX_MASK_BINDINGS: u32 = 1;

        let display_textures =
            output_to_display.then(|| self.display_textures(output_precision.texture_format()));

        let high_precision_tile = output_precision
            .is_high()
            .then(|| self.high_precision_tile(output_precision.texture_format()));
        let output_pipeline = if request.hsl_probe {
            self.hsl_probe_pipeline().clone()
        } else {
            self.main_pipeline_for(
                output_precision,
                features,
                request.adjustments.crs_output() == 2,
            )
        };
        let (output_bgl, output_tile_texture, output_tile_view, bytes_per_pixel) =
            if let Some(high_precision_tile) = &high_precision_tile {
                let hp = self.high_precision_pipeline(output_precision);
                (
                    &hp.bgl,
                    &high_precision_tile.texture,
                    &high_precision_tile.view,
                    8,
                )
            } else {
                (
                    &self.pipelines.main_bgl,
                    &self.tile_output_texture,
                    &self.tile_output_texture_view,
                    4,
                )
            };

        let bounds = request.roi.unwrap_or(Roi {
            x: 0,
            y: 0,
            width,
            height,
        });
        let out_width = bounds.width;
        let out_height = bounds.height;
        let lut_texture_view = match &request.lut {
            Some(lut) => crate::rapid_compute::lut_view(&self.context, lut),
            None => self.pipelines.dummy_lut_view.clone(),
        };

        let adjustments = request.adjustments;
        let light = match crate::rapid_light::LightJob::new(input.id, &adjustments) {
            Some(job) => Some(self.light_maps(input, job)?),
            None => None,
        };
        let light_view = |pick: fn(
            &crate::rapid_light::LightMaps,
        ) -> Option<&crate::rapid_compute::Slot>| {
            light
                .as_deref()
                .and_then(pick)
                .map_or(&self.pipelines.dummy_blur_view, |slot| &slot.view)
        };

        const TILE_SIZE: u32 = 2048;
        const TILE_OVERLAP: u32 = 128;

        let output_len = if output_to_display {
            0
        } else {
            (out_width * out_height * 4) as usize
        };
        let mut final_pixels = if output_precision.is_high() {
            RenderedPixels::U16(vec![0u16; output_len])
        } else {
            RenderedPixels::U8(vec![0u8; output_len])
        };

        let start_tile_x = bounds.x / TILE_SIZE;
        let start_tile_y = bounds.y / TILE_SIZE;
        let end_tile_x = (bounds.x + bounds.width).div_ceil(TILE_SIZE);
        let end_tile_y = (bounds.y + bounds.height).div_ceil(TILE_SIZE);

        for tile_y in start_tile_y..end_tile_y {
            for tile_x in start_tile_x..end_tile_x {
                let x_start_unclamped = tile_x * TILE_SIZE;
                let y_start_unclamped = tile_y * TILE_SIZE;

                let x_start = x_start_unclamped.max(bounds.x);
                let y_start = y_start_unclamped.max(bounds.y);
                let x_end = (x_start_unclamped + TILE_SIZE)
                    .min(bounds.x + bounds.width)
                    .min(width);
                let y_end = (y_start_unclamped + TILE_SIZE)
                    .min(bounds.y + bounds.height)
                    .min(height);

                let tile_width = x_end - x_start;
                let tile_height = y_end - y_start;

                let input_x_start = (x_start as i32 - TILE_OVERLAP as i32).max(0) as u32;
                let input_y_start = (y_start as i32 - TILE_OVERLAP as i32).max(0) as u32;
                let input_x_end = (x_end + TILE_OVERLAP).min(width);
                let input_y_end = (y_end + TILE_OVERLAP).min(height);
                let input_width = input_x_end - input_x_start;
                let input_height = input_y_end - input_y_start;

                let run_blur = |base_radius: f32, output_view: &wgpu::TextureView| -> bool {
                    let radius = (base_radius * scale).ceil().max(1.0) as u32;
                    if radius == 0 {
                        return false;
                    }

                    let params = BlurParams {
                        radius,
                        tile_offset_x: input_x_start,
                        tile_offset_y: input_y_start,
                        input_width,
                        input_height,
                        _pad1: 0,
                        _pad2: 0,
                        _pad3: 0,
                    };

                    let source = Some((input.id, params));
                    if *self.blur_source.lock().unwrap_or_else(|e| e.into_inner()) == source {
                        return true;
                    }

                    queue.write_buffer(&self.blur_params_buffer, 0, bytemuck::bytes_of(&params));

                    let mut blur_encoder = device.create_command_encoder(&Default::default());

                    let h_blur_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
                        label: Some("H-Blur BG"),
                        layout: &self.pipelines.blur_bgl,
                        entries: &[
                            wgpu::BindGroupEntry {
                                binding: 0,
                                resource: wgpu::BindingResource::TextureView(input_texture_view),
                            },
                            wgpu::BindGroupEntry {
                                binding: 1,
                                resource: wgpu::BindingResource::TextureView(&self.ping_pong_view),
                            },
                            wgpu::BindGroupEntry {
                                binding: 2,
                                resource: self.blur_params_buffer.as_entire_binding(),
                            },
                        ],
                    });

                    let direct = radius <= DIRECT_BLUR_MAX_RADIUS;

                    {
                        let mut cpass = blur_encoder.begin_compute_pass(&Default::default());
                        cpass.set_pipeline(if direct {
                            &self.pipelines.h_blur_direct_pipeline
                        } else {
                            &self.pipelines.h_blur_pipeline
                        });
                        cpass.set_bind_group(0, &h_blur_bg, &[]);
                        cpass.dispatch_workgroups(
                            input_width.div_ceil(BLUR_H_GROUP_WIDTH),
                            input_height,
                            1,
                        );
                    }

                    let v_blur_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
                        label: Some("V-Blur BG"),
                        layout: &self.pipelines.blur_bgl,
                        entries: &[
                            wgpu::BindGroupEntry {
                                binding: 0,
                                resource: wgpu::BindingResource::TextureView(&self.ping_pong_view),
                            },
                            wgpu::BindGroupEntry {
                                binding: 1,
                                resource: wgpu::BindingResource::TextureView(output_view),
                            },
                            wgpu::BindGroupEntry {
                                binding: 2,
                                resource: self.blur_params_buffer.as_entire_binding(),
                            },
                        ],
                    });

                    {
                        let mut cpass = blur_encoder.begin_compute_pass(&Default::default());
                        cpass.set_bind_group(0, &v_blur_bg, &[]);
                        if direct {
                            cpass.set_pipeline(&self.pipelines.v_blur_direct_pipeline);
                            cpass.dispatch_workgroups(input_width, input_height.div_ceil(256), 1);
                        } else {
                            cpass.set_pipeline(&self.pipelines.v_blur_pipeline);
                            cpass.dispatch_workgroups(
                                input_width.div_ceil(BLUR_V_GROUP_SIZE.0),
                                input_height.div_ceil(BLUR_V_GROUP_SIZE.1),
                                1,
                            );
                        }
                    }

                    queue.submit(Some(blur_encoder.finish()));
                    *self.blur_source.lock().unwrap_or_else(|e| e.into_inner()) = source;
                    true
                };

                let need_sharpen = adjustments.global.sharpness != 0.0
                    || adjustments
                        .mask_adjustments
                        .iter()
                        .take(adjustments.mask_count as usize)
                        .any(|m| m.sharpness != 0.0);

                let need_grain_softness = adjustments.global.grain_softness > 0.0;
                let did_create_sharpness_blur = (need_sharpen || need_grain_softness)
                    && run_blur(1.0, &self.sharpness_blur_view);

                let mut main_encoder = device.create_command_encoder(&Default::default());

                let mut tile_adjustments = adjustments;
                tile_adjustments.tile_offset_x = input_x_start;
                tile_adjustments.tile_offset_y = input_y_start;
                queue.write_buffer(
                    &self.adjustments_buffer,
                    0,
                    bytemuck::bytes_of(&tile_adjustments),
                );

                let mut bind_group_entries = vec![
                    wgpu::BindGroupEntry {
                        binding: 0,
                        resource: wgpu::BindingResource::TextureView(input_texture_view),
                    },
                    wgpu::BindGroupEntry {
                        binding: 1,
                        resource: wgpu::BindingResource::TextureView(output_tile_view),
                    },
                    wgpu::BindGroupEntry {
                        binding: 2,
                        resource: self.adjustments_buffer.as_entire_binding(),
                    },
                ];
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 3,
                    resource: wgpu::BindingResource::TextureView(mask_texture_view),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 3 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(&lut_texture_view),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 4 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::Sampler(&self.pipelines.lut_sampler),
                });

                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 5 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(if did_create_sharpness_blur {
                        &self.sharpness_blur_view
                    } else {
                        &self.pipelines.dummy_blur_view
                    }),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 8 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(light_view(|maps| {
                        maps.bloom.as_ref()
                    })),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 9 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(light_view(|maps| {
                        maps.flare.as_ref()
                    })),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 10 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::Sampler(&self.pipelines.light_sampler),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 11 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(gf_coeffs_view),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 12 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(tone_base_view),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 13 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(haze_view),
                });
                bind_group_entries.push(wgpu::BindGroupEntry {
                    binding: 14 + MAX_MASK_BINDINGS,
                    resource: wgpu::BindingResource::TextureView(airlight_view),
                });

                let bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
                    label: Some("Tile Bind Group"),
                    layout: output_bgl,
                    entries: &bind_group_entries,
                });

                {
                    let mut compute_pass = main_encoder.begin_compute_pass(&Default::default());
                    compute_pass.set_pipeline(&output_pipeline);
                    compute_pass.set_bind_group(0, &bind_group, &[]);
                    compute_pass.dispatch_workgroups(
                        input_width.div_ceil(8),
                        input_height.div_ceil(8),
                        1,
                    );
                }

                let crop_x_start = x_start - input_x_start;
                let crop_y_start = y_start - input_y_start;

                if let Some(display_textures) = &display_textures {
                    main_encoder.copy_texture_to_texture(
                        wgpu::TexelCopyTextureInfo {
                            texture: output_tile_texture,
                            mip_level: 0,
                            origin: wgpu::Origin3d {
                                x: crop_x_start,
                                y: crop_y_start,
                                z: 0,
                            },
                            aspect: wgpu::TextureAspect::All,
                        },
                        wgpu::TexelCopyTextureInfo {
                            texture: &display_textures.working_texture,
                            mip_level: 0,
                            origin: wgpu::Origin3d {
                                x: x_start,
                                y: y_start,
                                z: 0,
                            },
                            aspect: wgpu::TextureAspect::All,
                        },
                        wgpu::Extent3d {
                            width: tile_width,
                            height: tile_height,
                            depth_or_array_layers: 1,
                        },
                    );
                }

                queue.submit(Some(main_encoder.finish()));

                if !output_to_display {
                    let processed_tile_data = read_texture_data_roi(
                        device,
                        queue,
                        output_tile_texture,
                        wgpu::Origin3d {
                            x: crop_x_start,
                            y: crop_y_start,
                            z: 0,
                        },
                        wgpu::Extent3d {
                            width: tile_width,
                            height: tile_height,
                            depth_or_array_layers: 1,
                        },
                        bytes_per_pixel,
                    )?;

                    match &mut final_pixels {
                        RenderedPixels::U8(final_pixels) => {
                            for row in 0..tile_height {
                                let final_y = y_start + row - bounds.y;
                                let final_x = x_start - bounds.x;
                                let final_row_offset = (final_y * out_width + final_x) as usize * 4;
                                let source_row_offset = (row * tile_width) as usize * 4;
                                let copy_bytes = (tile_width * 4) as usize;

                                final_pixels[final_row_offset..final_row_offset + copy_bytes]
                                    .copy_from_slice(
                                        &processed_tile_data
                                            [source_row_offset..source_row_offset + copy_bytes],
                                    );
                            }
                        }
                        RenderedPixels::U16(final_pixels) => {
                            for row in 0..tile_height {
                                let final_y = y_start + row - bounds.y;
                                let final_x = x_start - bounds.x;
                                let final_row_offset = (final_y * out_width + final_x) as usize * 4;
                                let source_pixel_offset = (row * tile_width) as usize;

                                for sample in 0..(tile_width as usize * 4) {
                                    let source_byte_offset = (source_pixel_offset * 4 + sample) * 2;
                                    final_pixels[final_row_offset + sample] = u16::from_ne_bytes([
                                        processed_tile_data[source_byte_offset],
                                        processed_tile_data[source_byte_offset + 1],
                                    ]);
                                }
                            }
                        }
                    }
                }
            }
        }

        Ok((final_pixels, out_width, out_height, bounds.x, bounds.y))
    }
}

pub struct DisplayTextures {
    pub format: wgpu::TextureFormat,
    pub working_texture: wgpu::Texture,
    pub output_texture: wgpu::Texture,
    pub output_texture_view: wgpu::TextureView,
}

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
