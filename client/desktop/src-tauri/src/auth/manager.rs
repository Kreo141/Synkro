//! Authentication Manager: Pairing, Single-Flight JWT Refresh Coalescing,
//! Ed25519 Challenge-Response Fallback & Self-Revocation (Task C-03).

use std::future::Future;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use chrono::Utc;
use tokio::sync::{Mutex, RwLock};
use tracing::{info, warn};

use crate::auth::keystore::{CredentialStore, Ed25519Identity, KeystoreError, StoredCredentials};
use crate::auth::AuthState;
use crate::contracts::{
    AuthChallengeRequest, ChallengeResponse, ClientOs, PairRequest, PairResponse,
    TokenRefreshRequest, TokenRefreshResponse, VerifyChallengeRequest,
};
use crate::net::http::{SynkroClientError, SynkroHttpClient};

/// Proactive JWT refresh threshold (`WEBSOCKET_SPECIFICATION.md` §5: refresh when <5m remain).
pub const PROACTIVE_REFRESH_MARGIN: Duration = Duration::from_secs(300);

/// Transport abstraction implemented by [`SynkroHttpClient`] for production use
/// and mockable in unit tests for deterministic concurrency/error testing.
#[async_trait]
pub trait AuthApiClient: Send + Sync {
    async fn pair(&self, req: &PairRequest) -> Result<PairResponse, SynkroClientError>;
    async fn refresh_token(
        &self,
        req: &TokenRefreshRequest,
    ) -> Result<TokenRefreshResponse, SynkroClientError>;
    async fn auth_challenge(
        &self,
        req: &AuthChallengeRequest,
    ) -> Result<ChallengeResponse, SynkroClientError>;
    async fn auth_verify(
        &self,
        req: &VerifyChallengeRequest,
    ) -> Result<TokenRefreshResponse, SynkroClientError>;
    async fn revoke_self(&self, access_token: &str) -> Result<(), SynkroClientError>;
    fn expected_spki_pin(&self) -> &str;
}

#[async_trait]
impl AuthApiClient for SynkroHttpClient {
    async fn pair(&self, req: &PairRequest) -> Result<PairResponse, SynkroClientError> {
        SynkroHttpClient::pair(self, req).await
    }

    async fn refresh_token(
        &self,
        req: &TokenRefreshRequest,
    ) -> Result<TokenRefreshResponse, SynkroClientError> {
        SynkroHttpClient::refresh_token(self, req).await
    }

    async fn auth_challenge(
        &self,
        req: &AuthChallengeRequest,
    ) -> Result<ChallengeResponse, SynkroClientError> {
        SynkroHttpClient::auth_challenge(self, req).await
    }

    async fn auth_verify(
        &self,
        req: &VerifyChallengeRequest,
    ) -> Result<TokenRefreshResponse, SynkroClientError> {
        SynkroHttpClient::auth_verify(self, req).await
    }

    async fn revoke_self(&self, access_token: &str) -> Result<(), SynkroClientError> {
        SynkroHttpClient::revoke_self(self, access_token).await
    }

    fn expected_spki_pin(&self) -> &str {
        &self.endpoint().spki_sha256_pin
    }
}

#[derive(Debug, Clone)]
struct AuthInnerState {
    auth_state: AuthState,
    credentials: Option<StoredCredentials>,
}

/// Coordinates pairing, single-flight JWT refresh, Ed25519 challenge fallback,
/// and revocation for a single Android device.
pub struct AuthManager<C: AuthApiClient, S: CredentialStore> {
    api: Arc<C>,
    store: Arc<S>,
    state: RwLock<AuthInnerState>,
    /// Serializes refresh/challenge-response transitions so concurrent `401 TOKEN_EXPIRED`
    /// callers coalesce into a single `/auth/token` rotation.
    refresh_lock: Mutex<()>,
}

impl<C: AuthApiClient, S: CredentialStore> AuthManager<C, S> {
    pub fn new(api: Arc<C>, store: Arc<S>) -> Self {
        Self {
            api,
            store,
            state: RwLock::new(AuthInnerState {
                auth_state: AuthState::Unpaired,
                credentials: None,
            }),
            refresh_lock: Mutex::new(()),
        }
    }

