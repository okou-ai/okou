//! Passive Inner Voice is sampled by the main agent, never a producer of input.
//! The private socket exposes bounded, API-rendered reminders. In particular
//! the CLI and its hooks never receive the Guest API credentials.
use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

use tokio::io::AsyncWriteExt;
use tokio::net::UnixListener;
use tokio_util::task::AbortOnDropHandle;

pub(super) fn command_hook() -> serde_json::Value {
    serde_json::json!({
        "type": "command",
        "command": format!("{} inner-voice", guest_contracts::guest_binary::TOOL_EXEC_PATH),
        "timeout": 1,
    })
}

// Never truncate a reminder. If two ready hints exceed the hook budget,
// leave the second for the next natural invocation.
#[derive(Default)]
struct Pending(Mutex<VecDeque<String>>);

impl Pending {
    fn publish(&self, prompt: String) {
        self.0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push_back(prompt);
    }

    fn take(&self) -> Option<String> {
        let mut ready = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let mut prompt = ready.pop_front()?;
        while let Some(next) = ready.pop_front_if(|hint| prompt.len() + 2 + hint.len() <= 1024) {
            prompt.push_str("\n\n");
            prompt.push_str(&next);
        }
        Some(prompt)
    }
}

pub(super) struct PassiveVoice {
    socket: String,
    pending: Arc<Pending>,
    _lookups: Vec<AbortOnDropHandle<()>>,
    _server: AbortOnDropHandle<()>,
    _directory: tempfile::TempDir,
}

impl PassiveVoice {
    pub(super) fn start(
        sources: impl IntoIterator<Item = impl Future<Output = Option<String>> + Send + 'static>,
    ) -> Option<Self> {
        let mut sources = sources.into_iter().peekable();
        sources.peek()?;
        // Discovery is optional. Failure to prepare the local hook must never
        // prevent the agent from starting or turn into an active steer.
        let directory = tempfile::tempdir().ok()?;
        let socket = directory.path().join("voice").to_str()?.to_owned();
        let listener = UnixListener::bind(&socket).ok()?;
        let pending = Arc::new(Pending::default());
        let lookups = sources
            .map(|source| {
                let queue = Arc::clone(&pending);
                AbortOnDropHandle::new(tokio::spawn(async move {
                    if let Some(prompt) = source.await {
                        queue.publish(prompt);
                    }
                }))
            })
            .collect();
        let sample = Arc::clone(&pending);
        let server = tokio::spawn(async move {
            while let Ok((mut stream, _)) = listener.accept().await {
                // EOF means "nothing ready". Never wait for discovery. The
                // payload is at most 1 KiB and the connection is one way.
                let prompt = sample.take();
                if let Some(prompt) = prompt {
                    let _ = stream.write_all(prompt.as_bytes()).await;
                }
            }
        });
        Some(Self {
            socket,
            pending,
            _lookups: lookups,
            _server: AbortOnDropHandle::new(server),
            _directory: directory,
        })
    }

    #[cfg(test)]
    pub(super) async fn finish_lookup(&mut self) {
        for lookup in self._lookups.drain(..) {
            lookup.await.unwrap();
        }
    }

    pub(super) fn socket(&self) -> &str {
        &self.socket
    }

    // Codex and Grok can take a ready hint at startup. Their PostToolUse
    // hooks compete for the same slot on subsequent steps.
    pub(super) fn take(&self) -> Option<String> {
        self.pending.take()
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
        let mut voice = PassiveVoice::start([async { receive.await.ok() }]).unwrap();
        assert_eq!(poll(&voice).await, "");
        send.send("Use GitHub".into()).unwrap();
        voice.finish_lookup().await;
        let (first, second) = tokio::join!(poll(&voice), poll(&voice));
        assert_eq!(first + &second, "Use GitHub");
        assert_eq!(voice.take(), None);
        assert_eq!(poll(&voice).await, "");
    }

    #[tokio::test]
    async fn ready_suggestion_does_not_wait_for_connector_selection() {
        let (send, slow) = oneshot::channel();
        let (suggest, fast) = oneshot::channel();
        let mut voice =
            PassiveVoice::start([slow, fast].map(|rx| async { rx.await.ok() })).unwrap();
        suggest.send("Review For You".into()).unwrap();
        (&mut voice._lookups[1]).await.unwrap();
        assert_eq!(poll(&voice).await, "Review For You");
        send.send("Use GitHub".into()).unwrap();
        (&mut voice._lookups[0]).await.unwrap();
        assert_eq!(voice.take().as_deref(), Some("Use GitHub"));
        assert_eq!(poll(&voice).await, "");
    }

    #[tokio::test]
    async fn ready_hints_share_the_hook_budget_without_truncation() {
        for size in [1, 1024] {
            let mut voice = PassiveVoice::start(
                ["a".repeat(size), "b".into()].map(|hint| std::future::ready(Some(hint))),
            )
            .unwrap();
            voice.finish_lookup().await;
            let first = poll(&voice).await;
            let second = poll(&voice).await;
            assert!(first.len() <= 1024);
            assert_eq!(second.is_empty(), size == 1);
            let mut received = [first, second]
                .into_iter()
                .filter(|s| !s.is_empty())
                .flat_map(|s| s.split("\n\n").map(str::to_owned).collect::<Vec<_>>())
                .collect::<Vec<_>>();
            received.sort();
            assert_eq!(received, ["a".repeat(size), "b".into()]);
            assert_eq!(voice.take(), None);
        }
    }

    #[tokio::test]
    async fn terminal_drop_closes_discovery_and_discards_the_endpoint() {
        let (mut send, receive) = oneshot::channel();
        let voice = PassiveVoice::start([async { receive.await.ok() }]).unwrap();
        let socket = voice.socket.clone();
        drop(voice);
        send.closed().await;
        assert!(UnixStream::connect(socket).await.is_err());
    }
}
