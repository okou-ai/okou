//! Passive Inner Voice is sampled by the main agent, never a producer of input.
//! The private socket exposes only one bounded, API-rendered hint. In particular
//! the CLI and its hooks never receive the Guest API credentials.
use std::sync::{Arc, Mutex};

use tokio::io::AsyncWriteExt;
use tokio::net::UnixListener;
use tokio_util::task::AbortOnDropHandle;

pub(super) struct PassiveVoice {
    socket: String,
    pending: Arc<Mutex<Option<String>>>,
    _lookup: AbortOnDropHandle<()>,
    _server: AbortOnDropHandle<()>,
    _directory: tempfile::TempDir,
}

impl PassiveVoice {
    pub(super) fn start(
        source: impl Future<Output = Option<String>> + Send + 'static,
    ) -> Option<Self> {
        // Discovery is optional. Failure to prepare the local hook must never
        // prevent the agent from starting or turn into an active steer.
        let directory = tempfile::tempdir().ok()?;
        let socket = directory.path().join("voice").to_str()?.to_owned();
        let listener = UnixListener::bind(&socket).ok()?;
        let pending = Arc::new(Mutex::new(None));
        let publish = Arc::clone(&pending);
        let lookup = tokio::spawn(async move {
            let result = source.await;
            *publish.lock().unwrap_or_else(|e| e.into_inner()) = result;
        });
        let sample = Arc::clone(&pending);
        let server = tokio::spawn(async move {
            while let Ok((mut stream, _)) = listener.accept().await {
                // EOF means "nothing ready". Never wait for discovery. The
                // payload is at most 1 KiB and the connection is one way.
                let prompt = sample.lock().unwrap_or_else(|e| e.into_inner()).take();
                if let Some(prompt) = prompt {
                    let _ = stream.write_all(prompt.as_bytes()).await;
                }
            }
        });
        Some(Self {
            socket,
            pending,
            _lookup: AbortOnDropHandle::new(lookup),
            _server: AbortOnDropHandle::new(server),
            _directory: directory,
        })
    }

    #[cfg(test)]
    pub(super) async fn finish_lookup(&mut self) {
        (&mut self._lookup).await.unwrap();
    }

    pub(super) fn socket(&self) -> &str {
        &self.socket
    }

    // Codex can take an already published hint directly at turn/start. Its
    // PostToolUse hook competes for the same slot on subsequent steps.
    pub(super) fn take(&self) -> Option<String> {
        self.pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;
    use tokio::net::UnixStream;
    use tokio::sync::oneshot;

    async fn poll(voice: &PassiveVoice) -> String {
        let mut stream = UnixStream::connect(voice.socket()).await.unwrap();
        let mut result = String::new();
        stream.read_to_string(&mut result).await.unwrap();
        result
    }

    #[tokio::test]
    async fn delayed_hint_is_available_to_only_one_parallel_tool_hook() {
        let (send, receive) = oneshot::channel();
        let mut voice = PassiveVoice::start(async { receive.await.ok() }).unwrap();
        assert_eq!(poll(&voice).await, "");
        send.send("Use GitHub".into()).unwrap();
        voice.finish_lookup().await;
        let (first, second) = tokio::join!(poll(&voice), poll(&voice));
        assert_eq!(first + &second, "Use GitHub");
        assert_eq!(voice.take(), None);
        assert_eq!(poll(&voice).await, "");
    }

    #[tokio::test]
    async fn terminal_drop_closes_discovery_and_discards_the_endpoint() {
        let (mut send, receive) = oneshot::channel();
        let voice = PassiveVoice::start(async { receive.await.ok() }).unwrap();
        let socket = voice.socket.clone();
        drop(voice);
        send.closed().await;
        assert!(UnixStream::connect(socket).await.is_err());
    }
}