    /// Loads previously paired credentials for `device_id` from the credential store.
    pub async fn load_from_store(&self, device_id: &str) -> Result<bool, SynkroClientError> {
        let loaded = self
            .store
            .load(device_id)
            .map_err(|e| SynkroClientError::Auth(e.to_string()))?;

        let mut guard = self.state.write().await;
        match loaded {
            Some(creds) => {
                guard.auth_state = if creds.access_token.is_some() {
                    AuthState::Authenticated
                } else {
                    AuthState::ChallengeRequired
                };
                guard.credentials = Some(creds);
                Ok(true)
            }
            None => {
                guard.auth_state = AuthState::Unpaired;
                guard.credentials = None;
                Ok(false)
            }
        }
    }

    pub async fn auth_state(&self) -> AuthState {
        self.state.read().await.auth_state
    }

    pub async fn credentials_snapshot(&self) -> Option<StoredCredentials> {
        self.state.read().await.credentials.clone()
    }

    /// Returns remaining lifetime of the current access JWT, or `None` if unknown/missing.
    pub async fn time_until_token_expiry(&self) -> Option<Duration> {
        let guard = self.state.read().await;
        let exp = guard.credentials.as_ref()?.access_token_expires_at_epoch_secs?;
        let now = Utc::now().timestamp();
        if exp <= now {
            Some(Duration::ZERO)
        } else {
            Some(Duration::from_secs((exp - now) as u64))
        }
    }

    /// Returns `true` when the current access JWT is missing or has `< margin` seconds remaining.
    pub async fn needs_proactive_refresh(&self, margin: Duration) -> bool {
        let guard = self.state.read().await;
        if guard.auth_state == AuthState::Revoked || guard.auth_state == AuthState::Unpaired {
            return false;
        }
        let Some(creds) = guard.credentials.as_ref() else {
            return false;
        };
        if creds.access_token.is_none() {
            return true;
        }
        match creds.access_token_expires_at_epoch_secs {
            Some(exp) => {
                let remaining = exp - Utc::now().timestamp();
                remaining <= margin.as_secs() as i64
            }
            None => false,
        }
    }

    /// Completes out-of-band pairing (`POST /api/v1/auth/pair`).
    ///
    /// Generates a fresh Ed25519 identity keypair, verifies the server's returned SPKI matches
    /// the pinned endpoint SPKI, and stores credentials exclusively in the [`CredentialStore`].
    pub async fn pair_device(
        &self,
        pairing_code: &str,
        client_name: &str,
        client_os: ClientOs,
    ) -> Result<PairResponse, SynkroClientError> {
        let identity = Ed25519Identity::generate();
        let req = PairRequest {
            pairing_code: pairing_code.to_owned(),
            client_name: client_name.to_owned(),
            client_os,
            client_public_key: identity.public_key_b64url(),
        };

        let resp = self.api.pair(&req).await?;

        let expected_pin = self.api.expected_spki_pin();
        if !expected_pin.is_empty() && resp.spki_sha256 != expected_pin {
            return Err(SynkroClientError::Auth(format!(
                "pairing response SPKI ({}) does not match pinned TLS SPKI ({expected_pin})",
                resp.spki_sha256
            )));
        }

        let expires_at = Utc::now().timestamp() + resp.expires_in_seconds as i64;
        let creds = StoredCredentials {
            device_id: resp.device_id.clone(),
            device_name: resp.device_name.clone(),
            client_id: resp.client_id.clone(),
            ed25519_private_key_b64url: identity.secret_b64url(),
            access_token: Some(resp.access_token.clone()),
            refresh_token: Some(resp.refresh_token.clone()),
            access_token_expires_at_epoch_secs: Some(expires_at),
            spki_sha256: resp.spki_sha256.clone(),
        };

        self.store
            .save(&creds.device_id, &creds)
            .map_err(keystore_to_client_err)?;

        let mut guard = self.state.write().await;
        guard.credentials = Some(creds);
        guard.auth_state = AuthState::Authenticated;
        info!(
            device_id = %resp.device_id,
            client_id = %resp.client_id,
            "paired desktop client successfully"
        );

        Ok(resp)
    }

