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

/// Persistent Ed25519 identity backing an `iroh::Endpoint`.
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
            endpoint_proof: self.sign_endpoint_proof(installation_id, proof_timestamp),
            proof_timestamp,
            relay_urls: Vec::new(),
            direct_addrs: Vec::new(),
        }
    }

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
    pub endpoint_proof: String,
    pub proof_timestamp: u64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub relay_urls: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub direct_addrs: Vec<String>,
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
    }
}
