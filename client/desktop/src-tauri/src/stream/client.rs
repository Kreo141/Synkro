//! `SBSP/1` SPKI-Pinned TLS 1.3 Stream Client (`TCP :8444`, Task C-07).
//!
//! Features:
//! - Enforces TLS 1.3 + exact SHA-256 SPKI certificate pinning via [`build_tls13_pinned_stream_config`].
//! - Enforces `TCP_NODELAY = true` for immediate low-latency input packet transmission.
//! - Performs fixed 48-byte `ClientHello` -> 24-byte `ServerHello` handshake.
//! - Spawns full-duplex reader & writer tasks with monotonic uplink `seq` numbering.
//! - Sends `KEEPALIVE_PING` every `2s` (configurable), computes RTT from `KEEPALIVE_PONG`,
//!   and detects stalls if no `VIDEO_FRAME` or `KEEPALIVE_PONG` arrives within `5s` (configurable).
//! - Demuxes `VIDEO_CONFIG` (never dropped) and `VIDEO_FRAME` into a bounded(2) drop-stale
//!   [`VideoPacketReceiver`] while routing control events cleanly to `events_rx`.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use rustls::pki_types::ServerName;
use tokio::io::{AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, watch};
use tokio::time::{self, Instant};
use tokio_rustls::TlsConnector;
use tracing::{debug, info, warn};

use crate::contracts::SYNKRO_DEFAULT_STREAM_PORT;
use crate::net::tls::build_tls13_pinned_stream_config;
use crate::stream::protocol::{
    decode_stream_token, read_downlink_frame, write_uplink_frame, ClientHello,
    ClipboardEventFrame, DisplayStateFrame, GlobalAction, InputAckFrame, InputKeyFrame,
    InputScrollFrame, InputTouchFrame, SbspDownlinkFrame, SbspError, SbspUplinkFrame, ServerHello,
    ServerHelloStatus, SetClipboardFrame, StreamErrorFrame, VideoConfigFrame,
    CLIENT_FLAG_SUPPORTS_CLIPBOARD, CLIENT_FLAG_SUPPORTS_H265,
};
use crate::stream::queue::{video_packet_channel, VideoPacketReceiver, VIDEO_QUEUE_CAPACITY};
use crate::stream::SBSP_SERVER_HELLO_LEN;

pub const DEFAULT_KEEPALIVE_INTERVAL: Duration = Duration::from_secs(2);
pub const DEFAULT_STALL_TIMEOUT: Duration = Duration::from_secs(5);
pub const DEFAULT_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

/// Configuration for connecting to an Android server's `SBSP/1` stream listener (`:8444`).
#[derive(Debug, Clone)]
pub struct SbspClientConfig {
    pub host: String,
    pub port: u16,
    pub spki_sha256_pin: String,
    /// Single-use 43-char unpadded base64url `stream_token` from `POST/GET /api/v1/stream/sessions`.
    pub stream_token_b64url: String,
    pub client_flags: u16,
    pub keepalive_interval: Duration,
    pub stall_timeout: Duration,
    pub connect_timeout: Duration,
}

impl SbspClientConfig {
    #[must_use]
    pub fn new(
        host: impl Into<String>,
        spki_sha256_pin: impl Into<String>,
        stream_token_b64url: impl Into<String>,
    ) -> Self {
        Self {
            host: host.into(),
            port: SYNKRO_DEFAULT_STREAM_PORT,
            spki_sha256_pin: spki_sha256_pin.into(),
            stream_token_b64url: stream_token_b64url.into(),
            client_flags: CLIENT_FLAG_SUPPORTS_H265 | CLIENT_FLAG_SUPPORTS_CLIPBOARD,
            keepalive_interval: DEFAULT_KEEPALIVE_INTERVAL,
            stall_timeout: DEFAULT_STALL_TIMEOUT,
            connect_timeout: DEFAULT_CONNECT_TIMEOUT,
        }
    }
}

/// Live stream telemetry updated from `KEEPALIVE_PONG` and local queue counters.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct StreamTelemetry {
    pub rtt_us: Option<u64>,
    pub last_server_ts_us: Option<u64>,
    pub server_dropped_frames_total: u32,
    pub current_bitrate_bps: u32,
    pub local_dropped_stale_frames: u64,
    pub received_video_frames: u64,
}

