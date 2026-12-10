//! OS Keychain Credential Store & Ed25519 Client Identity (`keyring` + `ed25519-dalek`).
//!
//! Security guarantees (`docs/SECURITY.md` §2 T3 & §3.2):
//! - Private keys and refresh tokens NEVER touch plaintext disk files; production persistence
//!   uses the OS secret store (`keyring`: Linux Secret Service / KWallet, Windows Credential Manager).
//! - [`StoredCredentials`] implements a custom redacted `Debug` so secrets never leak into logs.
//! - [`InMemoryCredentialStore`] enables deterministic headless unit testing without OS daemons.

use std::collections::HashMap;
use std::fmt;
use std::sync::RwLock;

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use rand::rngs::OsRng;
use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::auth::KEYCHAIN_SERVICE_NAME;

#[derive(Debug, Error)]
pub enum KeystoreError {
    #[error("OS keychain error: {0}")]
    Keyring(String),
    #[error("credential serialization error: {0}")]
    Serialization(#[from] serde_json::Error),
    #[error("invalid base64url encoding: {0}")]
    InvalidBase64(String),
    #[error("invalid Ed25519 key material: {0}")]
    InvalidKey(String),
    #[error("Ed25519 signature verification failed")]
    SignatureVerificationFailed,
    #[error("internal credential store lock poisoned")]
    LockPoisoned,
}

/// Per-device secret credentials persisted exclusively inside the OS keychain.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StoredCredentials {
    pub device_id: String,
    pub device_name: String,
    pub client_id: String,
    /// Unpadded base64url-encoded 32-byte Ed25519 private signing key seed.
    pub ed25519_private_key_b64url: String,
    /// Short-lived Bearer JWT (1h TTL).
    pub access_token: Option<String>,
    /// Rotating 256-bit refresh token (30d TTL).
    pub refresh_token: Option<String>,
    /// UTC Unix timestamp (seconds) when `access_token` expires.
    pub access_token_expires_at_epoch_secs: Option<i64>,
    /// Pinned Android server SPKI fingerprint (`sha256:<base64url_nopad>`).
    pub spki_sha256: String,
}

impl fmt::Debug for StoredCredentials {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("StoredCredentials")
            .field("device_id", &self.device_id)
            .field("device_name", &self.device_name)
            .field("client_id", &self.client_id)
            .field("ed25519_private_key_b64url", &"[REDACTED]")
            .field(
                "access_token",
                &self.access_token.as_ref().map(|_| "[REDACTED]"),
            )
            .field(
                "refresh_token",
                &self.refresh_token.as_ref().map(|_| "[REDACTED]"),
            )
            .field(
                "access_token_expires_at_epoch_secs",
                &self.access_token_expires_at_epoch_secs,
            )
            .field("spki_sha256", &self.spki_sha256)
            .finish()
    }
}

/// Abstraction over secret credential persistence (OS keychain vs in-memory test double).
pub trait CredentialStore: Send + Sync {
    fn save(&self, device_id: &str, creds: &StoredCredentials) -> Result<(), KeystoreError>;
    fn load(&self, device_id: &str) -> Result<Option<StoredCredentials>, KeystoreError>;
    fn delete(&self, device_id: &str) -> Result<(), KeystoreError>;
}

/// Production credential store backed by OS secret services via the `keyring` crate.
#[derive(Debug, Clone)]
pub struct KeyringCredentialStore {
    service_name: String,
}

impl KeyringCredentialStore {
    #[must_use]
    pub fn new(service_name: impl Into<String>) -> Self {
        Self {
            service_name: service_name.into(),
        }
    }

    fn account_key(device_id: &str) -> String {
        format!("device:{device_id}")
    }

    fn entry(&self, device_id: &str) -> Result<keyring::Entry, KeystoreError> {
        keyring::Entry::new(&self.service_name, &Self::account_key(device_id))
            .map_err(|e| KeystoreError::Keyring(e.to_string()))
    }
}

impl Default for KeyringCredentialStore {
    fn default() -> Self {
        Self::new(KEYCHAIN_SERVICE_NAME)
    }
}

