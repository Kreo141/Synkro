//! Resumable file upload/download queue with SHA-256 verification.
//!
//! Planned implementation:
//! - Task C-15: Chunked `PATCH /api/v1/files/uploads/{uploadId}` with `X-Upload-Offset` & `X-Chunk-Sha256`,
//!   RFC 9110 `Range` downloads with atomic `.part` rename, and pause/resume across reconnects.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransferDirection {
    Upload,
    Download,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransferStatus {
    Queued,
    Running,
    Paused,
    Verifying,
    Completed,
    Failed,
    Canceled,
}
