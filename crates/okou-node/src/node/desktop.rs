//! A dedicated, single-use encrypted byte stream to the native screen helper.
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
                tokio::pin!(changed);
                changed.as_mut().enable();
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
        out.write_all(&record).await?;
        out.flush().await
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
    stream.flush().await?;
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

/// A native session never listens on a port. Authenticate before launching
/// capture and close the private stream on either transport or helper exit.
pub(super) async fn serve(
    mut stream: super::session::TunnelStream,
    secret: [u8; 32],
    opened: impl FnOnce(tokio::sync::mpsc::Sender<super::session::TunnelStream>),
) -> io::Result<()> {
    let (rx, tx) = timeout(
        Duration::from_secs(10),
        handshake(&mut stream, secret, b"okou-screen-v2"),
    )
    .await??;
    let is_v3 = matches!(&stream, super::session::TunnelStream::Iroh(_));
    let (client, host) = tokio::io::duplex(64 * 1024);
    let (sender, streams) = tokio::sync::mpsc::channel(1);
    opened(sender);
    tokio::select! {
        result = bridge(stream, rx, tx, client) => result,
        result = super::screen::serve(host, streams, secret, is_v3) => result,
    }
}

// Run at most one clipboard helper at a time. Capture termination drops this
// future, including the child and any queued stream. Each new control interval
// proves the pairing again with fresh ephemeral keys and a distinct HKDF label.
pub(super) async fn clipboard(
    mut streams: tokio::sync::mpsc::Receiver<super::session::TunnelStream>,
    secret: [u8; 32],
) {
    while let Some(stream) = streams.recv().await {
        // EOF, rejected pairing and helper exit only close this optional
        // stream. The viewer reports failure without losing desktop input.
        let _ = clipboard_link(stream, secret).await;
    }
}

async fn clipboard_link(
    mut stream: super::session::TunnelStream,
    secret: [u8; 32],
) -> io::Result<()> {
    use std::process::Stdio;
    let (rx, tx) = timeout(
        Duration::from_secs(10),
        handshake(&mut stream, secret, b"okou-clipboard-v1"),
    )
    .await??;
    // The clipboard can outlive an individual paste. Keep staging files
    // private until control ends, including on cancellation or helper failure.
    let staging = tempfile::tempdir()?;
    let mut child = super::screen::clipboard_helper()?
        .arg(staging.path())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let socket = tokio::io::join(
        child.stdout.take().ok_or(io::ErrorKind::BrokenPipe)?,
        child.stdin.take().ok_or(io::ErrorKind::BrokenPipe)?,
    );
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
            writer.flush().await?;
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

    #[tokio::test]
    async fn pairing_take_wakes_immediately_when_registered_concurrently() {
        use std::sync::Arc;
        let pairings = Arc::new(Pairings::default());
        let key_bytes = [0x42u8; 32];
        let encoded = URL_SAFE_NO_PAD.encode(key_bytes);

        for i in 0..50 {
            let id = format!("ticket-{i}");
            let p_take = pairings.clone();
            let id_take = id.clone();
            let taker = tokio::spawn(async move { p_take.take(&id_take).await });
            tokio::task::yield_now().await;
            pairings.register(Pairing {
                ticket_id: id,
                pairing_key: encoded.clone(),
            });
            let got = timeout(Duration::from_millis(500), taker)
                .await
                .expect("take must not miss notify_waiters")
                .unwrap();
            assert_eq!(got, Some(key_bytes));
        }
    }

    #[tokio::test]
    async fn handshake_and_bridge_flush_records_on_buffered_stream() {
        use tokio::io::BufStream;

        let secret = [0x11u8; 32];
        let purpose = b"okou-terminal-v1";
        let (server_io, mut client_io) = tokio::io::duplex(4096);
        let (local_server, mut local_peer) = tokio::io::duplex(4096);

        let server = tokio::spawn(async move {
            let mut buffered = BufStream::new(server_io);
            let (rx, tx) = handshake(&mut buffered, secret, purpose).await?;
            bridge(buffered, rx, tx, local_server).await
        });

        let client = tokio::spawn(async move {
            let private = EphemeralPrivateKey::generate(&ECDH_P256, &SystemRandom::new()).unwrap();
            let client_pub = private.compute_public_key().unwrap();
            client_io.write_all(client_pub.as_ref()).await.unwrap();
            let mut server_pub = [0u8; 65];
            client_io.read_exact(&mut server_pub).await.unwrap();
            let peer = UnparsedPublicKey::new(&ECDH_P256, server_pub);
            let (mut tx, mut rx) =
                agreement::agree_ephemeral(private, peer, Unspecified, |shared| {
                    let prk = hkdf::Salt::new(hkdf::HKDF_SHA256, &secret).extract(shared);
                    let mut material = [0; 64];
                    struct KeyPair;
                    impl hkdf::KeyType for KeyPair {
                        fn len(&self) -> usize {
                            64
                        }
                    }
                    prk.expand(&[purpose, client_pub.as_ref(), &server_pub], KeyPair)?
                        .fill(&mut material)?;
                    Ok((Cipher::new(&material[..32])?, Cipher::new(&material[32..])?))
                })
                .unwrap();
            // Send proof of possession, receive ready frame, then exchange payload.
            tx.send(&mut client_io, &[]).await.unwrap();
            let mut buf = [0u8; MAX_RECORD + TAG];
            assert_eq!(rx.receive(&mut client_io, &mut buf).await.unwrap(), b"");
            tx.send(&mut client_io, b"ping").await.unwrap();
            assert_eq!(rx.receive(&mut client_io, &mut buf).await.unwrap(), b"pong");
            tx.send(&mut client_io, &[]).await.unwrap();
        });

        let mut received = [0u8; 4];
        timeout(Duration::from_secs(2), local_peer.read_exact(&mut received))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(&received, b"ping");
        local_peer.write_all(b"pong").await.unwrap();
        local_peer.flush().await.unwrap();

        timeout(Duration::from_secs(2), client)
            .await
            .unwrap()
            .unwrap();
        timeout(Duration::from_secs(2), server)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
    }
}
