//! `SBSP/1` binary stream client (`TCP :8444` over SPKI-pinned TLS 1.3, Task C-07).
//!
//! Strictly conforms to `shared/protocols/STREAM_BINARY_PROTOCOL.md`:
//! - [`protocol`]: Big-endian `ClientHello`, `ServerHello`, 12-byte `FrameHeader`, payload caps,
//!   43-char base64url `stream_token` decoder, and all downlink/uplink frame codecs.
//! - [`queue`]: Bounded(2) drop-stale compressed video packet channel that never drops `VIDEO_CONFIG`.
//! - [`client`]: Full-duplex TLS 1.3 SPKI-pinned client with `TCP_NODELAY`, `KEEPALIVE_PING`/`PONG`
//!   RTT telemetry, 5s stall detector, and async uplink input API ready for C-08 and C-09.

pub mod client;
pub mod protocol;
pub mod queue;

/// 4-byte ASCII magic prefix `"SBSP"` (`0x53 0x42 0x53 0x50`).
pub const SBSP_MAGIC: [u8; 4] = *b"SBSP";
pub const SBSP_PROTOCOL_MAJOR: u8 = 1;
pub const SBSP_PROTOCOL_MINOR: u8 = 0;
pub const SBSP_CLIENT_HELLO_LEN: usize = 48;
pub const SBSP_SERVER_HELLO_LEN: usize = 24;
pub const SBSP_FRAME_HEADER_LEN: usize = 12;
pub const SBSP_MAX_VIDEO_PAYLOAD_BYTES: u32 = 16 * 1024 * 1024;
pub const SBSP_MAX_CONTROL_PAYLOAD_BYTES: u32 = 64 * 1024;
