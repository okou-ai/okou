//! Minimal provider for exercising the actual proxy from the guest RPC entry point.

use async_trait::async_trait;
use futures_util::{SinkExt, StreamExt};
use runner_browser::{ProxyStartupError, UpstreamConnector, UpstreamIo};
use serde_json::{Value, json};
use std::sync::{
    Arc,
    atomic::{AtomicBool, AtomicUsize, Ordering},
};
use tokio::{
    io::DuplexStream,
    sync::{mpsc, oneshot},
};
use tokio_tungstenite::{
    WebSocketStream,
    tungstenite::{Message, protocol::Role},
};
use tokio_util::sync::CancellationToken;

use super::RUNTIME;

pub(super) struct ProviderConnection {
    pub(super) closed: oneshot::Receiver<()>,
    release: CancellationToken,
}

impl ProviderConnection {
    pub(super) fn release(&self) {
        self.release.cancel();
    }
}

pub(super) struct Provider {
    connections: mpsc::Sender<ProviderConnection>,
    pub(super) hold: CancellationToken,
    pub(super) fail_next: AtomicBool,
    pub(super) bridge_missing_next: AtomicBool,
    pub(super) attempts: AtomicUsize,
}

impl Provider {
    pub(super) fn new() -> (Arc<Self>, mpsc::Receiver<ProviderConnection>) {
        let (connections, receiver) = mpsc::channel(4);
        (
            Arc::new(Self {
                connections,
                hold: CancellationToken::new(),
                fail_next: AtomicBool::new(false),
                bridge_missing_next: AtomicBool::new(false),
                attempts: 0.into(),
            }),
            receiver,
        )
    }
}

#[async_trait]
impl UpstreamConnector for Provider {
    async fn connect(
        &self,
        _: &str,
        cancel: CancellationToken,
    ) -> Result<WebSocketStream<Box<dyn UpstreamIo>>, ProxyStartupError> {
        self.attempts.fetch_add(1, Ordering::SeqCst);
        if self.fail_next.swap(false, Ordering::SeqCst) {
            return Err(ProxyStartupError::UpstreamUnavailable);
        }
        let release = CancellationToken::new();
        let (closed, observed) = oneshot::channel();
        self.connections
            .send(ProviderConnection {
                closed: observed,
                release: release.clone(),
            })
            .await
            .unwrap();
        let bridge_missing = self.bridge_missing_next.swap(false, Ordering::SeqCst);
        let (client, server) = tokio::io::duplex(64 * 1024);
        tokio::spawn(async move {
            serve(server, bridge_missing).await;
            let _ = closed.send(());
        });
        if self.hold.is_cancelled() {
            tokio::select! {
                () = cancel.cancelled() => return Err(ProxyStartupError::Cancelled),
                () = release.cancelled() => {}
            }
        }
        let client: Box<dyn UpstreamIo> = Box::new(client);
        Ok(WebSocketStream::from_raw_socket(client, Role::Client, None).await)
    }
}

async fn serve(io: DuplexStream, bridge_missing: bool) {
    let mut ws = WebSocketStream::from_raw_socket(io, Role::Server, None).await;
    let page = json!({"targetId":"page","type":"page","url":"about:blank","title":"Test page","attached":false});
    let worker_url = format!("chrome-extension://{RUNTIME}/background.js");
    let worker = json!({"targetId":"worker","type":"service_worker","url":worker_url,"title":"Worker","attached":false});
    while let Some(Ok(Message::Text(text))) = ws.next().await {
        let command: Value = serde_json::from_str(&text).unwrap();
        let method = command["method"].as_str().unwrap();
        let id = &command["id"];
        let result = match method {
            "Target.attachToBrowserTarget" | "Target.attachToTarget" => {
                json!({"sessionId": format!("session-{id}")})
            }
            "Target.getTargets" => json!({"targetInfos": [page, worker]}),
            "Browser.getWindowForTarget" => json!({"windowId":91,"bounds":{}}),
            "Browser.getVersion" => json!({"product":"fixture-browser"}),
            "Runtime.evaluate" => native_reply(&command["params"]["expression"], bridge_missing),
            _ => json!({}),
        };
        if method == "ServiceWorker.enable" {
            let event = json!({
                "method":"ServiceWorker.workerVersionUpdated",
                "sessionId":command["sessionId"],
                "params":{"versions":[{"scriptURL":worker_url,"runningStatus":"running","targetId":"worker"}]},
            });
            if ws
                .send(Message::Text(event.to_string().into()))
                .await
                .is_err()
            {
                return;
            }
        }
        let mut reply = json!({"id":id, "result":result});
        if let Some(session) = command.get("sessionId") {
            reply["sessionId"] = session.clone();
        }
        if ws
            .send(Message::Text(reply.to_string().into()))
            .await
            .is_err()
        {
            return;
        }
    }
}

fn native_reply(expression: &Value, bridge_missing: bool) -> Value {
    let expression = expression.as_str().unwrap();
    let request: Value = serde_json::from_str(
        expression
            .strip_prefix("globalThis.__okouBrowser?.invoke(")
            .unwrap()
            .strip_suffix(')')
            .unwrap(),
    )
    .unwrap();
    let method = request["method"].as_str().unwrap();
    if bridge_missing && method == "hello" {
        return json!({"result": {"type": "undefined"}});
    }
    let result = match method {
        "hello" => json!({"protocol":1,"capabilities":["windows","tabs","events"]}),
        "getWindow" => json!({"id":91,"tabs":[{"id":1,"windowId":91,"url":"about:blank"}]}),
        method => panic!("unexpected extension method {method}"),
    };
    json!({"result":{"value":{"ok":true,"epoch":"test","startedSequence":0,"sequence":0,"value":result}}})
}
