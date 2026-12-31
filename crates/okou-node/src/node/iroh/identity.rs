//! Ephemeral in-memory Ed25519 `iroh` identity and domain-separated signatures.

use std::fmt;
use std::str::FromStr;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use iroh::{EndpointId, SecretKey, Signature};
use serde::{Deserialize, Serialize};

const ENDPOINT_PROOF_DOMAIN: &str = "okou-iroh-endpoint-proof-v3";

/// In-memory Ed25519 identity backing an `iroh::Endpoint`.
#[derive(Clone)]
pub struct IrohIdentity {
    secret: SecretKey,
}

impl fmt::Debug for IrohIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("IrohIdentity")
            .field("endpoint_id", &self.endpoint_id_hex())
            .finish()
    }
}

impl IrohIdentity {
    /// Sign a registration before binding, when the API supplies the first relay URLs.
    pub fn registration(&self, installation_id: &str) -> IrohTransportRegistration {
        let proof_timestamp = crate::node::ticket::now_unix();
        IrohTransportRegistration {
            endpoint_id: self.endpoint_id_hex(),
            endpoint_registration: false,
            endpoint_proof: self.sign_endpoint_proof(installation_id, proof_timestamp),
            proof_timestamp,
            relay_urls: Vec::new(),
            relay_status: None,
            direct_addrs: Vec::new(),
        }
    }

    /// Generates a fresh in-memory Ed25519 identity.
    pub fn ephemeral() -> Self {
        Self {
            secret: SecretKey::generate(),
        }
    }

    /// Returns a clone of the underlying `iroh::SecretKey`.
    pub fn secret_key(&self) -> SecretKey {
        self.secret.clone()
    }

    /// Returns the public `iroh::EndpointId`.
    pub fn endpoint_id(&self) -> EndpointId {
        self.secret.public()
    }

    /// Returns the canonical lowercase 64-character hex `EndpointId`.
    pub fn endpoint_id_hex(&self) -> String {
        self.secret.public().to_string()
    }

    /// Signs a registration/state proof-of-possession binding `installation_id` and `timestamp`.
    pub fn sign_endpoint_proof(&self, installation_id: &str, timestamp: u64) -> String {
        let message = endpoint_proof_message(installation_id, &self.endpoint_id_hex(), timestamp);
        let sig = self.secret.sign(message.as_bytes());
        URL_SAFE_NO_PAD.encode(sig.to_bytes())
    }
}

/// Transport registration payload sent to Okou API on host register/state.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IrohTransportRegistration {
    pub endpoint_id: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub endpoint_registration: bool,
    pub endpoint_proof: String,
    pub proof_timestamp: u64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub relay_urls: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub relay_status: Option<RelayStatus>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub direct_addrs: Vec<String>,
}

/// A sandbox snapshot. A null index means no advertised relay was connected.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelayStatus {
    pub connected_index: Option<usize>,
}

/// Canonical message for host endpoint proof-of-possession.
pub fn endpoint_proof_message(installation_id: &str, endpoint_id: &str, timestamp: u64) -> String {
    format!("{ENDPOINT_PROOF_DOMAIN}\n{installation_id}\n{endpoint_id}\n{timestamp}")
}

/// Verifies a registration `endpointProof` signature against `endpoint_id`.
pub fn verify_endpoint_proof(
    endpoint_id: &str,
    installation_id: &str,
    timestamp: u64,
    proof_b64: &str,
) -> bool {
    let message = endpoint_proof_message(installation_id, endpoint_id, timestamp);
    verify_ed25519(endpoint_id, message.as_bytes(), proof_b64)
}

fn verify_ed25519(endpoint_id_hex: &str, message: &[u8], sig_b64: &str) -> bool {
    let Ok(endpoint_id) = EndpointId::from_str(endpoint_id_hex) else {
        return false;
    };
    let Ok(sig_bytes) = URL_SAFE_NO_PAD.decode(sig_b64) else {
        return false;
    };
    let Ok(sig_arr): Result<[u8; 64], _> = sig_bytes.try_into() else {
        return false;
    };
    let signature = Signature::from_bytes(&sig_arr);
    endpoint_id.verify(message, &signature).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ephemeral_identities_produce_distinct_hex_endpoint_ids() {
        let first = IrohIdentity::ephemeral();
        let second = IrohIdentity::ephemeral();
        assert_ne!(first.endpoint_id(), second.endpoint_id());
        assert_eq!(first.endpoint_id_hex().len(), 64);
        assert_eq!(second.endpoint_id_hex().len(), 64);
    }

    #[test]
    fn domain_separated_signatures_verify_and_reject_tampering() {
        let id = IrohIdentity::ephemeral();
        let other = IrohIdentity::ephemeral();
        let eid = id.endpoint_id_hex();

        let proof = id.sign_endpoint_proof("inst-1", 1_700_000_000);
        assert!(verify_endpoint_proof(&eid, "inst-1", 1_700_000_000, &proof));
        assert!(!verify_endpoint_proof(
            &eid,
            "inst-2",
            1_700_000_000,
            &proof
        ));
        assert!(!verify_endpoint_proof(
            &eid,
            "inst-1",
            1_700_000_001,
            &proof
        ));
        assert!(!verify_endpoint_proof(
            &other.endpoint_id_hex(),
            "inst-1",
            1_700_000_000,
            &proof
        ));
    }
}
