//! A dedicated, single-use encrypted byte stream to local Screen Sharing.
//! The private wake and HTTPS response pair the two endpoints independently
//! of the Yamux carrier. Never put pairing material in the ticket or relay URL.
use aws_lc_rs::{
    aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey},
    agreement::{self, ECDH_P256, EphemeralPrivateKey, UnparsedPublicKey},
    error::Unspecified,
    hkdf,
    rand::SystemRandom,
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::Deserialize;
use std::{collections::HashMap, fmt, io, sync::Mutex, time::Duration};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    sync::Notify,
    time::{Instant, timeout},
};

#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Pairing {
    ticket_id: String,
    pairing_key: String,
}
impl fmt::Debug for Pairing {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Pairing(REDACTED)")
    }
}

#[derive(Default)]
pub(crate) struct Pairings {
    keys: Mutex<HashMap<String, (Instant, [u8; 32])>>,
    changed: Notify,
}
impl Pairings {
    pub fn clear(&self) {
        self.keys.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
    pub fn register(&self, pairing: Pairing) {
        let mut key = [0; 32];
        if URL_SAFE_NO_PAD.decode_slice(pairing.pairing_key, &mut key) != Ok(32) {
            return;
        }
        let mut keys = self.keys.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        keys.retain(|_, (expiry, _)| *expiry > now);
        if keys.len() < 64 {
            keys.insert(pairing.ticket_id, (now + Duration::from_secs(45), key));
            self.changed.notify_waiters();
        }
    }
    pub async fn take(&self, id: &str) -> Option<[u8; 32]> {
        // A local client can beat delivery of its private wake.
        timeout(Duration::from_secs(4), async {
            loop {
                let changed = self.changed.notified();
                let entry = self
                    .keys
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .remove(id);
                if let Some((expiry, key)) = entry {
                    return (expiry > Instant::now()).then_some(key);
                }
                changed.await;
            }
        })
        .await
        .ok()
        .flatten()
    }
}

const MAX_RECORD: usize = 16384;
const TAG: usize = 16;
fn invalid(_: Unspecified) -> io::Error {
    io::Error::from(io::ErrorKind::InvalidData)
}
struct Cipher {
    key: LessSafeKey,
    sequence: u64,
}
impl Cipher {
    fn new(bytes: &[u8]) -> Result<Self, Unspecified> {
        Ok(Self {
            key: LessSafeKey::new(UnboundKey::new(&AES_256_GCM, bytes)?),
            sequence: 0,
        })
    }
    fn nonce(&mut self) -> Nonce {
        let mut bytes = [0; 12];
        bytes[4..].copy_from_slice(&self.sequence.to_be_bytes());
        self.sequence += 1;
        Nonce::assume_unique_for_key(bytes)
    }
    async fn send(&mut self, out: &mut (impl AsyncWrite + Unpin), bytes: &[u8]) -> io::Result<()> {
        let mut record = Vec::with_capacity(2 + bytes.len() + TAG);
        record.extend_from_slice(&((bytes.len() + TAG) as u16).to_be_bytes());
        record.extend_from_slice(bytes);
        let nonce = self.nonce();
        let tag = self
            .key
            .seal_in_place_separate_tag(
                nonce,
                Aad::empty(),
                record.get_mut(2..).ok_or_else(|| invalid(Unspecified))?,
            )
            .map_err(invalid)?;
        record.extend_from_slice(tag.as_ref());
        out.write_all(&record).await
    }
    async fn receive<'a>(
        &mut self,
        input: &mut (impl AsyncRead + Unpin),
        buf: &'a mut [u8],
    ) -> io::Result<&'a [u8]> {
        let n = usize::from(input.read_u16().await?);
        if !(TAG..=buf.len()).contains(&n) {
            return Err(invalid(Unspecified));
        }
        let record = buf.get_mut(..n).ok_or_else(|| invalid(Unspecified))?;
        input.read_exact(record).await?;
        let nonce = self.nonce();
        Ok(self
            .key
            .open_in_place(nonce, Aad::empty(), record)
            .map_err(invalid)?)
    }
}

