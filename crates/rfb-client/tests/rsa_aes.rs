//! Public RSA-AES entry/stream tests against a controlled protocol peer.
//! Independent TigerVNC evidence is a separate opt-in target.
mod common_rsa;

use aes::{Aes128, Aes256};
use crypto_bigint::BoxedUint;
use eax::{AeadInOut, Eax, KeyInit, Nonce, Tag, cipher::consts::U16};
use rand::{
    SeedableRng,
    rngs::{StdRng, SysRng},
};
use rfb_client::{
    AuthenticationStage, Error, MAX_HANDSHAKE_DURATION, RsaAesCredentials, RsaAesSecurity,
    RsaServerKeyPin, authenticate_rsa_aes,
};
use rsa::{Pkcs1v15Encrypt, RsaPrivateKey, RsaPublicKey, traits::PublicKeyParts};
use sha1::Sha1;
use sha2::{Digest, Sha256};
use std::time::Duration;
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream},
    sync::{Mutex, oneshot},
    time::Instant,
};

// The authentication engine's two-job crypto limit is process-global.
// Every matrix that reaches crypto must hold this guard through peer completion.
static CRYPTO_TEST_LOCK: Mutex<()> = Mutex::const_new(());

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error + Send + Sync>>;
fn wire(key: &RsaPublicKey) -> Vec<u8> {
    let size = key.size();
    let mut b = key.n().bit_width().to_be_bytes().to_vec();
    for x in [key.n().as_ref(), key.e()] {
        let v = x.to_be_bytes();
        b.resize(b.len() + size - v.len(), 0);
        b.extend_from_slice(&v);
    }
    b
}
fn hash(wide: bool, a: &[u8], b: &[u8]) -> Vec<u8> {
    if wide {
        let mut h = Sha256::new();
        h.update(a);
        h.update(b);
        h.finalize().to_vec()
    } else {
        let mut h = Sha1::new();
        h.update(a);
        h.update(b);
        h.finalize().to_vec()
    }
}
fn username() -> String {
    "界".repeat(85)
}
fn password() -> String {
    format!(" {} ", "p".repeat(253))
}
struct Peer {
    io: DuplexStream,
    read_key: Vec<u8>,
    write_key: Vec<u8>,
    read_count: u128,
    write_count: u128,
}
impl Peer {
    async fn send(&mut self, plain: &[u8], corrupt: bool) -> TestResult {
        let header = (plain.len() as u16).to_be_bytes();
        let mut frame = Vec::with_capacity(header.len() + plain.len() + 16);
        frame.extend_from_slice(&header);
        frame.extend_from_slice(plain);
        let (_, data) = frame.split_at_mut(header.len());
        let nonce: Nonce<U16> = self.write_count.to_le_bytes().into();
        let tag = if self.write_key.len() == 16 {
            Eax::<Aes128>::new_from_slice(&self.write_key)?.encrypt_inout_detached(
                &nonce,
                &header,
                data.into(),
            )
        } else {
            Eax::<Aes256>::new_from_slice(&self.write_key)?.encrypt_inout_detached(
                &nonce,
                &header,
                data.into(),
            )
        }?;
        let mut tag: [u8; 16] = tag.into();
        if corrupt {
            tag[0] ^= 1;
        }
        frame.extend_from_slice(&tag);
        // Deliberate fragmentation is a peer condition, not a timer/sleep.
        for chunk in frame.chunks(3) {
            self.io.write_all(chunk).await?;
        }
        self.write_count += 1;
        Ok(())
    }
    async fn recv(&mut self) -> TestResult<Vec<u8>> {
        let size = self.io.read_u16().await?;
        let header = size.to_be_bytes();
        let mut data = vec![0; usize::from(size)];
        self.io.read_exact(&mut data).await?;
        let mut tag = [0; 16];
        self.io.read_exact(&mut tag).await?;
        let tag: Tag<U16> = tag.into();
        let nonce: Nonce<U16> = self.read_count.to_le_bytes().into();
        if self.read_key.len() == 16 {
            Eax::<Aes128>::new_from_slice(&self.read_key)?.decrypt_inout_detached(
                &nonce,
                &header,
                data.as_mut_slice().into(),
                &tag,
            )
        } else {
            Eax::<Aes256>::new_from_slice(&self.read_key)?.decrypt_inout_detached(
                &nonce,
                &header,
                data.as_mut_slice().into(),
                &tag,
            )
        }?;
        self.read_count += 1;
        Ok(data)
    }
    async fn closed(&mut self) -> TestResult<bool> {
        Ok(self.io.read(&mut [0]).await? == 0)
    }
}
#[derive(Clone, Copy, Debug)]
enum Fault {
    None,
    Proof,
    Mac,
    Subtype,
    AlternateSubtype,
    CiphertextLength,
    RandomLength,
    Extra,
    Password,
    PostAuthMac,
    PostAuthTruncated,
    PostAuthUnreadDrop,
    Deadline(DeadlinePoint),
}

