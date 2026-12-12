//! Bounded(2) drop-stale compressed video packet queue (`STREAM_BINARY_PROTOCOL.md` §6).
//!
//! Guarantees deterministic sub-frame latency bounds between the `:8444` TLS reader task
//! and the video decoder thread:
//! - Caps queued compressed `VIDEO_FRAME` items at capacity **2**.
//! - When full, evicts the **oldest stale `VIDEO_FRAME`** (never blocking the TLS reader),
//!   increments `dropped_stale_frames`, and marks `VIDEO_FLAG_DISCONTINUITY` on the next
//!   queued `VIDEO_FRAME` so the downstream decoder (C-08) knows to recover on the next IDR.
//! - **NEVER drops `VIDEO_CONFIG`** frames (SPS/PPS/VPS/dimensions stay intact and ordered).

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

use tokio::sync::Notify;

use crate::stream::protocol::{VideoConfigFrame, VideoFrame, VIDEO_FLAG_DISCONTINUITY};

/// Mandatory compressed video queue bound (`docs/ARCHITECTURE.md` §4.2 & `STREAM_BINARY_PROTOCOL.md` §6).
pub const VIDEO_QUEUE_CAPACITY: usize = 2;

/// Ordered video packet delivered to the downstream decoder consumer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VideoPacket {
    Config(VideoConfigFrame),
    Frame(VideoFrame),
}

struct VideoQueueState {
    items: VecDeque<VideoPacket>,
    video_frame_count: usize,
    dropped_stale_frames: u64,
    pending_discontinuity: bool,
    closed: bool,
}

struct VideoQueueShared {
    capacity: usize,
    state: Mutex<VideoQueueState>,
    notify: Notify,
}

/// Non-blocking producer handle used by the SBSP/1 TLS reader task.
#[derive(Clone)]
pub struct VideoPacketSender {
    shared: Arc<VideoQueueShared>,
}

/// Async consumer handle used by the decoder pipeline (Task C-08).
pub struct VideoPacketReceiver {
    shared: Arc<VideoQueueShared>,
}

/// Creates a bounded(2) drop-stale video packet channel preserving `VIDEO_CONFIG` reliably.
#[must_use]
pub fn video_packet_channel(capacity: usize) -> (VideoPacketSender, VideoPacketReceiver) {
    let cap = capacity.max(1);
    let shared = Arc::new(VideoQueueShared {
        capacity: cap,
        state: Mutex::new(VideoQueueState {
            items: VecDeque::with_capacity(cap + 2),
            video_frame_count: 0,
            dropped_stale_frames: 0,
            pending_discontinuity: false,
            closed: false,
        }),
        notify: Notify::new(),
    });
    (
        VideoPacketSender {
            shared: Arc::clone(&shared),
        },
        VideoPacketReceiver { shared },
    )
}

impl VideoPacketSender {
    /// Pushes a `VIDEO_CONFIG` frame without ever dropping it.
    pub fn push_config(&self, config: VideoConfigFrame) {
        {
            let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
            if state.closed {
                return;
            }
            state.items.push_back(VideoPacket::Config(config));
        }
        self.shared.notify.notify_one();
    }

    /// Pushes a compressed `VIDEO_FRAME`, evicting the oldest stale `VIDEO_FRAME` if at capacity.
    ///
    /// Returns `true` if a stale frame was evicted.
    pub fn push_frame(&self, mut frame: VideoFrame) -> bool {
        let evicted = {
            let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
            if state.closed {
                return false;
            }
            let mut did_evict = false;
            while state.video_frame_count >= self.shared.capacity {
                if let Some(oldest_idx) = state
                    .items
                    .iter()
                    .position(|item| matches!(item, VideoPacket::Frame(_)))
                {
                    state.items.remove(oldest_idx);
                    state.video_frame_count -= 1;
                    state.dropped_stale_frames = state.dropped_stale_frames.saturating_add(1);
                    state.pending_discontinuity = true;
                    did_evict = true;
                } else {
                    break;
                }
            }
            if state.pending_discontinuity {
                frame.flags |= VIDEO_FLAG_DISCONTINUITY;
                state.pending_discontinuity = false;
            }
            state.items.push_back(VideoPacket::Frame(frame));
            state.video_frame_count += 1;
            did_evict
        };
        self.shared.notify.notify_one();
        evicted
    }

