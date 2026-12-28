//! One Mac capture helper survives a change of viewer. Only its pipes cross
//! this boundary. Authorization, clipboard streams and video credits never do.
use super::super::session::TunnelStream;
use super::{Duration, invalid, timeout};
use std::io;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::process::{ChildStdin, ChildStdout};
use tokio::sync::{Mutex, mpsc, oneshot};

pub(super) const HANDOFF: u8 = 0x80;
const LEGACY: u8 = 6;
const REPLACED: u8 = 7;

#[derive(Default)]
pub(crate) struct Hub(Mutex<Option<Owner>>);

struct Owner {
    device: u8,
    requests: mpsc::Sender<Request>,
}

#[derive(Debug)]
pub(super) struct Helper {
    pub input: ChildStdin,
    pub output: ChildStdout,
    pub _lifetime: oneshot::Sender<()>,
}

#[derive(Debug)]
pub(super) struct Request {
    device: u8,
    reply: oneshot::Sender<Option<Helper>>,
}

pub(super) struct Seat {
    pub requests: mpsc::Receiver<Request>,
    pub helper: Option<Helper>,
    pub replacing: bool,
}

pub(super) async fn admit(
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    hub: Option<&Hub>,
    flags: u8,
    bind_clipboard: impl FnOnce(mpsc::Sender<TunnelStream>),
) -> io::Result<(Option<Seat>, mpsc::Receiver<TunnelStream>)> {
    let seat = match hub {
        Some(hub) => Some(hub.claim(stream, flags & HANDOFF != 0).await?),
        None => None,
    };
    // Two windows can share a QUIC session. Replacing its clipboard sender
    // ends the previous screen, so never do this while a prompt is pending.
    let (sender, streams) = mpsc::channel(1);
    bind_clipboard(sender);
    Ok((seat, streams))
}

