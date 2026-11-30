// VNC authentication flow adapted from vnc-rs at
// ab684d009d767c968af2f7559576334038623124 (MIT; see ../LICENSE-vnc-rs).
// DES is supplied by RustCrypto, not the upstream custom implementation.

use std::{future::Future, sync::Arc};

use des::cipher::{Block, BlockCipherEncrypt, KeyInit};
use rustls::{ClientConfig, pki_types::ServerName};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::time::Instant;
use tokio_rustls::TlsConnector;
use zeroize::Zeroizing;

use crate::{
    Authenticated, AuthenticatedStream, AuthenticationStage, ClientCertificateAuthentication,
    ClientIdentity, Error, PlainCredentials, TrustRoots, VncPassword, X509Authentication,
    qemu_sasl,
    trust::ClientAuthSelection,
    version::{ServerVersion, exchange_version},
};

const VENCRYPT: u8 = 19;
const MAX_ERROR_BYTES: u32 = 4096;

pub(crate) fn start_handshake(deadline: Instant) -> Result<Instant, Error> {
    let deadline = deadline.min(Instant::now() + crate::MAX_HANDSHAKE_DURATION);
    // Check before polling any I/O: timeout_at may first poll a ready inner future.
    if deadline <= Instant::now() {
        return Err(Error::AuthenticationDeadlineExceeded {
            stage: AuthenticationStage::RfbVersion,
        });
    }
    Ok(deadline)
}

pub(crate) fn finish_handshake<S>(
    authenticated: Authenticated<S>,
    deadline: Instant,
    stage: AuthenticationStage,
) -> Result<Authenticated<S>, Error> {
    if deadline <= Instant::now() {
        return Err(Error::AuthenticationDeadlineExceeded { stage });
    }
    Ok(authenticated)
}

pub(crate) async fn authenticate<S>(
    stream: S,
    server_name: &str,
    authentication: X509Authentication,
    roots: TrustRoots,
    deadline: Instant,
) -> Result<Authenticated<S>, Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let config = roots.into_config()?;
    authenticate_with_config(stream, server_name, authentication, config, None, deadline).await
}

pub(crate) async fn authenticate_with_client_certificate<S>(
    stream: S,
    server_name: &str,
    authentication: ClientCertificateAuthentication,
    roots: TrustRoots,
    identity: ClientIdentity,
    deadline: Instant,
) -> Result<Authenticated<S>, Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let (config, selection) = roots.into_client_auth_config(identity)?;
    let authentication = match authentication {
        ClientCertificateAuthentication::None => X509Authentication::None,
        ClientCertificateAuthentication::VncPassword(password) => {
            X509Authentication::VncPassword(password)
        }
    };
    authenticate_with_config(
        stream,
        server_name,
        authentication,
        config,
        Some(selection),
        deadline,
    )
    .await
}

async fn authenticate_with_config<S>(
    stream: S,
    server_name: &str,
    authentication: X509Authentication,
    config: Arc<ClientConfig>,
    client_auth: Option<Arc<ClientAuthSelection>>,
    deadline: Instant,
) -> Result<Authenticated<S>, Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let mut stream = verified_tls(
        stream,
        server_name,
        authentication.subtype(),
        config,
        deadline,
    )
    .await?;
    // No password or SecurityResult may be processed for a required-client-cert
    // profile unless this *handshake* received a request and selected the key.
    if let Some(selection) = client_auth {
        selection.require_selected()?;
    }
    let stage = authentication.stage();
    phase(
        stage,
        deadline,
        authenticate_x509(&mut stream, authentication),
    )
    .await?;

    Ok(Authenticated {
        stream: AuthenticatedStream::verified_tls(stream),
    })
}

pub(crate) async fn verified_tls<S>(
    mut stream: S,
    server_name: &str,
    subtype: u32,
    config: Arc<ClientConfig>,
    deadline: Instant,
) -> Result<tokio_rustls::client::TlsStream<S>, Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let server_name = ServerName::try_from(server_name)
        .map_err(|_| Error::InvalidServerName)?
        .to_owned();
    exchange_version(&mut stream, ServerVersion::Rfb38, deadline).await?;
    phase(
        AuthenticationStage::SecurityNegotiation,
        deadline,
        negotiate_security(&mut stream, subtype),
    )
    .await?;
    phase(AuthenticationStage::TlsHandshake, deadline, async {
        TlsConnector::from(config)
            .connect(server_name, stream)
            .await
            .map_err(Error::Tls)
    })
    .await
}

