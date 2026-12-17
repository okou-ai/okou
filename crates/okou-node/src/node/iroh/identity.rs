//! Persistent Ed25519 `iroh` identity and domain-separated signatures.

use std::fmt;
use std::fs;
use std::io::Write;
use std::path::Path;
use std::str::FromStr;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use iroh::{EndpointId, SecretKey, Signature};
use serde::{Deserialize, Serialize};
use zeroize::Zeroize;

const ENDPOINT_PROOF_DOMAIN: &str = "okou-iroh-endpoint-proof-v3";
const BRIDGE_DESCRIPTOR_DOMAIN: &str = "okou-bridge-descriptor-v3";
const WS_CHALLENGE_DOMAIN: &str = "okou-bridge-challenge-v3";

/// Persistent Ed25519 identity backing an `iroh::Endpoint` and local bridge proofs.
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
    /// Generates a fresh in-memory Ed25519 identity.
    pub fn ephemeral() -> Self {
        Self {
            secret: SecretKey::generate(),
        }
    }

    /// Reconstructs an identity from a raw 32-byte Ed25519 seed.
    pub fn from_bytes(bytes: [u8; 32]) -> Self {
        Self {
            secret: SecretKey::from_bytes(&bytes),
        }
    }

    /// Reconstructs an identity from a 64-character hex-encoded 32-byte Ed25519 seed.
    pub fn from_seed_hex(seed_hex: &str) -> Result<Self, String> {
        let mut raw = decode_secret_hex(seed_hex.trim())?;
        let identity = Self::from_bytes(raw);
        raw.zeroize();
        Ok(identity)
    }

    /// Loads an identity from `path`, or generates and atomically saves one with `0600` permissions.
    pub fn load_or_create(path: &Path) -> Result<Self, String> {
        if path.exists() {
            return Self::load(path);
        }
        let identity = Self::ephemeral();
        identity.save(path)?;
        Ok(identity)
    }

    /// Loads an existing hex-encoded 32-byte Ed25519 seed from `path`.
    pub fn load(path: &Path) -> Result<Self, String> {
        let mut content = fs::read_to_string(path)
            .map_err(|err| format!("Failed to read iroh identity {}: {err}", path.display()))?;
        let parsed = decode_secret_hex(content.trim());
        content.zeroize();
        let mut raw = parsed?;
        let identity = Self::from_bytes(raw);
        raw.zeroize();
        Ok(identity)
    }

    /// Atomically persists the hex-encoded seed to `path` with `0600` permissions.
    pub fn save(&self, path: &Path) -> Result<(), String> {
        let parent = path
            .parent()
            .ok_or_else(|| format!("Invalid identity path {}", path.display()))?;
        fs::create_dir_all(parent)
            .map_err(|err| format!("Failed to create {}: {err}", parent.display()))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
        }

        let mut raw = self.secret.to_bytes();
        let mut encoded = hex::encode(raw);
        raw.zeroize();
        encoded.push('\n');

        let tmp_name = format!(".iroh-identity.{}.tmp", uuid::Uuid::new_v4().simple());
        let tmp_path = parent.join(tmp_name);
        let write_result = write_secret_file(&tmp_path, encoded.as_bytes());
        encoded.zeroize();
        write_result?;

        fs::rename(&tmp_path, path).map_err(|err| {
            let _ = fs::remove_file(&tmp_path);
            format!(
                "Failed to move iroh identity into {}: {err}",
                path.display()
            )
        })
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

    /// Signs a registration/heartbeat proof-of-possession binding `installation_id` and `timestamp`.
    pub fn sign_endpoint_proof(&self, installation_id: &str, timestamp: u64) -> String {
        let message = endpoint_proof_message(installation_id, &self.endpoint_id_hex(), timestamp);
        let sig = self.secret.sign(message.as_bytes());
        URL_SAFE_NO_PAD.encode(sig.to_bytes())
    }

    /// Signs a local bridge descriptor so both the API and browser can authenticate ports and cert hash.
    pub fn sign_bridge_descriptor(
        &self,
        unsigned: &UnsignedBridgeDescriptor,
    ) -> SignedBridgeDescriptor {
        let endpoint_id = self.endpoint_id_hex();
        let message = bridge_descriptor_message(
            &endpoint_id,
            unsigned.wt_port,
            unsigned.ws_port,
            &unsigned.wt_cert_sha256,
            unsigned.wt_cert_exp,
        );
        let sig = self.secret.sign(message.as_bytes());
        SignedBridgeDescriptor {
            wt_port: unsigned.wt_port,
            ws_port: unsigned.ws_port,
            wt_cert_sha256: unsigned.wt_cert_sha256.clone(),
            wt_cert_exp: unsigned.wt_cert_exp,
            bridge_sig: URL_SAFE_NO_PAD.encode(sig.to_bytes()),
        }
    }

    /// Signs a WebSocket local bridge challenge before the browser transmits `bridgeToken`.
    pub fn sign_ws_challenge(&self, ws_port: u16, origin: &str, nonce: &str) -> String {
        let message = ws_challenge_message(&self.endpoint_id_hex(), ws_port, origin, nonce);
        let sig = self.secret.sign(message.as_bytes());
        URL_SAFE_NO_PAD.encode(sig.to_bytes())
    }
}

