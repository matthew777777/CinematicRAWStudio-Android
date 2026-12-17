// SPDX-License-Identifier: AGPL-3.0-or-later
// Executable bring-up checks for the independent upstream compute graph.
use crs_rapidraw_core::{prepare,render::RapidRenderer,baseline_exposure::{RawExposure,BaselineOptions}};
use std::{path::PathBuf,time::Instant};

fn main()->Result<(),String> {
    let mut args=std::env::args().skip(1);
    let directory=args.next().ok_or("Usage: render-fixture output-directory [--benchmark-guided]")?;
    let directory=PathBuf::from(directory);std::fs::create_dir_all(&directory).map_err(|e|e.to_string())?;
    match args.next().as_deref() {
        Some("--benchmark-guided") if args.next().is_none() => return benchmark_guided(&directory),
        Some(_) => return Err("Usage: render-fixture output-directory [--benchmark-guided]".into()),
        None => {}
    }
    let width=64u32;let height=32u32;
    let mut pixels=Vec::new();
    for y in 0..height {for x in 0..width {
        let rgb=[x as f32/(width-1) as f32*2.0,y as f32/(height-1) as f32,(x+y) as f32/(width+height-2) as f32,1.0];
        pixels.extend(rgb.map(|v|half::f16::from_f32(v).to_bits()));
    }}
    let mut renderer=RapidRenderer::new(width,height)?;
    println!("Adapter: {}",renderer.adapter_name);
    renderer.upload(&pixels,1)?;
    let identity=[1.0f32,0.0,0.0,0.0,1.0,0.0,0.0,0.0,1.0];
    let mut demosaic_cases=Vec::new();
    for (phase,channels) in [[0,1,2,3],[1,0,3,2],[2,3,0,1],[3,2,1,0]].into_iter().enumerate() {
        let codes:Vec<u16>=(0..width*height).map(|i|64+((i*71+(i/width)*119)%960) as u16).collect();
        renderer.upload_bayer(&codes,channels,[64.0;4],1088.0,&identity,&identity,&[1.0;3])?;
        let words=renderer.camera_words()?;
        let flat:Vec<u16>=(0..width*height).map(|i|{let x=i%width;let y=i/width;let q=((y&1)*2+(x&1)) as i32;
            if q==channels[0] {832} else if q==channels[3] {320} else {576}}).collect();
        renderer.upload_bayer(&flat,channels,[64.0;4],1088.0,&identity,&identity,&[1.0;3])?;
        let flat_rgb=renderer.camera_words()?;
        if flat_rgb.chunks_exact(4).any(|pixel|pixel.iter().zip([0.75,0.5,0.25,1.0]).any(|(v,e)|(half::f16::from_bits(*v).to_f32()-e).abs()>0.001)) {return Err(format!("Demosaic phase {phase} changed a flat field"));}
        let rgba:Vec<f32>=words.iter().map(|v|half::f16::from_bits(*v).to_f32()).collect();
        if rgba.iter().any(|v|!v.is_finite()||*v<0.0||*v>4.0) {return Err("Invalid reconstruction".into());}
        demosaic_cases.push(serde_json::json!({"phase":phase,"channels":channels,"codes":codes,"rgba":rgba}));
    }
    std::fs::write(directory.join("demosaic-gpu.json"),serde_json::to_vec(&serde_json::json!({"width":width,"height":height,"adapter":renderer.adapter_name,"cases":demosaic_cases})).unwrap()).map_err(|e|e.to_string())?;
    renderer.upload(&pixels,1)?;
    let defaults:serde_json::Value=serde_json::from_str(include_str!("../../../../assets/rapidraw/defaults.json")).map_err(|e|e.to_string())?;
    let mut cases=vec![("default",serde_json::json!({})),
        ("exposure",serde_json::json!({"exposure":1.0})),
        ("tonal",serde_json::json!({"contrast":25,"highlights":-45,"shadows":35})),
        ("detail",serde_json::json!({"sharpness":30,"clarity":25,"structure":20,"dehaze":15})),
        ("pixelate",serde_json::json!({"pixelateAmount":60})),
        ("creative",serde_json::json!({"glowAmount":25,"halationAmount":20,"flareAmount":15})),
        ("grain",serde_json::json!({"grainAmount":50})),
        ("monochrome",serde_json::json!({"monochromeEnabled":true,"monochromeFilm":"infrared"})),
        ("agx",serde_json::json!({"toneMapper":"agx"})),
        ("filament",serde_json::json!({})),
        ("aces2",serde_json::json!({}))];
    let mut wheels=defaults["colorGrading"].clone();wheels["shadows"]["hue"]=220.into();wheels["shadows"]["saturation"]=60.into();
    cases.push(("wheels",serde_json::json!({"colorGrading":wheels})));
    let mut curves=defaults["curves"].clone();curves["red"]=serde_json::json!([{"x":0,"y":0},{"x":100,"y":160},{"x":255,"y":255}]);
    cases.push(("curves",serde_json::json!({"curves":curves})));
    let mut hsl=defaults["hsl"].clone();hsl["reds"]["hue"]=75.into();hsl["reds"]["saturation"]=50.into();
    cases.push(("mixer",serde_json::json!({"hsl":hsl})));
    let mask=serde_json::json!({"id":"test","name":"Radial","visible":true,"invert":false,"opacity":100,
        "adjustments":{"exposure":0.8},"subMasks":[{"id":"radial","type":"radial","visible":true,"invert":false,"opacity":100,"mode":"additive",
        "parameters":{"centerX":32,"centerY":16,"radiusX":20,"radiusY":12,"rotation":0,"feather":0.5}}]});
    cases.push(("mask-radial",serde_json::json!({"masks":[mask.clone()]})));
    let mut guided_mask = mask;
    guided_mask["adjustments"] = serde_json::json!({"clarity": 35, "shadows": 25, "dehaze": 10});
    cases.push(("mask-guided",serde_json::json!({"masks":[guided_mask]})));
    let brush=serde_json::json!({"id":"brush","name":"Brush","visible":true,"invert":false,"opacity":100,"adjustments":{"exposure":-0.8},
        "subMasks":[{"id":"brush1","type":"brush","visible":true,"invert":false,"opacity":100,"mode":"additive","parameters":{"lines":[{"tool":"brush","brushSize":16,"feather":0.5,"points":[{"x":12,"y":12},{"x":42,"y":20}]}]}}]});
    cases.push(("mask-brush",serde_json::json!({"masks":[brush]})));
    let shape=|kind:&str,parameters:serde_json::Value|serde_json::json!({"masks":[{"id":kind,"name":kind,"visible":true,"invert":false,"opacity":100,
        "adjustments":{"exposure":0.8},"subMasks":[{"id":"s","type":kind,"visible":true,"invert":false,"opacity":100,"mode":"additive","parameters":parameters}]}]});
    let corner=|x:i32,y:i32|serde_json::json!({"x":x,"y":y});
    cases.push(("mask-rectangle",shape("rectangle",serde_json::json!({"centerX":32,"centerY":16,"width":24,"height":12,"rotation":10,"feather":0.2,"roundness":0.3}))));
    cases.push(("mask-pen",shape("pen",serde_json::json!({"points":[corner(10,6),corner(50,8),corner(30,28)],"closed":true,"feather":0.1}))));
    cases.push(("mask-color",shape("color",serde_json::json!({"targetX":40,"targetY":8,"tolerance":25,"grow":0,"feather":0}))));
    cases.push(("mask-luminance",shape("luminance",serde_json::json!({"targetX":-1,"targetY":-1,"reference":[180.0,180.0,180.0],"tolerance":20,"grow":0,"feather":10}))));
    cases.push(("overlay",shape("radial",serde_json::json!({"centerX":32,"centerY":16,"radiusX":20,"radiusY":12,"rotation":0,"feather":0.5}))));
    let mut cube=Vec::new();for b in 0..2 {for g in 0..2 {for r in 0..2 {cube.extend([1.0-r as f32,g as f32,b as f32]);}}}
    let cube_copy=cube.clone();
    cases.push(("lut",serde_json::json!({"lutPath":"fixture://inverse-red","lutSize":2,"lutData":cube})));
    let scene=|data:&Vec<f32>|serde_json::json!({"lutPath":"fixture://inverse-red","lutSize":2,"lutData":data,"lutIsSceneReferred":true});
    let logs=[("lut-vlog",0),("lut-slog3",1),("lut-logc3",2)];
    for (name,_) in logs {cases.push((name,scene(&cube_copy)));}
    // Picking a pixel and masking that colour must affect the picked pixel fully.
    let picked=renderer.pick(40,8)?;
    if picked.iter().any(|v|!(0.0..=255.0).contains(v)) {return Err("Picked colour out of range".into());}
    let picking=shape("color",serde_json::json!({"targetX":-1,"targetY":-1,"reference":picked,"tolerance":25,"grow":0,"feather":0}));
    cases.push(("mask-picked",picking));
    let mut reference:Option<Vec<u8>>=None;let mut results=Vec::new();
    for (name,patch) in cases {
        let mut parameters=defaults.clone();for (key,value) in patch.as_object().unwrap(){parameters[key]=value.clone();}
        let mut packed=prepare(&parameters.to_string(),true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None)?;
        if name=="filament" {packed.set_crs_output(1)?;}
        if name=="aces2" {packed.set_crs_output(2)?;}
        if let Some((_,mode))=logs.iter().find(|log|log.0==name) {packed.set_crs_lut_input(*mode)?;}
        let start=Instant::now();renderer.configure(&parameters.to_string(),1.0,true)?;
        let mut output=renderer.render_configured8(packed)?;
        if name=="overlay" {
            let plain=output;packed.set_crs_overlay(Some(0))?;output=renderer.render_configured8(packed)?;
            if plain==output {return Err("Mask overlay is invisible".into());}
        }
        if name=="mask-picked" {
            packed.set_crs_overlay(Some(0))?;let tinted=renderer.render_configured8(packed)?;packed.set_crs_overlay(None)?;
            let at=((8*width+40)*4) as usize;
            if output[at..at+3]==reference.as_ref().unwrap()[at..at+3]||tinted[at]<=tinted[at+1] {return Err("Picked colour is not inside its own mask".into());}
        }
        let (output_width,output_height)=renderer.output_size();
        let precise=renderer.render16(packed)?;
        let assembled=renderer.render16_gpu_words(packed)?;
        if precise!=assembled {return Err(format!("{name}: GPU frame assembly changed high-precision output bits"));}
        let p010=renderer.render_p010(packed,width,height,&UNFRAMED(width,height))?;
        if p010.len()!=width as usize*height as usize*3 {return Err("P010 output size mismatch".into());}
        if p010.chunks_exact(2).any(|p|u16::from_le_bytes([p[0],p[1]])&63!=0) {return Err("P010 words are not MSB-aligned".into());}
        let y_words=width as usize*height as usize;
        for (i,p) in p010.chunks_exact(2).enumerate() {let code=u16::from_le_bytes([p[0],p[1]])>>6;
            if !(64..=if i<y_words {940}else{960}).contains(&code) {return Err("P010 code outside limited range".into());}}

        if precise.len()!=output.len()||precise.iter().any(|v|!half::f16::from_bits(*v).to_f32().is_finite()) {return Err("Invalid high-precision output".into());}
        if name=="default" && !precise.iter().any(|v|{let x=half::f16::from_bits(*v).to_f32()*255.0;x.fract().abs()>0.01}) {return Err("High-precision export collapsed to 8-bit values".into());}
        if output.len()!=output_width as usize*output_height as usize*4{return Err("Output length mismatch".into());}
        let differing=reference.as_ref().map(|baseline|baseline.iter().zip(&output).filter(|(a,b)|a!=b).count()).unwrap_or(0);
        if name=="default"{reference=Some(output.clone());}else if differing==0{return Err(format!("{name} did not affect output"));}
        let ms=start.elapsed().as_secs_f64()*1000.0;
        println!("{name}: {ms:.2} ms; differing components {differing}");
        std::fs::write(directory.join(format!("{name}.rgba8")),&output).map_err(|e|e.to_string())?;
        std::fs::write(directory.join(format!("{name}.rgba16f")),bytemuck::cast_slice(&precise)).map_err(|e|e.to_string())?;
        std::fs::write(directory.join(format!("{name}.p010")),&p010).map_err(|e|e.to_string())?;
        results.push(serde_json::json!({"case":name,"milliseconds":ms,"differing_components":differing}));
    }
    renderer.configure(&defaults.to_string(),1.0,true)?;
    let restored=renderer.render_configured8(prepare(&defaults.to_string(),true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None)?)?;
    if restored!=reference.unwrap() {return Err("Resetting all host effects did not restore the exact default frame".into());}
    check_framing_and_hlg(&mut renderer,&defaults,width,height)?;
    check_demosaic()?;
    check_camera_calibration(&defaults)?;
    check_denoise()?;
    std::fs::write(directory.join("report.json"),serde_json::to_vec_pretty(&serde_json::json!({"adapter":renderer.adapter_name,"width":width,"height":height,
        "scope":"Independent graph bring-up on synthetic linear RGBA16F; not reference image parity or throughput acceptance","cases":results})).unwrap()).map_err(|e|e.to_string())?;
    Ok(())
}

