// Synkro Native Viewport — Color-Aware NV12 -> RGB WGSL Shader with Sharp Downscale Filter
//
// Samples two GPU textures uploaded directly from decoded NV12 frames:
// - binding(0): Y luminance plane (`TextureFormat::R8Unorm`, size W x H)
// - binding(1): Interleaved UV chroma plane (`TextureFormat::Rg8Unorm`, size W/2 x H/2)
// - binding(2): Linear clamp sampler
// - binding(3): ViewportUniforms (48 bytes: letterbox + src/dst sizes + color/sRGB params)

struct ViewportUniforms {
    scale: vec2<f32>,
    offset: vec2<f32>,
    src_size: vec2<f32>,
    dst_size: vec2<f32>,
    // x: color_space (0.0 = BT.709, 1.0 = BT.601)
    // y: color_range (0.0 = Limited 16..235, 1.0 = Full 0..255)
    // z: surface_is_srgb (0.0 = Unorm direct sRGB output, 1.0 = *Srgb attachment needing EOTF)
    // w: reserved (0.0)
    color_params: vec4<f32>,
};

@group(0) @binding(0)
var y_tex: texture_2d<f32>;

@group(0) @binding(1)
var uv_tex: texture_2d<f32>;

@group(0) @binding(2)
var tex_sampler: sampler;

@group(0) @binding(3)
var<uniform> viewport: ViewportUniforms;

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

    let ndc = positions[vertex_index] * viewport.scale + viewport.offset;
    var out: VertexOutput;
    out.clip_position = vec4<f32>(ndc, 0.0, 1.0);
    out.uv = tex_coords[vertex_index];
    return out;
}

fn srgb_to_linear_channel(c: f32) -> f32 {
    if (c <= 0.04045) {
        return c / 12.92;
    }
    return pow((c + 0.055) / 1.055, 2.4);
}

fn yuv_to_srgb(y_sample: f32, uv_sample: vec2<f32>) -> vec3<f32> {
    var y: f32;
    var cb: f32;
    var cr: f32;

    if (viewport.color_params.y >= 0.5) {
        // Full range (JPEG: 0..255)
        y = y_sample;
        cb = uv_sample.x - (128.0 / 255.0);
        cr = uv_sample.y - (128.0 / 255.0);
    } else {
        // Limited range (MPEG: Y 16..235, Cb/Cr 16..240)
        y = (y_sample - (16.0 / 255.0)) * (255.0 / 219.0);
        cb = (uv_sample.x - (128.0 / 255.0)) * (255.0 / 224.0);
        cr = (uv_sample.y - (128.0 / 255.0)) * (255.0 / 224.0);
    }

    var r: f32;
    var g: f32;
    var b: f32;
    if (viewport.color_params.x >= 0.5) {
        // ITU-R BT.601 conversion matrix
        r = y + 1.402 * cr;
        g = y - 0.344136 * cb - 0.714136 * cr;
        b = y + 1.772 * cb;
    } else {
        // ITU-R BT.709 conversion matrix
        r = y + 1.5748 * cr;
        g = y - 0.187324 * cb - 0.468124 * cr;
        b = y + 1.8556 * cb;
    }

    return clamp(vec3<f32>(r, g, b), vec3<f32>(0.0), vec3<f32>(1.0));
}

@fragment
fn fs_main(in: VertexOutput) -> @location(0) vec4<f32> {
    let safe_dst = max(viewport.dst_size, vec2<f32>(1.0));
    let texels_per_pixel = viewport.src_size / safe_dst;

    var y_sample: f32;
    var uv_sample: vec2<f32>;

    // Uniform branch: when downscaling below 0.75x (texels_per_pixel > 1.333),
    // average 4 bilinear taps across the pixel footprint (covering up to 4x4 source texels)
    // to eliminate Nyquist aliasing and shimmering on crisp phone UI text.
    if (max(texels_per_pixel.x, texels_per_pixel.y) > 1.3333) {
        let d = 0.25 / safe_dst;
        let uv0 = in.uv + vec2<f32>(-d.x, -d.y);
        let uv1 = in.uv + vec2<f32>( d.x, -d.y);
        let uv2 = in.uv + vec2<f32>(-d.x,  d.y);
        let uv3 = in.uv + vec2<f32>( d.x,  d.y);

        y_sample = 0.25 * (
            textureSample(y_tex, tex_sampler, uv0).r +
            textureSample(y_tex, tex_sampler, uv1).r +
            textureSample(y_tex, tex_sampler, uv2).r +
            textureSample(y_tex, tex_sampler, uv3).r
        );
        uv_sample = 0.25 * (
            textureSample(uv_tex, tex_sampler, uv0).rg +
            textureSample(uv_tex, tex_sampler, uv1).rg +
            textureSample(uv_tex, tex_sampler, uv2).rg +
            textureSample(uv_tex, tex_sampler, uv3).rg
        );
    } else {
        y_sample = textureSample(y_tex, tex_sampler, in.uv).r;
        uv_sample = textureSample(uv_tex, tex_sampler, in.uv).rg;
    }

    var rgb = yuv_to_srgb(y_sample, uv_sample);

    // If the platform only exposed an *Srgb swapchain surface, convert gamma-encoded
    // video RGB to linear light so hardware sRGB encoding does not apply double gamma.
    if (viewport.color_params.z >= 0.5) {
        rgb = vec3<f32>(
            srgb_to_linear_channel(rgb.r),
            srgb_to_linear_channel(rgb.g),
            srgb_to_linear_channel(rgb.b),
        );
    }

    return vec4<f32>(rgb, 1.0);
}
