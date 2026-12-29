//! Ephemeral in-memory Ed25519 `iroh` identity and domain-separated signatures.

use std::fmt;
use std::fs;
use std::io;
use std::path::Path;
use std::str::FromStr;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use iroh::{EndpointId, SecretKey, Signature};
use serde::{Deserialize, Serialize};

const ENDPOINT_PROOF_DOMAIN: &str = "okou-iroh-endpoint-proof-v3";

/// Legacy plaintext key filename created by older Desktop/Standalone releases.
pub(crate) const LEGACY_IDENTITY_FILE_NAME: &str = "iroh-identity.key";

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

/// Best-effort startup cleanup for legacy plaintext `iroh-identity.key` files written by older
/// Desktop and Standalone releases. Only regular files are removed (symlinks and directories are
/// left untouched), missing files are ignored, and removal errors warn without blocking startup.
/// Surface: Desktop and Standalone host upgrade. Removable once both minimum supported versions
/// exclude key-writing releases and the upgrade window has elapsed (tracked in #60062).
pub(crate) fn remove_legacy_file(path: &Path) {
    let meta = match fs::symlink_metadata(path) {
        Ok(meta) => meta,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return,
        Err(err) => {
            tracing::warn!(
                path = %path.display(),
                error = %err,
                "Failed to inspect legacy iroh identity path"
            );
            return;
        }
    };
    if !meta.file_type().is_file() {
        return;
    }
    if let Err(err) = fs::remove_file(path)
        && err.kind() != io::ErrorKind::NotFound
    {
        tracing::warn!(
            path = %path.display(),
            error = %err,
            "Failed to remove legacy iroh identity file"
        );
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
    fn remove_legacy_file_deletes_regular_file_and_ignores_missing() {
        let dir = tempfile::tempdir().unwrap();
        let key = dir.path().join(LEGACY_IDENTITY_FILE_NAME);
        remove_legacy_file(&key);
        fs::write(&key, b"legacy-plaintext-seed").unwrap();
        assert!(key.exists());

        remove_legacy_file(&key);
        assert!(!key.exists());
    }

    #[test]
    fn remove_legacy_file_preserves_directory_and_symlink() {
        let dir = tempfile::tempdir().unwrap();
        let nested_dir = dir.path().join("dir-as-key");
        fs::create_dir(&nested_dir).unwrap();
        remove_legacy_file(&nested_dir);
        assert!(nested_dir.is_dir());

        #[cfg(unix)]
        {
            let target = dir.path().join("target.txt");
            fs::write(&target, b"keep-me").unwrap();
            let link = dir.path().join(LEGACY_IDENTITY_FILE_NAME);
            std::os::unix::fs::symlink(&target, &link).unwrap();

            remove_legacy_file(&link);
            assert!(
                fs::symlink_metadata(&link)
                    .unwrap()
                    .file_type()
                    .is_symlink()
            );
            assert_eq!(fs::read(&target).unwrap(), b"keep-me");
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
