// SPDX-License-Identifier: AGPL-3.0-or-later
// Delivery only: frame (crop / straighten / turn) and aspect-fit the already
// graded RGB16F frame, then write limited-range P010: BT.709 SDR, or HLG
// (BT.2100) from an HDR grade. No grading arithmetic here.
struct Delivery {
    source:vec2<u32>, output:vec2<u32>,
    // Framed picture (u,v in 0..1) -> graded source (s,t in 0..1): s = row0.x*u + row0.y*v + row0.z.
    row0:vec4<f32>, row1:vec4<f32>,
    // x: framed width / height; y: 1 = HLG from an HDR grade, 0 = BT.709 SDR.
    shape:vec4<f32>,
}
@group(0) @binding(0) var graded:texture_2d<f32>;
@group(0) @binding(1) var<storage,read_write> words:array<u32>;
@group(0) @binding(2) var<uniform> dimensions:Delivery;

fn hdr() -> bool { return dimensions.shape.y > 0.5; }

fn sample_rgb(pixel:vec2<u32>)->vec3<f32> {
    let output=vec2<f32>(dimensions.output);
    let aspect=dimensions.shape.x;
    var picture=output;
    if(output.x/output.y>aspect){picture.x=output.y*aspect;}else{picture.y=output.x/aspect;}
    let offset=(output-picture)*0.5;
    let uv=(vec2<f32>(pixel)+0.5-offset)/picture;
    if(any(uv<vec2<f32>(0.0))||any(uv>=vec2<f32>(1.0))){return vec3<f32>(0.0);}
    let st=vec2<f32>(dot(dimensions.row0.xyz,vec3<f32>(uv,1.0)),dot(dimensions.row1.xyz,vec3<f32>(uv,1.0)));
    if(any(st<vec2<f32>(0.0))||any(st>vec2<f32>(1.0))){return vec3<f32>(0.0);}
    let source=vec2<f32>(dimensions.source);
    let p=clamp(st*source-0.5,vec2<f32>(0.0),source-1.0);
    let lo=vec2<i32>(floor(p));let hi=min(lo+1,vec2<i32>(dimensions.source)-1);
    let weight=fract(p);
    // HDR grades carry highlights above 1.0 (reference white).
    let top=select(1.0,64.0,hdr());
    let a=clamp(textureLoad(graded,lo,0).rgb,vec3<f32>(0.0),vec3<f32>(top));
    let b=clamp(textureLoad(graded,vec2<i32>(hi.x,lo.y),0).rgb,vec3<f32>(0.0),vec3<f32>(top));
    let c=clamp(textureLoad(graded,vec2<i32>(lo.x,hi.y),0).rgb,vec3<f32>(0.0),vec3<f32>(top));
    let d=clamp(textureLoad(graded,hi,0).rgb,vec3<f32>(0.0),vec3<f32>(top));
    return mix(mix(a,b,weight.x),mix(c,d,weight.x),weight.y);
}

// The HDR grade's BT.709 transfer (RapidRAW TransferCurve::REC709), undone.
fn bt709_linear(e:vec3<f32>)->vec3<f32> {
    return select(pow((e+0.09929683)/1.09929683,vec3<f32>(1.0/0.45)),e/4.5,e<vec3<f32>(4.5*0.01805397));
}
// BT.2100 HLG for a 1000 cd/m2 display: display light (reference white 203
// cd/m2 = 1.0) -> inverse OOTF (system gamma 1.2) -> OETF.
fn hlg(relative:vec3<f32>)->vec3<f32> {
    let display=clamp(relative*(203.0/1000.0),vec3<f32>(0.0),vec3<f32>(1.0));
    let ys=dot(display,vec3<f32>(0.2627,0.6780,0.0593));
    let scene=select(display*pow(max(ys,1e-6),(1.0-1.2)/1.2),vec3<f32>(0.0),ys<=0.0);
    let a=0.17883277;let b=0.28466892;let c=0.55991073;
    return select(a*log(max(12.0*scene-b,vec3<f32>(1e-6)))+c,sqrt(3.0*scene),scene<=vec3<f32>(1.0/12.0));
}
fn yuv(rgb:vec3<f32>)->vec3<f32> {
    if(hdr()){
        let e=hlg(bt709_linear(rgb));
        let y=dot(e,vec3<f32>(0.2627,0.6780,0.0593));
        return vec3<f32>(y,(e.b-y)/1.8814,(e.r-y)/1.4746);
    }
    let y=dot(rgb,vec3<f32>(0.2126,0.7152,0.0722));
    return vec3<f32>(y,(rgb.b-y)/1.8556,(rgb.r-y)/1.5748);
}
fn code(value:f32,low:f32,high:f32)->u32 {return u32(clamp(floor(value+0.5),low,high))<<6u;}
@compute @workgroup_size(8,8)
fn main(@builtin(global_invocation_id) id:vec3<u32>) {
    let pixel=id.xy*2u;
    if(any(pixel>=dimensions.output)){return;}
    let a=yuv(sample_rgb(pixel));let b=yuv(sample_rgb(pixel+vec2<u32>(1,0)));
    let c=yuv(sample_rgb(pixel+vec2<u32>(0,1)));let d=yuv(sample_rgb(pixel+vec2<u32>(1,1)));
    let stride=dimensions.output.x/2u;
    let index=pixel.y*stride+id.x;
    words[index]=code(64.0+876.0*a.x,64.0,940.0)|(code(64.0+876.0*b.x,64.0,940.0)<<16u);
    words[index+stride]=code(64.0+876.0*c.x,64.0,940.0)|(code(64.0+876.0*d.x,64.0,940.0)<<16u);
    let uv=(a.yz+b.yz+c.yz+d.yz)*224.0+512.0;
    let chroma=dimensions.output.x*dimensions.output.y/2u+id.y*stride+id.x;
    words[chroma]=code(uv.x,64.0,960.0)|(code(uv.y,64.0,960.0)<<16u);
}