#[derive(Clone, Copy, Debug)]
enum DeadlinePoint {
    Proof,
    SecurityResult,
}

const SMALL_RECORDS: usize = 128;
const SMALL_PAYLOAD: usize = 1024;

async fn peer(
    io: DuplexStream,
    private: RsaPrivateKey,
    mode: RsaAesSecurity,
    user: bool,
    fault: Fault,
) -> TestResult<bool> {
    peer_with_deadline_gate(io, private, mode, user, fault, None).await
}

async fn peer_with_deadline_gate(
    mut io: DuplexStream,
    private: RsaPrivateKey,
    mode: RsaAesSecurity,
    user: bool,
    fault: Fault,
    gate: Option<oneshot::Sender<(Peer, Vec<u8>)>>,
) -> TestResult<bool> {
    let raw = wire(&private.to_public_key());
    let wide = matches!(mode, RsaAesSecurity::Ra2_256 | RsaAesSecurity::Ra2ne256);
    let full = matches!(mode, RsaAesSecurity::Ra2 | RsaAesSecurity::Ra2_256);
    io.write_all(b"RFB 003.008\n").await?;
    let mut banner = [0; 12];
    io.read_exact(&mut banner).await?;
    assert_eq!(&banner, b"RFB 003.008\n");
    io.write_all(&[2, mode as u8, 1]).await?;
    assert_eq!(io.read_u8().await?, mode as u8);
    io.write_all(&raw).await?;
    let bits = io.read_u32().await?;
    assert_eq!(bits, 2048);
    let mut pubwire = bits.to_be_bytes().to_vec();
    let mut parts = vec![0; 512];
    io.read_exact(&mut parts).await?;
    pubwire.extend_from_slice(&parts);
    let (n, e) = parts
        .split_at_checked(256)
        .ok_or("fixed client components missing")?;
    let pubkey = RsaPublicKey::new(
        BoxedUint::from_be_slice(n, 2048)?,
        BoxedUint::from_be_slice(e, 2048)?,
    )?;
    assert_eq!(io.read_u16().await?, 256);
    let mut ciphertext = vec![0; 256];
    io.read_exact(&mut ciphertext).await?;
    let client_random = private.decrypt(Pkcs1v15Encrypt, &ciphertext)?;
    let amount = if wide { 32 } else { 16 };
    assert_eq!(client_random.len(), amount);
    let random = vec![
        0x65;
        if matches!(fault, Fault::RandomLength) {
            amount + 1
        } else {
            amount
        }
    ];
    let encrypted = pubkey.encrypt(
        &mut StdRng::try_from_rng(&mut SysRng)?,
        Pkcs1v15Encrypt,
        &random,
    )?;
    if matches!(fault, Fault::CiphertextLength) {
        io.write_u16(255).await?;
        return Ok(io.read(&mut [0]).await? == 0);
    }
    io.write_u16(256).await?;
    io.write_all(&encrypted).await?;
    if matches!(fault, Fault::RandomLength) {
        return Ok(io.read(&mut [0]).await? == 0);
    }
    let mut read_key = hash(wide, &random, &client_random);
    read_key.truncate(amount);
    let mut write_key = hash(wide, &client_random, &random);
    write_key.truncate(amount);
    let mut p = Peer {
        io,
        read_key,
        write_key,
        read_count: 0,
        write_count: 0,
    };
    assert_eq!(p.recv().await?, hash(wide, &pubwire, &raw));
    let mut proof = hash(wide, &raw, &pubwire);
    if matches!(fault, Fault::Proof) {
        *proof.first_mut().ok_or("nonempty hash required")? ^= 1;
    }
    // Proof and subtype share a record: record != RFB message.
    proof.push(if matches!(fault, Fault::Subtype) {
        3
    } else if matches!(fault, Fault::AlternateSubtype) {
        if user { 2 } else { 1 }
    } else if user {
        1
    } else {
        2
    });
    if matches!(fault, Fault::Extra) {
        proof.push(9);
    }
    if matches!(fault, Fault::Deadline(DeadlinePoint::Proof)) {
        gate.ok_or("missing proof observer")?
            .send((p, proof))
            .map_err(|_| "proof observer dropped")?;
        return Ok(true);
    }
    p.send(&proof, matches!(fault, Fault::Mac)).await?;
    if matches!(
        fault,
        Fault::Proof | Fault::Mac | Fault::Subtype | Fault::AlternateSubtype
    ) {
        return p.closed().await;
    }
    let creds = p.recv().await?;
    let name = if user { username() } else { String::new() };
    let secret = password();
    let mut expected = vec![name.len() as u8];
    expected.extend_from_slice(name.as_bytes());
    expected.push(secret.len() as u8);
    expected.extend_from_slice(secret.as_bytes());
    assert_eq!(creds, expected);
    if matches!(fault, Fault::Extra) {
        return p.closed().await;
    }
    if matches!(fault, Fault::Deadline(DeadlinePoint::SecurityResult)) {
        gate.ok_or("missing SecurityResult observer")?
            .send((p, Vec::new()))
            .map_err(|_| "SecurityResult observer dropped")?;
        return Ok(true);
    }
    let result = if matches!(fault, Fault::Password) {
        vec![0, 0, 0, 1, 0, 0, 0, 0]
    } else {
        vec![0, 0, 0, 0]
    };
    if full {
        p.send(&result, false).await?;
    } else {
        p.io.write_all(&result).await?;
    }
    if matches!(fault, Fault::Password) {
        return p.closed().await;
    }
    if full {
        assert_eq!(p.recv().await?, b"hello");
        if matches!(
            fault,
            Fault::PostAuthMac | Fault::PostAuthTruncated | Fault::PostAuthUnreadDrop
        ) {
            p.send(&vec![0x5a; usize::from(u16::MAX)], false).await?;
            for index in 0..SMALL_RECORDS {
                p.send(&[], false).await?;
                p.send(&vec![index as u8; SMALL_PAYLOAD], false).await?;
            }
            if matches!(fault, Fault::PostAuthMac) {
                p.send(b"late secret", true).await?;
                return p.closed().await;
            }
            if matches!(fault, Fault::PostAuthTruncated) {
                // A complete length followed by an incomplete ciphertext/tag.
                p.io.write_all(&[0, 6, 0x11, 0x22]).await?;
                return Ok(true);
            }
            p.send(b"unread authenticated plaintext", false).await?;
            return p.closed().await;
        }
        p.send(b"reply", false).await?;
    } else {
        let mut b = [0; 5];
        p.io.read_exact(&mut b).await?;
        assert_eq!(&b, b"hello");
        p.io.write_all(b"reply").await?;
    }
    Ok(true)
}
fn credential(user: bool) -> Result<RsaAesCredentials, Error> {
    if user {
        RsaAesCredentials::username_password(username(), password())
    } else {
        RsaAesCredentials::password(password())
    }
}

