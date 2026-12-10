//! Authentication & credential storage subsystem (Tasks C-02 & C-03).
//!
//! - [`keystore`]: Ed25519 identity keypair & OS keychain (`keyring`) credential storage
//! - [`manager`]: Pairing flow, single-flight JWT refresh coalescing, Ed25519 challenge fallback & self-revocation

pub mod keystore;
pub mod manager;

/// Keychain service namespace used with the `keyring` crate.
pub const KEYCHAIN_SERVICE_NAME: &str = "dev.synkro.desktop";

/// High-level client authentication state for a paired Android device.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AuthState {
    Unpaired,
    Authenticated,
    Refreshing,
    ChallengeRequired,
    Revoked,
}
