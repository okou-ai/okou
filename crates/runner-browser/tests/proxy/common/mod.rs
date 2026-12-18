pub mod provider;

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use base64::{Engine, engine::general_purpose::STANDARD};
use futures_util::{SinkExt, StreamExt};
use runner_browser::{
    AllowAllPolicy, BrowserPolicy, ProxyConfig, ProxyExitReason, ProxyLimits, ProxyStartupError,
    UpstreamConnector, UpstreamIo, WindowProxy,
};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream};
use tokio_tungstenite::tungstenite::{Message, protocol::Role};
use tokio_tungstenite::{WebSocketStream, client_async};
use tokio_util::sync::CancellationToken;

use self::provider::Provider;

pub const RUNTIME_ID: &str = "abcdefghijklmnopabcdefghijklmnop";
pub const DEADLINE: Duration = Duration::from_secs(3);
pub fn upgrade_key() -> String {
    STANDARD.encode(b"the sample nonce")
}

pub fn upgrade_header() -> String {
    let key = upgrade_key();
    format!(
        "GET /devtools/browser HTTP/1.1\r\nHost: test\r\nConnection: keep-alive, Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n\r\n"
    )
}

pub async fn within<T>(future: impl Future<Output = T>) -> T {
    tokio::time::timeout(DEADLINE, future)
        .await
        .expect("fixture deadline exceeded")
}

pub struct Connector(Mutex<Option<DuplexStream>>);

#[async_trait]
impl UpstreamConnector for Connector {
    async fn connect(
        &self,
        cdp_url: &str,
        cancel: CancellationToken,
    ) -> Result<WebSocketStream<Box<dyn UpstreamIo>>, ProxyStartupError> {
        assert_eq!(cdp_url, "opaque provider connection");
        assert!(!cancel.is_cancelled());
        let io = self
            .0
            .lock()
            .unwrap()
            .take()
            .expect("one upstream connection per window");
        Ok(WebSocketStream::from_raw_socket(
            Box::new(io) as Box<dyn UpstreamIo>,
            Role::Client,
            None,
        )
        .await)
    }
}

pub struct Harness {
    pub proxy: WindowProxy,
    pub provider: Provider,
}

impl Harness {
    pub fn provider() -> (Provider, Connector) {
        let (local, upstream) = tokio::io::duplex(64 * 1024);
        (
            Provider::spawn(upstream),
            Connector(Mutex::new(Some(local))),
        )
    }

    pub async fn recover(provider: Provider) -> Self {
        Self::recover_with(provider, |_| {}).await
    }

    pub async fn recover_with(
        provider: Provider,
        edit: impl FnOnce(&mut provider::Browser),
    ) -> Self {
        let mut previous = provider.join().await;
        edit(&mut previous);
        let (local, upstream) = tokio::io::duplex(64 * 1024);
        let provider = Provider::resume(upstream, previous);
        let connector = Connector(Mutex::new(Some(local)));
        let proxy = Self::start(
            &connector,
            Arc::new(AllowAllPolicy),
            ProxyLimits::default(),
            CancellationToken::new(),
        )
        .await
        .unwrap();
        Self { proxy, provider }
    }

    pub async fn start(
        connector: &Connector,
        policy: Arc<dyn BrowserPolicy>,
        limits: ProxyLimits,
        owner: CancellationToken,
    ) -> Result<WindowProxy, ProxyStartupError> {
        within(WindowProxy::start(
            "opaque provider connection",
            ProxyConfig {
                primary_window_id: 0,
                extension_runtime_id: RUNTIME_ID.into(),
                policy,
                limits,
            },
            connector,
            owner,
        ))
        .await
    }

    pub async fn new() -> Self {
        Self::with(Arc::new(AllowAllPolicy), ProxyLimits::default()).await
    }

    pub async fn with(policy: Arc<dyn BrowserPolicy>, limits: ProxyLimits) -> Self {
        let (provider, connector) = Self::provider();
        let proxy = Self::start(&connector, policy, limits, CancellationToken::new())
            .await
            .unwrap();
        Self { proxy, provider }
    }