async fn assert_selected_transport(
    private: RsaPrivateKey,
    pin: RsaServerKeyPin,
    mode: RsaAesSecurity,
    user: bool,
) -> TestResult {
    let (client, server) = tokio::io::duplex(512);
    let exchange = async move {
        let mut authenticated = authenticate_rsa_aes(
            client,
            mode,
            credential(user)?,
            pin,
            Instant::now() + Duration::from_secs(30),
        )
        .await?
        .into_stream();
        authenticated.write_all(b"hello").await?;
        authenticated.flush().await?;
        let mut reply = [0; 5];
        authenticated.read_exact(&mut reply).await?;
        Ok::<_, Error>(reply)
    };
    let (reply, server_finished) =
        tokio::join!(exchange, peer(server, private, mode, user, Fault::None));
    assert_eq!(reply?, *b"reply", "{mode:?}, username={user}");
    assert!(server_finished?, "{mode:?}, username={user}");
    Ok(())
}

#[tokio::test]
async fn all_four_exact_modes_and_both_credential_subtypes_keep_the_selected_post_auth_transport()
-> TestResult {
    let _crypto_guard = CRYPTO_TEST_LOCK.lock().await;
    let private = common_rsa::server_key()?;
    let pin = RsaServerKeyPin::new(Sha256::digest(wire(&private.to_public_key())).into());
    for mode in [
        RsaAesSecurity::Ra2,
        RsaAesSecurity::Ra2_256,
        RsaAesSecurity::Ra2ne,
        RsaAesSecurity::Ra2ne256,
    ] {
        // Both exchanges own separate streams and fit the two-job crypto limit.
        let (password, username_password) = tokio::join!(
            assert_selected_transport(private.clone(), pin, mode, false),
            assert_selected_transport(private.clone(), pin, mode, true),
        );
        password?;
        username_password?;
    }
    Ok(())
}