#[allow(non_snake_case)]
fn UNFRAMED(width:u32,height:u32)->[f32;8] {[1.0,0.0,0.0,0.0,1.0,0.0,width as f32/height as f32,0.0]}

/// Framing (crop) and HLG delivery through the P010 shader.
fn check_framing_and_hlg(renderer:&mut crs_rapidraw_core::render::RapidRenderer,defaults:&serde_json::Value,width:u32,height:u32)->Result<(),String> {
    renderer.configure(&defaults.to_string(),1.0,true)?;
    let sdr=prepare(&defaults.to_string(),true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None)?;
    // The right half, cropped, is exactly the right half of the whole picture:
    // its pixel centres land on source pixel centres, so nothing is resampled.
    let whole=renderer.render_p010(sdr,width,height,&UNFRAMED(width,height))?;
    let half=width/2;
    let right=renderer.render_p010(sdr,half,height,&[0.5,0.0,0.5,0.0,1.0,0.0,half as f32/height as f32,0.0])?;
    let luma=|p:&[u8],w:u32,x:u32,y:u32|u16::from_le_bytes([p[((y*w+x)*2) as usize],p[((y*w+x)*2+1) as usize]]);
    for y in 0..height { for x in 0..half {
        if luma(&right,half,x,y)!=luma(&whole,width,half+x,y) {return Err(format!("Cropped luma differs at {x},{y}"));}
    }}
    // A 2.39:1 frame letterboxes inside the 16:9-ish output: black rows at the top.
    let wide=renderer.render_p010(sdr,width,height,&[1.0,0.0,0.0,0.0,1.0,0.0,2.39,0.0])?;
    if (width as f32)/(height as f32)<2.39 && luma(&wide,width,width/2,0)>>6!=64 {return Err("2.39:1 frame is not letterboxed".into());}
    // HLG: push the exposure so SDR clips. SDR flattens the highlights at the
    // top code; HLG keeps them as a range between reference white and peak.
    let mut bright=defaults.clone(); bright["exposure"]=1.5.into();
    renderer.configure(&bright.to_string(),1.0,true)?;
    let sdr=prepare(&bright.to_string(),true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None)?;
    let hdr=crs_rapidraw_core::prepare_for(&bright.to_string(),true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None,crs_rapidraw_core::Target::Hdr)?;
    let codes=|p:&[u8]|p[..(width*height*2) as usize].chunks_exact(2).map(|c|u16::from_le_bytes([c[0],c[1]])>>6).collect::<Vec<_>>();
    let s=codes(&renderer.render_p010(sdr,width,height,&UNFRAMED(width,height))?);
    let mut framing=UNFRAMED(width,height); framing[7]=1.0;
    let h=codes(&renderer.render_p010(hdr,width,height,&framing)?);
    let clipped=|c:&[u16]|c.iter().filter(|&&v|v>=938).count() as f64/c.len() as f64;
    let distinct=|c:&[u16]|c.iter().filter(|&&v|v>721).collect::<std::collections::BTreeSet<_>>().len();
    println!("hlg: SDR clipped {:.1} %, HLG clipped {:.1} %; luma codes above HLG reference white: {} (SDR {}), peak {}",
        clipped(&s)*100.0,clipped(&h)*100.0,distinct(&h),distinct(&s),h.iter().max().unwrap());
    if clipped(&s)<0.05 {return Err("Fixture is not bright enough to test highlights".into());}
    if clipped(&h)>=clipped(&s)/2.0 {return Err("HLG clips highlights like SDR".into());}
    if distinct(&h)<20 {return Err("HLG has no highlight range above reference white".into());}
    if h.iter().any(|v|!(64..=940).contains(v)) {return Err("HLG luma outside limited range".into());}
    Ok(())
}