    /// Marks the queue closed so awaiting consumers drain remaining items and return `None`.
    pub fn close(&self) {
        {
            let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
            state.closed = true;
        }
        self.shared.notify.notify_waiters();
    }

    #[must_use]
    pub fn dropped_stale_frames(&self) -> u64 {
        let state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
        state.dropped_stale_frames
    }
}

impl VideoPacketReceiver {
    /// Awaits the next [`VideoPacket`], returning `None` once closed and drained.
    pub async fn recv(&mut self) -> Option<VideoPacket> {
        loop {
            let notified = self.shared.notify.notified();
            {
                let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(packet) = state.items.pop_front() {
                    if matches!(packet, VideoPacket::Frame(_)) {
                        state.video_frame_count = state.video_frame_count.saturating_sub(1);
                    }
                    return Some(packet);
                }
                if state.closed {
                    return None;
                }
            }
            notified.await;
        }
    }

    /// Non-blocking pop for tests or polling loops.
    #[must_use]
    pub fn try_recv(&mut self) -> Option<VideoPacket> {
        let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
        let packet = state.items.pop_front()?;
        if matches!(packet, VideoPacket::Frame(_)) {
            state.video_frame_count = state.video_frame_count.saturating_sub(1);
        }
        Some(packet)
    }

    #[must_use]
    pub fn dropped_stale_frames(&self) -> u64 {
        let state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
        state.dropped_stale_frames
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::stream::protocol::{SbspCodecId, VIDEO_FLAG_KEYFRAME};

    fn make_frame(seq: u32, keyframe: bool) -> VideoFrame {
        VideoFrame {
            seq,
            flags: if keyframe { VIDEO_FLAG_KEYFRAME } else { 0 },
            pts_us: u64::from(seq) * 16_667,
            encoded_bytes: vec![0x00, 0x00, 0x00, 0x01, 0x41],
        }
    }

    fn make_config(seq: u32, width: u16, height: u16) -> VideoConfigFrame {
        VideoConfigFrame {
            seq,
            width,
            height,
            rotation: 0,
            codec_id: SbspCodecId::H264,
            reserved: 0,
            extradata: vec![0x00, 0x00, 0x00, 0x01, 0x67],
        }
    }

    #[tokio::test]
    async fn drops_oldest_stale_video_frames_while_preserving_newest_two_and_config() {
        let (tx, mut rx) = video_packet_channel(VIDEO_QUEUE_CAPACITY);

        tx.push_config(make_config(1, 1080, 2400));
        assert!(!tx.push_frame(make_frame(2, true)));
        assert!(!tx.push_frame(make_frame(3, false)));
        // Overflow: seq=2 evicted, seq=4 enters with discontinuity flag set
        assert!(tx.push_frame(make_frame(4, false)));
        // Another overflow: seq=3 evicted, seq=5 enters with discontinuity flag set
        assert!(tx.push_frame(make_frame(5, false)));

        assert_eq!(tx.dropped_stale_frames(), 2);
        assert_eq!(rx.dropped_stale_frames(), 2);

        // VIDEO_CONFIG must NEVER be dropped and remains first
        match rx.recv().await.unwrap() {
            VideoPacket::Config(cfg) => assert_eq!(cfg.seq, 1),
            other => panic!("expected Config(1), got {other:?}"),
        }

        // Only newest two frames (seq 4 and seq 5) remain, marked with discontinuity
        match rx.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 4);
                assert!(f.has_discontinuity());
            }
            other => panic!("expected Frame(4), got {other:?}"),
        }
        match rx.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 5);
                assert!(f.has_discontinuity());
            }
            other => panic!("expected Frame(5), got {other:?}"),
        }

        tx.close();
        assert!(rx.recv().await.is_none());
    }
}