async fn handshake(
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    secret: [u8; 32],
    purpose: &[u8],
) -> io::Result<(Cipher, Cipher)> {
    let mut client = [0; 65];
    stream.read_exact(&mut client).await?;
    let private =
        EphemeralPrivateKey::generate(&ECDH_P256, &SystemRandom::new()).map_err(invalid)?;
    let public = private.compute_public_key().map_err(invalid)?;
    stream.write_all(public.as_ref()).await?;
    let peer = UnparsedPublicKey::new(&ECDH_P256, client);
    let (mut rx, tx) = agreement::agree_ephemeral(private, peer, Unspecified, |shared| {
        let prk = hkdf::Salt::new(hkdf::HKDF_SHA256, &secret).extract(shared);
        let mut material = [0; 64];
        struct KeyPair;
        impl hkdf::KeyType for KeyPair {
            fn len(&self) -> usize {
                64
            }
        }
        prk.expand(&[purpose, &client, public.as_ref()], KeyPair)?
            .fill(&mut material)?;
        Ok((Cipher::new(&material[..32])?, Cipher::new(&material[32..])?))
    })
    .map_err(invalid)?;
    // Require proof of possession before touching the local service.
    rx.receive(stream, &mut [0; TAG]).await?;
    Ok((rx, tx))
}

pub(super) async fn serve(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    secret: [u8; 32],
    opened: impl FnOnce(),
) -> io::Result<()> {
    let (rx, tx, socket) = timeout(Duration::from_secs(10), async {
        let (rx, tx) = handshake(&mut stream, secret, b"okou-vnc-v1").await?;
        let socket = TcpStream::connect(("127.0.0.1", 5900)).await?;
        Ok::<_, io::Error>((rx, tx, socket))
    })
    .await??;
    opened();
    bridge(stream, rx, tx, socket).await
}

pub(super) async fn terminal_link(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    secret: [u8; 32],
    socket: tokio::io::DuplexStream,
) -> io::Result<()> {
    let (rx, tx) = timeout(
        Duration::from_secs(10),
        handshake(&mut stream, secret, b"okou-terminal-v1"),
    )
    .await??;
    bridge(stream, rx, tx, socket).await
}

async fn bridge(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    mut rx: Cipher,
    mut tx: Cipher,
    socket: impl AsyncRead + AsyncWrite + Unpin,
) -> io::Result<()> {
    tx.send(&mut stream, &[]).await?;
    let (mut input, mut output) = tokio::io::split(stream);
    let (mut reader, mut writer) = tokio::io::split(socket);
    let upstream = async {
        let mut buffer = vec![0; MAX_RECORD + TAG];
        loop {
            let bytes = rx.receive(&mut input, &mut buffer).await?;
            if bytes.is_empty() {
                return Ok(());
            }
            writer.write_all(bytes).await?;
        }
    };
    let downstream = async {
        let mut buffer = vec![0; MAX_RECORD];
        loop {
            let n = reader.read(&mut buffer).await?;
            if n == 0 {
                return Ok(());
            }
            tx.send(
                &mut output,
                buffer.get(..n).ok_or_else(|| invalid(Unspecified))?,
            )
            .await?;
        }
    };
    tokio::select! { result=upstream => result, result=downstream => result }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn rejects_modified_and_replayed_records() {
        let mut sender = Cipher::new(&[1; 32]).unwrap();
        let mut receiver = Cipher::new(&[1; 32]).unwrap();
        let mut frame = Vec::new();
        sender.send(&mut frame, b"screen data").await.unwrap();
        let mut buf = [0; 128];
        assert_eq!(
            receiver
                .receive(&mut frame.as_slice(), &mut buf)
                .await
                .unwrap(),
            b"screen data"
        );
        assert!(
            receiver
                .receive(&mut frame.as_slice(), &mut buf)
                .await
                .is_err()
        );
        frame[2] ^= 1;
        let mut fresh = Cipher::new(&[1; 32]).unwrap();
        assert!(
            fresh
                .receive(&mut frame.as_slice(), &mut buf)
                .await
                .is_err()
        );
    }
}
