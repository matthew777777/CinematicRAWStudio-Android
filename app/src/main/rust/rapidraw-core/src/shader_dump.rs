// SPDX-License-Identifier: AGPL-3.0-or-later
//! Writes the noise-reduction pipelines as SPIR-V, one file per entry point,
//! with the options wgpu 29 uses on Vulkan, for vendors' offline compilers:
//! CRS_SHADER_DUMP=dir cargo test --features gpu shader_dump
use naga::back::spv;

#[test]
fn shader_dump() {
    let Ok(dir) = std::env::var("CRS_SHADER_DUMP") else { return };
    let source = crate::color_space::with_shader_prelude(&format!("{}\n{}",
        include_str!("generated/shaders/denoise.wgsl"), include_str!("generated/shaders/compute_common.wgsl")));
    let module = naga::front::wgsl::parse_str(&source).expect("WGSL");
    let checks = naga::proc::BoundsCheckPolicies { index: naga::proc::BoundsCheckPolicy::Restrict,
        buffer: naga::proc::BoundsCheckPolicy::Restrict, image_load: naga::proc::BoundsCheckPolicy::Restrict,
        binding_array: naga::proc::BoundsCheckPolicy::Unchecked };
    let options = spv::Options { lang_version: (1, 3), flags: spv::WriterFlags::ADJUST_COORDINATE_SPACE | spv::WriterFlags::LABEL_VARYINGS,
        bounds_check_policies: checks, zero_initialize_workgroup_memory: spv::ZeroInitializeWorkgroupMemoryMode::None,
        force_loop_bounding: true, ..Default::default() };
    std::fs::create_dir_all(&dir).unwrap();
    // Offline compilers take the entry point named "main".
    for name in module.entry_points.iter().map(|e| e.name.clone()).collect::<Vec<_>>() {
        let mut single = module.clone();
        single.entry_points.retain(|e| e.name == name);
        single.entry_points[0].name = "main".into();
        let info = naga::valid::Validator::new(naga::valid::ValidationFlags::all(), naga::valid::Capabilities::all())
            .validate(&single).expect("valid");
        let words = spv::write_vec(&single, &info, &options,
            Some(&spv::PipelineOptions { shader_stage: naga::ShaderStage::Compute, entry_point: "main".into() })).expect("SPIR-V");
        std::fs::write(format!("{dir}/{name}.spv"), bytemuck::cast_slice(&words)).unwrap();
    }
}