pub(crate) async fn phase<T>(
    stage: AuthenticationStage,
    deadline: Instant,
    future: impl Future<Output = Result<T, Error>>,
) -> Result<T, Error> {
    let expired = || Error::AuthenticationDeadlineExceeded { stage };
    // timeout_at polls a ready future before its timer. Guard EVERY poll, not
    // just entry/result: a pending authority/IO gate can become ready at expiry
    // and otherwise send credential bytes before the final check rejects it.
    if deadline <= Instant::now() {
        return Err(expired());
    }
    let mut future = std::pin::pin!(future);
    let guarded = std::future::poll_fn(|cx| {
        if deadline <= Instant::now() {
            return std::task::Poll::Ready(Err(expired()));
        }
        future.as_mut().poll(cx)
    });
    let value = tokio::time::timeout_at(deadline, guarded)
        .await
        .map_err(|_| expired())??;
    if deadline <= Instant::now() {
        return Err(expired());
    }
    Ok(value)
}

/// The configured Apple method determines the wire code and selection timing.
pub(crate) enum AppleSecurityType {
    VncPassword,
    Dh,
    RsaSrp,
    DirectSrp,
}

impl AppleSecurityType {
    pub(crate) const fn code(&self) -> u8 {
        match self {
            Self::VncPassword => 2,
            Self::Dh => 30,
            Self::RsaSrp => 33,
            Self::DirectSrp => 36,
        }
    }

    pub(crate) async fn negotiate<S>(self, stream: &mut S, deadline: Instant) -> Result<(), Error>
    where
        S: AsyncRead + AsyncWrite + Unpin,
    {
        exchange_version(stream, ServerVersion::Apple, deadline).await?;
        let expected = self.code();
        phase(AuthenticationStage::SecurityNegotiation, deadline, async {
            match self {
                Self::VncPassword | Self::Dh => select_security_type(stream, expected).await,
                // Both SRP methods carry their selection in the first authentication message.
                Self::RsaSrp | Self::DirectSrp => require_security_type(stream, expected).await,
            }
        })
        .await
    }
}

/// Requires the exact outer type, consuming a bounded reason for an empty offer.
async fn require_security_type<S>(stream: &mut S, expected: u8) -> Result<(), Error>
where
    S: AsyncRead + Unpin,
{
    let count = stream.read_u8().await?;
    if count == 0 {
        discard_reason(stream).await?;
        return Err(Error::ServerRejected);
    }
    let mut types = [0u8; u8::MAX as usize];
    // Every possible wire count fits this buffer because the count is a u8.
    let (offered, _) = types.split_at_mut(usize::from(count));
    stream.read_exact(offered).await?;
    if !offered.contains(&expected) {
        return Err(Error::UnsupportedSecurity);
    }
    Ok(())
}

/// Selects an offered outer type with a standalone byte and flush.
async fn select_security_type<S>(stream: &mut S, expected: u8) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    require_security_type(stream, expected).await?;
    stream.write_u8(expected).await?;
    stream.flush().await?;
    Ok(())
}

async fn negotiate_security<S>(stream: &mut S, subtype: u32) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    select_security_type(stream, VENCRYPT).await?;

    let mut version = [0; 2];
    stream.read_exact(&mut version).await?;
    if version != [0, 2] {
        return Err(Error::UnsupportedSecurity);
    }
    stream.write_all(&[0, 2]).await?;
    stream.flush().await?;
    if stream.read_u8().await? != 0 {
        return Err(Error::NegotiationRejected);
    }

    let count = stream.read_u8().await?;
    let mut offered = false;
    for _ in 0..count {
        offered |= stream.read_u32().await? == subtype;
    }
    if !offered {
        return Err(Error::UnsupportedSecurity);
    }
    stream.write_u32(subtype).await?;
    stream.flush().await?;
    if stream.read_u8().await? != 1 {
        return Err(Error::NegotiationRejected);
    }
    Ok(())
}

