//! GPU NV12 -> RGB renderer using `wgpu` 24 and `shader.wgsl` (Task C-06).

use std::sync::Arc;
use std::time::Instant;

use thiserror::Error;
use tracing::info;
use winit::window::Window;

use crate::decoder::{DecodedNv12Frame, VideoColorRange, VideoColorSpace};
use crate::viewport::{ViewportRenderUniforms, ViewportTransform, NV12_BT709_WGSL};

#[derive(Debug, Error)]
pub enum RendererError {
    #[error("failed to create wgpu surface: {0}")]
    CreateSurface(String),
    #[error("no compatible GPU adapter found")]
    NoAdapter,
    #[error("failed to request wgpu device: {0}")]
    RequestDevice(String),
    #[error("wgpu surface texture error: {0}")]
    SurfaceTexture(String),
}

struct Nv12Textures {
    width: u32,
    height: u32,
    y_texture: wgpu::Texture,
    uv_texture: wgpu::Texture,
    bind_group: wgpu::BindGroup,
}

/// Hardware-accelerated `wgpu` renderer presenting NV12 frames via color-aware WGSL shader.
pub struct Nv12WgpuRenderer {
    surface: wgpu::Surface<'static>,
    device: wgpu::Device,
    queue: wgpu::Queue,
    surface_config: wgpu::SurfaceConfiguration,
    surface_is_srgb: bool,
    pipeline: wgpu::RenderPipeline,
    bind_group_layout: wgpu::BindGroupLayout,
    sampler: wgpu::Sampler,
    uniform_buffer: wgpu::Buffer,
    textures: Option<Nv12Textures>,
    transform: ViewportTransform,
    color_space: VideoColorSpace,
    color_range: VideoColorRange,
}