impl CredentialStore for KeyringCredentialStore {
    fn save(&self, device_id: &str, creds: &StoredCredentials) -> Result<(), KeystoreError> {
        let serialized = serde_json::to_string(creds)?;
        self.entry(device_id)?
            .set_password(&serialized)
            .map_err(|e| KeystoreError::Keyring(e.to_string()))
    }

    fn load(&self, device_id: &str) -> Result<Option<StoredCredentials>, KeystoreError> {
        match self.entry(device_id)?.get_password() {
            Ok(raw) => Ok(Some(serde_json::from_str(&raw)?)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(e) => Err(KeystoreError::Keyring(e.to_string())),
        }
    }

    fn delete(&self, device_id: &str) -> Result<(), KeystoreError> {
        match self.entry(device_id)?.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(e) => Err(KeystoreError::Keyring(e.to_string())),
        }
    }
}

/// Headless in-memory credential store for unit tests and CI runners.
#[derive(Debug, Default)]
pub struct InMemoryCredentialStore {
    entries: RwLock<HashMap<String, StoredCredentials>>,
}

impl InMemoryCredentialStore {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }
}

impl CredentialStore for InMemoryCredentialStore {
    fn save(&self, device_id: &str, creds: &StoredCredentials) -> Result<(), KeystoreError> {
        let mut guard = self.entries.write().map_err(|_| KeystoreError::LockPoisoned)?;
        guard.insert(device_id.to_owned(), creds.clone());
        Ok(())
    }

    fn load(&self, device_id: &str) -> Result<Option<StoredCredentials>, KeystoreError> {
        let guard = self.entries.read().map_err(|_| KeystoreError::LockPoisoned)?;
        Ok(guard.get(device_id).cloned())
    }

    fn delete(&self, device_id: &str) -> Result<(), KeystoreError> {
        let mut guard = self.entries.write().map_err(|_| KeystoreError::LockPoisoned)?;
        guard.remove(device_id);
        Ok(())
    }
}

/// Ed25519 client identity keypair with unpadded base64url helpers matching `contracts-v1.0.0`.
#[derive(Clone)]
pub struct Ed25519Identity {
    signing_key: SigningKey,
}

impl fmt::Debug for Ed25519Identity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Ed25519Identity")
            .field("public_key_b64url", &self.public_key_b64url())
            .field("signing_key", &"[REDACTED]")
            .finish()
    }
}

impl Ed25519Identity {
    /// Generates a fresh cryptographically random Ed25519 keypair via `OsRng`.
    #[must_use]
    pub fn generate() -> Self {
        let signing_key = SigningKey::generate(&mut OsRng);
        Self { signing_key }
    }

    #[must_use]
    pub fn from_secret_bytes(bytes: [u8; 32]) -> Self {
        Self {
            signing_key: SigningKey::from_bytes(&bytes),
        }
    }

    pub fn from_secret_b64url(encoded: &str) -> Result<Self, KeystoreError> {
        let decoded = URL_SAFE_NO_PAD
            .decode(encoded)
            .map_err(|e| KeystoreError::InvalidBase64(e.to_string()))?;
        let secret: [u8; 32] = decoded
            .try_into()
            .map_err(|_| KeystoreError::InvalidKey("expected 32-byte Ed25519 secret seed".into()))?;
        Ok(Self::from_secret_bytes(secret))
    }

    #[must_use]
    pub fn secret_b64url(&self) -> String {
        URL_SAFE_NO_PAD.encode(self.signing_key.to_bytes())
    }

    /// Unpadded base64url encoding of the 32-byte Ed25519 public key (`PairRequest.client_public_key`).
    #[must_use]
    pub fn public_key_b64url(&self) -> String {
        URL_SAFE_NO_PAD.encode(self.signing_key.verifying_key().to_bytes())
    }

    /// Signs arbitrary bytes and returns unpadded base64url of the 64-byte Ed25519 signature.
    #[must_use]
    pub fn sign_bytes_b64url(&self, message: &[u8]) -> String {
        let sig: Signature = self.signing_key.sign(message);
        URL_SAFE_NO_PAD.encode(sig.to_bytes())
    }

