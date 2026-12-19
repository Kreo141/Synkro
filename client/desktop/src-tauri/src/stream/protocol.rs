//! `SBSP/1` Big-Endian Binary Wire Codec (`shared/protocols/STREAM_BINARY_PROTOCOL.md`).
//!
//! Enforces:
//! - Exact fixed-size handshakes (`ClientHello` 48 bytes, `ServerHello` 24 bytes).
//! - 12-byte big-endian `FrameHeader` with pre-allocation payload cap checks
//!   (`16 MiB` for `VIDEO_CONFIG`/`VIDEO_FRAME`, `64 KiB` for all control/clipboard frames).
//! - Strict 43-character unpadded RFC 4648 base64url `stream_token` decoding (`[u8; 32]`).
//! - Byte-for-byte parity with all 6 golden fixtures under `shared/fixtures/sbsp/*.bin`.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

use crate::net::tls::TlsPinError;
use crate::stream::{
    SBSP_CLIENT_HELLO_LEN, SBSP_FRAME_HEADER_LEN, SBSP_MAGIC, SBSP_MAX_CONTROL_PAYLOAD_BYTES,
    SBSP_MAX_VIDEO_PAYLOAD_BYTES, SBSP_PROTOCOL_MAJOR, SBSP_PROTOCOL_MINOR, SBSP_SERVER_HELLO_LEN,
};

// Client Hello feature flags
pub const CLIENT_FLAG_SUPPORTS_H265: u16 = 0x0001;
pub const CLIENT_FLAG_SUPPORTS_AV1: u16 = 0x0002;
pub const CLIENT_FLAG_SUPPORTS_CLIPBOARD: u16 = 0x0004;

// Server Hello input capability flags
pub const INPUT_CAP_TOUCH: u8 = 0x01;
pub const INPUT_CAP_KEYCODES: u8 = 0x02;
pub const INPUT_CAP_TEXT_UTF8: u8 = 0x04;
pub const INPUT_CAP_SCROLL: u8 = 0x08;
pub const INPUT_CAP_CLIPBOARD: u8 = 0x10;
pub const INPUT_CAP_DISPLAY_POWER: u8 = 0x20;

// VIDEO_FRAME header flags
pub const VIDEO_FLAG_KEYFRAME: u8 = 0x01;
pub const VIDEO_FLAG_DISCONTINUITY: u8 = 0x02;

// DISPLAY_STATE flags
pub const DISPLAY_FLAG_SECURE_ACTIVE: u16 = 0x0001;

// Payload byte limits
pub const SBSP_MAX_INPUT_TEXT_BYTES: usize = 4096;
pub const SBSP_MAX_CLIPBOARD_UTF8_BYTES: usize = 65_527;

// Downlink msg_type constants
pub mod msg_type {
    pub const VIDEO_CONFIG: u8 = 0x01;
    pub const VIDEO_FRAME: u8 = 0x02;
    pub const DISPLAY_STATE: u8 = 0x03;
    pub const CLIPBOARD_EVENT: u8 = 0x04;
    pub const KEEPALIVE_PONG: u8 = 0x05;
    pub const INPUT_ACK: u8 = 0x06;
    pub const STREAM_ERROR: u8 = 0x7F;

    // Uplink msg_type constants
    pub const INPUT_TOUCH: u8 = 0x81;
    pub const INPUT_KEY: u8 = 0x82;
    pub const INPUT_TEXT: u8 = 0x83;
    pub const INPUT_SCROLL: u8 = 0x84;
    pub const INPUT_GLOBAL_ACTION: u8 = 0x85;
    pub const SET_CLIPBOARD: u8 = 0x86;
    pub const REQUEST_KEYFRAME: u8 = 0x87;
    pub const KEEPALIVE_PING: u8 = 0x88;
}

#[derive(Debug, Error)]
pub enum SbspError {
    #[error("invalid SBSP magic bytes: expected \"SBSP\", got {0:02x?}")]
    InvalidMagic([u8; 4]),

    #[error("unsupported SBSP protocol major version: {0} (expected 1)")]
    UnsupportedVersion(u8),

    #[error("invalid stream token: {0}")]
    InvalidStreamToken(String),

    #[error("SBSP handshake rejected by server: {0:?}")]
    HandshakeRejected(ServerHelloStatus),

    #[error(
        "SBSP frame payload too large for msg_type 0x{msg_type:02x}: {payload_len} bytes exceeds max {max_allowed}"
    )]
    PayloadTooLarge {
        msg_type: u8,
        payload_len: u32,
        max_allowed: u32,
    },

    #[error("malformed SBSP frame payload for msg_type 0x{msg_type:02x}: {reason}")]
    MalformedFrame { msg_type: u8, reason: String },

    #[error("invalid UTF-8 string in SBSP frame 0x{msg_type:02x}: {source}")]
    InvalidUtf8 {
        msg_type: u8,
        #[source]
        source: std::string::FromUtf8Error,
    },

    #[error("TLS SPKI pinning error: {0}")]
    TlsPin(#[from] TlsPinError),

    #[error("invalid server hostname or IP for TLS connection: {0}")]
    InvalidServerName(String),

    #[error("SBSP connection timed out: {0}")]
    Timeout(String),

    #[error("SBSP stream stalled (no VIDEO_FRAME or KEEPALIVE_PONG for {silent_for_ms}ms)")]
    Stalled { silent_for_ms: u64 },

    #[error("SBSP I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("SBSP uplink channel closed")]
    ChannelClosed,
}

/// Decodes a 43-character unpadded RFC 4648 base64url `stream_token` into raw `[u8; 32]`.
pub fn decode_stream_token(token_b64url: &str) -> Result<[u8; 32], SbspError> {
    if token_b64url.len() != 43 {
        return Err(SbspError::InvalidStreamToken(format!(
            "expected 43 unpadded base64url characters, got {}",
            token_b64url.len()
        )));
    }
    if !token_b64url
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err(SbspError::InvalidStreamToken(
            "token contains non-base64url characters".into(),
        ));
    }
    let decoded = URL_SAFE_NO_PAD
        .decode(token_b64url)
        .map_err(|e| SbspError::InvalidStreamToken(e.to_string()))?;
    decoded
        .try_into()
        .map_err(|_| SbspError::InvalidStreamToken("decoded token must be exactly 32 bytes".into()))
}