async fn assert_authenticated_records(
    private: RsaPrivateKey,
    pin: RsaServerKeyPin,
    mode: RsaAesSecurity,
    fault: Fault,
) -> TestResult {
    let (client, server) = tokio::io::duplex(512);
    let exchange = async move {
        let mut authenticated = authenticate_rsa_aes(
            client,
            mode,
            credential(false)?,
            pin,
            Instant::now() + Duration::from_secs(30),
        )
        .await?
        .into_stream();
        authenticated.write_all(b"hello").await?;
        authenticated.flush().await?;

        // Caller reads split both large and small records at unrelated boundaries.
        let mut expected = vec![0x5a; usize::from(u16::MAX)];
        for index in 0..SMALL_RECORDS {
            expected.extend(std::iter::repeat_n(index as u8, SMALL_PAYLOAD));
        }
        let mut got = vec![0; expected.len()];
        for chunk in got.chunks_mut(257) {
            authenticated.read_exact(chunk).await?;
        }
        assert_eq!(got, expected, "{mode:?}/{fault:?}");

        if matches!(fault, Fault::PostAuthUnreadDrop) {
            let mut first = [0];
            authenticated.read_exact(&mut first).await?;
            assert_eq!(first, [b'u']);
        } else {
            let mut out = [0xa5; 6];
            let expected_kind = if matches!(fault, Fault::PostAuthMac) {
                std::io::ErrorKind::InvalidData
            } else {
                std::io::ErrorKind::UnexpectedEof
            };
            assert_eq!(
                authenticated
                    .read_exact(&mut out)
                    .await
                    .map_err(|error| error.kind()),
                Err(expected_kind)
            );
            assert_eq!(out, [0xa5; 6]);
            assert_eq!(
                authenticated
                    .read_exact(&mut out)
                    .await
                    .map_err(|error| error.kind()),
                Err(std::io::ErrorKind::InvalidData)
            );
            assert_eq!(out, [0xa5; 6]);
            assert_eq!(
                authenticated
                    .write_all(b"new")
                    .await
                    .map_err(|error| error.kind()),
                Err(std::io::ErrorKind::InvalidData)
            );
        }
        drop(authenticated);
        Ok::<_, Error>(())
    };
    let (client_finished, server_finished) =
        tokio::join!(exchange, peer(server, private, mode, false, fault));
    client_finished?;
    assert!(server_finished?, "{mode:?}/{fault:?}: peer must complete");
    Ok(())
}

#[tokio::test]
async fn large_then_small_authenticated_records_preserve_plaintext_and_late_failure_cleanup()
-> TestResult {
    let _crypto_guard = CRYPTO_TEST_LOCK.lock().await;
    let private = common_rsa::server_key()?;
    let pin = RsaServerKeyPin::new(Sha256::digest(wire(&private.to_public_key())).into());
    for fault in [
        Fault::PostAuthMac,
        Fault::PostAuthTruncated,
        Fault::PostAuthUnreadDrop,
    ] {
        // The two modes use independent streams within the crypto job limit.
        tokio::try_join!(
            assert_authenticated_records(private.clone(), pin, RsaAesSecurity::Ra2, fault),
            assert_authenticated_records(private.clone(), pin, RsaAesSecurity::Ra2_256, fault),
        )?;
    }
    Ok(())
}

