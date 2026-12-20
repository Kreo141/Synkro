//! Wait for phone approval without retaining an Android consent token or polling the hot path.
use std::{future::Future, time::Duration};

use tokio::sync::{broadcast, watch};

use crate::{
    contracts::{StreamSessionResponse, StreamState, StreamStateEvent},
    net::{http::SynkroClientError, ws::WsClientEvent},
    sync::DeviceEventEnvelope,
};

pub(super) async fn wait_for_consent<F, Fut>(
    device_id: &str,
    session_id: &str,
    mut events: broadcast::Receiver<DeviceEventEnvelope>,
    mut cancel: watch::Receiver<()>,
    mut fetch: F,
) -> Result<StreamSessionResponse, SynkroClientError>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = Result<StreamSessionResponse, SynkroClientError>>,
{
    let wait = async {
        // WSS may be reconnecting or replaying. Reconcile via authenticated GET even
        // if the ready event was lost. Never use the event itself as authorization.
        let mut poll = tokio::time::interval(Duration::from_secs(3));
        poll.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        poll.tick().await;
        let mut listening = true;
        loop {
            tokio::select! {
                _ = poll.tick() => {}
                message = events.recv(), if listening => {
                    match message {
                        Ok(DeviceEventEnvelope { device_id: id, event: WsClientEvent::DomainEvent { envelope } })
                            if id == device_id && envelope.event_type == "stream.state_changed" => {
                            let Ok(state) = serde_json::from_value::<StreamStateEvent>(envelope.payload) else { continue };
                            if state.session_id != session_id { continue; }
                            match state.state {
                                StreamState::Ready => {}
                                StreamState::Failed | StreamState::Stopped => {
                                    let message = match state.reason.as_deref() {
                                        Some("STREAM_CONSENT_DENIED") => "Screen sharing was declined on Android.",
                                        Some("STREAM_CONSENT_TIMEOUT") => "Android approval timed out. Start a new session.",
                                        _ => "Screen sharing was stopped on Android.",
                                    };
                                    return Err(SynkroClientError::Auth(message.into()));
                                }
                                _ => continue,
                            }
                        }
                        Err(broadcast::error::RecvError::Closed) => listening = false,
                        Err(broadcast::error::RecvError::Lagged(_)) => {}
                        _ => continue,
                    }
                }
            }

            match fetch().await {
                Err(SynkroClientError::Transport(_)) => continue,
                Err(error) if error.http_status() == Some(404) => {
                    return Err(SynkroClientError::Auth(
                        "Screen sharing was declined, stopped or expired on Android.".into(),
                    ));
                }
                Ok(session) if session.session_id != session_id => {
                    return Err(SynkroClientError::Auth(
                        "Unexpected screen sharing session.".into(),
                    ));
                }
                Ok(session) if session.state == StreamState::AwaitingDeviceConsent => continue,
                result => return result,
            }
        }
    };
    tokio::select! {
        biased;
        _ = cancel.changed() => Err(SynkroClientError::Auth("Screen sharing cancelled.".into())),
        _ = tokio::time::sleep(Duration::from_secs(60)) => Err(SynkroClientError::Auth("Android approval timed out after 60 seconds. Start a new session.".into())),
        result = wait => result,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::contracts::WsEnvelope;

    fn event(device: &str, session: &str, state: &str) -> DeviceEventEnvelope {
        DeviceEventEnvelope {
            device_id: device.to_owned(),
            event: WsClientEvent::DomainEvent {
                envelope: WsEnvelope {
                    id: "event".into(),
                    event_type: "stream.state_changed".into(),
                    seq: Some(1),
                    timestamp: "2026-12-10T10:20:00Z".into(),
                    correlation_id: None,
                    payload: serde_json::json!({
                        "session_id": session, "backend": "media_projection", "state": state,
                        "reason": if state == "failed" { Some("STREAM_CONSENT_DENIED") } else { None },
                    }),
                },
            },
        }
    }

    #[tokio::test]
    async fn filters_unrelated_replay_and_fetches_ready_session_once() {
        let (tx, events) = broadcast::channel(8);
        let (_abort, cancel) = watch::channel(());
        tx.send(event("other", "session", "failed")).unwrap();
        tx.send(event("phone", "old", "failed")).unwrap();
        tx.send(event("phone", "session", "ready")).unwrap();
        tx.send(event("phone", "session", "ready")).unwrap();
        let mut calls = 0;
        let result = wait_for_consent("phone", "session", events, cancel, || {
            calls += 1;
            async {
                let mut session: StreamSessionResponse = serde_json::from_str(include_str!(
                    "../../../../../shared/fixtures/json/valid/stream-session-response.json"
                ))?;
                session.session_id = "session".into();
                session.backend = crate::contracts::StreamActiveBackend::MediaProjection;
                session.turn_screen_off = false;
                Ok(session)
            }
        })
        .await
        .unwrap();
        assert!(result.stream_token.is_some());
        assert_eq!(calls, 1);
    }

    #[tokio::test]
    async fn rejection_and_cancellation_abort_before_fetch() {
        for cancelled in [false, true] {
            let (tx, events) = broadcast::channel(8);
            let (abort, cancel) = watch::channel(());
            if cancelled {
                tx.send(event("phone", "session", "ready")).unwrap();
                abort.send_replace(());
            } else {
                tx.send(event("phone", "session", "failed")).unwrap();
            }
            let error = wait_for_consent("phone", "session", events, cancel, || async {
                panic!("must not fetch after denial or cancellation");
            })
            .await
            .unwrap_err()
            .to_string();
            assert!(error.contains(if cancelled { "cancelled" } else { "declined" }));
        }
    }
}