/// Returns the hard maximum payload size in bytes for a given `SBSP/1` `msg_type`.
#[must_use]
pub const fn max_payload_len_for_type(msg_type: u8) -> u32 {
    match msg_type {
        msg_type::VIDEO_CONFIG | msg_type::VIDEO_FRAME => SBSP_MAX_VIDEO_PAYLOAD_BYTES,
        _ => SBSP_MAX_CONTROL_PAYLOAD_BYTES,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ServerHelloStatus {
    Ok,
    InvalidToken,
    SessionExpired,
    VersionUnsupported,
    EngineError,
    Unknown(u8),
}

impl ServerHelloStatus {
    #[must_use]
    pub const fn from_u8(val: u8) -> Self {
        match val {
            0x00 => Self::Ok,
            0x01 => Self::InvalidToken,
            0x02 => Self::SessionExpired,
            0x03 => Self::VersionUnsupported,
            0x04 => Self::EngineError,
            other => Self::Unknown(other),
        }
    }

    #[must_use]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::Ok => 0x00,
            Self::InvalidToken => 0x01,
            Self::SessionExpired => 0x02,
            Self::VersionUnsupported => 0x03,
            Self::EngineError => 0x04,
            Self::Unknown(v) => v,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SbspCodecId {
    H264,
    H265,
    Av1,
    Unknown(u8),
}

impl SbspCodecId {
    #[must_use]
    pub const fn from_u8(val: u8) -> Self {
        match val {
            0x01 => Self::H264,
            0x02 => Self::H265,
            0x03 => Self::Av1,
            other => Self::Unknown(other),
        }
    }

    #[must_use]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::H264 => 0x01,
            Self::H265 => 0x02,
            Self::Av1 => 0x03,
            Self::Unknown(v) => v,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SbspBackendMode {
    ShizukuScrcpy,
    MediaProjectionFallback,
    Unknown(u8),
}

impl SbspBackendMode {
    #[must_use]
    pub const fn from_u8(val: u8) -> Self {
        match val {
            0x01 => Self::ShizukuScrcpy,
            0x02 => Self::MediaProjectionFallback,
            other => Self::Unknown(other),
        }
    }

    #[must_use]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::ShizukuScrcpy => 0x01,
            Self::MediaProjectionFallback => 0x02,
            Self::Unknown(v) => v,
        }
    }
}

/// Fixed 48-byte `SBSP/1` Client Hello handshake message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClientHello {
    pub protocol_major: u8,
    pub protocol_minor: u8,
    pub client_flags: u16,
    pub stream_token: [u8; 32],
    pub reserved: u64,
}

impl ClientHello {
    #[must_use]
    pub const fn new(client_flags: u16, stream_token: [u8; 32]) -> Self {
        Self {
            protocol_major: SBSP_PROTOCOL_MAJOR,
            protocol_minor: SBSP_PROTOCOL_MINOR,
            client_flags,
            stream_token,
            reserved: 0,
        }
    }

    #[must_use]
    pub fn encode(&self) -> [u8; SBSP_CLIENT_HELLO_LEN] {
        let mut buf = [0u8; SBSP_CLIENT_HELLO_LEN];
        buf[0..4].copy_from_slice(&SBSP_MAGIC);
        buf[4] = self.protocol_major;
        buf[5] = self.protocol_minor;
        buf[6..8].copy_from_slice(&self.client_flags.to_be_bytes());
        buf[8..40].copy_from_slice(&self.stream_token);
        buf[40..48].copy_from_slice(&self.reserved.to_be_bytes());
        buf
    }

    pub fn decode(bytes: &[u8; SBSP_CLIENT_HELLO_LEN]) -> Result<Self, SbspError> {
        let magic: [u8; 4] = bytes[0..4].try_into().unwrap();
        if magic != SBSP_MAGIC {
            return Err(SbspError::InvalidMagic(magic));
        }
        let protocol_major = bytes[4];
        if protocol_major != SBSP_PROTOCOL_MAJOR {
            return Err(SbspError::UnsupportedVersion(protocol_major));
        }
        let mut stream_token = [0u8; 32];
        stream_token.copy_from_slice(&bytes[8..40]);
        Ok(Self {
            protocol_major,
            protocol_minor: bytes[5],
            client_flags: u16::from_be_bytes([bytes[6], bytes[7]]),
            stream_token,
            reserved: u64::from_be_bytes(bytes[40..48].try_into().unwrap()),
        })
    }
}

/// Fixed 24-byte `SBSP/1` Server Hello handshake response.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ServerHello {
    pub protocol_major: u8,
    pub status: ServerHelloStatus,
    pub negotiated_flags: u16,
    pub codec_id: SbspCodecId,
    pub backend_mode: SbspBackendMode,
    pub initial_width: u16,
    pub initial_height: u16,
    pub initial_rotation: u8,
    pub input_capabilities: u8,
    pub server_time_us: u64,
}

impl ServerHello {
    #[must_use]
    pub fn encode(&self) -> [u8; SBSP_SERVER_HELLO_LEN] {
        let mut buf = [0u8; SBSP_SERVER_HELLO_LEN];
        buf[0..4].copy_from_slice(&SBSP_MAGIC);
        buf[4] = self.protocol_major;
        buf[5] = self.status.to_u8();
        buf[6..8].copy_from_slice(&self.negotiated_flags.to_be_bytes());
        buf[8] = self.codec_id.to_u8();
        buf[9] = self.backend_mode.to_u8();
        buf[10..12].copy_from_slice(&self.initial_width.to_be_bytes());
        buf[12..14].copy_from_slice(&self.initial_height.to_be_bytes());
        buf[14] = self.initial_rotation;
        buf[15] = self.input_capabilities;
        buf[16..24].copy_from_slice(&self.server_time_us.to_be_bytes());
        buf
    }