/// Reconstruct scenes with known colour, in every Bayer phase.
fn check_demosaic()->Result<(),String> {
    const SIZE:u32=256;
    let identity=[1.0f32,0.0,0.0,0.0,1.0,0.0,0.0,0.0,1.0];
    let mut renderer=RapidRenderer::new(SIZE,SIZE)?;
    // Smooth colour with a slanted edge; and a neutral grille finer than the red/blue lattice.
    let scene=|x:u32,y:u32|->[f32;3] {
        let (x,y)=(x as f32,y as f32);let bright=if x+0.3*y>160.0 {0.9} else {0.35};
        [0.55+0.3*(x/37.0).sin(),0.5+0.2*(y/29.0).cos(),0.4+0.25*((x+y)/43.0).sin()].map(|v|v*bright)
    };
    let grille=|x:u32,_:u32|->[f32;3] {[if x%5<2 {0.15} else {0.7};3]};
    for channels in [[0,1,2,3],[1,0,3,2],[2,3,0,1],[3,2,1,0]] {
        let mut reconstruct=|scene:&dyn Fn(u32,u32)->[f32;3]|->Result<(f64,f32,f64),String> {
            let channel=|x:u32,y:u32|{let q=((y&1)*2+(x&1)) as i32;if q==channels[0] {0} else if q==channels[3] {2} else {1}};
            let codes:Vec<u16>=(0..SIZE*SIZE).map(|i|(256.0+scene(i%SIZE,i/SIZE)[channel(i%SIZE,i/SIZE)]*16128.0).round() as u16).collect();
            renderer.upload_bayer(&codes,channels,[256.0;4],16384.0,&identity,&identity,&[1.0;3])?;
            let words=renderer.camera_words()?;let (mut squared,mut measured,mut colour)=(0f64,0f32,0f64);
            for y in 0..SIZE {for x in 0..SIZE {
                let truth=scene(x,y);let at=((y*SIZE+x)*4) as usize;
                let got:[f32;3]=std::array::from_fn(|c|half::f16::from_bits(words[at+c]).to_f32());
                for c in 0..3 {squared+=f64::from(got[c]-truth[c]).powi(2);}
                let c=channel(x,y);measured=measured.max((got[c]-truth[c]).abs());
                colour+=f64::from((got[0]-got[1]).abs()+(got[2]-got[1]).abs());
            }}
            let samples=f64::from(SIZE*SIZE);
            Ok((-10.0*(squared/samples/3.0).log10(),measured,colour/samples))
        };
        let (psnr,measured,_)=reconstruct(&scene)?;let (_,_,false_colour)=reconstruct(&grille)?;
        println!("demosaic {channels:?}: {psnr:.1} dB, measured samples within {measured:.5}, grille false colour {false_colour:.4}");
        if psnr<45.0||measured>0.005 {return Err("Demosaic does not reproduce a smooth colour scene".into());}
        if false_colour>0.06 {return Err("Moire guard leaves false colour on a grille".into());}
    }
    Ok(())
}

