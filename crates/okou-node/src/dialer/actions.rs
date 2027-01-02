use super::{
    Command, Request, Result, interactive,
    session::{Link, Tunnel},
};
use clap::Subcommand;
use futures_util::{StreamExt, TryStreamExt, stream::FuturesUnordered};
use http_body_util::{BodyExt, StreamBody};
use okou_node::node::{frame::OpenPayload, iroh::client::IrohSession};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};
use tokio::{
    io::AsyncWriteExt,
    net::{TcpListener, TcpStream},
};
use tokio_util::{io::ReaderStream, sync::CancellationToken};
use uuid::Uuid;

#[derive(Debug, Subcommand, Serialize, Deserialize)]
pub enum File {
    List { path: String },
    Search { path: String, query: String },
    Read { path: String },
    Write { path: String, text: String },
}

#[derive(Debug, Subcommand, Serialize, Deserialize)]
pub enum Pipe {
    /// Forward a local loopback port to a device-side host:port
    Open {
        address: String,
        #[arg(long, default_value_t = 0)]
        port: u16,
    },
    List,
    Close {
        id: Uuid,
    },
}

#[derive(Default)]
pub(super) struct Tasks {
    jobs: Mutex<BTreeMap<Uuid, Arc<Job>>>,
}

#[derive(Default)]
struct State {
    log: Vec<u8>,
    result: Option<Value>,
    last_connection_error: Option<String>,
}

struct Job {
    id: Uuid,
    port: Option<u16>,
    state: Mutex<State>,
    stop: CancellationToken,
}

impl Job {
    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|err| err.into_inner())
    }
    fn status(&self, details: bool) -> Value {
        let state = self.state();
        let mut value = json!({"id":self.id,"port":self.port,"running":state.result.is_none()});
        if let Some(fields) = value.as_object_mut() {
            if let Some(error) = &state.last_connection_error {
                fields.insert("lastConnectionError".into(), json!(error));
            }
            if details {
                fields.insert("output".into(), json!(String::from_utf8_lossy(&state.log)));
                fields.insert("result".into(), json!(state.result));
            }
        }
        value
    }
    fn finish(&self, result: Result<Value>) {
        self.state().result = Some(result.unwrap_or_else(|err| json!({"error":err.to_string()})));
    }
}