async fn assert_rejected_exchange(
    private: RsaPrivateKey,
    pin: RsaServerKeyPin,
    (mode, user, fault): (RsaAesSecurity, bool, Fault),
) -> TestResult {
    let (client, server) = tokio::io::duplex(512);
    let exchange = async move {
        let result = authenticate_rsa_aes(
            client,
            mode,
            credential(user)?,
            pin,
            Instant::now() + Duration::from_secs(30),
        )
        .await;
        let rejected = match fault {
            Fault::Subtype | Fault::AlternateSubtype => {
                matches!(result, Err(Error::InvalidRsaAesCredential))
            }
            Fault::Mac => matches!(result, Err(Error::Io(_))),
            Fault::Password => matches!(result, Err(Error::AuthenticationFailed)),
            Fault::Proof | Fault::CiphertextLength | Fault::RandomLength | Fault::Extra => {
                matches!(result, Err(Error::InvalidRsaAesExchange))
            }
            Fault::None
            | Fault::PostAuthMac
            | Fault::PostAuthTruncated
            | Fault::PostAuthUnreadDrop
            | Fault::Deadline(_) => false,
        };
        assert!(
            rejected,
            "expected exact rejection for {mode:?}/{user}/{fault:?}"
        );
        Ok::<_, Error>(())
    };
    let (client_finished, server_finished) =
        tokio::join!(exchange, peer(server, private, mode, user, fault));
    client_finished?;
    assert!(
        server_finished?,
        "{mode:?}/{user}/{fault:?}: peer must complete"
    );
    Ok(())
}

#[tokio::test]
async fn wrong_proof_mac_subtype_raw_transition_and_security_result_never_return_a_session()
-> TestResult {
    let _crypto_guard = CRYPTO_TEST_LOCK.lock().await;
    let private = common_rsa::server_key()?;
    let pin = RsaServerKeyPin::new(Sha256::digest(wire(&private.to_public_key())).into());
    for [first, second] in [
        [
            (RsaAesSecurity::Ra2ne, false, Fault::Proof),
            (RsaAesSecurity::Ra2ne, false, Fault::Mac),
        ],
        [
            (RsaAesSecurity::Ra2ne, false, Fault::Subtype),
            (RsaAesSecurity::Ra2ne, false, Fault::AlternateSubtype),
        ],
        [
            (RsaAesSecurity::Ra2ne, false, Fault::CiphertextLength),
            (RsaAesSecurity::Ra2ne, false, Fault::RandomLength),
        ],
        [
            (RsaAesSecurity::Ra2ne, false, Fault::Extra),
            (RsaAesSecurity::Ra2ne, false, Fault::Password),
        ],
        [
            (RsaAesSecurity::Ra2_256, false, Fault::AlternateSubtype),
            (RsaAesSecurity::Ra2_256, true, Fault::AlternateSubtype),
        ],
    ] {
        tokio::try_join!(
            assert_rejected_exchange(private.clone(), pin, first),
            assert_rejected_exchange(private.clone(), pin, second),
        )?;
    }
    Ok(())
}
async fn prefix<S: AsyncRead + AsyncWrite + Unpin>(io: &mut S, offered: u8) -> TestResult {
    io.write_all(b"RFB 003.008\n").await?;
    let mut b = [0; 12];
    io.read_exact(&mut b).await?;
    io.write_all(&[1, offered]).await?;
    Ok(())
}
#[tokio::test]
async fn missing_exact_offer_and_wrong_pin_close_without_client_key_or_credentials() -> TestResult {
    let raw = wire(&common_rsa::server_key()?.to_public_key());
    for wrong_pin in [false, true] {
        let (a, mut b) = tokio::io::duplex(2048);
        let raw = raw.clone();
        let server = tokio::spawn(async move {
            prefix(&mut b, if wrong_pin { 5 } else { 129 }).await?;
            if wrong_pin {
                assert_eq!(b.read_u8().await?, 5);
                b.write_all(&raw).await?;
            }
            assert_eq!(b.read(&mut [0]).await?, 0);
            Ok::<_, Box<dyn std::error::Error + Send + Sync>>(())
        });
        assert!(matches!(
            authenticate_rsa_aes(
                a,
                RsaAesSecurity::Ra2,
                credential(false)?,
                RsaServerKeyPin::new([0; 32]),
                Instant::now() + Duration::from_secs(30)
            )
            .await,
            Err(Error::RsaServerKeyMismatch | Error::UnsupportedSecurity)
        ));
        server.await??;
    }
    Ok(())
}
#[tokio::test]
async fn peer_key_size_is_rejected_before_body_or_crypto_and_deadlines_drop_the_stream()
-> TestResult {
    for bits in [0u32, 1024, 2049, 8192, u32::MAX] {
        let (a, mut b) = tokio::io::duplex(64);
        let server = tokio::spawn(async move {
            prefix(&mut b, 5).await?;
            assert_eq!(b.read_u8().await?, 5);
            b.write_u32(bits).await?;
            assert_eq!(b.read(&mut [0]).await?, 0);
            Ok::<_, Box<dyn std::error::Error + Send + Sync>>(())
        });
        assert!(matches!(
            authenticate_rsa_aes(
                a,
                RsaAesSecurity::Ra2,
                credential(false)?,
                RsaServerKeyPin::new([0; 32]),
                Instant::now() + Duration::from_secs(30)
            )
            .await,
            Err(Error::InvalidRsaAesExchange)
        ));
        server.await??;
    }
    let (a, mut b) = tokio::io::duplex(64);
    assert!(matches!(
        authenticate_rsa_aes(
            a,
            RsaAesSecurity::Ra2,
            credential(false)?,
            RsaServerKeyPin::new([0; 32]),
            Instant::now()
        )
        .await,
        Err(Error::AuthenticationDeadlineExceeded {
            stage: AuthenticationStage::RfbVersion
        })
    ));
    assert_eq!(b.read(&mut [0]).await?, 0);
    Ok(())
}