/// A flat camera-neutral field through a non-identity recorded calibration must
/// render neutral grey. The demosaic/grade fixtures use identity matrices,
/// which cannot catch a transposed camera-matrix packing in the calibration
/// shader (that maps this neutral to a strong blue/green cast).
fn check_camera_calibration(defaults:&serde_json::Value)->Result<(),String> {
    const WIDTH:u32=64; const HEIGHT:u32=32;
    // Recorded PhotonCamera D65 ColorMatrix (flat row-major) and its neutral.
    let matrix=[0.60156f32,-0.08594,-0.125, -0.59375,1.59375,-0.02344, -0.16406,0.375,0.35156];
    let neutral=[0.51855f32,1.0,0.39551];
    let (black,white)=(256.0f32,16384.0f32);
    let level=|channel:usize| (black + neutral[channel]*(white-black)*0.5).round() as u16;
    let mut renderer=RapidRenderer::new(WIDTH,HEIGHT)?;
    let assert_neutral=|output:&[u8],case:&str|->Result<(),String> {
        let mut spread=0i32;
        for pixel in output.chunks_exact(4) {
            let (r,g,b)=(pixel[0] as i32,pixel[1] as i32,pixel[2] as i32);
            spread=spread.max((r-g).abs()).max((g-b).abs()).max((r-b).abs());
        }
        println!("camera calibration {case}: max channel spread {spread}");
        if spread>2 {return Err(format!("Camera calibration {case} left a channel spread of {spread}"));}
        Ok(())
    };
    // Bayer path: flat neutral codes in RGGB phase.
    let codes:Vec<u16>=(0..WIDTH*HEIGHT).map(|i|{let x=i%WIDTH;let y=i/WIDTH;let q=((y&1)*2+(x&1)) as usize;
        level(if q==0 {0} else if q==3 {2} else {1})}).collect();
    let wb=renderer.upload_bayer(&codes,[0,1,2,3],[black;4],white,&matrix,&matrix,&neutral)?;
    if !wb.temperature.is_finite()||!(2500.0..8000.0).contains(&wb.temperature) {return Err(format!("Recorded neutral resolved to {}",wb.temperature));}
    let grade=defaults.to_string();
    let packed=prepare(&grade,true,wb.temperature,wb.tint,RawExposure::default(),BaselineOptions::default(),None)?;
    renderer.configure(&grade,1.0,true)?;
    assert_neutral(&renderer.render_configured8(packed)?,"bayer")?;
    // Recorded-RGB path: flat neutral camera words straight into calibration.
    let words:Vec<u16>=(0..WIDTH*HEIGHT).flat_map(|_| neutral.map(|n|half::f16::from_f32(n*0.5).to_bits()).into_iter().chain([half::f16::ONE.to_bits()])).collect();
    let wb=renderer.upload_camera(&words,&matrix,&matrix,&neutral)?;
    let packed=prepare(&grade,true,wb.temperature,wb.tint,RawExposure::default(),BaselineOptions::default(),None)?;
    assert_neutral(&renderer.render_configured8(packed)?,"rgb")?;
    Ok(())
}