impl Tasks {
    fn jobs(&self) -> std::sync::MutexGuard<'_, BTreeMap<Uuid, Arc<Job>>> {
        self.jobs.lock().unwrap_or_else(|err| err.into_inner())
    }

    fn create(&self, port: Option<u16>) -> Result<Arc<Job>> {
        let mut jobs = self.jobs();
        if jobs.len() >= 64 {
            jobs.retain(|_, j| j.state().result.is_none())
        }
        if jobs.len() >= 64 {
            return Err("Too many active jobs".into());
        }
        let job = Arc::new(Job {
            id: Uuid::new_v4(),
            port,
            state: Default::default(),
            stop: CancellationToken::new(),
        });
        jobs.insert(job.id, Arc::clone(&job));
        Ok(job)
    }
    fn list(&self, pipes: bool) -> Value {
        Value::Array(
            self.jobs()
                .values()
                .filter(|j| j.port.is_some() == pipes)
                .map(|j| j.status(false))
                .collect(),
        )
    }

    fn lookup(&self, id: Uuid, pipe: bool, stop: bool) -> Result<Value> {
        let jobs = self.jobs();
        let job = jobs
            .get(&id)
            .filter(|j| j.port.is_some() == pipe)
            .ok_or("Unknown job or pipe")?;
        if stop {
            job.stop.cancel();
            return Ok(json!({"stopRequested":id}));
        }
        Ok(job.status(true))
    }

    pub async fn run(&self, link: &Link, req: Request) -> Result<Value> {
        let cmd = match req {
            Request::Run(command) => command,
            Request::Desktop(session, args) => {
                if args.is_empty() {
                    return Err("Specify an agent-desktop action".into());
                }
                let mut script = String::from("agent-desktop");
                if let Some(id) = session {
                    if id.is_empty()
                        || !id
                            .bytes()
                            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
                    {
                        return Err("Invalid desktop session ID".into());
                    }
                    script = format!("env AGENT_DESKTOP_SESSION={id} agent-desktop");
                }
                for arg in args {
                    script.push_str(" '");
                    script.push_str(&arg.replace('\'', "'\"'\"'"));
                    script.push('\'');
                }
                return self.exec(link, script, false).await;
            }
            _ => return Err("Invalid operation".into()),
        };
        match cmd {
            Command::Exec {
                script, background, ..
            } => self.exec(link, script, background).await,
            Command::Jobs { .. } => Ok(self.list(false)),
            Command::Logs { id, .. } => self.lookup(id, false, false),
            Command::Kill { id, .. } => self.lookup(id, false, true),
            Command::Pipe { action, .. } => match action {
                Pipe::List => Ok(self.list(true)),
                Pipe::Close { id } => self.lookup(id, true, true),
                Pipe::Open { address, port } => {
                    let tunnel = link.open("tcp").await?;
                    let listener = TcpListener::bind(("127.0.0.1", port)).await?;
                    let job = self.create(Some(listener.local_addr()?.port()))?;
                    let info = job.status(false);
                    tokio::spawn(async move {
                        job.finish(
                            tunnel
                                .during(forward(&tunnel, listener, address, &job))
                                .await,
                        );
                    });
                    Ok(info)
                }
            },
            Command::Fs { action, .. } => {
                let tunnel = link.open("fs").await?;
                tunnel.during(files(&tunnel.session, action)).await
            }
            Command::Upload { local, remote, .. } => {
                let tunnel = link.open("fs").await?;
                tunnel
                    .during(upload(&tunnel.session, &local, &remote))
                    .await
            }
            Command::Download { local, remote, .. } => {
                let tunnel = link.open("fs").await?;
                tunnel
                    .during(download(&tunnel.session, local, &remote))
                    .await
            }
            Command::Resources { .. } => {
                let tunnel = link.open("resources").await?;
                tunnel
                    .during(async {
                        let (code, body) = tunnel
                            .session
                            .http_request("svc:resources", "GET", "/v1/resources", None, None)
                            .await?;
                        response(code, &body)
                    })
                    .await
            }
            Command::Terminal { action, .. } => interactive::terminal(link, action).await,
            Command::Agent { args, .. } => {
                let mut script = String::from("herdr-core");
                for arg in args {
                    script.push_str(" '");
                    script.push_str(&arg.replace('\'', "'\"'\"'"));
                    script.push('\'');
                }
                self.exec(link, script, false).await
            }
            Command::Browser { action, .. } => interactive::browser(link, action).await,
            _ => Err("Invalid operation".into()),
        }
    }

    async fn exec(&self, link: &Link, script: String, background: bool) -> Result<Value> {
        let tunnel = link.open("exec").await?;
        if !background {
            return tunnel.during(execute(&tunnel.session, &script, None)).await;
        }
        let job = self.create(None)?;
        let info = job.status(false);
        tokio::spawn(async move {
            job.finish(
                tunnel
                    .during(execute(&tunnel.session, &script, Some(&job)))
                    .await,
            );
        });
        Ok(info)
    }
}

async fn execute(session: &IrohSession, script: &str, job: Option<&Job>) -> Result<Value> {
    let stop = job.map(|j| j.stop.clone()).unwrap_or_default();
    let result = session
        .exec_with_signal(script, Some(1024 * 1024), stop.cancelled(), |bytes| {
            if let Some(job) = job {
                let mut state = job.state();
                state.log.extend_from_slice(bytes);
                let excess = state.log.len().saturating_sub(65536);
                state.log.drain(..excess);
            }
        })
        .await?;
    Ok(
        json!({"exitCode":result.exit_code,"stdout":result.stdout,"stderr":result.stderr,"truncated":result.truncated,"signal":result.signal}),
    )
}

async fn forward_client(
    session: &IrohSession,
    mut socket: TcpStream,
    target: &OpenPayload,
    job: &Job,
) -> Result<()> {
    let pending = session.open_target_pipelined(target).await?;
    let mut remote = match pending.finish_open_io().await {
        Ok(stream) => stream,
        Err(err)
            if matches!(
                err.kind(),
                std::io::ErrorKind::ConnectionRefused | std::io::ErrorKind::TimedOut
            ) =>
        {
            job.state().last_connection_error = Some(err.to_string());
            return Ok(());
        }
        Err(err) => return Err(err.into()),
    };
    // A peer reset belongs to this client. Never replay its bytes on another stream.
    if let Err(err) = tokio::io::copy_bidirectional(&mut socket, &mut remote).await {
        job.state().last_connection_error = Some(err.to_string());
    }
    Ok(())
}