#[tokio::test(start_paused = true)]
async fn early_deadlines_report_the_active_stage_and_close_without_credentials() -> TestResult {
    for mode in [
        RsaAesSecurity::Ra2,
        RsaAesSecurity::Ra2ne,
        RsaAesSecurity::Ra2_256,
        RsaAesSecurity::Ra2ne256,
    ] {
        for stage in [
            AuthenticationStage::RfbVersion,
            AuthenticationStage::SecurityNegotiation,
            AuthenticationStage::RsaAesAuthentication,
        ] {
            for budget in [Duration::from_secs(2), Duration::from_secs(60)] {
                let (client, mut server) = tokio::io::duplex(64);
                let mut authentication = Box::pin(authenticate_rsa_aes(
                    client,
                    mode,
                    credential(false)?,
                    RsaServerKeyPin::new([0; 32]),
                    Instant::now() + budget,
                ));
                let mut transcript = Vec::new();
                tokio::select! {
                    biased;
                    result = &mut authentication => {
                        panic!("authentication ended before the {stage:?} gate: {}", result.is_ok());
                    }
                    ready = async {
                        if stage != AuthenticationStage::RfbVersion {
                            server.write_all(b"RFB 003.008\n").await?;
                            let mut banner = [0; 12];
                            server.read_exact(&mut banner).await?;
                            assert_eq!(&banner, b"RFB 003.008\n");
                            transcript.extend_from_slice(&banner);
                        }
                        if stage == AuthenticationStage::RsaAesAuthentication {
                            server.write_all(&[1, mode as u8]).await?;
                            assert_eq!(server.read_u8().await?, mode as u8);
                            transcript.push(mode as u8);
                        }
                        Ok::<_, Box<dyn std::error::Error + Send + Sync>>(())
                    } => ready?,
                }
                let bounded = budget.min(MAX_HANDSHAKE_DURATION);
                tokio::time::advance(bounded - Duration::from_millis(1)).await;
                tokio::select! {
                    biased;
                    result = &mut authentication => {
                        panic!("authentication ended before its deadline: {}", result.is_ok());
                    }
                    _ = std::future::ready(()) => {}
                }
                tokio::time::advance(Duration::from_millis(1)).await;
                assert!(matches!(
                    authentication.await,
                    Err(Error::AuthenticationDeadlineExceeded { stage: actual }) if actual == stage
                ));
                let mut trailing = Vec::new();
                server.read_to_end(&mut trailing).await?;
                assert!(
                    trailing.is_empty(),
                    "unexpected output after {transcript:?}"
                );
            }
        }
    }
    Ok(())
}

#[derive(Clone, Copy, Debug)]
enum DeadlineCase {
    Proof,
    ReadyProof,
    CredentialWrite,
    SecurityResult,
    ReadySecurityResult,
}