    /// Returns a valid access token, triggering a proactive coalesced refresh when `<5m` remain.
    pub async fn current_or_refreshed_access_token(&self) -> Result<String, SynkroClientError> {
        {
            let guard = self.state.read().await;
            match guard.auth_state {
                AuthState::Revoked => return Err(SynkroClientError::ClientRevoked),
                AuthState::Unpaired => {
                    return Err(SynkroClientError::Auth("device is not paired".into()));
                }
                _ => {}
            }
            if let Some(creds) = guard.credentials.as_ref() {
                if let Some(token) = creds.access_token.as_ref() {
                    let near_expiry = creds
                        .access_token_expires_at_epoch_secs
                        .map(|exp| exp - Utc::now().timestamp() <= PROACTIVE_REFRESH_MARGIN.as_secs() as i64)
                        .unwrap_or(false);
                    if !near_expiry {
                        return Ok(token.clone());
                    }
                }
            }
        }

        self.refresh_token_coalesced(None).await
    }

    /// Single-flight token refresh with automatic Ed25519 challenge-response fallback.
    ///
    /// - If `failed_access_token` is `Some(stale)` and another task already rotated the token
    ///   while this caller waited on `refresh_lock`, returns the new token immediately without
    ///   calling `/auth/token` a second time.
    /// - If `/auth/token` returns `401 REFRESH_TOKEN_REVOKED` (or no refresh token exists),
    ///   automatically falls back to `/auth/challenge` -> Ed25519 sign -> `/auth/verify`.
    /// - On `403 CLIENT_REVOKED`, immediately marks [`AuthState::Revoked`], clears stored tokens,
    ///   and halts retries.
    pub async fn refresh_token_coalesced(
        &self,
        failed_access_token: Option<&str>,
    ) -> Result<String, SynkroClientError> {
        let _guard = self.refresh_lock.lock().await;

        let creds = {
            let state = self.state.read().await;
            if state.auth_state == AuthState::Revoked {
                return Err(SynkroClientError::ClientRevoked);
            }
            let Some(creds) = state.credentials.clone() else {
                return Err(SynkroClientError::Auth("device is not paired".into()));
            };

            // Coalescing check: did a concurrent leader already refresh the token?
            if let Some(current_token) = creds.access_token.as_ref() {
                let already_rotated = match failed_access_token {
                    Some(stale) => current_token != stale,
                    None => creds
                        .access_token_expires_at_epoch_secs
                        .map(|exp| {
                            exp - Utc::now().timestamp() > PROACTIVE_REFRESH_MARGIN.as_secs() as i64
                        })
                        .unwrap_or(false),
                };
                if already_rotated {
                    return Ok(current_token.clone());
                }
            }
            creds
        };

        {
            let mut state = self.state.write().await;
            state.auth_state = AuthState::Refreshing;
        }

        // Step 1: Attempt refresh-token rotation if a refresh token is available.
        if let Some(refresh_token) = creds.refresh_token.clone() {
            let req = TokenRefreshRequest {
                client_id: creds.client_id.clone(),
                refresh_token,
            };
            match self.api.refresh_token(&req).await {
                Ok(tokens) => {
                    return self.persist_refreshed_tokens(creds, tokens).await;
                }
                Err(err) if err.is_client_revoked() => {
                    self.mark_revoked_locked(&creds.device_id).await;
                    return Err(SynkroClientError::ClientRevoked);
                }
                Err(err)
                    if err.is_refresh_token_revoked()
                        || matches!(
                            err.error_code(),
                            Some("TOKEN_INVALID" | "TOKEN_EXPIRED" | "AUTH_REQUIRED")
                        ) =>
                {
                    warn!(
                        device_id = %creds.device_id,
                        code = ?err.error_code(),
                        "refresh token rejected; falling back to Ed25519 challenge-response"
                    );
                }
                Err(err) => {
                    // Transient network/server failure — restore state without losing credentials.
                    let mut state = self.state.write().await;
                    if state.auth_state == AuthState::Refreshing {
                        state.auth_state = AuthState::Authenticated;
                    }
                    return Err(err);
                }
            }
        }

        // Step 2: Ed25519 Challenge-Response Fallback (`POST /auth/challenge` -> `POST /auth/verify`).
        self.run_ed25519_challenge_fallback_locked(creds).await
    }