    pub fn decode(bytes: &[u8; SBSP_SERVER_HELLO_LEN]) -> Result<Self, SbspError> {
        let magic: [u8; 4] = bytes[0..4].try_into().unwrap();
        if magic != SBSP_MAGIC {
            return Err(SbspError::InvalidMagic(magic));
        }
        let protocol_major = bytes[4];
        let status = ServerHelloStatus::from_u8(bytes[5]);
        if protocol_major != SBSP_PROTOCOL_MAJOR && status == ServerHelloStatus::Ok {
            return Err(SbspError::UnsupportedVersion(protocol_major));
        }
        Ok(Self {
            protocol_major,
            status,
            negotiated_flags: u16::from_be_bytes([bytes[6], bytes[7]]),
            codec_id: SbspCodecId::from_u8(bytes[8]),
            backend_mode: SbspBackendMode::from_u8(bytes[9]),
            initial_width: u16::from_be_bytes([bytes[10], bytes[11]]),
            initial_height: u16::from_be_bytes([bytes[12], bytes[13]]),
            initial_rotation: bytes[14],
            input_capabilities: bytes[15],
            server_time_us: u64::from_be_bytes(bytes[16..24].try_into().unwrap()),
        })
    }
}

/// Common 12-byte big-endian `SBSP/1` frame header.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameHeader {
    pub msg_type: u8,
    pub flags: u8,
    pub reserved: u16,
    pub payload_len: u32,
    pub seq: u32,
}

impl FrameHeader {
    #[must_use]
    pub fn encode(&self) -> [u8; SBSP_FRAME_HEADER_LEN] {
        let mut buf = [0u8; SBSP_FRAME_HEADER_LEN];
        buf[0] = self.msg_type;
        buf[1] = self.flags;
        buf[2..4].copy_from_slice(&self.reserved.to_be_bytes());
        buf[4..8].copy_from_slice(&self.payload_len.to_be_bytes());
        buf[8..12].copy_from_slice(&self.seq.to_be_bytes());
        buf
    }

    pub fn decode(bytes: &[u8; SBSP_FRAME_HEADER_LEN]) -> Result<Self, SbspError> {
        let msg_type = bytes[0];
        let payload_len = u32::from_be_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]);
        let max_allowed = max_payload_len_for_type(msg_type);
        if payload_len > max_allowed {
            return Err(SbspError::PayloadTooLarge {
                msg_type,
                payload_len,
                max_allowed,
            });
        }
        Ok(Self {
            msg_type,
            flags: bytes[1],
            reserved: u16::from_be_bytes([bytes[2], bytes[3]]),
            payload_len,
            seq: u32::from_be_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]),
        })
    }
}

// ---------------------------------------------------------------------------
// Downlink Frames (Server -> Client)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoConfigFrame {
    pub seq: u32,
    pub width: u16,
    pub height: u16,
    pub rotation: u8,
    pub codec_id: SbspCodecId,
    pub reserved: u16,
    pub extradata: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoFrame {
    pub seq: u32,
    pub flags: u8,
    pub pts_us: u64,
    pub encoded_bytes: Vec<u8>,
}

impl VideoFrame {
    #[must_use]
    pub const fn is_keyframe(&self) -> bool {
        (self.flags & VIDEO_FLAG_KEYFRAME) != 0
    }