/// Photon and read noise on grey steps must get quieter without moving the mean.
fn check_denoise()->Result<(),String> {
    const SIZE:u32=512;
    let mut state=0x1234_5678_9abc_def0u64;
    let mut uniform=||{state^=state<<13;state^=state>>7;state^=state<<17;(state>>11) as f32/(1u64<<53) as f32};
    let mut pixels=Vec::new();
    for _y in 0..SIZE {for x in 0..SIZE {
        let level=[0.03f32,0.1,0.25,0.5][(x*4/SIZE) as usize];
        for _ in 0..3 {let noise=(0..12).map(|_|uniform()).sum::<f32>()-6.0;
            pixels.push(half::f16::from_f32((level+noise*(0.0004*level+0.00001).sqrt()).max(0.0)).to_bits());}
        pixels.push(half::f16::ONE.to_bits());
    }}
    let mut renderer=RapidRenderer::new(SIZE,SIZE)?;renderer.upload(&pixels,1)?;
    let defaults:serde_json::Value=serde_json::from_str(include_str!("../../../../assets/rapidraw/defaults.json")).map_err(|e|e.to_string())?;
    let mut measure=|luma:f64,color:f64|->Result<Vec<(f64,f64)>,String> {
        let mut grade=defaults.clone();grade["lumaNoiseReduction"]=luma.into();grade["colorNoiseReduction"]=color.into();
        renderer.configure(&grade.to_string(),1.0,true)?;
        let out=renderer.render16(prepare(&grade.to_string(),true,6504.0,0.0,RawExposure::default(),BaselineOptions::default(),None)?)?;
        Ok((0..4).map(|step|{let values:Vec<f64>=(32..SIZE-32).flat_map(|y|(step*SIZE/4+32..(step+1)*SIZE/4-32).map(move |x|(x,y)))
            .map(|(x,y)|half::f16::from_bits(out[((y*SIZE+x)*4+1) as usize]).to_f64()).collect();
            let mean=values.iter().sum::<f64>()/values.len() as f64;
            (mean,(values.iter().map(|v|(v-mean).powi(2)).sum::<f64>()/values.len() as f64).sqrt())}).collect())
    };
    let noisy=measure(0.0,0.0)?;let clean=measure(100.0,100.0)?;
    for (a,b) in noisy.iter().zip(&clean) {
        println!("denoise: mean {:.4} -> {:.4}, deviation {:.5} -> {:.5}",a.0,b.0,a.1,b.1);
        if b.1>a.1*0.6||(a.0-b.0).abs()>0.01 {return Err("Noise reduction failed on synthetic sensor noise".into());}
    }
    Ok(())
}