/// Unsigned local bridge ports and WebTransport certificate digest.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnsignedBridgeDescriptor {
    pub wt_port: u16,
    pub ws_port: u16,
    pub wt_cert_sha256: String,
    pub wt_cert_exp: u64,
}

/// Signed local bridge descriptor published in `irohTransport.localBridge`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SignedBridgeDescriptor {
    pub wt_port: u16,
    pub ws_port: u16,
    pub wt_cert_sha256: String,
    pub wt_cert_exp: u64,
    pub bridge_sig: String,
}

/// Transport registration payload sent to Okou API on host register/heartbeat/state.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IrohTransportRegistration {
    pub endpoint_id: String,
    pub endpoint_proof: String,
    pub proof_timestamp: u64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub relay_urls: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub direct_addrs: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub local_bridge: Option<SignedBridgeDescriptor>,
}

/// Canonical message for host endpoint proof-of-possession.
pub fn endpoint_proof_message(installation_id: &str, endpoint_id: &str, timestamp: u64) -> String {
    format!("{ENDPOINT_PROOF_DOMAIN}\n{installation_id}\n{endpoint_id}\n{timestamp}")
}

/// Canonical message for local bridge descriptor authentication.
pub fn bridge_descriptor_message(
    endpoint_id: &str,
    wt_port: u16,
    ws_port: u16,
    wt_cert_sha256: &str,
    wt_cert_exp: u64,
) -> String {
    format!(
        "{BRIDGE_DESCRIPTOR_DOMAIN}\n{endpoint_id}\n{wt_port}\n{ws_port}\n{wt_cert_sha256}\n{wt_cert_exp}"
    )
}

/// Canonical message for WS local bridge Ed25519 challenge-response.
pub fn ws_challenge_message(endpoint_id: &str, ws_port: u16, origin: &str, nonce: &str) -> String {
    format!("{WS_CHALLENGE_DOMAIN}\n{endpoint_id}\n{ws_port}\n{origin}\n{nonce}")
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

/// Verifies a `SignedBridgeDescriptor` signature against `endpoint_id`.
pub fn verify_bridge_descriptor(endpoint_id: &str, descriptor: &SignedBridgeDescriptor) -> bool {
    let message = bridge_descriptor_message(
        endpoint_id,
        descriptor.wt_port,
        descriptor.ws_port,
        &descriptor.wt_cert_sha256,
        descriptor.wt_cert_exp,
    );
    verify_ed25519(endpoint_id, message.as_bytes(), &descriptor.bridge_sig)
}

/// Verifies a WS bridge challenge proof signature against `endpoint_id`.
pub fn verify_ws_challenge(
    endpoint_id: &str,
    ws_port: u16,
    origin: &str,
    nonce: &str,
    sig_b64: &str,
) -> bool {
    let message = ws_challenge_message(endpoint_id, ws_port, origin, nonce);
    verify_ed25519(endpoint_id, message.as_bytes(), sig_b64)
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

fn decode_secret_hex(trimmed: &str) -> Result<[u8; 32], String> {
    let mut bytes =
        hex::decode(trimmed).map_err(|err| format!("Invalid hex in iroh identity file: {err}"))?;
    let arr: Result<[u8; 32], _> = bytes.as_slice().try_into();
    bytes.zeroize();
    arr.map_err(|_| "iroh identity key must be exactly 32 bytes".to_string())
}

fn write_secret_file(path: &Path, content: &[u8]) -> Result<(), String> {
    #[cfg(unix)]
    let mut file = {
        use std::os::unix::fs::OpenOptionsExt;
        fs::OpenOptions::new()
            .create_new(true)
            .write(true)
            .mode(0o600)
            .open(path)
            .map_err(|err| format!("Failed to create {}: {err}", path.display()))?
    };
    #[cfg(not(unix))]
    let mut file = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(path)
        .map_err(|err| format!("Failed to create {}: {err}", path.display()))?;

    file.write_all(content)
        .and_then(|()| file.sync_all())
        .map_err(|err| {
            let _ = fs::remove_file(path);
            format!("Failed to write {}: {err}", path.display())
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_persists_with_0600_and_reloads_same_endpoint_id() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("iroh-identity.key");
        let created = IrohIdentity::load_or_create(&path).unwrap();
        let reloaded = IrohIdentity::load_or_create(&path).unwrap();
        assert_eq!(created.endpoint_id(), reloaded.endpoint_id());
        assert_eq!(created.endpoint_id_hex().len(), 64);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&path).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }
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

        let signed = id.sign_bridge_descriptor(&UnsignedBridgeDescriptor {
            wt_port: 44321,
            ws_port: 44322,
            wt_cert_sha256: "abc123".into(),
            wt_cert_exp: 1_700_864_000,
        });
        assert!(verify_bridge_descriptor(&eid, &signed));
        let mut tampered = signed.clone();
        tampered.ws_port = 44323;
        assert!(!verify_bridge_descriptor(&eid, &tampered));

        let ws_sig = id.sign_ws_challenge(44322, "https://app.okou.ai", "nonce-123");
        assert!(verify_ws_challenge(
            &eid,
            44322,
            "https://app.okou.ai",
            "nonce-123",
            &ws_sig
        ));
        assert!(!verify_ws_challenge(
            &eid,
            44322,
            "https://evil.example",
            "nonce-123",
            &ws_sig
        ));
    }
}
