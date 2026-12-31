//! Device-owned trust store. Public keys are exchanged by the user, outside
//! the relay. The server cannot enroll another browser by issuing a ticket.
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as B64};
use hpke::{
    Deserializable, Kem as KemTrait, OpModeR, OpModeS, Serializable, aead::AesGcm256,
    kdf::HkdfSha256, kem::DhP256HkdfSha256 as Kem, single_shot_open, single_shot_seal,
};
use std::{fs, io, io::Write, os::unix::fs::DirBuilderExt, path::PathBuf};
use uuid::Uuid;

type Public = <Kem as KemTrait>::PublicKey;
type Private = <Kem as KemTrait>::PrivateKey;
const PUBLIC_BYTES: usize = 65;

fn root(id: Uuid) -> io::Result<PathBuf> {
    Ok(crate::config::home_dir()?
        .join(".local/state/okou/agent-catalog")
        .join(id.to_string()))
}
fn identity(id: Uuid) -> io::Result<(Private, Public)> {
    let bytes = fs::read(root(id)?.join("identity"))?;
    let secret = Private::from_bytes(&bytes).map_err(|_| io::ErrorKind::InvalidData)?;
    let public = Kem::sk_to_pk(&secret);
    Ok((secret, public))
}
fn browser(id: Uuid, key: &Public) -> io::Result<PathBuf> {
    Ok(root(id)?.join(B64.encode(key.to_bytes())))
}

/// Run on the host. Only the public key is printed, never the private key.
pub fn pair_agent_browser(id: Uuid, encoded: &str, revoke: bool) -> io::Result<()> {
    let bytes = B64
        .decode(encoded)
        .map_err(|_| io::ErrorKind::InvalidInput)?;
    let peer = Public::from_bytes(&bytes).map_err(|_| io::ErrorKind::InvalidInput)?;
    let path = browser(id, &peer)?;
    if revoke {
        return fs::remove_file(path);
    }
    let dir = root(id)?;
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&dir)?;
    if !dir.join("identity").try_exists()? {
        let mut secret = tempfile::NamedTempFile::new_in(&dir)?;
        secret.write_all(&Kem::gen_keypair().0.to_bytes())?;
        secret.as_file().sync_all()?;
        secret.persist_noclobber(dir.join("identity"))?;
    }
    let (_, public) = identity(id)?;
    fs::write(path, [])?;
    println!("{}", B64.encode(public.to_bytes()));
    Ok(())
}

pub(super) struct Browser {
    pub host: Uuid,
    pub challenge: Uuid,
    pub peer: Public,
    pub permit: Uuid,
}
impl Browser {
    pub fn active(&self, host: Uuid) -> bool {
        browser(host, &self.peer).is_ok_and(|p| p.is_file())
    }
    pub fn authenticate(id: Uuid, packet: &str, now: u64) -> Option<Self> {
        let bytes = B64.decode(packet).ok()?;
        let (peer, body) = bytes.split_at_checked(PUBLIC_BYTES)?;
        let peer = Public::from_bytes(peer).ok()?;
        if !browser(id, &peer).ok()?.is_file() {
            return None;
        }
        let (enc, ct) = body.split_at_checked(PUBLIC_BYTES)?;
        let (secret, _) = identity(id).ok()?;
        let msg = single_shot_open::<AesGcm256, HkdfSha256, Kem>(
            &OpModeR::Auth(peer.clone()),
            &secret,
            &<Kem as KemTrait>::EncappedKey::from_bytes(enc).ok()?,
            format!("okou-agent-catalog/v1/{id}/subscribe").as_bytes(),
            ct,
            b"",
        )
        .ok()?;
        #[derive(serde::Deserialize)]
        struct Offer {
            challenge: Uuid,
            issued: u64,
        }
        let offer: Offer = serde_json::from_slice(&msg).ok()?;
        (offer.issued.abs_diff(now) <= 90).then(|| Self {
            host: id,
            challenge: offer.challenge,
            peer,
            permit: Uuid::new_v4(),
        })
    }
    pub fn seal(&self, id: Uuid, bytes: &[u8]) -> io::Result<String> {
        let keys = identity(id)?;
        let (enc, ct) = single_shot_seal::<AesGcm256, HkdfSha256, Kem>(
            &OpModeS::Auth(keys),
            &self.peer,
            format!("okou-agent-catalog/v1/{id}/update").as_bytes(),
            bytes,
            b"",
        )
        .map_err(|_| io::ErrorKind::InvalidData)?;
        Ok(B64.encode([&enc.to_bytes()[..], &ct].concat()))
    }
}
