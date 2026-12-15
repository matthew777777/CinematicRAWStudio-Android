// SPDX-License-Identifier: GPL-3.0-or-later
// Dispatch adapter only. The arithmetic is the pinned GLSL in assets/dualgreen.
use crate::render::GpuContext;

/// Size-independent pipelines, compiled once per device and shared by every
/// session (see GpuContext::demosaic_pipelines).
pub struct DualGreenPipelines {
    green: wgpu::ComputePipeline,
    moire: wgpu::ComputePipeline,
    colour: wgpu::ComputePipeline,
}
impl DualGreenPipelines {
    pub fn new(device: &wgpu::Device, cache: Option<&wgpu::PipelineCache>) -> Self {
        let make_pipeline=|name,bytes: &'static [u8]| {
            let module=device.create_shader_module(wgpu::ShaderModuleDescriptor { label:Some(name),source:wgpu::util::make_spirv(bytes) });
            device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor { label:Some(name),layout:None,module:&module,
                entry_point:Some("main"),compilation_options:Default::default(),cache })
        };
        Self {
            green: make_pipeline("DualGreen green",include_bytes!("../../../assets/dualgreen/green.spv")),
            moire: make_pipeline("DualGreen moire guard",include_bytes!("../../../assets/dualgreen/moire.spv")),
            colour: make_pipeline("DualGreen colour",include_bytes!("../../../assets/dualgreen/camera.spv")),
        }
    }
}

pub struct DualGreenPipeline {
    pipelines: std::sync::Arc<DualGreenPipelines>,
    codes: wgpu::Buffer,
    params: wgpu::Buffer,
    greens: wgpu::Buffer,
    width: u32,
    height: u32,
}
impl DualGreenPipeline {
    pub fn new(context: &GpuContext,width: u32,height: u32) -> Result<Self,String> {
        if width<8 || height<8 || width%2!=0 || height%2!=0 { return Err("Demosaic requires even dimensions of at least 8 pixels".into()); }
        let device=&context.device;
        let pipelines=context.demosaic_pipelines.get_or_init(||std::sync::Arc::new(DualGreenPipelines::new(device,context.pipeline_cache.as_deref()))).clone();
        let buffer=|label,size,usage|device.create_buffer(&wgpu::BufferDescriptor { label:Some(label),size,usage,mapped_at_creation:false });
        let codes=buffer("Packed sensor samples",u64::from(width)*u64::from(height)*2,wgpu::BufferUsages::STORAGE|wgpu::BufferUsages::COPY_DST);
        let params=buffer("DualGreen parameters",192,wgpu::BufferUsages::STORAGE|wgpu::BufferUsages::COPY_DST);
        // Green plane (two halves per word), then two words per 8x8 block each
        // for the moire statistics and the resulting guard.
        let plane=u64::from(width.div_ceil(2))*u64::from(height);
        let blocks=u64::from(width.div_ceil(8))*u64::from(height.div_ceil(8));
        let greens=buffer("DualGreen planes",(plane+4*blocks)*4,wgpu::BufferUsages::STORAGE);
        Ok(Self {pipelines,codes,params,greens,width,height})
    }
    pub fn run(&self,context: &GpuContext,words: &[u16],channels: [i32;4],levels: [f32;4],white: f32,output: &wgpu::Texture) -> Result<(),String> {
        if words.len()!=self.width as usize*self.height as usize || channels.iter().copied().collect::<std::collections::BTreeSet<_>>()!=[0,1,2,3].into_iter().collect()
            || levels.iter().any(|v|!v.is_finite()) || !white.is_finite() { return Err("Invalid Bayer source parameters".into()); }
        let mut params=[0u32;48];
        params[0]=self.width;params[1]=self.height;
        for i in 0..4 { params[4+i]=channels[i] as u32;
            // f32 normalization, folded into one multiply-add per sample.
            let inv=1.0f32/(white-levels[i]).max(1.0);
            params[8+i]=(-levels[i]*inv).to_bits();params[12+i]=inv.to_bits();
        }
        params[16]=self.width;params[18]=self.width;params[19]=self.height;
        context.queue.write_buffer(&self.codes,0,bytemuck::cast_slice(words));
        context.queue.write_buffer(&self.params,0,bytemuck::cast_slice(&params));
        let device=&context.device;
        let group=|pipeline: &wgpu::ComputePipeline,entries: &[wgpu::BindGroupEntry<'_>]| device.create_bind_group(&wgpu::BindGroupDescriptor {
            label:Some("DualGreen pass resources"),layout:&pipeline.get_bind_group_layout(0),entries });
        let green=group(&self.pipelines.green,&[
            wgpu::BindGroupEntry { binding:0,resource:self.codes.as_entire_binding() },
            wgpu::BindGroupEntry { binding:2,resource:self.params.as_entire_binding() },
            wgpu::BindGroupEntry { binding:5,resource:self.greens.as_entire_binding() }]);
        let moire=group(&self.pipelines.moire,&[
            wgpu::BindGroupEntry { binding:2,resource:self.params.as_entire_binding() },
            wgpu::BindGroupEntry { binding:5,resource:self.greens.as_entire_binding() }]);
        let view=output.create_view(&Default::default());
        let colour=group(&self.pipelines.colour,&[
            wgpu::BindGroupEntry { binding:0,resource:self.codes.as_entire_binding() },
            wgpu::BindGroupEntry { binding:1,resource:wgpu::BindingResource::TextureView(&view) },
            wgpu::BindGroupEntry { binding:2,resource:self.params.as_entire_binding() },
            wgpu::BindGroupEntry { binding:5,resource:self.greens.as_entire_binding() }]);
        let mut encoder=device.create_command_encoder(&Default::default());
        // Separate passes make wgpu insert the storage-write/read dependency.
        for (pipeline,bindings,step) in [(&self.pipelines.green,&green,16),(&self.pipelines.moire,&moire,128),(&self.pipelines.colour,&colour,16)] {
            let mut pass=encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(pipeline);pass.set_bind_group(0,bindings,&[]);
            pass.dispatch_workgroups(self.width.div_ceil(step),self.height.div_ceil(step),1);
        }
        context.queue.submit(Some(encoder.finish()));
        Ok(())
    }
}