impl Hub {
    async fn claim(
        &self,
        stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
        negotiated: bool,
    ) -> io::Result<Seat> {
        let device = if negotiated {
            let kind = timeout(Duration::from_secs(10), stream.read_u8()).await??;
            if !(1..LEGACY).contains(&kind) {
                return Err(invalid());
            }
            kind
        } else {
            LEGACY
        };
        let mut slot = self.0.lock().await;
        let previous = slot.as_ref().filter(|owner| !owner.requests.is_closed());
        let replacing = previous.is_some();
        let mut helper = None;
        if let Some(owner) = previous {
            if !negotiated {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            let displayed = owner.requests.clone();
            let label = owner.device;
            drop(slot);
            stream.write_u8(label).await?;
            stream.flush().await?;
            if timeout(Duration::from_secs(60), stream.read_u8()).await?? != 1 {
                return Err(io::ErrorKind::ConnectionAborted.into());
            }
            // The dialog only authorizes replacing the viewer it named.
            slot = self.0.lock().await;
            if !slot
                .as_ref()
                .is_some_and(|owner| owner.requests.same_channel(&displayed))
            {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            if !displayed.is_closed() {
                let (reply, receive) = oneshot::channel();
                displayed
                    .try_send(Request { device, reply })
                    .map_err(|_| io::ErrorKind::BrokenPipe)?;
                helper = timeout(Duration::from_secs(10), receive)
                    .await?
                    .map_err(|_| io::ErrorKind::BrokenPipe)?;
            }
        }
        let (sender, requests) = mpsc::channel(1);
        *slot = Some(Owner {
            device,
            requests: sender,
        });
        drop(slot);
        if negotiated && !replacing {
            stream.write_u8(0).await?;
            stream.flush().await?;
        }
        Ok(Seat {
            requests,
            helper,
            replacing,
        })
    }
}

impl Request {
    pub(super) fn cancelled(&self) -> bool {
        self.reply.is_closed()
    }

    pub(super) async fn finish(
        self,
        helper: Option<Helper>,
        mut stream: impl AsyncWrite + Unpin,
        notify: bool,
    ) -> io::Result<()> {
        // Hand the helper over before waiting for a potentially slow old viewer.
        self.reply
            .send(helper)
            .map_err(|_| io::ErrorKind::BrokenPipe)?;
        if notify {
            timeout(Duration::from_secs(2), async {
                stream
                    .write_all(&[REPLACED, 0, 0, 0, 1, self.device])
                    .await?;
                stream.flush().await
            })
            .await??;
        }
        Ok(())
    }
}

/// A private barrier follows the last old frame. The helper releases held
/// input, retains its panels and renegotiates geometry and codec in place.
pub(super) async fn restart(
    input: &mut (impl AsyncWrite + Unpin),
    output: &mut (impl AsyncRead + Unpin),
    flags: u8,
) -> io::Result<(u8, [u8; 5])> {
    input.write_all(format!("H {flags}\n").as_bytes()).await?;
    loop {
        let kind = output.read_u8().await?;
        let len = output.read_u32().await?;
        if kind == REPLACED && len == 6 {
            let style = output.read_u8().await?;
            if style > 4 {
                return Err(invalid());
            }
            let mut header = [0; 5];
            output.read_exact(&mut header).await?;
            return Ok((style, header));
        }
        if !(1..=16 * 1024 * 1024).contains(&len) || kind == REPLACED {
            return Err(invalid());
        }
        let mut stale = (&mut *output).take(u64::from(len));
        tokio::io::copy(&mut stale, &mut tokio::io::sink()).await?;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::duplex;

    async fn start(hub: &Hub) -> Seat {
        let (mut client, mut host) = duplex(32);
        client.write_u8(1).await.unwrap();
        let seat = hub.claim(&mut host, true).await.unwrap();
        assert_eq!(client.read_u8().await.unwrap(), 0);
        seat
    }

    #[tokio::test]
    async fn declining_or_connecting_without_the_extension_preserves_the_owner() {
        let hub = Hub::default();
        let mut original = start(&hub).await;
        let (mut phone, mut host) = duplex(32);
        assert!(hub.claim(&mut host, false).await.is_err());
        phone.write_all(&[2, 0]).await.unwrap();
        assert!(hub.claim(&mut host, true).await.is_err());
        assert_eq!(phone.read_u8().await.unwrap(), 1);
        assert!(matches!(
            original.requests.try_recv(),
            Err(mpsc::error::TryRecvError::Empty)
        ));
        drop(original);
        let _new = start(&hub).await;
    }

    #[tokio::test]
    async fn cancelled_second_window_keeps_the_shared_session_clipboard_alive() {
        let hub = Hub::default();
        let mut active = None;
        let (mut client, mut host) = duplex(32);
        client.write_u8(4).await.unwrap();
        let (_seat, mut clipboard) = admit(&mut host, Some(&hub), HANDOFF, |sender| {
            active = Some(sender);
        })
        .await
        .unwrap();
        assert_eq!(client.read_u8().await.unwrap(), 0);
        let (mut popup, mut pending) = duplex(32);
        popup.write_u8(4).await.unwrap();
        let second = admit(&mut pending, Some(&hub), HANDOFF, |sender| {
            active = Some(sender);
        });
        let cancel = async {
            assert_eq!(popup.read_u8().await.unwrap(), 4);
            assert!(matches!(
                clipboard.try_recv(),
                Err(mpsc::error::TryRecvError::Empty)
            ));
            popup.shutdown().await.unwrap();
        };
        let (result, ()) = tokio::join!(second, cancel);
        assert!(result.is_err());
        assert!(matches!(
            clipboard.try_recv(),
            Err(mpsc::error::TryRecvError::Empty)
        ));
        assert!(!active.unwrap().is_closed());
    }

    #[tokio::test]
    async fn confirmation_is_bound_to_one_owner_and_notifies_the_retired_viewer() {
        let hub = Hub::default();
        let mut original = start(&hub).await;
        let (mut phone, mut host) = duplex(32);
        let (mut tablet, mut second) = duplex(32);
        let (mut old, retired) = duplex(32);
        let clients = async {
            phone.write_u8(2).await.unwrap();
            tablet.write_u8(3).await.unwrap();
            assert_eq!(phone.read_u8().await.unwrap(), 1);
            assert_eq!(tablet.read_u8().await.unwrap(), 1);
            phone.write_u8(1).await.unwrap();
            let request = original.requests.recv().await.unwrap();
            request.finish(None, retired, true).await.unwrap();
            let mut notice = [0; 6];
            old.read_exact(&mut notice).await.unwrap();
            assert_eq!(notice, [7, 0, 0, 0, 1, 2]);
            tablet.write_u8(1).await.unwrap();
        };
        let ((), accepted, stale) = tokio::join!(
            clients,
            hub.claim(&mut host, true),
            hub.claim(&mut second, true)
        );
        assert!(accepted.unwrap().replacing);
        assert!(matches!(stale, Err(e) if e.kind() == io::ErrorKind::AlreadyExists));
    }

    #[tokio::test]
    async fn restart_discards_old_pictures_and_transfers_exact_cover_state() {
        for style in [0, 1, 4] {
            let mut commands = Vec::new();
            let output = [
                2, 0, 0, 0, 1, 55, 6, 0, 0, 0, 2, 1, 0, 7, 0, 0, 0, 6, style, 0, 16, 0, 8, 1, 4,
            ];
            let mut pipe = output.as_slice();
            let header = restart(&mut commands, &mut pipe, 41).await.unwrap();
            assert_eq!(commands, b"H 41\n");
            assert_eq!(header, (style, [0, 16, 0, 8, 1]));
            assert_eq!(pipe, [4]);
        }
    }
}