    async fn run_ed25519_challenge_fallback_locked(
        &self,
        creds: StoredCredentials,
    ) -> Result<String, SynkroClientError> {
        {
            let mut state = self.state.write().await;
            state.auth_state = AuthState::ChallengeRequired;
        }

        let challenge_req = AuthChallengeRequest {
            client_id: creds.client_id.clone(),
        };
        let challenge = match self.api.auth_challenge(&challenge_req).await {
            Ok(c) => c,
            Err(err) if err.is_client_revoked() => {
                self.mark_revoked_locked(&creds.device_id).await;
                return Err(SynkroClientError::ClientRevoked);
            }
            Err(err) => return Err(err),
        };

        let identity = Ed25519Identity::from_secret_b64url(&creds.ed25519_private_key_b64url)
            .map_err(keystore_to_client_err)?;
        let signature_b64url = identity
            .sign_challenge_nonce_b64url(&challenge.nonce_b64url)
            .map_err(keystore_to_client_err)?;

        let verify_req = VerifyChallengeRequest {
            client_id: creds.client_id.clone(),
            challenge_id: challenge.challenge_id,
            signature_b64url,
        };
        match self.api.auth_verify(&verify_req).await {
            Ok(tokens) => {
                info!(
                    device_id = %creds.device_id,
                    "re-authenticated successfully via Ed25519 challenge-response"
                );
                self.persist_refreshed_tokens(creds, tokens).await
            }
            Err(err) if err.is_client_revoked() => {
                self.mark_revoked_locked(&creds.device_id).await;
                Err(SynkroClientError::ClientRevoked)
            }
            Err(err) => Err(err),
        }
    }

    async fn persist_refreshed_tokens(
        &self,
        mut creds: StoredCredentials,
        tokens: TokenRefreshResponse,
    ) -> Result<String, SynkroClientError> {
        let expires_at = Utc::now().timestamp() + tokens.expires_in_seconds as i64;
        creds.access_token = Some(tokens.access_token.clone());
        creds.refresh_token = Some(tokens.refresh_token);
        creds.access_token_expires_at_epoch_secs = Some(expires_at);

        self.store
            .save(&creds.device_id, &creds)
            .map_err(keystore_to_client_err)?;

        let mut state = self.state.write().await;
        state.credentials = Some(creds);
        state.auth_state = AuthState::Authenticated;
        Ok(tokens.access_token)
    }

    /// Marks this device as terminally revoked (e.g. upon `403 CLIENT_REVOKED` or WS `4003`).
    pub async fn mark_revoked(&self) {
        let device_id = self
            .state
            .read()
            .await
            .credentials
            .as_ref()
            .map(|c| c.device_id.clone());
        if let Some(id) = device_id {
            self.mark_revoked_locked(&id).await;
        } else {
            self.state.write().await.auth_state = AuthState::Revoked;
        }
    }

    async fn mark_revoked_locked(&self, device_id: &str) {
        warn!(device_id = %device_id, "client revoked by Android device; halting all retries");
        let mut state = self.state.write().await;
        state.auth_state = AuthState::Revoked;
        if let Some(creds) = state.credentials.as_mut() {
            creds.access_token = None;
            creds.refresh_token = None;
            creds.access_token_expires_at_epoch_secs = None;
        }
        let _ = self.store.delete(device_id);
    }

