// Synkro Native Viewport — BT.709 Limited-Range NV12 -> RGB WGSL Shader (Task C-06)
//
// Samples two GPU textures uploaded directly from decoded NV12 frames:
// - binding(0): Y luminance plane (`TextureFormat::R8Unorm`, size W x H)
// - binding(1): Interleaved UV chroma plane (`TextureFormat::Rg8Unorm`, size W/2 x H/2)
// - binding(2): Linear clamp sampler
// - binding(3): Letterbox uniform (`scale: vec2<f32>`, `offset: vec2<f32>`)

struct LetterboxUniforms {
    scale: vec2<f32>,
    offset: vec2<f32>,
};

@group(0) @binding(0)
var y_tex: texture_2d<f32>;

@group(0) @binding(1)
var uv_tex: texture_2d<f32>;

@group(0) @binding(2)
var tex_sampler: sampler;

@group(0) @binding(3)
var<uniform> letterbox: LetterboxUniforms;

struct VertexOutput {
    @builtin(position) clip_position: vec4<f32>,
    @location(0) uv: vec2<f32>,
};

@vertex
fn vs_main(@builtin(vertex_index) vertex_index: u32) -> VertexOutput {
    // Fullscreen quad (2 triangles = 6 vertices) in NDC [-1, 1] scaled into letterbox rect.
    var positions = array<vec2<f32>, 6>(
        vec2<f32>(-1.0, -1.0),
        vec2<f32>( 1.0, -1.0),
        vec2<f32>( 1.0,  1.0),
        vec2<f32>(-1.0, -1.0),
        vec2<f32>( 1.0,  1.0),
        vec2<f32>(-1.0,  1.0),
    );
    var tex_coords = array<vec2<f32>, 6>(
        vec2<f32>(0.0, 1.0),
        vec2<f32>(1.0, 1.0),
        vec2<f32>(1.0, 0.0),
        vec2<f32>(0.0, 1.0),
        vec2<f32>(1.0, 0.0),
        vec2<f32>(0.0, 0.0),
    );

    let ndc = positions[vertex_index] * letterbox.scale + letterbox.offset;
    var out: VertexOutput;
    out.clip_position = vec4<f32>(ndc, 0.0, 1.0);
    out.uv = tex_coords[vertex_index];
    return out;
}

@fragment
fn fs_main(in: VertexOutput) -> @location(0) vec4<f32> {
    // Limited-range BT.709 (Y: 16..235, Cb/Cr: 16..240) to full-range RGB [0.0, 1.0].
    let y_sample = textureSample(y_tex, tex_sampler, in.uv).r;
    let uv_sample = textureSample(uv_tex, tex_sampler, in.uv).rg;

    let y = (y_sample - (16.0 / 255.0)) * (255.0 / 219.0);
    let cb = (uv_sample.x - (128.0 / 255.0)) * (255.0 / 224.0);
    let cr = (uv_sample.y - (128.0 / 255.0)) * (255.0 / 224.0);

    // ITU-R BT.709 conversion matrix
    let r = clamp(y + 1.5748 * cr, 0.0, 1.0);
    let g = clamp(y - 0.187324 * cb - 0.468124 * cr, 0.0, 1.0);
    let b = clamp(y + 1.8556 * cb, 0.0, 1.0);

    return vec4<f32>(r, g, b, 1.0);
}
