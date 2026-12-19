//! Bounded drop-stale compressed video packet queue (`STREAM_BINARY_PROTOCOL.md` §6).
//!
//! Guarantees deterministic low-latency bounds between the `:8444` TLS reader task
//! and the dedicated OS video decoder thread:
//! - Caps queued compressed `VIDEO_FRAME` items at `VIDEO_QUEUE_CAPACITY` (default **8**,
//!   absorbing short Wi-Fi / Tailscale IDR bursts without tripping false keyframe storms).
//! - When full, prefers evicting the oldest non-keyframe delta frame (never evicting an IDR
//!   keyframe when a delta frame can be dropped instead), increments `dropped_stale_frames`,
//!   and marks `VIDEO_FLAG_DISCONTINUITY` on the **exact** non-keyframe packet immediately
//!   following the gap (so post-gap delta frames are never decoded with corrupt references).
//! - **NEVER drops `VIDEO_CONFIG`** frames (SPS/PPS/VPS/dimensions stay intact and ordered).

use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex};

use tokio::sync::Notify;

use crate::stream::protocol::{VideoConfigFrame, VideoFrame, VIDEO_FLAG_DISCONTINUITY};

/// Default compressed video packet queue bound (8 frames ≈ 133ms burst headroom at 60 FPS).
pub const VIDEO_QUEUE_CAPACITY: usize = 8;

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
    condvar: Condvar,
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
        condvar: Condvar::new(),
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
        self.shared.condvar.notify_one();
        self.shared.notify.notify_one();
    }

    /// Pushes a compressed `VIDEO_FRAME`, evicting the oldest non-keyframe delta frame if at
    /// capacity (preserving IDR keyframes whenever possible) and tagging the immediate post-gap
    /// delta frame with `VIDEO_FLAG_DISCONTINUITY`.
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
                // Prefer evicting the oldest non-keyframe delta frame; only evict an IDR
                // keyframe if every queued frame is already a keyframe.
                let evict_idx = state
                    .items
                    .iter()
                    .position(|item| matches!(item, VideoPacket::Frame(vf) if !vf.is_keyframe()))
                    .or_else(|| {
                        state
                            .items
                            .iter()
                            .position(|item| matches!(item, VideoPacket::Frame(_)))
                    });

                if let Some(idx) = evict_idx {
                    state.items.remove(idx);
                    state.video_frame_count -= 1;
                    state.dropped_stale_frames = state.dropped_stale_frames.saturating_add(1);
                    did_evict = true;

                    // Tag the actual next frame immediately following the evicted packet so
                    // no post-gap delta frame is decoded against a missing reference.
                    let mut marked_successor = false;
                    for item in state.items.iter_mut().skip(idx) {
                        if let VideoPacket::Frame(next_vf) = item {
                            if !next_vf.is_keyframe() {
                                next_vf.flags |= VIDEO_FLAG_DISCONTINUITY;
                            }
                            marked_successor = true;
                            break;
                        }
                    }
                    if !marked_successor {
                        state.pending_discontinuity = true;
                    }
                } else {
                    break;
                }
            }
            if state.pending_discontinuity {
                if !frame.is_keyframe() {
                    frame.flags |= VIDEO_FLAG_DISCONTINUITY;
                }
                state.pending_discontinuity = false;
            }
            state.items.push_back(VideoPacket::Frame(frame));
            state.video_frame_count += 1;
            did_evict
        };
        self.shared.condvar.notify_one();
        self.shared.notify.notify_one();
        evicted
    }

    /// Marks the queue closed so awaiting consumers drain remaining items and return `None`.
    pub fn close(&self) {
        {
            let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
            state.closed = true;
        }
        self.shared.condvar.notify_all();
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

    /// Blocking pop for a dedicated OS decode thread (never stalls Tokio worker threads).
    pub fn recv_blocking(&mut self) -> Option<VideoPacket> {
        let mut state = self.shared.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(packet) = state.items.pop_front() {
                if matches!(packet, VideoPacket::Frame(_)) {
                    state.video_frame_count = state.video_frame_count.saturating_sub(1);
                }
                return Some(packet);
            }
            if state.closed {
                return None;
            }
            state = self
                .shared
                .condvar
                .wait(state)
                .unwrap_or_else(|e| e.into_inner());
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
    async fn preserves_idr_keyframe_and_config_while_evicting_delta_frames() {
        let (tx, mut rx) = video_packet_channel(2);

        tx.push_config(make_config(1, 1080, 2400));
        assert!(!tx.push_frame(make_frame(2, true)));
        assert!(!tx.push_frame(make_frame(3, false)));
        // Overflow: delta seq=3 is evicted (IDR seq=2 MUST be preserved!), seq=4 gets discontinuity
        assert!(tx.push_frame(make_frame(4, false)));
        // Another overflow: delta seq=4 is evicted (IDR seq=2 STILL preserved!), seq=5 gets discontinuity
        assert!(tx.push_frame(make_frame(5, false)));

        assert_eq!(tx.dropped_stale_frames(), 2);
        assert_eq!(rx.dropped_stale_frames(), 2);

        // VIDEO_CONFIG must NEVER be dropped and remains first
        match rx.recv().await.unwrap() {
            VideoPacket::Config(cfg) => assert_eq!(cfg.seq, 1),
            other => panic!("expected Config(1), got {other:?}"),
        }

        // Preserved IDR keyframe arrives cleanly without spurious discontinuity
        match rx.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 2);
                assert!(f.is_keyframe());
                assert!(!f.has_discontinuity());
            }
            other => panic!("expected preserved IDR Frame(2), got {other:?}"),
        }

        // Post-gap delta frame carries discontinuity so decoder knows seq 3..4 were skipped
        match rx.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 5);
                assert!(!f.is_keyframe());
                assert!(f.has_discontinuity());
            }
            other => panic!("expected Frame(5), got {other:?}"),
        }

        tx.close();
        assert!(rx.recv().await.is_none());
    }

    #[tokio::test]
    async fn tags_exact_post_gap_delta_frame_and_avoids_spurious_discontinuity_on_idr() {
        // Case 1: All deltas [2, 3] + push 4 -> evicts 2 and marks 3 (immediate successor!), not just 4
        let (tx, mut rx) = video_packet_channel(2);
        assert!(!tx.push_frame(make_frame(2, false)));
        assert!(!tx.push_frame(make_frame(3, false)));
        assert!(tx.push_frame(make_frame(4, false)));

        match rx.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 3);
                assert!(f.has_discontinuity(), "immediate post-gap delta seq=3 must carry discontinuity");
            }
            other => panic!("expected Frame(3), got {other:?}"),
        }
        match rx.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 4);
                assert!(!f.has_discontinuity());
            }
            other => panic!("expected Frame(4), got {other:?}"),
        }

        // Case 2: [Delta(10), IDR(11)] + push Delta(12) -> evicts Delta(10), IDR(11) recovers cleanly with 0 discontinuity
        let (tx2, mut rx2) = video_packet_channel(2);
        assert!(!tx2.push_frame(make_frame(10, false)));
        assert!(!tx2.push_frame(make_frame(11, true)));
        assert!(tx2.push_frame(make_frame(12, false)));

        match rx2.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 11);
                assert!(f.is_keyframe());
                assert!(!f.has_discontinuity());
            }
            other => panic!("expected IDR Frame(11), got {other:?}"),
        }
        match rx2.recv().await.unwrap() {
            VideoPacket::Frame(f) => {
                assert_eq!(f.seq, 12);
                assert!(!f.has_discontinuity(), "delta immediately after clean IDR must not be flagged");
            }
            other => panic!("expected clean Delta Frame(12), got {other:?}"),
        }
    }

    #[test]
    fn recv_blocking_wakes_os_thread_and_respects_default_capacity_8() {
        assert_eq!(VIDEO_QUEUE_CAPACITY, 8);
        let (tx, mut rx) = video_packet_channel(VIDEO_QUEUE_CAPACITY);

        let producer = std::thread::spawn(move || {
            for seq in 1..=8 {
                assert!(!tx.push_frame(make_frame(seq, seq == 1)));
            }
            tx.close();
        });

        let mut received = Vec::new();
        while let Some(pkt) = rx.recv_blocking() {
            if let VideoPacket::Frame(f) = pkt {
                received.push(f.seq);
            }
        }
        producer.join().unwrap();
        assert_eq!(received, vec![1, 2, 3, 4, 5, 6, 7, 8]);
        assert_eq!(rx.dropped_stale_frames(), 0);
    }
}