    /// Decodes a server-issued base64url challenge nonce (`ChallengeResponse.nonce_b64url`)
    /// and signs the raw decoded nonce bytes, returning `VerifyChallengeRequest.signature_b64url`.
    pub fn sign_challenge_nonce_b64url(&self, nonce_b64url: &str) -> Result<String, KeystoreError> {
        let nonce_bytes = URL_SAFE_NO_PAD
            .decode(nonce_b64url)
            .map_err(|e| KeystoreError::InvalidBase64(e.to_string()))?;
        Ok(self.sign_bytes_b64url(&nonce_bytes))
    }

    /// Verifies an unpadded base64url Ed25519 signature against a base64url public key and raw message.
    pub fn verify_signature_b64url(
        public_key_b64url: &str,
        message: &[u8],
        signature_b64url: &str,
    ) -> Result<(), KeystoreError> {
        let pk_raw = URL_SAFE_NO_PAD
            .decode(public_key_b64url)
            .map_err(|e| KeystoreError::InvalidBase64(e.to_string()))?;
        let pk_bytes: [u8; 32] = pk_raw
            .try_into()
            .map_err(|_| KeystoreError::InvalidKey("expected 32-byte Ed25519 public key".into()))?;
        let verifying_key = VerifyingKey::from_bytes(&pk_bytes)
            .map_err(|e| KeystoreError::InvalidKey(e.to_string()))?;

        let sig_raw = URL_SAFE_NO_PAD
            .decode(signature_b64url)
            .map_err(|e| KeystoreError::InvalidBase64(e.to_string()))?;
        let sig_bytes: [u8; 64] = sig_raw
            .try_into()
            .map_err(|_| KeystoreError::InvalidKey("expected 64-byte Ed25519 signature".into()))?;
        let signature = Signature::from_bytes(&sig_bytes);

        verifying_key
            .verify(message, &signature)
            .map_err(|_| KeystoreError::SignatureVerificationFailed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ed25519_identity_roundtrip_and_challenge_signing() {
        let id = Ed25519Identity::generate();
        let restored = Ed25519Identity::from_secret_b64url(&id.secret_b64url()).unwrap();
        assert_eq!(id.public_key_b64url(), restored.public_key_b64url());

        let nonce = [0x42u8; 32];
        let nonce_b64url = URL_SAFE_NO_PAD.encode(nonce);
        let sig_b64url = id.sign_challenge_nonce_b64url(&nonce_b64url).unwrap();

        Ed25519Identity::verify_signature_b64url(&id.public_key_b64url(), &nonce, &sig_b64url)
            .expect("valid signature must verify");

        let tampered = [0x99u8; 32];
        assert!(Ed25519Identity::verify_signature_b64url(
            &id.public_key_b64url(),
            &tampered,
            &sig_b64url
        )
        .is_err());
    }

    #[test]
    fn in_memory_credential_store_crud_and_debug_redaction() {
        let store = InMemoryCredentialStore::new();
        let id = Ed25519Identity::generate();
        let creds = StoredCredentials {
            device_id: "dev_01".to_owned(),
            device_name: "Pixel 9 Pro".to_owned(),
            client_id: "cli_01".to_owned(),
            ed25519_private_key_b64url: id.secret_b64url(),
            access_token: Some("secret_jwt_value".to_owned()),
            refresh_token: Some("secret_refresh_value".to_owned()),
            access_token_expires_at_epoch_secs: Some(1_800_000_000),
            spki_sha256: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU".to_owned(),
        };

        // Ensure Debug never leaks private key or tokens
        let debug_str = format!("{creds:?}");
        assert!(!debug_str.contains("secret_jwt_value"));
        assert!(!debug_str.contains("secret_refresh_value"));
        assert!(!debug_str.contains(&creds.ed25519_private_key_b64url));
        assert!(debug_str.contains("[REDACTED]"));

        assert_eq!(store.load("dev_01").unwrap(), None);
        store.save("dev_01", &creds).unwrap();
        assert_eq!(store.load("dev_01").unwrap(), Some(creds));
        store.delete("dev_01").unwrap();
        assert_eq!(store.load("dev_01").unwrap(), None);
    }
}
