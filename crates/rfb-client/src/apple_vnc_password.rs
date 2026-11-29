//! Apple Remote Management's optional classic VNC password / RFB security
//! type 2. The password authenticates the client, not the server; neither the
//! challenge nor SecurityResult encrypts the subsequent RFB desktop stream.

use tokio::{
    io::{AsyncRead, AsyncWrite},
    time::Instant,
};

use crate::{
    Authenticated, AuthenticatedStream, AuthenticationStage, Error, VncPassword,
    authentication::{AppleSecurityType, authenticate_apple_vnc, phase},
};

pub(crate) async fn authenticate<S>(
    mut stream: S,
    password: VncPassword,
    deadline: Instant,
) -> Result<Authenticated<S>, Error>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    AppleSecurityType::VncPassword
        .negotiate(&mut stream, deadline)
        .await?;
    phase(
        AuthenticationStage::VncAuthentication,
        deadline,
        authenticate_apple_vnc(&mut stream, password),
    )
    .await?;
    Ok(Authenticated {
        stream: AuthenticatedStream::raw(stream),
    })
}