async fn authenticate_x509<S>(
    stream: &mut tokio_rustls::client::TlsStream<S>,
    authentication: X509Authentication,
) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    match authentication {
        X509Authentication::None => read_security_result(stream).await,
        X509Authentication::VncPassword(password) => authenticate_vnc(stream, password).await,
        X509Authentication::Plain(credentials) => authenticate_plain(stream, credentials).await,
        X509Authentication::QemuScramSha256(credentials) => {
            qemu_sasl::authenticate(stream, credentials).await
        }
    }
}

pub(crate) async fn authenticate_vnc<S>(stream: &mut S, password: VncPassword) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    authenticate_vnc_with_result(stream, password, false).await
}

pub(crate) async fn authenticate_apple_vnc<S>(
    stream: &mut S,
    password: VncPassword,
) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    authenticate_vnc_with_result(stream, password, true).await
}

async fn authenticate_vnc_with_result<S>(
    stream: &mut S,
    password: VncPassword,
    apple_classic: bool,
) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let mut challenge = [0; 16];
    stream.read_exact(&mut challenge).await?;
    // Erase password and DES key before awaiting the write or SecurityResult.
    let response = challenge_response(password, challenge);
    stream.write_all(&*response).await?;
    stream.flush().await?;
    drop(response);

    read_security_result_with_apple_classic(stream, apple_classic).await
}

async fn authenticate_plain<S>(
    stream: &mut tokio_rustls::client::TlsStream<S>,
    credentials: PlainCredentials,
) -> Result<(), Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let username_length =
        u32::try_from(credentials.username.len()).map_err(|_| Error::InvalidPlainUsername)?;
    let password_length =
        u32::try_from(credentials.password.len()).map_err(|_| Error::InvalidPlainPassword)?;
    stream.write_u32(username_length).await?;
    stream.write_u32(password_length).await?;
    stream.write_all(&credentials.username).await?;
    stream.write_all(&credentials.password).await?;
    stream.flush().await?;
    // Erase both fields before waiting for a potentially silent peer result.
    drop(credentials);
    read_security_result(stream).await
}

pub(crate) async fn read_security_result<S>(stream: &mut S) -> Result<(), Error>
where
    S: AsyncRead + Unpin,
{
    read_security_result_with_apple_classic(stream, false).await
}

async fn read_security_result_with_apple_classic<S>(
    stream: &mut S,
    apple_classic: bool,
) -> Result<(), Error>
where
    S: AsyncRead + Unpin,
{
    match stream.read_u32().await? {
        0 => Ok(()),
        1 => {
            discard_reason(stream).await?;
            Err(Error::AuthenticationFailed)
        }
        // Real macOS ARD classic type 2 sends failure 01 00 00 00, followed by
        // a network-order reason length. This exception is rejection-only and
        // must not change the standard/TLS profiles or accept a nonzero result.
        0x0100_0000 if apple_classic => {
            discard_reason(stream).await?;
            Err(Error::AuthenticationFailed)
        }
        _ => Err(Error::InvalidAuthenticationResult),
    }
}

pub(crate) async fn discard_reason<S: AsyncRead + Unpin>(stream: &mut S) -> Result<(), Error> {
    let length = stream.read_u32().await?;
    if length > MAX_ERROR_BYTES {
        return Err(Error::RemoteDataTooLarge);
    }
    // The peer controls this data: do not convert it to text or attach it to errors.
    let mut bytes = Zeroizing::new(vec![0; length as usize]);
    stream.read_exact(&mut bytes).await?;
    Ok(())
}

fn challenge_response(password: VncPassword, challenge: [u8; 16]) -> Zeroizing<[u8; 16]> {
    let mut key = Zeroizing::new([0u8; 8]);
    for (target, byte) in key.iter_mut().zip(password.0.iter()) {
        *target = byte.reverse_bits();
    }
    let cipher = des::Des::new((&*key).into());
    let mut response = Zeroizing::new(challenge);
    for chunk in response.as_chunks_mut::<8>().0 {
        let mut block = Block::<des::Des>::default();
        block.copy_from_slice(chunk);
        cipher.encrypt_block(&mut block);
        chunk.copy_from_slice(&block);
    }
    response
}

#[cfg(test)]
mod tests;