impl Nv12WgpuRenderer {
    pub async fn new(window: Arc<Window>) -> Result<Self, RendererError> {
        let size = window.inner_size();
        let instance = wgpu::Instance::new(&wgpu::InstanceDescriptor::default());
        let surface = instance
            .create_surface(window)
            .map_err(|e| RendererError::CreateSurface(e.to_string()))?;

        let adapter = instance
            .request_adapter(&wgpu::RequestAdapterOptions {
                power_preference: wgpu::PowerPreference::HighPerformance,
                compatible_surface: Some(&surface),
                force_fallback_adapter: false,
            })
            .await
            .ok_or(RendererError::NoAdapter)?;

        info!(
            adapter = %adapter.get_info().name,
            backend = ?adapter.get_info().backend,
            "initialized wgpu NV12 viewport adapter"
        );

        let (device, queue) = adapter
            .request_device(&wgpu::DeviceDescriptor::default(), None)
            .await
            .map_err(|e| RendererError::RequestDevice(e.to_string()))?;

        let caps = surface.get_capabilities(&adapter);
        // Prefer a non-sRGB Unorm surface (e.g. Bgra8Unorm / Rgba8Unorm) because decoded video
        // YCbCr->RGB is already gamma-encoded; writing it to an *Srgb attachment without EOTF
        // applies double gamma (washed-out gray). If only *Srgb formats exist, `surface_is_srgb`
        // instructs `shader.wgsl` to apply the exact sRGB->linear EOTF before returning.
        let format = caps
            .formats
            .iter()
            .copied()
            .find(|f| !f.is_srgb())
            .unwrap_or(caps.formats[0]);
        let surface_is_srgb = format.is_srgb();
        let present_mode = if caps.present_modes.contains(&wgpu::PresentMode::Mailbox) {
            wgpu::PresentMode::Mailbox
        } else {
            wgpu::PresentMode::Fifo
        };

        info!(
            ?format,
            surface_is_srgb,
            ?present_mode,
            "configured wgpu NV12 swapchain surface"
        );

        let surface_config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format,
            width: size.width.max(1),
            height: size.height.max(1),
            present_mode,
            alpha_mode: caps.alpha_modes[0],
            view_formats: vec![],
            desired_maximum_frame_latency: 1,
        };
        surface.configure(&device, &surface_config);

        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("synkro-nv12-bt709-shader"),
            source: wgpu::ShaderSource::Wgsl(NV12_BT709_WGSL.into()),
        });

        let bind_group_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("synkro-nv12-bgl"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        multisampled: false,
                        view_dimension: wgpu::TextureViewDimension::D2,
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        multisampled: false,
                        view_dimension: wgpu::TextureViewDimension::D2,
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 2,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 3,
                    visibility: wgpu::ShaderStages::VERTEX_FRAGMENT,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
            ],
        });

        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("synkro-nv12-pipeline-layout"),
            bind_group_layouts: &[&bind_group_layout],
            push_constant_ranges: &[],
        });

        let pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("synkro-nv12-pipeline"),
            layout: Some(&pipeline_layout),
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vs_main"),
                buffers: &[],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            },
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some("fs_main"),
                targets: &[Some(wgpu::ColorTargetState {
                    format,
                    blend: Some(wgpu::BlendState::REPLACE),
                    write_mask: wgpu::ColorWrites::ALL,
                })],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            }),
            primitive: wgpu::PrimitiveState::default(),
            depth_stencil: None,
            multisample: wgpu::MultisampleState::default(),
            multiview: None,
            cache: None,
        });

        let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("synkro-nv12-sampler"),
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            ..Default::default()
        });

        let uniform_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("synkro-viewport-uniforms"),
            size: ViewportRenderUniforms::BYTE_SIZE as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        let renderer = Self {
            surface,
            device,
            queue,
            surface_config,
            surface_is_srgb,
            pipeline,
            bind_group_layout,
            sampler,
            uniform_buffer,
            textures: None,
            transform: ViewportTransform::new(1920, 1080, 0),
            color_space: VideoColorSpace::Bt709,
            color_range: VideoColorRange::Limited,
        };
        renderer.update_letterbox_uniforms();
        Ok(renderer)
    }

    pub fn resize(&mut self, width: u32, height: u32) {
        if width == 0 || height == 0 {
            return;
        }
        self.surface_config.width = width;
        self.surface_config.height = height;
        self.surface.configure(&self.device, &self.surface_config);
        self.update_letterbox_uniforms();
    }

    fn update_letterbox_uniforms(&self) {
        let rect = self
            .transform
            .compute_letterbox(self.surface_config.width, self.surface_config.height);
        let uniforms = ViewportRenderUniforms {
            letterbox: rect,
            src_width: self.transform.video_width,
            src_height: self.transform.video_height,
            color_space: self.color_space,
            color_range: self.color_range,
            surface_is_srgb: self.surface_is_srgb,
        };
        self.queue
            .write_buffer(&self.uniform_buffer, 0, &uniforms.to_uniform_bytes());
    }

    fn ensure_textures(&mut self, width: u32, height: u32) {
        let needs_alloc = match &self.textures {
            Some(t) => t.width != width || t.height != height,
            None => true,
        };
        if !needs_alloc {
            return;
        }

        let y_texture = self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("synkro-nv12-y"),
            size: wgpu::Extent3d {
                width,
                height,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::R8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });

        let uv_texture = self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("synkro-nv12-uv"),
            size: wgpu::Extent3d {
                width: (width / 2).max(1),
                height: (height / 2).max(1),
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rg8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });

        let y_view = y_texture.create_view(&wgpu::TextureViewDescriptor::default());
        let uv_view = uv_texture.create_view(&wgpu::TextureViewDescriptor::default());

        let bind_group = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("synkro-nv12-bg"),
            layout: &self.bind_group_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: wgpu::BindingResource::TextureView(&y_view),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(&uv_view),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::Sampler(&self.sampler),
                },
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: self.uniform_buffer.as_entire_binding(),
                },
            ],
        });

        self.transform = ViewportTransform::new(width, height, self.transform.rotation_deg);
        self.update_letterbox_uniforms();
        self.textures = Some(Nv12Textures {
            width,
            height,
            y_texture,
            uv_texture,
            bind_group,
        });
    }

    /// Uploads an NV12 frame's Y & UV planes and renders a single frame, returning render time in µs.
    pub fn upload_and_render(&mut self, frame: &DecodedNv12Frame) -> Result<u64, RendererError> {
        let start = Instant::now();
        self.ensure_textures(frame.width, frame.height);

        if frame.color_space != self.color_space || frame.color_range != self.color_range {
            self.color_space = frame.color_space;
            self.color_range = frame.color_range;
            self.update_letterbox_uniforms();
        }

        let textures = self
            .textures
            .as_ref()
            .expect("textures allocated in ensure_textures");

        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &textures.y_texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            &frame.y_plane,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(frame.stride_y),
                rows_per_image: Some(frame.height),
            },
            wgpu::Extent3d {
                width: frame.width,
                height: frame.height,
                depth_or_array_layers: 1,
            },
        );

        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &textures.uv_texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            &frame.uv_plane,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(frame.stride_uv),
                rows_per_image: Some(frame.height / 2),
            },
            wgpu::Extent3d {
                width: frame.width / 2,
                height: frame.height / 2,
                depth_or_array_layers: 1,
            },
        );

        self.render_current_textures(start)
    }

    /// Re-presents the most recently uploaded GPU NV12 textures without re-uploading.
    /// Keeps static phone screens visible immediately after window resize or expose events.
    pub fn render_last_frame(&mut self) -> Result<u64, RendererError> {
        if self.textures.is_none() {
            return Ok(0);
        }
        self.render_current_textures(Instant::now())
    }

    fn render_current_textures(&mut self, start: Instant) -> Result<u64, RendererError> {
        let Some(textures) = self.textures.as_ref() else {
            return Ok(0);
        };

        let output = match self.surface.get_current_texture() {
            Ok(tex) => tex,
            Err(wgpu::SurfaceError::Outdated | wgpu::SurfaceError::Lost) => {
                self.surface.configure(&self.device, &self.surface_config);
                self.surface
                    .get_current_texture()
                    .map_err(|e| RendererError::SurfaceTexture(e.to_string()))?
            }
            Err(wgpu::SurfaceError::Timeout) => return Ok(0),
            Err(e) => return Err(RendererError::SurfaceTexture(e.to_string())),
        };
        let view = output
            .texture
            .create_view(&wgpu::TextureViewDescriptor::default());

        let mut encoder = self
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor {
                label: Some("synkro-nv12-render-encoder"),
            });

        {
            let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("synkro-nv12-render-pass"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color::BLACK),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(&self.pipeline);
            pass.set_bind_group(0, &textures.bind_group, &[]);
            pass.draw(0..6, 0..1);
        }

        self.queue.submit(Some(encoder.finish()));
        output.present();
        Ok(start.elapsed().as_micros().max(1) as u64)
    }
}