async fn forward(
    tunnel: &Tunnel,
    listener: TcpListener,
    address: String,
    job: &Job,
) -> Result<Value> {
    let target = OpenPayload {
        target: "svc:network".into(),
        operation: Some("tcp".into()),
        address: Some(address),
        reason: Some("Local loopback forward".into()),
        thread_id: None,
        thread_title: None,
        authorization: None,
    };
    let mut streams = FuturesUnordered::new();
    loop {
        tokio::select! {
            () = job.stop.cancelled() => return Ok(json!({"closed":true})),
            reason = tunnel.session.closed() => return Err(reason.into()),
            Some(result) = streams.next() => result?,
            accepted = listener.accept(), if streams.len() < 128 => {
                let (socket, _) = accepted?;
                streams.push(forward_client(&tunnel.session, socket, &target, job));
            }
        }
    }
}

fn encode(path: &str) -> String {
    url::form_urlencoded::byte_serialize(path.as_bytes()).collect()
}

fn response(code: u16, body: &[u8]) -> Result<Value> {
    if !(200..300).contains(&code) {
        return Err(format!("Device HTTP {code}: {}", String::from_utf8_lossy(body)).into());
    }
    if body.is_empty() {
        return Ok(json!({"status":code}));
    }
    Ok(serde_json::from_slice(body)?)
}

async fn files(session: &IrohSession, action: File) -> Result<Value> {
    let (method, path, body) = match &action {
        File::List { path } => ("GET", format!("/v1/fs/list?path={}", encode(path)), None),
        File::Read { path } => ("GET", format!("/v1/fs/read?path={}", encode(path)), None),
        File::Search { path, query } => (
            "GET",
            format!(
                "/v1/fs/search?workspace={}&q={}&limit=100",
                encode(path),
                encode(query)
            ),
            None,
        ),
        File::Write { path, text } => (
            "PUT",
            format!("/v1/fs/write?path={}", encode(path)),
            Some(text.as_bytes()),
        ),
    };
    let res = session
        .http_response(
            "svc:fs",
            method,
            &path,
            body,
            body.map(|_| "application/octet-stream"),
        )
        .await?;
    let status = res.status();
    let bytes = http_body_util::Limited::new(res.into_body(), 2 * 1024 * 1024)
        .collect()
        .await?
        .to_bytes();
    if matches!(action, File::Read { .. }) && status.is_success() {
        return Ok(json!({"text":std::str::from_utf8(&bytes)?}));
    }
    response(status.as_u16(), &bytes)
}

async fn upload(session: &IrohSession, source: &Path, path: &str) -> Result<Value> {
    let destination;
    let path = if path.ends_with('/') {
        let name = source
            .file_name()
            .and_then(|s| s.to_str())
            .ok_or("Expected a UTF-8 file name")?;
        destination = format!("{path}{name}");
        destination.as_str()
    } else {
        path
    };
    let file = tokio::fs::File::open(source).await?;
    let meta = file.metadata().await?;
    if !meta.is_file() {
        return Err("Expected a regular file".into());
    }
    let request = hyper::Request::put(format!("/v1/fs/write?path={}", encode(path)))
        .header("Host", "node")
        .header("Content-Type", "application/octet-stream")
        .header("Content-Length", meta.len())
        .header("Connection", "close")
        .body(StreamBody::new(
            ReaderStream::new(file).map_ok(http_body::Frame::data),
        ))?;
    let res = session.request("svc:fs", request).await?;
    let status = res.status();
    let bytes = http_body_util::Limited::new(res.into_body(), 65536)
        .collect()
        .await?
        .to_bytes();
    response(status.as_u16(), &bytes)
}

async fn download(session: &IrohSession, destination: PathBuf, path: &str) -> Result<Value> {
    let res = session
        .http_response(
            "svc:fs",
            "GET",
            &format!("/v1/fs/read?path={}", encode(path)),
            None,
            None,
        )
        .await?;
    if !res.status().is_success() {
        return Err(format!("Download failed ({})", res.status()).into());
    }
    let mut body = res.into_body().into_data_stream();
    let temp = tempfile::NamedTempFile::new_in(destination.parent().ok_or("Missing parent")?)?;
    let mut file = tokio::fs::File::from_std(temp.reopen()?);
    let mut count = 0;
    while let Some(chunk) = body.try_next().await? {
        file.write_all(&chunk).await?;
        count += chunk.len();
    }
    file.flush().await?;
    temp.persist_noclobber(&destination)?;
    Ok(json!({"path":destination,"bytes":count}))
}
