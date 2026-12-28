use super::{Result, session::Link};
use base64::{Engine, engine::general_purpose::STANDARD};
use clap::Subcommand;
use okou_node::node::{
    frame::{OpenPayload, read_json, write_json},
    iroh::{client::IrohSession, stream::IrohBiStream},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::time::Duration;
use tokio::{io::AsyncReadExt, time::timeout};
use uuid::Uuid;

#[derive(Debug, Subcommand, Serialize, Deserialize)]
pub enum Terminal {
    List,
    Create {
        #[arg(long)]
        cwd: Option<String>,
    },
    /// Stream the session as newline-delimited JSON until detached
    Attach {
        id: Uuid,
    },
    Read {
        id: Uuid,
    },
    /// Take control of the selected PTY and enqueue input
    Send {
        id: Uuid,
        text: String,
        #[arg(long)]
        enter: bool,
    },
    Close {
        id: Uuid,
    },
}

#[derive(Debug, Subcommand, Serialize, Deserialize)]
pub enum Agent {
    List,
    Start {
        agent: String,
        session: String,
        cwd: String,
    },
    /// Stream the session as newline-delimited JSON until detached
    Attach {
        session: String,
    },
    Read {
        session: String,
    },
    Send {
        session: String,
        text: String,
        #[arg(long)]
        enter: bool,
    },
    Stop {
        session: String,
    },
    Resume {
        session: String,
    },
}

pub(super) async fn terminal(link: &Link, action: Terminal) -> Result<Value> {
    let mut input = None;
    let request = match action {
        Terminal::Attach { .. } => return Err("Attach requires a live viewer".into()),
        Terminal::List => json!({"type":"list"}),
        Terminal::Create { cwd } => json!({"type":"create","cwd":cwd}),
        Terminal::Read { id } => json!({"type":"attach","id":id}),
        Terminal::Close { id } => json!({"type":"end","id":id}),
        Terminal::Send { id, text, enter } => {
            input = Some(keys(text, enter));
            json!({"type":"attach","id":id})
        }
    };
    view(link, "agent-pty", request, input).await
}

fn keys(mut text: String, enter: bool) -> String {
    if enter {
        text.push('\r')
    }
    text
}

pub(super) async fn agent(link: &Link, action: Agent) -> Result<Value> {
    let mut input = None;
    let request = match action {
        Agent::Attach { .. } => return Err("Attach requires a live viewer".into()),
        Agent::List => json!({"type":"list"}),
        Agent::Start {
            agent,
            session,
            cwd,
        } => json!({"type":"start","agent":agent,"name":session,"cwd":cwd}),
        Agent::Read { session } => {
            json!({"type":"attach","name":session})
        }
        Agent::Send {
            session,
            text,
            enter,
        } => {
            input = Some(keys(text, enter));
            json!({"type":"attach","name":session})
        }
        Agent::Resume { session } => json!({"type":"resume","name":session}),
        Agent::Stop { session } => json!({"type":"stop","name":session}),
    };
    view(link, "agent-sessions", request, input).await
}

async fn open(session: &IrohSession, operation: &str) -> Result<IrohBiStream> {
    Ok(session
        .open_target(&OpenPayload {
            target: "svc:control".into(),
            operation: Some(operation.into()),
            authorization: None,
            address: None,
            reason: Some("Agent dialer".into()),
            thread_id: None,
            thread_title: None,
        })
        .await?)
}

fn kind_of(message: &Value) -> Option<&str> {
    message.get("type").and_then(Value::as_str)
}

pub(super) async fn attach(
    link: &Link,
    operation: &'static str,
    request: Value,
    output: &mut (impl tokio::io::AsyncWrite + Unpin),
) -> Result<Value> {
    let tunnel = link.open(operation).await?;
    tunnel
        .during(async {
            let mut stream = open(&tunnel.session, operation).await?;
            write_json(&mut stream, &request).await?;
            loop {
                let frame: Value = read_json(&mut stream).await?;
                match kind_of(&frame) {
                    Some("ended" | "detached" | "exit") => return Ok(frame),
                    Some("unavailable" | "error") | None => {
                        return Err("Session unavailable".into());
                    }
                    _ => super::write_reply(output, Ok(frame)).await?,
                }
            }
        })
        .await
}

async fn view(
    link: &Link,
    operation: &'static str,
    request: Value,
    input: Option<String>,
) -> Result<Value> {
    let tunnel = link.open(operation).await?;
    timeout(Duration::from_secs(30), async {
        let mut stream = open(&tunnel.session, operation).await?;
        write_json(&mut stream, &request).await?;
        let mut first: Value = read_json(&mut stream).await?;
        if kind_of(&first) == Some("agentSessions") {
            let mut sessions = Vec::new();
            let mut total = 0;
            loop {
                total += serde_json::to_vec(&first)?.len() + 4;
                if total > 8 * 1024 * 1024
                    || !(kind_of(&first) == Some("agentSessions")
                        || kind_of(&first) == Some("agents"))
                {
                    return Err("Invalid Agent catalog".into());
                }
                sessions.append(
                    first
                        .get_mut("sessions")
                        .and_then(Value::as_array_mut)
                        .ok_or("Missing sessions")?,
                );
                if kind_of(&first) == Some("agents") {
                    break;
                }
                first = read_json(&mut stream).await?;
            }
            *first.get_mut("sessions").ok_or("Missing agent catalog")? = Value::Array(sessions);
        }
        if kind_of(&first) == Some("unavailable") {
            return Err("Session unavailable".into());
        }
        if kind_of(&first) != Some("snapshot") {
            return Ok(first);
        }
        let id = first.get("id").ok_or("Missing viewer ID")?.clone();
        let mut output = Vec::new();
        let terminal = operation == "agent-pty";
        let mut control = false;
        while terminal || Some(output.len() as u64) != first.get("bytes").and_then(Value::as_u64) {
            let frame: Value = read_json(&mut stream).await?;
            if terminal && kind_of(&frame) == Some("control") {
                control = frame.get("control").and_then(Value::as_bool) == Some(true);
                break;
            }
            if kind_of(&frame) != Some("output") || output.len() > 8 * 1024 * 1024 {
                return Err("Invalid session snapshot".into());
            }
            output.extend(
                STANDARD.decode(
                    frame
                        .get("data")
                        .and_then(Value::as_str)
                        .ok_or("Missing snapshot bytes")?,
                )?,
            );
        }
        if let Some(data) = input {
            if terminal && !control {
                write_json(&mut stream, &json!({"type":"take","id":id})).await?;
                until(&mut stream, "control", "control").await?;
            }
            write_json(
                &mut stream,
                &json!({"type":"input","id":id,"data":data,"ack":true}),
            )
            .await?;
            until(&mut stream, "inputQueued", "accepted").await?;
            return Ok(json!({"queued":true}));
        }
        first
            .as_object_mut()
            .ok_or("Missing snapshot")?
            .insert("screen".to_owned(), json!(String::from_utf8_lossy(&output)));
        Ok(first)
    })
    .await?
}

async fn until(stream: &mut IrohBiStream, kind: &str, field: &str) -> Result<()> {
    loop {
        let frame: Value = read_json(stream).await?;
        if kind_of(&frame) == Some(kind) && frame.get(field).and_then(Value::as_bool) == Some(true)
        {
            return Ok(());
        }
        if kind_of(&frame) != Some("output") && kind_of(&frame) != Some("size") {
            return Err("Input interrupted. Read session state before sending again".into());
        }
    }
}

#[derive(Debug, Subcommand, Serialize, Deserialize)]
pub enum Browser {
    Profiles,
    Tabs {
        profile: Uuid,
    },
    Open {
        profile: Uuid,
        url: String,
    },
    Snapshot {
        profile: Uuid,
        tab: Uuid,
    },
    Click {
        profile: Uuid,
        tab: Uuid,
        x: u32,
        y: u32,
    },
    Type {
        profile: Uuid,
        tab: Uuid,
        text: String,
    },
}

async fn reply(stream: &mut (impl tokio::io::AsyncRead + Unpin)) -> Result<Value> {
    let size = stream.read_u32().await?;
    if size > 1024 * 1024 {
        return Err("Chrome response too large".into());
    }
    let mut bytes = vec![0; size as usize];
    stream.read_exact(&mut bytes).await?;
    let frame: Value = serde_json::from_slice(&bytes)?;
    if frame.get("error").is_some() {
        return Err("Chrome operation failed. Inspect the page before retrying".into());
    }
    if frame.get("closed").and_then(Value::as_bool) == Some(true) {
        return Err("Chrome binding closed".into());
    }
    Ok(frame)
}

async fn cdp(
    stream: &mut (impl tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin),
    method: &str,
    params: Value,
) -> Result<Value> {
    write_json(stream, &json!({"method":method,"params":params})).await?;
    reply(stream).await
}

// The extension sends large accessibility snapshots in 384 KiB chunks.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SnapshotChunk {
    snapshot_id: Uuid,
    offset: usize,
    total: usize,
    chunk: String,
    done: bool,
}

