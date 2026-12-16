//! In-memory 10-day self-signed ECDSA P-256 certificate for the local WebTransport bridge.

use std::time::Duration;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use wtransport::Identity;

use crate::node::ticket::now_unix;

/// W3C WebTransport `serverCertificateHashes` mandates validity <= 14 days; we use 10 days.
pub const CERT_VALIDITY_DAYS: u32 = 10;
/// Rotate certificates automatically at 7 days so browsers always have >= 3 days margin.
pub const CERT_ROTATION_INTERVAL: Duration = Duration::from_secs(7 * 24 * 60 * 60);

/// Self-signed loopback certificate kept strictly in memory.
pub struct BridgeCert {
    identity: Identity,
    sha256: [u8; 32],
    sha256_b64: String,
    expires_at: u64,
}

impl BridgeCert {
    /// Generates a fresh in-memory 10-day ECDSA P-256 certificate for `127.0.0.1` and `localhost`.
    pub fn generate() -> Result<Self, String> {
        let identity = Identity::self_signed_builder()
            .subject_alt_names(["127.0.0.1", "localhost"])
            .from_now_utc()
            .validity_days(CERT_VALIDITY_DAYS)
            .build()
            .map_err(|err| format!("Failed to generate WebTransport bridge cert: {err}"))?;

        let leaf = identity
            .certificate_chain()
            .as_slice()
            .first()
            .ok_or_else(|| "Generated WebTransport identity has empty cert chain".to_string())?;
        let sha256: [u8; 32] = *leaf.hash().as_ref();
        let sha256_b64 = URL_SAFE_NO_PAD.encode(sha256);
        let expires_at = now_unix().saturating_add(u64::from(CERT_VALIDITY_DAYS) * 86_400);

        Ok(Self {
            identity,
            sha256,
            sha256_b64,
            expires_at,
        })
    }

    pub fn clone_identity(&self) -> Identity {
        self.identity.clone_identity()
    }

    pub fn sha256_bytes(&self) -> [u8; 32] {
        self.sha256
    }

    pub fn sha256_b64(&self) -> &str {
        &self.sha256_b64
    }

    pub fn expires_at(&self) -> u64 {
        self.expires_at
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_valid_10_day_sha256_cert() {
        let cert = BridgeCert::generate().unwrap();
        assert_eq!(cert.sha256_bytes().len(), 32);
        let decoded = URL_SAFE_NO_PAD.decode(cert.sha256_b64()).unwrap();
        assert_eq!(decoded.as_slice(), cert.sha256_bytes());
        assert!(cert.expires_at() > now_unix());
    }
}