/// Non-video control and lifecycle events emitted by an active [`SbspSession`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SbspStreamEvent {
    VideoConfig(VideoConfigFrame),
    DisplayState(DisplayStateFrame),
    Clipboard(ClipboardEventFrame),
    InputAck(InputAckFrame),
    KeepaliveTelemetry(StreamTelemetry),
    StreamError(StreamErrorFrame),
    Stalled { silent_for_ms: u64 },
    Disconnected { reason: String },
    Closed,
}

/// Cloneable async handle for sending uplink input & control frames over `SBSP/1`.
#[derive(Clone)]
pub struct SbspUplinkSender {
    tx: mpsc::Sender<SbspUplinkFrame>,
    shutdown_tx: watch::Sender<bool>,
}

impl SbspUplinkSender {
    async fn send_frame(&self, frame: SbspUplinkFrame) -> Result<(), SbspError> {
        self.tx.send(frame).await.map_err(|_| SbspError::ChannelClosed)
    }

    pub async fn send_touch(&self, frame: InputTouchFrame) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::InputTouch(frame)).await
    }

    pub async fn send_key(&self, frame: InputKeyFrame) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::InputKey(frame)).await
    }

    pub async fn send_text(&self, text: impl Into<String>) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::InputText(text.into())).await
    }

    pub async fn send_scroll(&self, frame: InputScrollFrame) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::InputScroll(frame)).await
    }

    pub async fn send_global_action(&self, action: GlobalAction) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::InputGlobalAction(action))
            .await
    }

    pub async fn send_clipboard(&self, frame: SetClipboardFrame) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::SetClipboard(frame)).await
    }

    pub async fn request_keyframe(&self) -> Result<(), SbspError> {
        self.send_frame(SbspUplinkFrame::RequestKeyframe).await
    }

    /// Non-blocking keyframe request suitable for dedicated OS decode threads.
    pub fn try_request_keyframe(&self) -> Result<(), SbspError> {
        match self.tx.try_send(SbspUplinkFrame::RequestKeyframe) {
            Ok(()) | Err(mpsc::error::TrySendError::Full(_)) => Ok(()),
            Err(mpsc::error::TrySendError::Closed(_)) => Err(SbspError::ChannelClosed),
        }
    }

    /// Signals graceful teardown of reader and writer tasks.
    pub fn close(&self) {
        let _ = self.shutdown_tx.send(true);
    }
}

/// Active full-duplex `SBSP/1` stream session returned by [`SbspClient::connect`].
pub struct SbspSession {
    pub server_hello: ServerHello,
    pub sender: SbspUplinkSender,
    pub video_rx: VideoPacketReceiver,
    pub events_rx: mpsc::Receiver<SbspStreamEvent>,
    telemetry: Arc<Mutex<StreamTelemetry>>,
    reader_handle: tokio::task::JoinHandle<()>,
    writer_handle: tokio::task::JoinHandle<()>,
}

impl SbspSession {
    #[must_use]
    pub fn telemetry(&self) -> StreamTelemetry {
        *self.telemetry.lock().unwrap_or_else(|e| e.into_inner())
    }

    #[must_use]
    pub fn dropped_stale_frames(&self) -> u64 {
        self.video_rx.dropped_stale_frames()
    }

    /// Signals shutdown and awaits background reader/writer task completion.
    pub async fn shutdown(self) {
        self.sender.close();
        let _ = self.reader_handle.await;
        let _ = self.writer_handle.await;
    }
}

/// Entry point for establishing SPKI-pinned TLS 1.3 `SBSP/1` sessions.
pub struct SbspClient;

