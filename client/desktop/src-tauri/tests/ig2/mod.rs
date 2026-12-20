//! Protocol regression only. Android capture and gesture delivery still require a phone.
use super::{E2eReadyFile, SynkroHttpClient};
use synkro_desktop_lib::contracts::{
    CreateStreamSessionRequest, PatchStreamSessionRequest, StreamBackendPreference, StreamState,
};
use synkro_desktop_lib::stream::{
    client::{SbspClient, SbspClientConfig, SbspStreamEvent},
    protocol::{GlobalAction, InputAckStatus},
    queue::VideoPacket,
};

pub async fn verify(http: &SynkroHttpClient, ready: &E2eReadyFile, token: &str) {
    for backend in [
        StreamBackendPreference::ShizukuScrcpy,
        StreamBackendPreference::MediaProjection,
    ] {
        let fallback = backend == StreamBackendPreference::MediaProjection;
        let request = CreateStreamSessionRequest {
            preferred_backend: Some(backend),
            ..Default::default()
        };
        let mut session = http.create_stream_session(token, &request).await.unwrap();
        let id = session.session_id.clone();
        if fallback {
            assert_eq!(session.state, StreamState::AwaitingDeviceConsent);
            assert!(session.stream_token.is_none());
            reqwest::Client::new()
                .post(format!(
                    "http://127.0.0.1:{}/control/approve-screen",
                    ready.control_port
                ))
                .send()
                .await
                .unwrap()
                .error_for_status()
                .unwrap();
            session = http.get_stream_session(token, &id).await.unwrap();
        }
        assert_eq!(session.state, StreamState::Ready);
        let mut config = SbspClientConfig::new(
            &ready.host,
            &ready.spki_sha256,
            session.stream_token.unwrap(),
        );
        config.port = session.stream_port;
        let mut stream = SbspClient::connect(config).await.unwrap();
        assert_eq!(
            stream.server_hello.input_capabilities,
            if fallback { 1 } else { 63 }
        );
        assert!(
            matches!(stream.video_rx.recv().await, Some(VideoPacket::Config(c)) if c.width == 720 && c.height == 1280)
        );
        assert!(
            matches!(stream.video_rx.recv().await, Some(VideoPacket::Frame(f)) if f.is_keyframe())
        );
        let active = http.get_stream_session(token, &id).await.unwrap();
        assert_eq!(active.state, StreamState::Streaming);
        assert!(active.stream_token.is_none());

        stream
            .sender
            .send_global_action(GlobalAction::Home)
            .await
            .unwrap();
        loop {
            if let SbspStreamEvent::InputAck(ack) = stream.events_rx.recv().await.unwrap() {
                assert_eq!(ack.status, InputAckStatus::Ok);
                break;
            }
        }
        let patch = PatchStreamSessionRequest {
            max_dimension: Some(960),
            max_fps: Some(15),
            bitrate_bps: Some(1_500_000),
            turn_screen_off: None,
        };
        let updated = http.patch_stream_session(token, &id, &patch).await.unwrap();
        assert_eq!(updated.session_id, id);
        assert_eq!((updated.max_fps, updated.bitrate_bps), (15, 1_500_000));
        assert!(
            matches!(stream.video_rx.recv().await, Some(VideoPacket::Config(c)) if (c.width, c.height, c.rotation) == (960, 540, 1))
        );
        http.request_stream_keyframe(token, &id).await.unwrap();
        assert!(
            matches!(stream.video_rx.recv().await, Some(VideoPacket::Frame(f)) if f.is_keyframe())
        );
        http.delete_stream_session(token, &id).await.unwrap();
        stream.shutdown().await;
        eprintln!("[IG-2] {backend:?} synthetic capture over pinned TLS passed");
    }
}
