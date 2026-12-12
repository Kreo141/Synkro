//! TLS 1.3 SPKI Certificate Pinning (`rustls`).
//!
//! Security guarantees (`docs/SECURITY.md` §3.1):
//! - Enforces **TLS 1.3 only** (`rustls::version::TLS13`); rejects TLS 1.2 and below.
//! - Extracts the leaf X.509 certificate's raw DER `SubjectPublicKeyInfo` (RFC 5280).
//! - Computes canonical `"sha256:" + base64url_nopad(SHA256(spki_der))`.
//! - Compares against the pinned 32-byte digest in **constant time** (`subtle::ConstantTimeEq`).
//! - Verifies the TLS 1.3 `CertificateVerify` handshake signature via `rustls`'s `ring` provider
//!   so the remote server proves live possession of the private key matching the pinned SPKI.

use std::sync::Arc;

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::CryptoProvider;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{CertificateError, ClientConfig, DigitallySignedStruct, Error as TlsError, OtherError, SignatureScheme};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use thiserror::Error;

pub const SPKI_PIN_PREFIX: &str = "sha256:";

#[derive(Debug, Error)]
pub enum TlsPinError {
    #[error("invalid SPKI pin format: expected 'sha256:<43-char base64url>'")]
    InvalidPinFormat,
    #[error("invalid X.509 DER certificate encoding: {0}")]
    InvalidCertificateDer(&'static str),
    #[error("server SPKI pin mismatch (expected {expected}, got {actual})")]
    SpkiPinMismatch { expected: String, actual: String },
    #[error("failed to initialize TLS 1.3 client configuration: {0}")]
    TlsConfig(#[from] TlsError),
}

/// Parses a canonical `"sha256:<base64url_nopad>"` pin into its raw 32-byte SHA-256 digest.
pub fn parse_spki_pin(pin: &str) -> Result<[u8; 32], TlsPinError> {
    let encoded = pin
        .strip_prefix(SPKI_PIN_PREFIX)
        .ok_or(TlsPinError::InvalidPinFormat)?;
    if encoded.len() != 43 {
        return Err(TlsPinError::InvalidPinFormat);
    }
    let decoded = URL_SAFE_NO_PAD
        .decode(encoded)
        .map_err(|_| TlsPinError::InvalidPinFormat)?;
    let digest: [u8; 32] = decoded
        .try_into()
        .map_err(|_| TlsPinError::InvalidPinFormat)?;
    Ok(digest)
}

/// Formats a raw 32-byte SHA-256 SPKI digest as `"sha256:<base64url_nopad>"`.
#[must_use]
pub fn format_spki_pin(digest: &[u8; 32]) -> String {
    format!("{SPKI_PIN_PREFIX}{}", URL_SAFE_NO_PAD.encode(digest))
}

/// Extracts the exact DER-encoded `SubjectPublicKeyInfo` TLV bytes from an X.509 certificate DER.
///
/// Follows RFC 5280 §4.1:
/// ```text
/// Certificate    ::= SEQUENCE { tbsCertificate TBSCertificate, ... }
/// TBSCertificate ::= SEQUENCE {
///     version              [0] EXPLICIT Version DEFAULT v1,
///     serialNumber         CertificateSerialNumber,  -- INTEGER (0x02)
///     signature            AlgorithmIdentifier,      -- SEQUENCE (0x30)
///     issuer               Name,                     -- SEQUENCE (0x30)
///     validity             Validity,                 -- SEQUENCE (0x30)
///     subject              Name,                     -- SEQUENCE (0x30)
///     subjectPublicKeyInfo SubjectPublicKeyInfo,     -- SEQUENCE (0x30)
///     ...
/// }
/// ```
pub fn extract_spki_der(cert_der: &[u8]) -> Result<&[u8], TlsPinError> {
    let (cert_tag, cert_body, cert_rest) = parse_der_tlv(cert_der)?;
    if cert_tag != 0x30 || !cert_rest.is_empty() {
        return Err(TlsPinError::InvalidCertificateDer(
            "outer Certificate must be a single SEQUENCE",
        ));
    }

    let (tbs_tag, mut tbs_cursor, _) = parse_der_tlv(cert_body)?;
    if tbs_tag != 0x30 {
        return Err(TlsPinError::InvalidCertificateDer(
            "tbsCertificate must be a SEQUENCE",
        ));
    }

    // Optional explicit [0] version tag (0xA0) for X.509 v2/v3 certificates
    if let Some(&0xA0) = tbs_cursor.first() {
        let (_, _, rest) = parse_der_tlv(tbs_cursor)?;
        tbs_cursor = rest;
    }

    // serialNumber: INTEGER (0x02)
    let (serial_tag, _, rest) = parse_der_tlv(tbs_cursor)?;
    if serial_tag != 0x02 {
        return Err(TlsPinError::InvalidCertificateDer(
            "serialNumber must be an INTEGER",
        ));
    }
    tbs_cursor = rest;

    // signature, issuer, validity, subject: 4 consecutive SEQUENCE (0x30) elements
    for field_name in ["signature", "issuer", "validity", "subject"] {
        let (tag, _, rest) = parse_der_tlv(tbs_cursor)?;
        if tag != 0x30 {
            return Err(TlsPinError::InvalidCertificateDer(match field_name {
                "signature" => "tbsCertificate.signature must be a SEQUENCE",
                "issuer" => "tbsCertificate.issuer must be a SEQUENCE",
                "validity" => "tbsCertificate.validity must be a SEQUENCE",
                _ => "tbsCertificate.subject must be a SEQUENCE",
            }));
        }
        tbs_cursor = rest;
    }

    // subjectPublicKeyInfo: SEQUENCE (0x30) — return full raw TLV (tag + length + value)
    let (spki_tag, spki_tlv, _) = parse_der_tlv_raw(tbs_cursor)?;
    if spki_tag != 0x30 {
        return Err(TlsPinError::InvalidCertificateDer(
            "subjectPublicKeyInfo must be a SEQUENCE",
        ));
    }

    Ok(spki_tlv)
}

/// Computes the canonical `"sha256:<base64url_nopad>"` SPKI pin from an X.509 DER certificate.
pub fn compute_spki_pin_from_cert_der(cert_der: &[u8]) -> Result<String, TlsPinError> {
    let spki_der = extract_spki_der(cert_der)?;
    let digest: [u8; 32] = Sha256::digest(spki_der).into();
    Ok(format_spki_pin(&digest))
}

/// Computes the raw 32-byte SHA-256 SPKI digest from an X.509 DER certificate.
pub fn compute_spki_digest_from_cert_der(cert_der: &[u8]) -> Result<[u8; 32], TlsPinError> {
    let spki_der = extract_spki_der(cert_der)?;
    Ok(Sha256::digest(spki_der).into())
}

/// Parses a single ASN.1 DER TLV returning `(tag, value_slice, remaining_slice)`.
fn parse_der_tlv(input: &[u8]) -> Result<(u8, &[u8], &[u8]), TlsPinError> {
    let (tag, header_len, value_len) = parse_der_header(input)?;
    let end = header_len
        .checked_add(value_len)
        .ok_or(TlsPinError::InvalidCertificateDer("DER length overflow"))?;
    if end > input.len() {
        return Err(TlsPinError::InvalidCertificateDer("truncated DER element"));
    }
    Ok((tag, &input[header_len..end], &input[end..]))
}

/// Parses a single ASN.1 DER TLV returning `(tag, full_tlv_slice, remaining_slice)`.
fn parse_der_tlv_raw(input: &[u8]) -> Result<(u8, &[u8], &[u8]), TlsPinError> {
    let (tag, header_len, value_len) = parse_der_header(input)?;
    let end = header_len
        .checked_add(value_len)
        .ok_or(TlsPinError::InvalidCertificateDer("DER length overflow"))?;
    if end > input.len() {
        return Err(TlsPinError::InvalidCertificateDer("truncated DER element"));
    }
    Ok((tag, &input[..end], &input[end..]))
}

fn parse_der_header(input: &[u8]) -> Result<(u8, usize, usize), TlsPinError> {
    if input.len() < 2 {
        return Err(TlsPinError::InvalidCertificateDer("unexpected EOF in DER header"));
    }
    let tag = input[0];
    let len_byte = input[1];

    if len_byte & 0x80 == 0 {
        return Ok((tag, 2, usize::from(len_byte)));
    }

    let num_octets = usize::from(len_byte & 0x7F);
    if num_octets == 0 || num_octets > 4 {
        return Err(TlsPinError::InvalidCertificateDer(
            "invalid DER long-form length octet count",
        ));
    }
    let header_len = 2 + num_octets;
    if input.len() < header_len {
        return Err(TlsPinError::InvalidCertificateDer(
            "truncated DER long-form length",
        ));
    }

    // Minimal DER encoding rule: no leading 0x00 byte in long-form length
    if input[2] == 0x00 {
        return Err(TlsPinError::InvalidCertificateDer(
            "non-minimal DER length encoding",
        ));
    }

    let mut length: usize = 0;
    for &b in &input[2..header_len] {
        length = (length << 8) | usize::from(b);
    }
    if length < 0x80 {
        return Err(TlsPinError::InvalidCertificateDer(
            "non-minimal DER length (< 128 encoded in long form)",
        ));
    }

    Ok((tag, header_len, length))
}

/// Custom `rustls` verifier enforcing exact SHA-256 SPKI pinning and TLS 1.3 only.
#[derive(Debug)]
pub struct SpkiPinnedVerifier {
    expected_digest: [u8; 32],
    expected_pin: String,
    provider: Arc<CryptoProvider>,
}

impl SpkiPinnedVerifier {
    pub fn new(expected_pin: &str, provider: Arc<CryptoProvider>) -> Result<Self, TlsPinError> {
        let expected_digest = parse_spki_pin(expected_pin)?;
        Ok(Self {
            expected_digest,
            expected_pin: expected_pin.to_owned(),
            provider,
        })
    }

    #[must_use]
    pub fn expected_pin(&self) -> &str {
        &self.expected_pin
    }
}

impl ServerCertVerifier for SpkiPinnedVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, TlsError> {
        let actual_digest = compute_spki_digest_from_cert_der(end_entity.as_ref())
            .map_err(|_| TlsError::InvalidCertificate(CertificateError::BadEncoding))?;

        if bool::from(actual_digest.ct_eq(&self.expected_digest)) {
            Ok(ServerCertVerified::assertion())
        } else {
            let err = TlsPinError::SpkiPinMismatch {
                expected: self.expected_pin.clone(),
                actual: format_spki_pin(&actual_digest),
            };
            Err(TlsError::InvalidCertificate(CertificateError::Other(
                OtherError(Arc::new(err)),
            )))
        }
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        Err(TlsError::General(
            "TLS 1.2 is strictly rejected by Synkro TLS 1.3 policy".to_owned(),
        ))
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

/// Returns the `ring` `CryptoProvider` used for TLS 1.3 handshake verification.
///
/// Centralized here so Windows CI runners do not require `cmake`/`nasm` for `aws-lc-rs`.
#[allow(deprecated)]
fn default_crypto_provider() -> Arc<CryptoProvider> {
    Arc::new(rustls::crypto::ring::default_provider())
}

/// Builds a `rustls::ClientConfig` enforcing TLS 1.3 only with exact SPKI pinning.
pub fn build_tls13_pinned_client_config(
    expected_pin: &str,
    alpn_protocols: Vec<Vec<u8>>,
) -> Result<ClientConfig, TlsPinError> {
    let provider = default_crypto_provider();
    let verifier = Arc::new(SpkiPinnedVerifier::new(expected_pin, Arc::clone(&provider))?);

    let mut config = ClientConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();
    config.alpn_protocols = alpn_protocols;
    Ok(config)
}

/// TLS 1.3 SPKI-pinned `ClientConfig` configured for HTTP/2 + HTTP/1.1 (`reqwest`).
pub fn build_tls13_pinned_http_config(expected_pin: &str) -> Result<ClientConfig, TlsPinError> {
    build_tls13_pinned_client_config(expected_pin, vec![b"h2".to_vec(), b"http/1.1".to_vec()])
}

/// TLS 1.3 SPKI-pinned `ClientConfig` configured for HTTP/1.1 WebSocket upgrade (`tokio-tungstenite`).
pub fn build_tls13_pinned_ws_config(expected_pin: &str) -> Result<ClientConfig, TlsPinError> {
    build_tls13_pinned_client_config(expected_pin, vec![b"http/1.1".to_vec()])
}

/// TLS 1.3 SPKI-pinned `ClientConfig` configured for raw binary `SBSP/1` streaming on `:8444`.
pub fn build_tls13_pinned_stream_config(expected_pin: &str) -> Result<ClientConfig, TlsPinError> {
    build_tls13_pinned_client_config(expected_pin, Vec::new())
}

#[cfg(test)]
pub(crate) fn test_crypto_provider() -> Arc<CryptoProvider> {
    default_crypto_provider()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn der_tlv(tag: u8, value: &[u8]) -> Vec<u8> {
        let mut out = vec![tag];
        let len = value.len();
        if len < 0x80 {
            out.push(len as u8);
        } else if len <= 0xFF {
            out.push(0x81);
            out.push(len as u8);
        } else {
            out.push(0x82);
            out.push((len >> 8) as u8);
            out.push((len & 0xFF) as u8);
        }
        out.extend_from_slice(value);
        out
    }

    fn synthetic_x509_cert_der(include_v3_version: bool, spki_payload: &[u8]) -> (Vec<u8>, Vec<u8>) {
        let spki_tlv = der_tlv(0x30, spki_payload);
        let mut tbs_body = Vec::new();
        if include_v3_version {
            // [0] EXPLICIT INTEGER 2 (X.509 v3)
            tbs_body.extend(der_tlv(0xA0, &der_tlv(0x02, &[0x02])));
        }
        // serialNumber: INTEGER 1
        tbs_body.extend(der_tlv(0x02, &[0x01]));
        // signature AlgorithmIdentifier: SEQUENCE
        tbs_body.extend(der_tlv(0x30, &[0x06, 0x03, 0x55, 0x04, 0x03]));
        // issuer Name: SEQUENCE
        tbs_body.extend(der_tlv(0x30, &[]));
        // validity Validity: SEQUENCE
        tbs_body.extend(der_tlv(0x30, &[]));
        // subject Name: SEQUENCE
        tbs_body.extend(der_tlv(0x30, &[]));
        // subjectPublicKeyInfo: SEQUENCE
        tbs_body.extend(&spki_tlv);

        let tbs_cert = der_tlv(0x30, &tbs_body);
        let mut cert_body = Vec::new();
        cert_body.extend(&tbs_cert);
        // signatureAlgorithm: SEQUENCE
        cert_body.extend(der_tlv(0x30, &[]));
        // signatureValue: BIT STRING
        cert_body.extend(der_tlv(0x03, &[0x00, 0xAA, 0xBB]));

        (der_tlv(0x30, &cert_body), spki_tlv)
    }

    #[test]
    fn extracts_spki_from_x509_v3_and_v1_certs_and_computes_pin() {
        let (cert_v3, spki_v3) = synthetic_x509_cert_der(true, &[0x30, 0x03, 0x01, 0x02, 0x03]);
        assert_eq!(extract_spki_der(&cert_v3).unwrap(), spki_v3.as_slice());

        let expected_hash: [u8; 32] = Sha256::digest(&spki_v3).into();
        let expected_pin = format_spki_pin(&expected_hash);
        assert_eq!(compute_spki_pin_from_cert_der(&cert_v3).unwrap(), expected_pin);
        assert_eq!(parse_spki_pin(&expected_pin).unwrap(), expected_hash);

        let (cert_v1, spki_v1) = synthetic_x509_cert_der(false, &[0xAA; 91]);
        assert_eq!(extract_spki_der(&cert_v1).unwrap(), spki_v1.as_slice());
    }

    #[test]
    fn spki_verifier_accepts_matching_pin_and_rejects_mismatch() {
        let (cert_a, _) = synthetic_x509_cert_der(true, &[0x11; 64]);
        let (cert_b, _) = synthetic_x509_cert_der(true, &[0x22; 64]);
        let pin_a = compute_spki_pin_from_cert_der(&cert_a).unwrap();

        let provider = default_crypto_provider();
        let verifier = SpkiPinnedVerifier::new(&pin_a, provider).unwrap();
        let server_name = ServerName::try_from("pixel9.tailnet.ts.net").unwrap();

        // Matching leaf certificate passes
        let ok = verifier.verify_server_cert(
            &CertificateDer::from(cert_a.as_slice()),
            &[],
            &server_name,
            &[],
            UnixTime::now(),
        );
        assert!(ok.is_ok(), "matching SPKI pin must be accepted");

        // Mismatched leaf certificate hard-fails
        let mismatch = verifier.verify_server_cert(
            &CertificateDer::from(cert_b.as_slice()),
            &[],
            &server_name,
            &[],
            UnixTime::now(),
        );
        assert!(mismatch.is_err(), "mismatched SPKI pin must be rejected");

        // Malformed DER certificate hard-fails
        let malformed = verifier.verify_server_cert(
            &CertificateDer::from(&[0x30, 0x03, 0xFF][..]),
            &[],
            &server_name,
            &[],
            UnixTime::now(),
        );
        assert!(malformed.is_err(), "malformed DER cert must be rejected");
    }

    #[test]
    fn spki_verifier_validates_pin_formats_and_supported_schemes() {
        assert!(parse_spki_pin("invalid-no-prefix").is_err());
        assert!(parse_spki_pin("sha256:short").is_err());
        assert!(parse_spki_pin("sha256:!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!").is_err());
        assert!(build_tls13_pinned_http_config("bad-pin").is_err());
        assert!(extract_spki_der(&[0x01, 0x00]).is_err());

        let (cert_a, _) = synthetic_x509_cert_der(true, &[0x33; 48]);
        let pin_a = compute_spki_pin_from_cert_der(&cert_a).unwrap();
        let provider = default_crypto_provider();
        let verifier = SpkiPinnedVerifier::new(&pin_a, provider).unwrap();

        assert_eq!(verifier.expected_pin(), pin_a);
        assert!(
            !verifier.supported_verify_schemes().is_empty(),
            "verifier must advertise TLS 1.3 signature verification schemes"
        );
    }

    #[test]
    fn builds_tls13_pinned_http_and_ws_configs() {
        let (cert, _) = synthetic_x509_cert_der(true, &[0x44; 64]);
        let pin = compute_spki_pin_from_cert_der(&cert).unwrap();

        let http_cfg = build_tls13_pinned_http_config(&pin).unwrap();
        assert_eq!(http_cfg.alpn_protocols, vec![b"h2".to_vec(), b"http/1.1".to_vec()]);

        let ws_cfg = build_tls13_pinned_ws_config(&pin).unwrap();
        assert_eq!(ws_cfg.alpn_protocols, vec![b"http/1.1".to_vec()]);
    }
}