    /// Executes an authenticated operation with automatic single-flight refresh-and-retry on
    /// `401 TOKEN_EXPIRED` and terminal halt on `403 CLIENT_REVOKED`.
    pub async fn execute_with_auth<T, F, Fut>(&self, mut op: F) -> Result<T, SynkroClientError>
    where
        F: FnMut(String) -> Fut,
        Fut: Future<Output = Result<T, SynkroClientError>>,
    {
        let token = self.current_or_refreshed_access_token().await?;
        match op(token.clone()).await {
            Ok(val) => Ok(val),
            Err(err) if err.is_client_revoked() => {
                self.mark_revoked().await;
                Err(SynkroClientError::ClientRevoked)
            }
            Err(err) if err.is_token_expired() => {
                let fresh_token = self.refresh_token_coalesced(Some(&token)).await?;
                match op(fresh_token).await {
                    Ok(val) => Ok(val),
                    Err(retry_err) if retry_err.is_client_revoked() => {
                        self.mark_revoked().await;
                        Err(SynkroClientError::ClientRevoked)
                    }
                    Err(retry_err) => Err(retry_err),
                }
            }
            Err(err) => Err(err),
        }
    }

    /// Self-revokes this desktop client via `POST /api/v1/auth/revoke` (no body, `204`)
    /// and clears stored credentials locally.
    pub async fn revoke_self(&self) -> Result<(), SynkroClientError> {
        let (device_id, token) = {
            let state = self.state.read().await;
            let Some(creds) = state.credentials.as_ref() else {
                return Err(SynkroClientError::Auth("device is not paired".into()));
            };
            (creds.device_id.clone(), creds.access_token.clone())
        };

        if let Some(access_token) = token {
            // Even if the server already revoked or expired the token, always clean local secrets.
            match self.api.revoke_self(&access_token).await {
                Ok(()) => {}
                Err(err) if err.is_client_revoked() => {}
                Err(err) => return Err(err),
            }
        }

        self.store
            .delete(&device_id)
            .map_err(keystore_to_client_err)?;

        let mut state = self.state.write().await;
        state.credentials = None;
        state.auth_state = AuthState::Unpaired;
        info!(device_id = %device_id, "self-revoked client and cleared credentials");
        Ok(())
    }
}