impl SbspClient {
    /// Opens a TLS 1.3 SPKI-pinned connection to `<host>:<port>`, enables `TCP_NODELAY`,
    /// completes the `SBSP/1` handshake, and spawns reader/writer tasks.
    pub async fn connect(config: SbspClientConfig) -> Result<SbspSession, SbspError> {
        let token_bytes = decode_stream_token(&config.stream_token_b64url)?;
        let tls_config = build_tls13_pinned_stream_config(&config.spki_sha256_pin)?;
        let server_name = ServerName::try_from(config.host.clone())
            .map_err(|e| SbspError::InvalidServerName(e.to_string()))?;

        let tcp_stream = time::timeout(
            config.connect_timeout,
            TcpStream::connect((config.host.as_str(), config.port)),
        )
        .await
        .map_err(|_| SbspError::Timeout(format!("TCP connect to {}:{}", config.host, config.port)))??;

        // Mandatory per STREAM_BINARY_PROTOCOL.md §1
        tcp_stream.set_nodelay(true)?;

        let connector = TlsConnector::from(Arc::new(tls_config));
        let mut tls_stream = time::timeout(
            config.connect_timeout,
            connector.connect(server_name, tcp_stream),
        )
        .await
        .map_err(|_| SbspError::Timeout("TLS 1.3 handshake timed out".into()))??;

        // Send 48-byte ClientHello
        let client_hello = ClientHello::new(config.client_flags, token_bytes);
        tls_stream.write_all(&client_hello.encode()).await?;
        tls_stream.flush().await?;

        // Read 24-byte ServerHello
        let mut sh_buf = [0u8; SBSP_SERVER_HELLO_LEN];
        time::timeout(config.connect_timeout, tls_stream.read_exact(&mut sh_buf))
            .await
            .map_err(|_| SbspError::Timeout("ServerHello read timed out".into()))??;

        let server_hello = ServerHello::decode(&sh_buf)?;
        if server_hello.status != ServerHelloStatus::Ok {
            return Err(SbspError::HandshakeRejected(server_hello.status));
        }

        info!(
            host = %config.host,
            port = config.port,
            codec = ?server_hello.codec_id,
            backend = ?server_hello.backend_mode,
            width = server_hello.initial_width,
            height = server_hello.initial_height,
            "SBSP/1 TLS 1.3 handshake succeeded"
        );

        let (read_half, mut write_half) = tokio::io::split(tls_stream);
        // Buffer TLS reads to minimize BiLock contention with uplink writes and batch small headers.
        let mut read_half = BufReader::with_capacity(64 * 1024, read_half);
        let (video_tx, video_rx) = video_packet_channel(VIDEO_QUEUE_CAPACITY);
        let (events_tx, events_rx) = mpsc::channel(64);
        let (uplink_tx, mut uplink_rx) = mpsc::channel::<SbspUplinkFrame>(64);
        let (shutdown_tx, mut writer_shutdown_rx) = watch::channel(false);
        let mut reader_shutdown_rx = shutdown_tx.subscribe();

        let telemetry = Arc::new(Mutex::new(StreamTelemetry::default()));
        let session_start = Instant::now();

        // Writer task: uplink frames + periodic KEEPALIVE_PING
        let writer_shutdown_trigger = shutdown_tx.clone();
        let keepalive_dur = config.keepalive_interval;
        let writer_handle = tokio::spawn(async move {
            let mut seq: u32 = 0;
            let mut ping_interval = time::interval(keepalive_dur);
            ping_interval.set_missed_tick_behavior(time::MissedTickBehavior::Delay);
            ping_interval.tick().await; // consume immediate initial tick
            let mut uplink_closed = false;

            loop {
                tokio::select! {
                    res = writer_shutdown_rx.changed() => {
                        if res.is_err() || *writer_shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = ping_interval.tick() => {
                        seq = seq.wrapping_add(1).max(1);
                        let ping = SbspUplinkFrame::KeepalivePing {
                            client_ts_us: session_start.elapsed().as_micros() as u64,
                        };
                        if let Err(err) = write_uplink_frame(&mut write_half, seq, &ping).await {
                            warn!(error = %err, "failed to write SBSP KEEPALIVE_PING");
                            let _ = writer_shutdown_trigger.send(true);
                            break;
                        }
                    }
                    maybe_frame = uplink_rx.recv(), if !uplink_closed => {
                        let Some(frame) = maybe_frame else {
                            uplink_closed = true;
                            continue;
                        };
                        seq = seq.wrapping_add(1).max(1);
                        if let Err(err) = write_uplink_frame(&mut write_half, seq, &frame).await {
                            warn!(error = %err, "failed to write SBSP uplink frame");
                            let _ = writer_shutdown_trigger.send(true);
                            break;
                        }
                    }
                }
            }
            let _ = write_half.shutdown().await;
        });

        // Reader task: downlink demux + bounded(8) drop-stale video queue + stall watchdog
        let reader_telemetry = Arc::clone(&telemetry);
        let reader_shutdown_trigger = shutdown_tx.clone();
        let stall_timeout = config.stall_timeout;
        let reader_handle = tokio::spawn(async move {
            let mut last_liveness = Instant::now();

            loop {
                let stall_deadline = last_liveness + stall_timeout;
                tokio::select! {
                    res = reader_shutdown_rx.changed() => {
                        if res.is_err() || *reader_shutdown_rx.borrow() {
                            // Never block teardown on a full control-event channel before closing video_tx.
                            let _ = events_tx.try_send(SbspStreamEvent::Closed);
                            break;
                        }
                    }
                    _ = time::sleep_until(stall_deadline) => {
                        let silent_for_ms = last_liveness.elapsed().as_millis() as u64;
                        warn!(silent_for_ms, "SBSP/1 stream stalled; triggering teardown");
                        let _ = events_tx.send(SbspStreamEvent::Stalled { silent_for_ms }).await;
                        let _ = reader_shutdown_trigger.send(true);
                        break;
                    }
                    frame_res = read_downlink_frame(&mut read_half) => {
                        match frame_res {
                            Ok(SbspDownlinkFrame::VideoConfig(cfg)) => {
                                // Never drop VIDEO_CONFIG; deliver both in-order to decoder and to control events.
                                video_tx.push_config(cfg.clone());
                                let _ = events_tx.send(SbspStreamEvent::VideoConfig(cfg)).await;
                            }
                            Ok(SbspDownlinkFrame::VideoFrame(vf)) => {
                                last_liveness = Instant::now();
                                video_tx.push_frame(vf);
                                let dropped = video_tx.dropped_stale_frames();
                                let mut t = reader_telemetry.lock().unwrap_or_else(|e| e.into_inner());
                                t.received_video_frames = t.received_video_frames.saturating_add(1);
                                t.local_dropped_stale_frames = dropped;
                            }
                            Ok(SbspDownlinkFrame::KeepalivePong(pong)) => {
                                last_liveness = Instant::now();
                                let now_us = session_start.elapsed().as_micros() as u64;
                                let rtt_us = now_us.saturating_sub(pong.client_ts_us);
                                let snapshot = {
                                    let mut t = reader_telemetry.lock().unwrap_or_else(|e| e.into_inner());
                                    t.rtt_us = Some(rtt_us);
                                    t.last_server_ts_us = Some(pong.server_ts_us);
                                    t.server_dropped_frames_total = pong.dropped_frames_total;
                                    t.current_bitrate_bps = pong.current_bitrate_bps;
                                    t.local_dropped_stale_frames = video_tx.dropped_stale_frames();
                                    *t
                                };
                                let _ = events_tx.send(SbspStreamEvent::KeepaliveTelemetry(snapshot)).await;
                            }
                            Ok(SbspDownlinkFrame::DisplayState(ds)) => {
                                let _ = events_tx.send(SbspStreamEvent::DisplayState(ds)).await;
                            }
                            Ok(SbspDownlinkFrame::ClipboardEvent(cb)) => {
                                let _ = events_tx.send(SbspStreamEvent::Clipboard(cb)).await;
                            }
                            Ok(SbspDownlinkFrame::InputAck(ack)) => {
                                let _ = events_tx.send(SbspStreamEvent::InputAck(ack)).await;
                            }
                            Ok(SbspDownlinkFrame::StreamError(err)) => {
                                warn!(code = ?err.error_code, reason = %err.reason, "received SBSP STREAM_ERROR");
                                let _ = events_tx.send(SbspStreamEvent::StreamError(err)).await;
                                let _ = reader_shutdown_trigger.send(true);
                                break;
                            }
                            Ok(SbspDownlinkFrame::Unknown { header, .. }) => {
                                debug!(msg_type = header.msg_type, seq = header.seq, "ignoring unknown SBSP downlink frame");
                            }
                            Err(err) => {
                                let _ = events_tx.send(SbspStreamEvent::Disconnected { reason: err.to_string() }).await;
                                let _ = reader_shutdown_trigger.send(true);
                                break;
                            }
                        }
                    }
                }
            }
            video_tx.close();
        });

        Ok(SbspSession {
            server_hello,
            sender: SbspUplinkSender {
                tx: uplink_tx,
                shutdown_tx,
            },
            video_rx,
            events_rx,
            telemetry,
            reader_handle,
            writer_handle,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;
    use tokio_rustls::TlsAcceptor;

    use crate::net::tls::{compute_spki_pin_from_cert_der, test_crypto_provider};
    use crate::stream::protocol::{
        read_raw_frame, KeepalivePongFrame, KeyAction, SbspBackendMode, SbspCodecId, TouchAction,
        VideoFrame, VIDEO_FLAG_KEYFRAME,
    };
    use crate::stream::queue::VideoPacket;
    use crate::stream::SBSP_CLIENT_HELLO_LEN;

    const TEST_TOKEN_B64URL: &str = "EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8";

    fn generate_loopback_tls13_acceptor() -> (TlsAcceptor, String) {
        let certified = rcgen::generate_simple_self_signed(vec![
            "127.0.0.1".to_owned(),
            "localhost".to_owned(),
        ])
        .expect("generate self-signed loopback cert");
        let cert_der = certified.cert.der().clone();
        let spki_pin =
            compute_spki_pin_from_cert_der(cert_der.as_ref()).expect("compute SPKI pin");
        let key_der = rustls::pki_types::PrivateKeyDer::Pkcs8(
            rustls::pki_types::PrivatePkcs8KeyDer::from(certified.key_pair.serialize_der()),
        );
        let server_cfg = rustls::ServerConfig::builder_with_provider(test_crypto_provider())
            .with_protocol_versions(&[&rustls::version::TLS13])
            .expect("TLS 1.3 versions")
            .with_no_client_auth()
            .with_single_cert(vec![cert_der], key_der)
            .expect("single cert server config");
        (TlsAcceptor::from(Arc::new(server_cfg)), spki_pin)
    }

    fn ok_server_hello() -> ServerHello {
        ServerHello {
            protocol_major: 1,
            status: ServerHelloStatus::Ok,
            negotiated_flags: CLIENT_FLAG_SUPPORTS_H265 | CLIENT_FLAG_SUPPORTS_CLIPBOARD,
            codec_id: SbspCodecId::H264,
            backend_mode: SbspBackendMode::ShizukuScrcpy,
            initial_width: 1080,
            initial_height: 2400,
            initial_rotation: 0,
            input_capabilities: 0x3F,
            server_time_us: 1_000_000,
        }
    }

    #[tokio::test]
    async fn loopback_tls13_handshake_video_demux_keepalive_rtt_and_uplink_input() {
        let (acceptor, spki_pin) = generate_loopback_tls13_acceptor();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();

        let (uplink_recorded_tx, mut uplink_recorded_rx) = mpsc::channel::<(u32, SbspUplinkFrame)>(16);

        let server_task = tokio::spawn(async move {
            let (tcp, _) = listener.accept().await.unwrap();
            let mut tls = acceptor.accept(tcp).await.unwrap();

            let mut ch_buf = [0u8; SBSP_CLIENT_HELLO_LEN];
            tls.read_exact(&mut ch_buf).await.unwrap();
            let ch = ClientHello::decode(&ch_buf).unwrap();
            assert_eq!(ch.stream_token, decode_stream_token(TEST_TOKEN_B64URL).unwrap());

            tls.write_all(&ok_server_hello().encode()).await.unwrap();

            // Send VIDEO_CONFIG + 1 IDR VIDEO_FRAME
            let vc = SbspDownlinkFrame::VideoConfig(VideoConfigFrame {
                seq: 1,
                width: 1080,
                height: 2400,
                rotation: 0,
                codec_id: SbspCodecId::H264,
                reserved: 0,
                extradata: vec![0, 0, 0, 1, 0x67, 0x42],
            });
            tls.write_all(&vc.encode().unwrap()).await.unwrap();

            let idr = SbspDownlinkFrame::VideoFrame(VideoFrame {
                seq: 2,
                flags: VIDEO_FLAG_KEYFRAME,
                pts_us: 33_333,
                encoded_bytes: vec![0, 0, 0, 1, 0x65, 0x88],
            });
            tls.write_all(&idr.encode().unwrap()).await.unwrap();
            tls.flush().await.unwrap();

            // Read uplink frames: answer KEEPALIVE_PING with KEEPALIVE_PONG and record inputs
            let mut pong_seq = 3u32;
            while let Ok((hdr, payload)) = read_raw_frame(&mut tls).await {
                if let Ok((seq, uplink)) = SbspUplinkFrame::decode(hdr, payload) {
                    if let SbspUplinkFrame::KeepalivePing { client_ts_us } = uplink {
                        let pong = SbspDownlinkFrame::KeepalivePong(KeepalivePongFrame {
                            seq: pong_seq,
                            client_ts_us,
                            server_ts_us: 2_000_000,
                            dropped_frames_total: 4,
                            current_bitrate_bps: 6_000_000,
                        });
                        pong_seq += 1;
                        let _ = tls.write_all(&pong.encode().unwrap()).await;
                        let _ = tls.flush().await;
                    } else {
                        let _ = uplink_recorded_tx.send((seq, uplink)).await;
                    }
                }
            }
        });

        let mut cfg = SbspClientConfig::new("127.0.0.1", spki_pin, TEST_TOKEN_B64URL);
        cfg.port = port;
        cfg.keepalive_interval = Duration::from_millis(80);
        cfg.stall_timeout = Duration::from_secs(3);

        let mut session = SbspClient::connect(cfg).await.expect("pinned SBSP connect");
        assert_eq!(session.server_hello.initial_width, 1080);
        assert_eq!(session.server_hello.initial_height, 2400);

        // Verify VIDEO_CONFIG followed by VIDEO_FRAME on video_rx
        match time::timeout(Duration::from_secs(3), session.video_rx.recv())
            .await
            .unwrap()
            .unwrap()
        {
            VideoPacket::Config(vc) => assert_eq!(vc.width, 1080),
            other => panic!("expected Config, got {other:?}"),
        }
        match time::timeout(Duration::from_secs(3), session.video_rx.recv())
            .await
            .unwrap()
            .unwrap()
        {
            VideoPacket::Frame(vf) => {
                assert!(vf.is_keyframe());
                assert_eq!(vf.pts_us, 33_333);
            }
            other => panic!("expected Frame, got {other:?}"),
        }

        // Wait for KEEPALIVE_PONG telemetry event
        let mut got_telemetry = false;
        let deadline = Instant::now() + Duration::from_secs(3);
        while !got_telemetry {
            let rem = deadline.checked_duration_since(Instant::now()).unwrap();
            let ev = time::timeout(rem, session.events_rx.recv())
                .await
                .unwrap()
                .unwrap();
            if let SbspStreamEvent::KeepaliveTelemetry(t) = ev {
                assert!(t.rtt_us.is_some());
                assert_eq!(t.server_dropped_frames_total, 4);
                assert_eq!(t.current_bitrate_bps, 6_000_000);
                got_telemetry = true;
            }
        }

        // Send uplink input frames and verify server receives them cleanly
        session
            .sender
            .send_touch(InputTouchFrame {
                action: TouchAction::Down,
                pointer_id: 1,
                x: 540,
                y: 1200,
                width: 1080,
                height: 2400,
                pressure: 65_535,
                buttons: 1,
            })
            .await
            .unwrap();
        session
            .sender
            .send_key(InputKeyFrame {
                action: KeyAction::Down,
                android_keycode: 66,
                repeat: 0,
                meta_state: 0,
            })
            .await
            .unwrap();
        session.sender.send_global_action(GlobalAction::Back).await.unwrap();
        session.sender.request_keyframe().await.unwrap();

        let (s1, f1) = time::timeout(Duration::from_secs(3), uplink_recorded_rx.recv())
            .await
            .unwrap()
            .unwrap();
        let (s2, f2) = time::timeout(Duration::from_secs(3), uplink_recorded_rx.recv())
            .await
            .unwrap()
            .unwrap();
        let (s3, f3) = time::timeout(Duration::from_secs(3), uplink_recorded_rx.recv())
            .await
            .unwrap()
            .unwrap();
        let (s4, f4) = time::timeout(Duration::from_secs(3), uplink_recorded_rx.recv())
            .await
            .unwrap()
            .unwrap();

        assert!(s1 < s2 && s2 < s3 && s3 < s4);
        assert!(matches!(f1, SbspUplinkFrame::InputTouch(_)));
        assert!(matches!(f2, SbspUplinkFrame::InputKey(_)));
        assert!(matches!(f3, SbspUplinkFrame::InputGlobalAction(GlobalAction::Back)));
        assert!(matches!(f4, SbspUplinkFrame::RequestKeyframe));

        session.shutdown().await;
        let _ = server_task.await;
    }

    #[tokio::test]
    async fn loopback_tls13_rejects_mismatched_spki_pin() {
        let (acceptor, _real_pin) = generate_loopback_tls13_acceptor();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();

        let server_task = tokio::spawn(async move {
            let (tcp, _) = listener.accept().await.unwrap();
            let _ = acceptor.accept(tcp).await;
        });

        let wrong_pin = "sha256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        let mut cfg = SbspClientConfig::new("127.0.0.1", wrong_pin, TEST_TOKEN_B64URL);
        cfg.port = port;

        let err = SbspClient::connect(cfg)
            .await
            .err()
            .expect("wrong SPKI pin must fail TLS handshake");
        assert!(matches!(err, SbspError::Io(_)));
        let _ = server_task.await;
    }

    #[tokio::test]
    async fn loopback_tls13_maps_server_hello_rejection_statuses() {
        for status in [
            ServerHelloStatus::InvalidToken,
            ServerHelloStatus::SessionExpired,
            ServerHelloStatus::VersionUnsupported,
        ] {
            let (acceptor, spki_pin) = generate_loopback_tls13_acceptor();
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = listener.local_addr().unwrap().port();

            let server_task = tokio::spawn(async move {
                let (tcp, _) = listener.accept().await.unwrap();
                let mut tls = acceptor.accept(tcp).await.unwrap();
                let mut ch_buf = [0u8; SBSP_CLIENT_HELLO_LEN];
                tls.read_exact(&mut ch_buf).await.unwrap();

                let mut sh = ok_server_hello();
                sh.status = status;
                tls.write_all(&sh.encode()).await.unwrap();
                tls.flush().await.unwrap();
            });

            let mut cfg = SbspClientConfig::new("127.0.0.1", spki_pin, TEST_TOKEN_B64URL);
            cfg.port = port;

            let err = SbspClient::connect(cfg)
                .await
                .err()
                .expect("non-OK ServerHello status must fail");
            assert!(
                matches!(err, SbspError::HandshakeRejected(s) if s == status),
                "expected HandshakeRejected({status:?}), got {err:?}"
            );
            let _ = server_task.await;
        }
    }

    #[tokio::test]
    async fn loopback_tls13_stall_watchdog_triggers_when_server_goes_silent() {
        let (acceptor, spki_pin) = generate_loopback_tls13_acceptor();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();

        let server_task = tokio::spawn(async move {
            let (tcp, _) = listener.accept().await.unwrap();
            let mut tls = acceptor.accept(tcp).await.unwrap();
            let mut ch_buf = [0u8; SBSP_CLIENT_HELLO_LEN];
            tls.read_exact(&mut ch_buf).await.unwrap();
            tls.write_all(&ok_server_hello().encode()).await.unwrap();
            tls.flush().await.unwrap();
            // Stay open silently without sending VIDEO_FRAME or KEEPALIVE_PONG
            time::sleep(Duration::from_secs(2)).await;
        });

        let mut cfg = SbspClientConfig::new("127.0.0.1", spki_pin, TEST_TOKEN_B64URL);
        cfg.port = port;
        cfg.keepalive_interval = Duration::from_millis(80);
        cfg.stall_timeout = Duration::from_millis(250);

        let mut session = SbspClient::connect(cfg).await.unwrap();
        let ev = time::timeout(Duration::from_secs(2), session.events_rx.recv())
            .await
            .expect("stall event must fire promptly")
            .expect("event channel open");
        assert!(
            matches!(ev, SbspStreamEvent::Stalled { silent_for_ms } if silent_for_ms >= 200),
            "expected Stalled event, got {ev:?}"
        );

        session.shutdown().await;
        server_task.abort();
    }
}