async fn assert_exchange_deadlines(
    private: &RsaPrivateKey,
    pin: RsaServerKeyPin,
    modes: &[(RsaAesSecurity, &[DeadlineCase])],
) -> TestResult {
    for &(mode, cases) in modes {
        for &case in cases {
            let (client, server) = tokio::io::duplex(64);
            let end = Instant::now() + Duration::from_secs(30);
            let mut authentication = Box::pin(authenticate_rsa_aes(
                client,
                mode,
                credential(false)?,
                pin,
                end,
            ));
            let point = match case {
                DeadlineCase::Proof | DeadlineCase::ReadyProof | DeadlineCase::CredentialWrite => {
                    DeadlinePoint::Proof
                }
                DeadlineCase::SecurityResult | DeadlineCase::ReadySecurityResult => {
                    DeadlinePoint::SecurityResult
                }
            };
            let (entered, ready) = oneshot::channel();
            let server = tokio::spawn(peer_with_deadline_gate(
                server,
                private.clone(),
                mode,
                false,
                Fault::Deadline(point),
                Some(entered),
            ));
            let (mut peer, proof) = tokio::select! {
                result = &mut authentication => {
                    return Err(std::io::Error::other(format!(
                        "authentication ended before {mode:?}/{case:?}: {}",
                        result.is_ok(),
                    )).into());
                }
                ready = ready => ready?,
            };
            assert!(server.await??);
            if matches!(
                case,
                DeadlineCase::ReadyProof | DeadlineCase::CredentialWrite
            ) {
                peer.send(&proof, false).await?;
            }
            if matches!(case, DeadlineCase::CredentialWrite) {
                let length = tokio::select! {
                    result = &mut authentication => {
                        return Err(std::io::Error::other(format!(
                            "authentication ended before the blocked credential write: {}",
                            result.is_ok(),
                        )).into());
                    }
                    length = peer.io.read_u16() => length?,
                };
                assert_eq!(usize::from(length), password().len() + 2);
            }
            if matches!(case, DeadlineCase::ReadySecurityResult) {
                if matches!(mode, RsaAesSecurity::Ra2 | RsaAesSecurity::Ra2_256) {
                    peer.send(&[0; 4], false).await?;
                } else {
                    peer.io.write_u32(0).await?;
                }
            }
            // Crypto and protocol setup use real time. Keep the public future
            // unpolled while both the IO gate and its absolute deadline become ready.
            tokio::time::pause();
            tokio::time::advance(end.saturating_duration_since(Instant::now())).await;
            assert!(Instant::now() >= end);
            let expired_at = Instant::now();
            let result = authentication.await;
            assert_eq!(
                Instant::now(),
                expired_at,
                "expired authentication must not wait beyond its deadline"
            );
            tokio::time::resume();
            assert!(matches!(
                result,
                Err(Error::AuthenticationDeadlineExceeded {
                    stage: AuthenticationStage::RsaAesAuthentication
                })
            ));
            let mut trailing = Vec::new();
            peer.io.read_to_end(&mut trailing).await?;
            if matches!(case, DeadlineCase::CredentialWrite) {
                // The bounded duplex buffer contains only a partial credential
                // record; expiry must not finish it when the peer drains it.
                assert!(!trailing.is_empty());
                assert!(trailing.len() < password().len() + 2 + 16);
            } else {
                assert!(
                    trailing.is_empty(),
                    "unexpected output for {mode:?}/{case:?}"
                );
            }
        }
    }
    Ok(())
}