async fn snapshot(
    stream: &mut (impl tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin),
) -> Result<Value> {
    let mut raw = cdp(
        stream,
        "Accessibility.getFullAXTree",
        json!({"okouSnapshotChunks":true}),
    )
    .await?;
    if raw.get("result").is_some() {
        return Ok(raw);
    }
    let mut transfer = None;
    let mut bytes = Vec::new();
    loop {
        let part: SnapshotChunk = serde_json::from_value(raw)?;
        let key = (part.snapshot_id, part.total);
        if part.total == 0
            || part.total > 16 * 1024 * 1024
            || part.offset != bytes.len()
            || transfer.is_some_and(|current| current != key)
        {
            return Err("Invalid Chrome snapshot sequence".into());
        }
        transfer = Some(key);
        let block = STANDARD.decode(part.chunk)?;
        if block.len() != (384 * 1024).min(part.total - part.offset) {
            return Err("Invalid Chrome snapshot block".into());
        }
        bytes.extend_from_slice(&block);
        if part.done != (bytes.len() == part.total) {
            return Err("Incomplete Chrome snapshot".into());
        }
        if part.done {
            let result: Value = serde_json::from_slice(&bytes)?;
            if !result.get("nodes").is_some_and(Value::is_array) {
                return Err("Invalid Chrome accessibility tree".into());
            }
            return Ok(json!({"result":result}));
        }
        raw = cdp(
            stream,
            "Okou.readSnapshotChunk",
            json!({"snapshotId":part.snapshot_id,"offset":bytes.len()}),
        )
        .await?;
    }
}