    pub async fn client(&self) -> Client {
        self.client_buffer(64 * 1024).await
    }

    pub async fn client_buffer(&self, bytes: usize) -> Client {
        let stream = self.stream(bytes, CancellationToken::new());
        // The URL supplies handshake fields on an already connected in-memory
        // stream. No resolver or network dial is involved.
        let (socket, _) = within(client_async(
            "wss://fixture.invalid/devtools/browser",
            stream,
        ))
        .await
        .expect("upgrade");
        Client {
            socket,
            next: 0,
            pending: VecDeque::new(),
        }
    }

    pub fn stream(&self, bytes: usize, cancel: CancellationToken) -> DuplexStream {
        let (user, runner) = tokio::io::duplex(bytes);
        self.proxy.serve_stream(runner, cancel);
        user
    }

    pub async fn raw_status(&self, head: &str) -> String {
        let mut stream = self.stream(8192, CancellationToken::new());
        within(stream.write_all(head.as_bytes())).await.unwrap();
        let mut reply = String::new();
        within(stream.read_to_string(&mut reply)).await.unwrap();
        reply
    }

    pub async fn finish(self) {
        within(self.proxy.close(ProxyExitReason::Closed.into())).await;
        self.provider.join().await;
    }
}

pub struct Client {
    socket: WebSocketStream<DuplexStream>,
    next: i64,
    pending: VecDeque<Value>,
}

impl Client {
    pub async fn send(&mut self, method: &str, params: Value, session: Option<&str>) -> i64 {
        self.next += 1;
        let id = self.next;
        self.send_id(id, method, params, session).await;
        id
    }

    pub async fn send_id(&mut self, id: i64, method: &str, params: Value, session: Option<&str>) {
        let mut request = json!({"id": id, "method": method, "params": params});
        if let Some(session) = session {
            request["sessionId"] = session.into();
        }
        self.send_message(request.to_string()).await;
    }

    pub async fn send_message(&mut self, message: String) {
        within(self.socket.send(Message::Text(message.into())))
            .await
            .unwrap();
    }

    pub async fn reply(&mut self, id: i64) -> Value {
        self.next_matching(|value| value["id"].as_i64() == Some(id))
            .await
    }

    pub async fn request(&mut self, method: &str, params: Value, session: Option<&str>) -> Value {
        let id = self.send(method, params, session).await;
        self.reply(id).await
    }

    pub async fn result(&mut self, method: &str, params: Value, session: Option<&str>) -> Value {
        let mut reply = self.request(method, params, session).await;
        assert!(reply.get("error").is_none(), "{method} failed: {reply}");
        reply["result"].take()
    }

    pub async fn attach(&mut self, target: &str, flatten: bool, parent: Option<&str>) -> String {
        self.result(
            "Target.attachToTarget",
            json!({"targetId": target, "flatten": flatten}),
            parent,
        )
        .await["sessionId"]
            .as_str()
            .unwrap()
            .into()
    }

    pub async fn event(&mut self, method: &str, predicate: impl Fn(&Value) -> bool) -> Value {
        self.next_matching(|value| value["method"] == method && predicate(value))
            .await
    }

    async fn next_matching(&mut self, predicate: impl Fn(&Value) -> bool) -> Value {
        if let Some(index) = self.pending.iter().position(&predicate) {
            return self.pending.remove(index).unwrap();
        }
        within(async {
            loop {
                match self.socket.next().await {
                    Some(Ok(Message::Text(message))) => {
                        let value = serde_json::from_str(&message).unwrap();
                        if predicate(&value) {
                            return value;
                        }
                        self.pending.push_back(value);
                    }
                    Some(Ok(Message::Ping(_) | Message::Pong(_))) => {}
                    other => panic!(
                        "socket ended waiting for CDP message: {other:?}, buffered: {:?}",
                        self.pending
                    ),
                }
            }
        })
        .await
    }

    pub async fn assert_closed(mut self) {
        within(async {
            while let Some(Ok(message)) = self.socket.next().await {
                if message.is_close() {
                    break;
                }
            }
        })
        .await;
    }

    pub fn pending(&self) -> &VecDeque<Value> {
        &self.pending
    }
}