    #[must_use]
    pub const fn has_discontinuity(&self) -> bool {
        (self.flags & VIDEO_FLAG_DISCONTINUITY) != 0
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DisplayStateFrame {
    pub seq: u32,
    pub width: u16,
    pub height: u16,
    pub rotation: u8,
    pub screen_on: bool,
    pub flags: u16,
}

impl DisplayStateFrame {
    #[must_use]
    pub const fn is_flag_secure_active(&self) -> bool {
        (self.flags & DISPLAY_FLAG_SECURE_ACTIVE) != 0
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClipboardEventFrame {
    pub seq: u32,
    pub sequence: u64,
    pub utf8_text: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeepalivePongFrame {
    pub seq: u32,
    pub client_ts_us: u64,
    pub server_ts_us: u64,
    pub dropped_frames_total: u32,
    pub current_bitrate_bps: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InputAckStatus {
    Ok,
    UnsupportedInFallback,
    InputDisabled,
    InjectFailed,
    Unknown(u8),
}

impl InputAckStatus {
    #[must_use]
    pub const fn from_u8(val: u8) -> Self {
        match val {
            0 => Self::Ok,
            1 => Self::UnsupportedInFallback,
            2 => Self::InputDisabled,
            3 => Self::InjectFailed,
            other => Self::Unknown(other),
        }
    }

    #[must_use]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::Ok => 0,
            Self::UnsupportedInFallback => 1,
            Self::InputDisabled => 2,
            Self::InjectFailed => 3,
            Self::Unknown(v) => v,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct InputAckFrame {
    pub seq: u32,
    pub input_seq: u32,
    pub status: InputAckStatus,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StreamErrorCode {
    ShizukuDied,
    MediaProjectionStopped,
    EncoderFailed,
    SessionReplaced,
    OwnerStopped,
    Unknown(u16),
}

impl StreamErrorCode {
    #[must_use]
    pub const fn from_u16(val: u16) -> Self {
        match val {
            0x0001 => Self::ShizukuDied,
            0x0002 => Self::MediaProjectionStopped,
            0x0003 => Self::EncoderFailed,
            0x0004 => Self::SessionReplaced,
            0x0005 => Self::OwnerStopped,
            other => Self::Unknown(other),
        }
    }

    #[must_use]
    pub const fn to_u16(self) -> u16 {
        match self {
            Self::ShizukuDied => 0x0001,
            Self::MediaProjectionStopped => 0x0002,
            Self::EncoderFailed => 0x0003,
            Self::SessionReplaced => 0x0004,
            Self::OwnerStopped => 0x0005,
            Self::Unknown(v) => v,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StreamErrorFrame {
    pub seq: u32,
    pub error_code: StreamErrorCode,
    pub reason: String,
}

/// Decoded Server -> Client `SBSP/1` frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SbspDownlinkFrame {
    VideoConfig(VideoConfigFrame),
    VideoFrame(VideoFrame),
    DisplayState(DisplayStateFrame),
    ClipboardEvent(ClipboardEventFrame),
    KeepalivePong(KeepalivePongFrame),
    InputAck(InputAckFrame),
    StreamError(StreamErrorFrame),
    Unknown {
        header: FrameHeader,
        payload: Vec<u8>,
    },
}

impl SbspDownlinkFrame {
    pub fn decode(header: FrameHeader, payload: Vec<u8>) -> Result<Self, SbspError> {
        let msg_type = header.msg_type;
        match msg_type {
            msg_type::VIDEO_CONFIG => {
                if payload.len() < 8 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("VIDEO_CONFIG requires >= 8 bytes, got {}", payload.len()),
                    });
                }
                Ok(Self::VideoConfig(VideoConfigFrame {
                    seq: header.seq,
                    width: u16::from_be_bytes([payload[0], payload[1]]),
                    height: u16::from_be_bytes([payload[2], payload[3]]),
                    rotation: payload[4],
                    codec_id: SbspCodecId::from_u8(payload[5]),
                    reserved: u16::from_be_bytes([payload[6], payload[7]]),
                    extradata: payload[8..].to_vec(),
                }))
            }
            msg_type::VIDEO_FRAME => {
                if payload.len() < 8 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("VIDEO_FRAME requires >= 8 bytes, got {}", payload.len()),
                    });
                }
                let pts_us = u64::from_be_bytes(payload[0..8].try_into().unwrap());
                let mut encoded_bytes = payload;
                encoded_bytes.drain(..8);
                Ok(Self::VideoFrame(VideoFrame {
                    seq: header.seq,
                    flags: header.flags,
                    pts_us,
                    encoded_bytes,
                }))
            }
            msg_type::DISPLAY_STATE => {
                if payload.len() != 8 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("DISPLAY_STATE requires 8 bytes, got {}", payload.len()),
                    });
                }
                Ok(Self::DisplayState(DisplayStateFrame {
                    seq: header.seq,
                    width: u16::from_be_bytes([payload[0], payload[1]]),
                    height: u16::from_be_bytes([payload[2], payload[3]]),
                    rotation: payload[4],
                    screen_on: payload[5] != 0,
                    flags: u16::from_be_bytes([payload[6], payload[7]]),
                }))
            }
            msg_type::CLIPBOARD_EVENT => {
                if payload.len() < 8 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!(
                            "CLIPBOARD_EVENT requires >= 8 bytes, got {}",
                            payload.len()
                        ),
                    });
                }
                if payload.len() - 8 > SBSP_MAX_CLIPBOARD_UTF8_BYTES {
                    return Err(SbspError::PayloadTooLarge {
                        msg_type,
                        payload_len: payload.len() as u32,
                        max_allowed: SBSP_MAX_CONTROL_PAYLOAD_BYTES,
                    });
                }
                let sequence = u64::from_be_bytes(payload[0..8].try_into().unwrap());
                let utf8_text = String::from_utf8(payload[8..].to_vec())
                    .map_err(|source| SbspError::InvalidUtf8 { msg_type, source })?;
                Ok(Self::ClipboardEvent(ClipboardEventFrame {
                    seq: header.seq,
                    sequence,
                    utf8_text,
                }))
            }
            msg_type::KEEPALIVE_PONG => {
                if payload.len() != 24 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("KEEPALIVE_PONG requires 24 bytes, got {}", payload.len()),
                    });
                }
                Ok(Self::KeepalivePong(KeepalivePongFrame {
                    seq: header.seq,
                    client_ts_us: u64::from_be_bytes(payload[0..8].try_into().unwrap()),
                    server_ts_us: u64::from_be_bytes(payload[8..16].try_into().unwrap()),
                    dropped_frames_total: u32::from_be_bytes(payload[16..20].try_into().unwrap()),
                    current_bitrate_bps: u32::from_be_bytes(payload[20..24].try_into().unwrap()),
                }))
            }
            msg_type::INPUT_ACK => {
                if payload.len() != 5 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("INPUT_ACK requires 5 bytes, got {}", payload.len()),
                    });
                }
                Ok(Self::InputAck(InputAckFrame {
                    seq: header.seq,
                    input_seq: u32::from_be_bytes(payload[0..4].try_into().unwrap()),
                    status: InputAckStatus::from_u8(payload[4]),
                }))
            }
            msg_type::STREAM_ERROR => {
                if payload.len() < 2 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("STREAM_ERROR requires >= 2 bytes, got {}", payload.len()),
                    });
                }
                let error_code = StreamErrorCode::from_u16(u16::from_be_bytes([payload[0], payload[1]]));
                let reason = String::from_utf8(payload[2..].to_vec())
                    .map_err(|source| SbspError::InvalidUtf8 { msg_type, source })?;
                Ok(Self::StreamError(StreamErrorFrame {
                    seq: header.seq,
                    error_code,
                    reason,
                }))
            }
            _ => Ok(Self::Unknown { header, payload }),
        }
    }

    pub fn encode(&self) -> Result<Vec<u8>, SbspError> {
        let (msg_type, flags, seq, payload) = match self {
            Self::VideoConfig(f) => {
                let mut p = Vec::with_capacity(8 + f.extradata.len());
                p.extend_from_slice(&f.width.to_be_bytes());
                p.extend_from_slice(&f.height.to_be_bytes());
                p.push(f.rotation);
                p.push(f.codec_id.to_u8());
                p.extend_from_slice(&f.reserved.to_be_bytes());
                p.extend_from_slice(&f.extradata);
                (msg_type::VIDEO_CONFIG, 0u8, f.seq, p)
            }
            Self::VideoFrame(f) => {
                let mut p = Vec::with_capacity(8 + f.encoded_bytes.len());
                p.extend_from_slice(&f.pts_us.to_be_bytes());
                p.extend_from_slice(&f.encoded_bytes);
                (msg_type::VIDEO_FRAME, f.flags, f.seq, p)
            }
            Self::DisplayState(f) => {
                let mut p = Vec::with_capacity(8);
                p.extend_from_slice(&f.width.to_be_bytes());
                p.extend_from_slice(&f.height.to_be_bytes());
                p.push(f.rotation);
                p.push(u8::from(f.screen_on));
                p.extend_from_slice(&f.flags.to_be_bytes());
                (msg_type::DISPLAY_STATE, 0u8, f.seq, p)
            }
            Self::ClipboardEvent(f) => {
                let bytes = f.utf8_text.as_bytes();
                if bytes.len() > SBSP_MAX_CLIPBOARD_UTF8_BYTES {
                    return Err(SbspError::PayloadTooLarge {
                        msg_type: msg_type::CLIPBOARD_EVENT,
                        payload_len: (8 + bytes.len()) as u32,
                        max_allowed: SBSP_MAX_CONTROL_PAYLOAD_BYTES,
                    });
                }
                let mut p = Vec::with_capacity(8 + bytes.len());
                p.extend_from_slice(&f.sequence.to_be_bytes());
                p.extend_from_slice(bytes);
                (msg_type::CLIPBOARD_EVENT, 0u8, f.seq, p)
            }
            Self::KeepalivePong(f) => {
                let mut p = Vec::with_capacity(24);
                p.extend_from_slice(&f.client_ts_us.to_be_bytes());
                p.extend_from_slice(&f.server_ts_us.to_be_bytes());
                p.extend_from_slice(&f.dropped_frames_total.to_be_bytes());
                p.extend_from_slice(&f.current_bitrate_bps.to_be_bytes());
                (msg_type::KEEPALIVE_PONG, 0u8, f.seq, p)
            }
            Self::InputAck(f) => {
                let mut p = Vec::with_capacity(5);
                p.extend_from_slice(&f.input_seq.to_be_bytes());
                p.push(f.status.to_u8());
                (msg_type::INPUT_ACK, 0u8, f.seq, p)
            }
            Self::StreamError(f) => {
                let bytes = f.reason.as_bytes();
                let mut p = Vec::with_capacity(2 + bytes.len());
                p.extend_from_slice(&f.error_code.to_u16().to_be_bytes());
                p.extend_from_slice(bytes);
                (msg_type::STREAM_ERROR, 0u8, f.seq, p)
            }
            Self::Unknown { header, payload } => {
                (header.msg_type, header.flags, header.seq, payload.clone())
            }
        };

        encode_framed(msg_type, flags, seq, &payload)
    }
}