async fn page(stream: &mut IrohBiStream, profile: Uuid, tab: Option<Uuid>) -> Result<()> {
    write_json(
        stream,
        &json!({"kind":"bind","profileId":profile,"tab":tab,"newTab":tab.is_none()}),
    )
    .await?;
    let binding = reply(stream).await?;
    if binding.get("pageDriver").and_then(Value::as_u64) != Some(1) {
        return Err("Update the Chrome extension for page operations".into());
    }
    Ok(())
}

pub(super) async fn browser(link: &Link, action: Browser) -> Result<Value> {
    let op = if matches!(action, Browser::Profiles) {
        "chrome-profiles"
    } else {
        "chrome"
    };
    let tunnel = link.open(op).await?;
    tunnel
        .during(async {
            let mut stream = open(&tunnel.session, op).await?;
            match action {
                Browser::Profiles => reply(&mut stream).await,
                Browser::Tabs { profile } => {
                    write_json(&mut stream, &json!({"kind":"tabs","profileId":profile})).await?;
                    reply(&mut stream).await
                }
                Browser::Open { profile, url } => {
                    if !matches!(url::Url::parse(&url)?.scheme(), "https" | "http") {
                        return Err("Expected an HTTP(S) page".into());
                    }
                    page(&mut stream, profile, None).await?;
                    cdp(&mut stream, "Page.navigate", json!({"url":url})).await
                }
                Browser::Snapshot { profile, tab } => {
                    page(&mut stream, profile, Some(tab)).await?;
                    snapshot(&mut stream).await
                }
                Browser::Click { profile, tab, x, y } => {
                    page(&mut stream, profile, Some(tab)).await?;
                    for event in ["mousePressed", "mouseReleased"] {
                        cdp(
                            &mut stream,
                            "Input.dispatchMouseEvent",
                            json!({"type":event,"button":"left","clickCount":1,"x":x,"y":y}),
                        )
                        .await?;
                    }
                    Ok(json!({"clicked":true}))
                }
                Browser::Type { profile, tab, text } => {
                    page(&mut stream, profile, Some(tab)).await?;
                    cdp(&mut stream, "Input.insertText", json!({"text":text})).await
                }
            }
        })
        .await
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncWriteExt, duplex};

    #[tokio::test]
    async fn reassembles_a_snapshot_only_from_the_bound_transfer() -> Result<()> {
        for switch_transfer in [false, true] {
            let (mut client, mut extension) = duplex(8192);
            let tree = json!({"nodes":[{"name":"a".repeat(400 * 1024)}]});
            let bytes = serde_json::to_vec(&tree)?;
            let server = async {
                let snapshot_id = Uuid::new_v4();
                let request: Value = read_json(&mut extension).await?;
                assert_eq!(request["params"]["okouSnapshotChunks"], true);
                let mut offset = 0;
                for block in bytes.chunks(384 * 1024) {
                    let mut id = snapshot_id;
                    if offset > 0 {
                        let next: Value = read_json(&mut extension).await?;
                        assert_eq!(
                            next,
                            json!({"method":"Okou.readSnapshotChunk","params":{"snapshotId":snapshot_id,"offset":offset}})
                        );
                        if switch_transfer {
                            id = Uuid::new_v4();
                        }
                    }
                    let part = serde_json::to_vec(&json!({
                        "snapshotId":id,"offset":offset,"total":bytes.len(),
                        "chunk":STANDARD.encode(block),"done":offset+block.len()==bytes.len()
                    }))?;
                    extension.write_u32(u32::try_from(part.len())?).await?;
                    extension.write_all(&part).await?;
                    offset += block.len();
                }
                Ok::<_, Box<dyn std::error::Error + Send + Sync>>(())
            };
            let (received, sent) = tokio::join!(snapshot(&mut client), server);
            sent?;
            if switch_transfer {
                assert!(received.is_err());
            } else {
                assert_eq!(received?["result"], tree);
            }
        }
        Ok(())
    }
}