fn keystore_to_client_err(err: KeystoreError) -> SynkroClientError {
    SynkroClientError::Auth(err.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use base64::engine::general_purpose::URL_SAFE_NO_PAD;
    use base64::Engine as _;
    use crate::auth::keystore::InMemoryCredentialStore;
    use crate::contracts::{ErrorBody, ErrorCategory};

    fn api_err(status: u16, code: &str, retryable: bool) -> SynkroClientError {
        SynkroClientError::Api {
            status,
            error: ErrorBody {
                code: code.to_owned(),
                category: ErrorCategory::Auth,
                message: format!("mock {code}"),
                details: serde_json::Map::new(),
                retryable,
                retry_after_ms: None,
                remediation: None,
                request_id: "req_test".to_owned(),
                timestamp: "2026-12-10T10:20:00.000Z".to_owned(),
            },
        }
    }

    enum MockRefreshBehavior {
        Succeed,
        RefreshTokenRevoked,
        ClientRevoked,
    }

    struct MockAuthApi {
        pin: String,
        refresh_calls: AtomicUsize,
        challenge_calls: AtomicUsize,
        verify_calls: AtomicUsize,
        revoke_calls: AtomicUsize,
        refresh_behavior: Mutex<MockRefreshBehavior>,
        pair_override_err: Mutex<Option<(u16, String)>>,
        paired_pub_key: Mutex<Option<String>>,
        last_nonce: Mutex<Option<[u8; 32]>>,
    }

    impl MockAuthApi {
        fn new(behavior: MockRefreshBehavior) -> Self {
            Self {
                pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU".to_owned(),
                refresh_calls: AtomicUsize::new(0),
                challenge_calls: AtomicUsize::new(0),
                verify_calls: AtomicUsize::new(0),
                revoke_calls: AtomicUsize::new(0),
                refresh_behavior: Mutex::new(behavior),
                pair_override_err: Mutex::new(None),
                paired_pub_key: Mutex::new(None),
                last_nonce: Mutex::new(None),
            }
        }
    }

    #[async_trait]
    impl AuthApiClient for MockAuthApi {
        async fn pair(&self, req: &PairRequest) -> Result<PairResponse, SynkroClientError> {
            if let Some((status, code)) = self.pair_override_err.lock().await.clone() {
                return Err(api_err(status, &code, status == 408 || status == 429));
            }
            *self.paired_pub_key.lock().await = Some(req.client_public_key.clone());
            Ok(PairResponse {
                device_id: "dev_test_01".to_owned(),
                device_name: "Pixel 9 Pro".to_owned(),
                client_id: "cli_test_01".to_owned(),
                access_token: "jwt_initial".to_owned(),
                refresh_token: "rt_initial".to_owned(),
                expires_in_seconds: 3600,
                spki_sha256: self.pin.clone(),
            })
        }

        async fn refresh_token(
            &self,
            _req: &TokenRefreshRequest,
        ) -> Result<TokenRefreshResponse, SynkroClientError> {
            let count = self.refresh_calls.fetch_add(1, Ordering::SeqCst) + 1;
            // Small yield/delay so concurrent tasks pile up behind refresh_lock
            tokio::time::sleep(Duration::from_millis(25)).await;
            match *self.refresh_behavior.lock().await {
                MockRefreshBehavior::Succeed => Ok(TokenRefreshResponse {
                    access_token: format!("jwt_rotated_{count}"),
                    refresh_token: format!("rt_rotated_{count}"),
                    expires_in_seconds: 3600,
                }),
                MockRefreshBehavior::RefreshTokenRevoked => {
                    Err(api_err(401, "REFRESH_TOKEN_REVOKED", false))
                }
                MockRefreshBehavior::ClientRevoked => Err(api_err(403, "CLIENT_REVOKED", false)),
            }
        }

        async fn auth_challenge(
            &self,
            _req: &AuthChallengeRequest,
        ) -> Result<ChallengeResponse, SynkroClientError> {
            self.challenge_calls.fetch_add(1, Ordering::SeqCst);
            let nonce = [0xABu8; 32];
            *self.last_nonce.lock().await = Some(nonce);
            Ok(ChallengeResponse {
                challenge_id: "chg_01".to_owned(),
                nonce_b64url: URL_SAFE_NO_PAD.encode(nonce),
                expires_at: "2026-12-10T10:21:00.000Z".to_owned(),
            })
        }

        async fn auth_verify(
            &self,
            req: &VerifyChallengeRequest,
        ) -> Result<TokenRefreshResponse, SynkroClientError> {
            self.verify_calls.fetch_add(1, Ordering::SeqCst);
            let pk = self.paired_pub_key.lock().await.clone().expect("paired key");
            let nonce = self.last_nonce.lock().await.expect("nonce issued");
            Ed25519Identity::verify_signature_b64url(&pk, &nonce, &req.signature_b64url)
                .map_err(|_| api_err(401, "TOKEN_INVALID", false))?;
            Ok(TokenRefreshResponse {
                access_token: "jwt_from_ed25519_challenge".to_owned(),
                refresh_token: "rt_from_ed25519_challenge".to_owned(),
                expires_in_seconds: 3600,
            })
        }

        async fn revoke_self(&self, _access_token: &str) -> Result<(), SynkroClientError> {
            self.revoke_calls.fetch_add(1, Ordering::SeqCst);
            Ok(())
        }

        fn expected_spki_pin(&self) -> &str {
            &self.pin
        }
    }

    #[tokio::test]
    async fn concurrent_token_expiry_coalesces_into_single_refresh_call() {
        let api = Arc::new(MockAuthApi::new(MockRefreshBehavior::Succeed));
        let store = Arc::new(InMemoryCredentialStore::new());
        let manager = Arc::new(AuthManager::new(Arc::clone(&api), Arc::clone(&store)));

        manager
            .pair_device("K7M9P2XQ", "workstation", ClientOs::Linux)
            .await
            .unwrap();

        let mut handles = Vec::new();
        for _ in 0..8 {
            let mgr = Arc::clone(&manager);
            handles.push(tokio::spawn(async move {
                mgr.refresh_token_coalesced(Some("jwt_initial")).await
            }));
        }

        for handle in handles {
            let token = handle.await.unwrap().unwrap();
            assert_eq!(token, "jwt_rotated_1");
        }

        assert_eq!(
            api.refresh_calls.load(Ordering::SeqCst),
            1,
            "8 concurrent 401 TOKEN_EXPIRED callers must coalesce into exactly 1 /auth/token call"
        );
    }

    #[tokio::test]
    async fn refresh_token_revoked_triggers_ed25519_challenge_fallback() {
        let api = Arc::new(MockAuthApi::new(MockRefreshBehavior::RefreshTokenRevoked));
        let store = Arc::new(InMemoryCredentialStore::new());
        let manager = AuthManager::new(Arc::clone(&api), Arc::clone(&store));

        manager
            .pair_device("K7M9P2XQ", "workstation", ClientOs::Linux)
            .await
            .unwrap();

        let fresh = manager
            .refresh_token_coalesced(Some("jwt_initial"))
            .await
            .unwrap();
        assert_eq!(fresh, "jwt_from_ed25519_challenge");
        assert_eq!(api.refresh_calls.load(Ordering::SeqCst), 1);
        assert_eq!(api.challenge_calls.load(Ordering::SeqCst), 1);
        assert_eq!(api.verify_calls.load(Ordering::SeqCst), 1);
        assert_eq!(manager.auth_state().await, AuthState::Authenticated);
    }

    #[tokio::test]
    async fn client_revoked_halts_retries_terminally_and_wipes_store() {
        let api = Arc::new(MockAuthApi::new(MockRefreshBehavior::ClientRevoked));
        let store = Arc::new(InMemoryCredentialStore::new());
        let manager = AuthManager::new(Arc::clone(&api), Arc::clone(&store));

        manager
            .pair_device("K7M9P2XQ", "workstation", ClientOs::Windows)
            .await
            .unwrap();

        let err = manager
            .refresh_token_coalesced(Some("jwt_initial"))
            .await
            .unwrap_err();
        assert!(err.is_client_revoked());
        assert_eq!(manager.auth_state().await, AuthState::Revoked);
        assert_eq!(store.load("dev_test_01").unwrap(), None);

        // Subsequent attempts fail fast locally without hitting /auth/token again
        let second = manager.current_or_refreshed_access_token().await.unwrap_err();
        assert!(second.is_client_revoked());
        assert_eq!(api.refresh_calls.load(Ordering::SeqCst), 1);
    }

    #[tokio::test]
    async fn pairing_error_codes_and_self_revoke_work_cleanly() {
        let api = Arc::new(MockAuthApi::new(MockRefreshBehavior::Succeed));
        let store = Arc::new(InMemoryCredentialStore::new());
        let manager = AuthManager::new(Arc::clone(&api), Arc::clone(&store));

        for (status, code) in [
            (401, "PAIRING_CODE_INVALID"),
            (403, "PAIRING_REJECTED"),
            (408, "PAIRING_TIMEOUT"),
            (410, "PAIRING_CODE_EXPIRED"),
            (429, "PAIRING_LOCKED"),
        ] {
            *api.pair_override_err.lock().await = Some((status, code.to_owned()));
            let err = manager
                .pair_device("BADCODE1", "workstation", ClientOs::Linux)
                .await
                .unwrap_err();
            assert_eq!(err.http_status(), Some(status));
            assert_eq!(err.error_code(), Some(code));
        }

        *api.pair_override_err.lock().await = None;
        manager
            .pair_device("K7M9P2XQ", "workstation", ClientOs::Linux)
            .await
            .unwrap();
        assert!(store.load("dev_test_01").unwrap().is_some());

        manager.revoke_self().await.unwrap();
        assert_eq!(api.revoke_calls.load(Ordering::SeqCst), 1);
        assert_eq!(manager.auth_state().await, AuthState::Unpaired);
        assert_eq!(store.load("dev_test_01").unwrap(), None);
    }
}