// ---------------------------------------------------------------------------
// Uplink Frames (Client -> Server)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TouchAction {
    Down = 0,
    Up = 1,
    Move = 2,
    Cancel = 3,
}

impl TouchAction {
    pub fn from_u8(val: u8) -> Result<Self, SbspError> {
        match val {
            0 => Ok(Self::Down),
            1 => Ok(Self::Up),
            2 => Ok(Self::Move),
            3 => Ok(Self::Cancel),
            other => Err(SbspError::MalformedFrame {
                msg_type: msg_type::INPUT_TOUCH,
                reason: format!("invalid touch action {other}"),
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct InputTouchFrame {
    pub action: TouchAction,
    pub pointer_id: u64,
    pub x: u32,
    pub y: u32,
    pub width: u16,
    pub height: u16,
    pub pressure: u16,
    pub buttons: u8,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum KeyAction {
    Down = 0,
    Up = 1,
}

impl KeyAction {
    pub fn from_u8(val: u8) -> Result<Self, SbspError> {
        match val {
            0 => Ok(Self::Down),
            1 => Ok(Self::Up),
            other => Err(SbspError::MalformedFrame {
                msg_type: msg_type::INPUT_KEY,
                reason: format!("invalid key action {other}"),
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct InputKeyFrame {
    pub action: KeyAction,
    pub android_keycode: u32,
    pub repeat: u32,
    pub meta_state: u32,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct InputScrollFrame {
    pub x: u32,
    pub y: u32,
    pub width: u16,
    pub height: u16,
    pub hscroll: f32,
    pub vscroll: f32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum GlobalAction {
    Back = 0x01,
    Home = 0x02,
    Recents = 0x03,
    NotificationsShade = 0x04,
    QuickSettings = 0x05,
    PowerWakeOrLock = 0x06,
    VolumeUp = 0x07,
    VolumeDown = 0x08,
    RotateDevice = 0x09,
}

impl GlobalAction {
    pub fn from_u8(val: u8) -> Result<Self, SbspError> {
        match val {
            0x01 => Ok(Self::Back),
            0x02 => Ok(Self::Home),
            0x03 => Ok(Self::Recents),
            0x04 => Ok(Self::NotificationsShade),
            0x05 => Ok(Self::QuickSettings),
            0x06 => Ok(Self::PowerWakeOrLock),
            0x07 => Ok(Self::VolumeUp),
            0x08 => Ok(Self::VolumeDown),
            0x09 => Ok(Self::RotateDevice),
            other => Err(SbspError::MalformedFrame {
                msg_type: msg_type::INPUT_GLOBAL_ACTION,
                reason: format!("invalid global action 0x{other:02x}"),
            }),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SetClipboardFrame {
    pub paste_immediately: bool,
    pub sequence: u64,
    pub utf8_text: String,
}

/// Client -> Server `SBSP/1` frame.
#[derive(Debug, Clone, PartialEq)]
pub enum SbspUplinkFrame {
    InputTouch(InputTouchFrame),
    InputKey(InputKeyFrame),
    InputText(String),
    InputScroll(InputScrollFrame),
    InputGlobalAction(GlobalAction),
    SetClipboard(SetClipboardFrame),
    RequestKeyframe,
    KeepalivePing { client_ts_us: u64 },
}

impl SbspUplinkFrame {
    pub fn encode(&self, seq: u32) -> Result<Vec<u8>, SbspError> {
        match self {
            Self::InputTouch(f) => {
                let mut p = Vec::with_capacity(24);
                p.push(f.action as u8);
                p.extend_from_slice(&f.pointer_id.to_be_bytes());
                p.extend_from_slice(&f.x.to_be_bytes());
                p.extend_from_slice(&f.y.to_be_bytes());
                p.extend_from_slice(&f.width.to_be_bytes());
                p.extend_from_slice(&f.height.to_be_bytes());
                p.extend_from_slice(&f.pressure.to_be_bytes());
                p.push(f.buttons);
                encode_framed(msg_type::INPUT_TOUCH, 0, seq, &p)
            }
            Self::InputKey(f) => {
                let mut p = Vec::with_capacity(13);
                p.push(f.action as u8);
                p.extend_from_slice(&f.android_keycode.to_be_bytes());
                p.extend_from_slice(&f.repeat.to_be_bytes());
                p.extend_from_slice(&f.meta_state.to_be_bytes());
                encode_framed(msg_type::INPUT_KEY, 0, seq, &p)
            }
            Self::InputText(text) => {
                let bytes = text.as_bytes();
                if bytes.len() > SBSP_MAX_INPUT_TEXT_BYTES {
                    return Err(SbspError::PayloadTooLarge {
                        msg_type: msg_type::INPUT_TEXT,
                        payload_len: bytes.len() as u32,
                        max_allowed: SBSP_MAX_INPUT_TEXT_BYTES as u32,
                    });
                }
                encode_framed(msg_type::INPUT_TEXT, 0, seq, bytes)
            }
            Self::InputScroll(f) => {
                let mut p = Vec::with_capacity(20);
                p.extend_from_slice(&f.x.to_be_bytes());
                p.extend_from_slice(&f.y.to_be_bytes());
                p.extend_from_slice(&f.width.to_be_bytes());
                p.extend_from_slice(&f.height.to_be_bytes());
                p.extend_from_slice(&f.hscroll.to_be_bytes());
                p.extend_from_slice(&f.vscroll.to_be_bytes());
                encode_framed(msg_type::INPUT_SCROLL, 0, seq, &p)
            }
            Self::InputGlobalAction(action) => {
                encode_framed(msg_type::INPUT_GLOBAL_ACTION, 0, seq, &[*action as u8])
            }
            Self::SetClipboard(f) => {
                let bytes = f.utf8_text.as_bytes();
                if bytes.len() > SBSP_MAX_CLIPBOARD_UTF8_BYTES {
                    return Err(SbspError::PayloadTooLarge {
                        msg_type: msg_type::SET_CLIPBOARD,
                        payload_len: (9 + bytes.len()) as u32,
                        max_allowed: SBSP_MAX_CONTROL_PAYLOAD_BYTES,
                    });
                }
                let mut p = Vec::with_capacity(9 + bytes.len());
                p.push(u8::from(f.paste_immediately));
                p.extend_from_slice(&f.sequence.to_be_bytes());
                p.extend_from_slice(bytes);
                encode_framed(msg_type::SET_CLIPBOARD, 0, seq, &p)
            }
            Self::RequestKeyframe => encode_framed(msg_type::REQUEST_KEYFRAME, 0, seq, &[]),
            Self::KeepalivePing { client_ts_us } => {
                encode_framed(msg_type::KEEPALIVE_PING, 0, seq, &client_ts_us.to_be_bytes())
            }
        }
    }

    pub fn decode(header: FrameHeader, payload: Vec<u8>) -> Result<(u32, Self), SbspError> {
        let msg_type = header.msg_type;
        let frame = match msg_type {
            msg_type::INPUT_TOUCH => {
                if payload.len() != 24 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("INPUT_TOUCH requires 24 bytes, got {}", payload.len()),
                    });
                }
                Self::InputTouch(InputTouchFrame {
                    action: TouchAction::from_u8(payload[0])?,
                    pointer_id: u64::from_be_bytes(payload[1..9].try_into().unwrap()),
                    x: u32::from_be_bytes(payload[9..13].try_into().unwrap()),
                    y: u32::from_be_bytes(payload[13..17].try_into().unwrap()),
                    width: u16::from_be_bytes([payload[17], payload[18]]),
                    height: u16::from_be_bytes([payload[19], payload[20]]),
                    pressure: u16::from_be_bytes([payload[21], payload[22]]),
                    buttons: payload[23],
                })
            }
            msg_type::INPUT_KEY => {
                if payload.len() != 13 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("INPUT_KEY requires 13 bytes, got {}", payload.len()),
                    });
                }
                Self::InputKey(InputKeyFrame {
                    action: KeyAction::from_u8(payload[0])?,
                    android_keycode: u32::from_be_bytes(payload[1..5].try_into().unwrap()),
                    repeat: u32::from_be_bytes(payload[5..9].try_into().unwrap()),
                    meta_state: u32::from_be_bytes(payload[9..13].try_into().unwrap()),
                })
            }
            msg_type::INPUT_TEXT => {
                if payload.len() > SBSP_MAX_INPUT_TEXT_BYTES {
                    return Err(SbspError::PayloadTooLarge {
                        msg_type,
                        payload_len: payload.len() as u32,
                        max_allowed: SBSP_MAX_INPUT_TEXT_BYTES as u32,
                    });
                }
                let text = String::from_utf8(payload)
                    .map_err(|source| SbspError::InvalidUtf8 { msg_type, source })?;
                Self::InputText(text)
            }
            msg_type::INPUT_SCROLL => {
                if payload.len() != 20 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("INPUT_SCROLL requires 20 bytes, got {}", payload.len()),
                    });
                }
                Self::InputScroll(InputScrollFrame {
                    x: u32::from_be_bytes(payload[0..4].try_into().unwrap()),
                    y: u32::from_be_bytes(payload[4..8].try_into().unwrap()),
                    width: u16::from_be_bytes([payload[8], payload[9]]),
                    height: u16::from_be_bytes([payload[10], payload[11]]),
                    hscroll: f32::from_be_bytes(payload[12..16].try_into().unwrap()),
                    vscroll: f32::from_be_bytes(payload[16..20].try_into().unwrap()),
                })
            }
            msg_type::INPUT_GLOBAL_ACTION => {
                if payload.len() != 1 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!(
                            "INPUT_GLOBAL_ACTION requires 1 byte, got {}",
                            payload.len()
                        ),
                    });
                }
                Self::InputGlobalAction(GlobalAction::from_u8(payload[0])?)
            }
            msg_type::SET_CLIPBOARD => {
                if payload.len() < 9 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("SET_CLIPBOARD requires >= 9 bytes, got {}", payload.len()),
                    });
                }
                if payload.len() - 9 > SBSP_MAX_CLIPBOARD_UTF8_BYTES {
                    return Err(SbspError::PayloadTooLarge {
                        msg_type,
                        payload_len: payload.len() as u32,
                        max_allowed: SBSP_MAX_CONTROL_PAYLOAD_BYTES,
                    });
                }
                let paste_immediately = payload[0] != 0;
                let sequence = u64::from_be_bytes(payload[1..9].try_into().unwrap());
                let utf8_text = String::from_utf8(payload[9..].to_vec())
                    .map_err(|source| SbspError::InvalidUtf8 { msg_type, source })?;
                Self::SetClipboard(SetClipboardFrame {
                    paste_immediately,
                    sequence,
                    utf8_text,
                })
            }
            msg_type::REQUEST_KEYFRAME => {
                if !payload.is_empty() {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!(
                            "REQUEST_KEYFRAME requires 0 bytes, got {}",
                            payload.len()
                        ),
                    });
                }
                Self::RequestKeyframe
            }
            msg_type::KEEPALIVE_PING => {
                if payload.len() != 8 {
                    return Err(SbspError::MalformedFrame {
                        msg_type,
                        reason: format!("KEEPALIVE_PING requires 8 bytes, got {}", payload.len()),
                    });
                }
                Self::KeepalivePing {
                    client_ts_us: u64::from_be_bytes(payload[0..8].try_into().unwrap()),
                }
            }
            other => {
                return Err(SbspError::MalformedFrame {
                    msg_type: other,
                    reason: format!("unknown uplink msg_type 0x{other:02x}"),
                });
            }
        };
        Ok((header.seq, frame))
    }
}