#[tokio::test]
async fn exchange_deadlines_reject_stalled_or_ready_io_and_close_the_stream() -> TestResult {
    let _crypto_guard = CRYPTO_TEST_LOCK.lock().await;
    let private = common_rsa::server_key()?;
    let pin = RsaServerKeyPin::new(Sha256::digest(wire(&private.to_public_key())).into());
    // Proof and credential IO share one deadline path. SecurityResult needs
    // both encrypted and raw carriers, representing both record key widths.
    const PROOF_CASES: &[(RsaAesSecurity, &[DeadlineCase])] = &[(
        RsaAesSecurity::Ra2,
        &[
            DeadlineCase::Proof,
            DeadlineCase::ReadyProof,
            DeadlineCase::CredentialWrite,
        ],
    )];
    const RESULT_CASES: &[DeadlineCase] = &[
        DeadlineCase::SecurityResult,
        DeadlineCase::ReadySecurityResult,
    ];
    const SECURITY_RESULT_MODES: &[(RsaAesSecurity, &[DeadlineCase])] = &[
        (RsaAesSecurity::Ra2, RESULT_CASES),
        (RsaAesSecurity::Ra2ne256, RESULT_CASES),
    ];

    // Each group owns its clock and finishes one exchange at a time.
    let spawn_checks = |private, modes| {
        tokio::task::spawn_blocking(move || {
            tokio::runtime::Builder::new_current_thread()
                .enable_time()
                .build()?
                .block_on(assert_exchange_deadlines(&private, pin, modes))
        })
    };
    // Keep the crypto guard until both runtimes have shut down, even on failure.
    let (proof, result) = tokio::join!(
        spawn_checks(private.clone(), PROOF_CASES),
        spawn_checks(private, SECURITY_RESULT_MODES),
    );
    proof??;
    result?
}

#[tokio::test]
async fn pinned_but_invalid_rsa_modulus_or_exponent_close_before_client_exchange() -> TestResult {
    let raw = wire(&common_rsa::server_key()?.to_public_key());
    let mut missing_top_bit = raw.clone();
    *missing_top_bit.get_mut(4).ok_or("modulus required")? &= 0x7f;
    let mut even_modulus = raw.clone();
    *even_modulus.get_mut(259).ok_or("modulus required")? &= 0xfe;
    let mut wrong_exponent = raw.clone();
    wrong_exponent
        .get_mut(260..)
        .ok_or("exponent required")?
        .fill(0);
    *wrong_exponent.last_mut().ok_or("exponent required")? = 3;
    for raw in [missing_top_bit, even_modulus, wrong_exponent] {
        // A matching independently supplied pin does not waive RSA parameter policy.
        let pin = RsaServerKeyPin::new(Sha256::digest(&raw).into());
        let (a, mut b) = tokio::io::duplex(2048);
        let server = tokio::spawn(async move {
            prefix(&mut b, 5).await?;
            assert_eq!(b.read_u8().await?, 5);
            b.write_all(&raw).await?;
            assert_eq!(b.read(&mut [0]).await?, 0);
            Ok::<_, Box<dyn std::error::Error + Send + Sync>>(())
        });
        assert!(matches!(
            authenticate_rsa_aes(
                a,
                RsaAesSecurity::Ra2,
                credential(false)?,
                pin,
                Instant::now() + Duration::from_secs(30)
            )
            .await,
            Err(Error::InvalidRsaAesExchange)
        ));
        server.await??;
    }
    Ok(())
}

#[tokio::test]
async fn cancelling_pending_key_negotiation_drops_the_owned_stream() -> TestResult {
    let (a, mut b) = tokio::io::duplex(64);
    let (entered, ready) = tokio::sync::oneshot::channel();
    let server = tokio::spawn(async move {
        prefix(&mut b, 5).await?;
        assert_eq!(b.read_u8().await?, 5);
        entered.send(()).map_err(|_| "cancel observer missing")?;
        assert_eq!(b.read(&mut [0]).await?, 0);
        Ok::<_, Box<dyn std::error::Error + Send + Sync>>(())
    });
    let mut waiting = Box::pin(authenticate_rsa_aes(
        a,
        RsaAesSecurity::Ra2,
        credential(false)?,
        RsaServerKeyPin::new([0; 32]),
        Instant::now() + Duration::from_secs(30),
    ));
    tokio::select! {result=&mut waiting=>panic!("unexpected completion {}",result.is_ok()),done=ready=>done?};
    drop(waiting);
    server.await??;
    Ok(())
}
#[test]
fn credentials_preserve_utf8_spaces_exact_255_byte_limits_and_redacted_debug() -> TestResult {
    let value = RsaAesCredentials::username_password(username(), password())?;
    assert_eq!(format!("{value:?}"), "RsaAesCredentials([REDACTED])");
    for value in [String::new(), "x".repeat(256), "bad\0secret".into()] {
        assert!(RsaAesCredentials::password(value).is_err());
    }
    assert!(RsaAesCredentials::username_password("界".repeat(86), "ok".into()).is_err());
    Ok(())
}