fn benchmark_guided(directory: &std::path::Path) -> Result<(), String> {
    const WIDTH: u32 = 1920;
    const HEIGHT: u32 = 1080;
    const WARMUP: usize = 8;
    const SAMPLES: usize = 30;
    let mut renderer = RapidRenderer::new(WIDTH, HEIGHT)?;
    let mut pixels = Vec::with_capacity((WIDTH * HEIGHT * 4) as usize);
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let r = x as f32 / (WIDTH - 1) as f32 * 2.0;
            let g = y as f32 / (HEIGHT - 1) as f32;
            let b = ((x ^ y) % 64) as f32 / 63.0;
            pixels.extend([r, g, b, 1.0].map(|v| half::f16::from_f32(v).to_bits()));
        }
    }
    let defaults: serde_json::Value =
        serde_json::from_str(include_str!("../../../../assets/rapidraw/defaults.json"))
            .map_err(|e| e.to_string())?;
    let mut cases = Vec::new();
    for (name, updates) in [
        ("neutral", &[][..]),
        ("exposure", &[("exposure", 0.75), ("saturation", 10.0)][..]),
        ("tonal", &[("shadows", 30.0), ("highlights", -25.0)][..]),
        ("detail", &[("clarity", 30.0), ("dehaze", 15.0)][..]),
        ("denoise", &[("lumaNoiseReduction", 40.0), ("colorNoiseReduction", 40.0)][..]),
    ] {
        let mut grade = defaults.clone();
        for &(key, value) in updates {
            grade[key] = value.into();
        }
        let grade = grade.to_string();
        let mut packed = prepare(&grade, true, 6504.0, 0.0,
            RawExposure::default(), BaselineOptions::default(), None)?;
        packed.set_crs_output(1)?;
        renderer.configure(&grade, 1.0, true)?;
        let mut milliseconds = Vec::with_capacity(SAMPLES);
        for frame in 0..WARMUP + SAMPLES {
            pixels[0] = half::f16::from_f32(frame as f32 / 64.0).to_bits();
            let start = Instant::now();
            renderer.upload(&pixels, 1)?;
            let output = renderer.render_configured8(packed)?;
            let elapsed = start.elapsed().as_secs_f64() * 1000.0;
            std::hint::black_box(output);
            if frame >= WARMUP {
                milliseconds.push(elapsed);
            }
        }
        cases.push(serde_json::json!({ "case": name, "milliseconds": milliseconds }));
    }
    let report = serde_json::json!({
        "adapter": renderer.adapter_name, "width": WIDTH, "height": HEIGHT, "warmup": WARMUP,
        "scope": "Synthetic linear RGBA16F upload through synchronous graded RGBA8 readback",
        "cases": cases,
    });
    std::fs::write(directory.join("guided-timings.json"), serde_json::to_vec_pretty(&report).unwrap())
        .map_err(|e| e.to_string())
}