fn encode_framed(msg_type: u8, flags: u8, seq: u32, payload: &[u8]) -> Result<Vec<u8>, SbspError> {
    let payload_len = u32::try_from(payload.len()).map_err(|_| SbspError::PayloadTooLarge {
        msg_type,
        payload_len: u32::MAX,
        max_allowed: max_payload_len_for_type(msg_type),
    })?;
    let max_allowed = max_payload_len_for_type(msg_type);
    if payload_len > max_allowed {
        return Err(SbspError::PayloadTooLarge {
            msg_type,
            payload_len,
            max_allowed,
        });
    }
    let header = FrameHeader {
        msg_type,
        flags,
        reserved: 0,
        payload_len,
        seq,
    };
    let mut out = Vec::with_capacity(SBSP_FRAME_HEADER_LEN + payload.len());
    out.extend_from_slice(&header.encode());
    out.extend_from_slice(payload);
    Ok(out)
}

/// Reads a single raw `(FrameHeader, payload)` from an async stream, enforcing payload caps before allocation.
pub async fn read_raw_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
) -> Result<(FrameHeader, Vec<u8>), SbspError> {
    let mut hdr_buf = [0u8; SBSP_FRAME_HEADER_LEN];
    reader.read_exact(&mut hdr_buf).await?;
    let header = FrameHeader::decode(&hdr_buf)?;
    let mut payload = vec![0u8; header.payload_len as usize];
    if !payload.is_empty() {
        reader.read_exact(&mut payload).await?;
    }
    Ok((header, payload))
}

/// Reads and decodes a single downlink `SBSP/1` frame from an async stream.
pub async fn read_downlink_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
) -> Result<SbspDownlinkFrame, SbspError> {
    let (header, payload) = read_raw_frame(reader).await?;
    SbspDownlinkFrame::decode(header, payload)
}

/// Encodes, writes, and flushes an uplink `SBSP/1` frame onto an async stream.
pub async fn write_uplink_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    seq: u32,
    frame: &SbspUplinkFrame,
) -> Result<(), SbspError> {
    let bytes = frame.encode(seq)?;
    writer.write_all(&bytes).await?;
    writer.flush().await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::Path;

    fn sbsp_fixture(name: &str) -> Vec<u8> {
        let path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../../shared/fixtures/sbsp")
            .join(name);
        fs::read(&path).unwrap_or_else(|e| panic!("failed to read {}: {e}", path.display()))
    }

    #[test]
    fn golden_client_hello_and_server_hello_byte_for_byte_parity() {
        let ch_bin = sbsp_fixture("client_hello.bin");
        let ch_arr: [u8; SBSP_CLIENT_HELLO_LEN] = ch_bin.as_slice().try_into().unwrap();
        let ch = ClientHello::decode(&ch_arr).unwrap();
        assert_eq!(ch.protocol_major, 1);
        assert_eq!(ch.protocol_minor, 0);
        assert_eq!(ch.client_flags, 5);
        assert_eq!(ch.reserved, 0);
        assert_eq!(ch.encode().as_slice(), ch_bin.as_slice());

        // Token in client_hello.bin matches base64url token in valid/stream-session-response.json
        let token_decoded =
            decode_stream_token("EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8").unwrap();
        assert_eq!(ch.stream_token, token_decoded);

        let sh_bin = sbsp_fixture("server_hello.bin");
        let sh_arr: [u8; SBSP_SERVER_HELLO_LEN] = sh_bin.as_slice().try_into().unwrap();
        let sh = ServerHello::decode(&sh_arr).unwrap();
        assert_eq!(sh.protocol_major, 1);
        assert_eq!(sh.status, ServerHelloStatus::Ok);
        assert_eq!(sh.negotiated_flags, 5);
        assert_eq!(sh.codec_id, SbspCodecId::H264);
        assert_eq!(sh.backend_mode, SbspBackendMode::ShizukuScrcpy);
        assert_eq!(sh.initial_width, 1080);
        assert_eq!(sh.initial_height, 2400);
        assert_eq!(sh.initial_rotation, 0);
        assert_eq!(sh.input_capabilities, 63);
        assert_eq!(sh.server_time_us, 1_765_361_730_123_456);
        assert_eq!(sh.encode().as_slice(), sh_bin.as_slice());
    }

    #[test]
    fn golden_video_config_and_video_frame_idr_byte_for_byte_parity() {
        let vc_bin = sbsp_fixture("video_config.bin");
        let vc_hdr = FrameHeader::decode(vc_bin[0..12].try_into().unwrap()).unwrap();
        let vc = SbspDownlinkFrame::decode(vc_hdr, vc_bin[12..].to_vec()).unwrap();
        match &vc {
            SbspDownlinkFrame::VideoConfig(cfg) => {
                assert_eq!(cfg.seq, 1);
                assert_eq!(cfg.width, 1080);
                assert_eq!(cfg.height, 2400);
                assert_eq!(cfg.rotation, 0);
                assert_eq!(cfg.codec_id, SbspCodecId::H264);
                assert_eq!(cfg.reserved, 0);
                assert_eq!(cfg.extradata.len(), 21);
            }
            other => panic!("expected VideoConfig, got {other:?}"),
        }
        assert_eq!(vc.encode().unwrap(), vc_bin);

        let idr_bin = sbsp_fixture("video_frame_idr.bin");
        let idr_hdr = FrameHeader::decode(idr_bin[0..12].try_into().unwrap()).unwrap();
        let idr = SbspDownlinkFrame::decode(idr_hdr, idr_bin[12..].to_vec()).unwrap();
        match &idr {
            SbspDownlinkFrame::VideoFrame(vf) => {
                assert_eq!(vf.seq, 2);
                assert!(vf.is_keyframe());
                assert!(!vf.has_discontinuity());
                assert_eq!(vf.pts_us, 33_333);
                assert_eq!(vf.encoded_bytes.len(), 10);
            }
            other => panic!("expected VideoFrame, got {other:?}"),
        }
        assert_eq!(idr.encode().unwrap(), idr_bin);
    }

    #[test]
    fn golden_input_touch_and_input_key_byte_for_byte_parity() {
        let touch_bin = sbsp_fixture("input_touch.bin");
        let touch_hdr = FrameHeader::decode(touch_bin[0..12].try_into().unwrap()).unwrap();
        let (seq, touch) = SbspUplinkFrame::decode(touch_hdr, touch_bin[12..].to_vec()).unwrap();
        assert_eq!(seq, 10);
        assert_eq!(
            touch,
            SbspUplinkFrame::InputTouch(InputTouchFrame {
                action: TouchAction::Down,
                pointer_id: 1,
                x: 540,
                y: 1200,
                width: 1080,
                height: 2400,
                pressure: 65_535,
                buttons: 1,
            })
        );
        assert_eq!(touch.encode(10).unwrap(), touch_bin);

        let key_bin = sbsp_fixture("input_key.bin");
        let key_hdr = FrameHeader::decode(key_bin[0..12].try_into().unwrap()).unwrap();
        let (kseq, key) = SbspUplinkFrame::decode(key_hdr, key_bin[12..].to_vec()).unwrap();
        assert_eq!(kseq, 11);
        assert_eq!(
            key,
            SbspUplinkFrame::InputKey(InputKeyFrame {
                action: KeyAction::Down,
                android_keycode: 66,
                repeat: 0,
                meta_state: 1,
            })
        );
        assert_eq!(key.encode(11).unwrap(), key_bin);
    }

    #[test]
    fn roundtrips_all_remaining_downlink_and_uplink_frame_types() {
        let downlinks = vec![
            SbspDownlinkFrame::DisplayState(DisplayStateFrame {
                seq: 3,
                width: 1080,
                height: 2400,
                rotation: 1,
                screen_on: false,
                flags: DISPLAY_FLAG_SECURE_ACTIVE,
            }),
            SbspDownlinkFrame::ClipboardEvent(ClipboardEventFrame {
                seq: 4,
                sequence: 99,
                utf8_text: "Hello Synkro".to_owned(),
            }),
            SbspDownlinkFrame::KeepalivePong(KeepalivePongFrame {
                seq: 5,
                client_ts_us: 100_000,
                server_ts_us: 200_000,
                dropped_frames_total: 7,
                current_bitrate_bps: 4_000_000,
            }),
            SbspDownlinkFrame::InputAck(InputAckFrame {
                seq: 6,
                input_seq: 10,
                status: InputAckStatus::UnsupportedInFallback,
            }),
            SbspDownlinkFrame::StreamError(StreamErrorFrame {
                seq: 7,
                error_code: StreamErrorCode::ShizukuDied,
                reason: "binder died".to_owned(),
            }),
        ];
        for frame in downlinks {
            let encoded = frame.encode().unwrap();
            let hdr = FrameHeader::decode(encoded[0..12].try_into().unwrap()).unwrap();
            let decoded = SbspDownlinkFrame::decode(hdr, encoded[12..].to_vec()).unwrap();
            assert_eq!(decoded, frame);
        }

        let uplinks = vec![
            SbspUplinkFrame::InputText("utf8 café 🚀".to_owned()),
            SbspUplinkFrame::InputScroll(InputScrollFrame {
                x: 200,
                y: 400,
                width: 1080,
                height: 2400,
                hscroll: -0.5,
                vscroll: 1.0,
            }),
            SbspUplinkFrame::InputGlobalAction(GlobalAction::Home),
            SbspUplinkFrame::SetClipboard(SetClipboardFrame {
                paste_immediately: true,
                sequence: 42,
                utf8_text: "paste me".to_owned(),
            }),
            SbspUplinkFrame::RequestKeyframe,
            SbspUplinkFrame::KeepalivePing {
                client_ts_us: 987_654,
            },
        ];
        for (idx, frame) in uplinks.into_iter().enumerate() {
            let seq = (idx + 20) as u32;
            let encoded = frame.encode(seq).unwrap();
            let hdr = FrameHeader::decode(encoded[0..12].try_into().unwrap()).unwrap();
            let (dseq, decoded) = SbspUplinkFrame::decode(hdr, encoded[12..].to_vec()).unwrap();
            assert_eq!(dseq, seq);
            assert_eq!(decoded, frame);
        }
    }

    #[test]
    fn rejects_bad_magic_oversize_payloads_and_invalid_tokens() {
        let mut bad_ch = ClientHello::new(0, [0u8; 32]).encode();
        bad_ch[0] = b'X';
        assert!(matches!(
            ClientHello::decode(&bad_ch),
            Err(SbspError::InvalidMagic(_))
        ));

        // Oversize control frame (> 64 KiB) rejected before allocation
        let oversize_ctrl = FrameHeader {
            msg_type: msg_type::CLIPBOARD_EVENT,
            flags: 0,
            reserved: 0,
            payload_len: SBSP_MAX_CONTROL_PAYLOAD_BYTES + 1,
            seq: 1,
        }
        .encode();
        assert!(matches!(
            FrameHeader::decode(&oversize_ctrl),
            Err(SbspError::PayloadTooLarge { .. })
        ));

        // Oversize video frame (> 16 MiB) rejected before allocation
        let oversize_vid = FrameHeader {
            msg_type: msg_type::VIDEO_FRAME,
            flags: 0,
            reserved: 0,
            payload_len: SBSP_MAX_VIDEO_PAYLOAD_BYTES + 1,
            seq: 2,
        }
        .encode();
        assert!(matches!(
            FrameHeader::decode(&oversize_vid),
            Err(SbspError::PayloadTooLarge { .. })
        ));

        // Invalid stream tokens
        assert!(decode_stream_token("short").is_err());
        assert!(decode_stream_token("EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi=").is_err());
        assert!(decode_stream_token("EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi+").is_err());
    }
}
