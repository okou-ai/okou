//! Outbound-only client. Each alias has a private, time-bounded worker. Neither
//! the verifier nor any tunnel credentials are printed or written to disk.
mod actions;
mod interactive;
mod session;

use clap::Subcommand;
use okou_node::config::{DEFAULT_API_URL, home_dir};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    fs,
    os::unix::{
        fs::{DirBuilderExt, MetadataExt},
        process::CommandExt,
    },
    path::{Path, PathBuf},
    process::{ExitCode, Stdio},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{UnixListener, UnixStream},
    sync::OnceCell,
    time::timeout,
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

#[derive(Debug, Subcommand, Serialize, Deserialize)]
pub enum Command {
    /// Start a private dialer, then pass the MCP permit on stdin with --authorize
    Connect {
        name: String,
        #[arg(long)]
        authorize: bool,
        #[arg(long, hide = true)]
        listen: bool,
        #[arg(long,default_value=DEFAULT_API_URL)]
        api_url: String,
    },
    /// Forget the permit and close all local streams
    Disconnect {
        name: String,
    },
    /// List active dialers, including pending authorizations
    Connections,
    /// Run a shell script and return its output and exit status
    Exec {
        name: String,
        script: String,
        #[arg(long)]
        background: bool,
    },
    Jobs {
        name: String,
    },
    Logs {
        name: String,
        id: Uuid,
    },
    Kill {
        name: String,
        id: Uuid,
    },
    /// Transfer a local file to an absolute or home-relative device path
    Upload {
        name: String,
        local: PathBuf,
        remote: String,
    },
    Download {
        name: String,
        remote: String,
        local: PathBuf,
    },
    Fs {
        name: String,
        #[command(subcommand)]
        action: actions::File,
    },
    Pipe {
        name: String,
        #[command(subcommand)]
        action: actions::Pipe,
    },
    Terminal {
        name: String,
        #[command(subcommand)]
        action: interactive::Terminal,
    },
    /// Run native herdr-core commands on a connected device
    Agent {
        name: String,
        #[arg(trailing_var_arg = true, allow_hyphen_values = true)]
        args: Vec<String>,
    },
    Browser {
        name: String,
        #[command(subcommand)]
        action: interactive::Browser,
    },
    Resources {
        name: String,
    },
}

#[derive(Serialize, Deserialize)]
enum Request {
    Status,
    Authorize(String),
    Desktop(Option<String>, Vec<String>),
    Run(Command),
}

fn sandbox_access_error(kind: &str, path: &Path, err: &std::io::Error) -> String {
    format!(
        "Cannot access dialer {kind} {} ({err}). If running inside a restricted agent sandbox, run okou-node outside the sandbox with access to ~/.okou-dialers and outbound network.",
        path.display()
    )
}

fn validate_directory(meta: &fs::Metadata) -> Result<()> {
    if !meta.is_dir() || meta.uid() != nix::unistd::geteuid().as_raw() || meta.mode() & 0o077 != 0 {
        return Err("Dialer directory must be private to this user".into());
    }
    Ok(())
}

fn ensure_directory(dir: &Path) -> Result<PathBuf> {
    let meta = match fs::symlink_metadata(dir) {
        Ok(meta) => meta,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            match fs::DirBuilder::new()
                .mode(0o700)
                .recursive(true)
                .create(dir)
            {
                Ok(()) => {}
                Err(create_err) if create_err.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(create_err) if create_err.kind() == std::io::ErrorKind::PermissionDenied => {
                    return Err(sandbox_access_error("directory", dir, &create_err).into());
                }
                Err(create_err) => {
                    return Err(format!(
                        "Failed to create dialer directory {}: {create_err}",
                        dir.display()
                    )
                    .into());
                }
            }
            fs::symlink_metadata(dir).map_err(
                |meta_err| -> Box<dyn std::error::Error + Send + Sync> {
                    if meta_err.kind() == std::io::ErrorKind::PermissionDenied {
                        sandbox_access_error("directory", dir, &meta_err).into()
                    } else {
                        format!(
                            "Failed to access dialer directory {}: {meta_err}",
                            dir.display()
                        )
                        .into()
                    }
                },
            )?
        }
        Err(err) if err.kind() == std::io::ErrorKind::PermissionDenied => {
            return Err(sandbox_access_error("directory", dir, &err).into());
        }
        Err(err) => {
            return Err(
                format!("Failed to access dialer directory {}: {err}", dir.display()).into(),
            );
        }
    };
    validate_directory(&meta)?;
    Ok(dir.to_path_buf())
}

fn directory() -> Result<PathBuf> {
    ensure_directory(&home_dir()?.join(".okou-dialers"))
}

fn socket(name: &str) -> Result<PathBuf> {
    if name.is_empty()
        || name.len() > 32
        || !name
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
    {
        return Err("Use 1–32 letters, digits, hyphens or underscores for the local name".into());
    }
    Ok(directory()?.join(format!("{name}.sock")))
}

async fn call(path: &Path, request: Request) -> Result<Value> {
    let mut stream = UnixStream::connect(path).await.map_err(
        |err| -> Box<dyn std::error::Error + Send + Sync> {
            if err.kind() == std::io::ErrorKind::PermissionDenied {
                sandbox_access_error("socket", path, &err).into()
            } else {
                err.into()
            }
        },
    )?;
    let bytes = serde_json::to_vec(&request)?;
    if bytes.len() > 2 * 1024 * 1024 {
        return Err("Request exceeds 2 MiB".into());
    }
    stream.write_u32(u32::try_from(bytes.len())?).await?;
    stream.write_all(&bytes).await?;
    let live = request.viewer().is_some();
    let mut reader = BufReader::new(stream);
    loop {
        let mut line = Vec::new();
        (&mut reader)
            .take(32 * 1024 * 1024)
            .read_until(b'\n', &mut line)
            .await?;
        if line.last() != Some(&b'\n') {
            return Err("Dialer disconnected. Check the result before retrying".into());
        }
        let response: Reply = serde_json::from_slice(&line)?;
        let value = response?;
        if !live
            || matches!(
                value.get("type").and_then(Value::as_str),
                Some("ended" | "detached" | "exit")
            )
        {
            return Ok(value);
        }
        println!("{value}");
    }
}

impl Request {
    fn viewer(&self) -> Option<(&'static str, Value)> {
        match self {
            Self::Run(Command::Terminal {
                action: interactive::Terminal::Attach { id },
                ..
            }) => Some(("agent-pty", json!({"type":"attach","id":id}))),
            _ => None,
        }
    }
}

type Reply = std::result::Result<Value, String>;

async fn write_reply(
    output: &mut (impl tokio::io::AsyncWrite + Unpin),
    reply: Reply,
) -> Result<()> {
    let mut line = serde_json::to_vec(&reply)?;
    line.push(b'\n');
    output.write_all(&line).await?;
    Ok(())
}

fn print(value: Value) -> ExitCode {
    println!("{value}");
    match value.get("exitCode") {
        None => ExitCode::SUCCESS,
        Some(code) => ExitCode::from(
            code.as_u64()
                .and_then(|n| u8::try_from(n).ok())
                .unwrap_or(1),
        ),
    }
}

pub async fn desktop(
    name: String,
    session: Option<String>,
    args: Vec<String>,
) -> std::result::Result<ExitCode, String> {
    async {
        Ok::<_, Box<dyn std::error::Error + Send + Sync>>(print(
            call(&socket(&name)?, Request::Desktop(session, args)).await?,
        ))
    }
    .await
    .map_err(|e| e.to_string())
}

pub async fn run(command: Command) -> std::result::Result<ExitCode, String> {
    execute(command).await.map_err(|err| err.to_string())
}

async fn execute(mut command: Command) -> Result<ExitCode> {
    match &mut command {
        Command::Connections => {
            let mut connections = Vec::new();
            for entry in fs::read_dir(directory()?)? {
                let path = entry?.path();
                if path.extension().is_some_and(|e| e == "sock") {
                    match call(&path, Request::Status).await {
                        Ok(value) => connections.push(value),
                        Err(err) if refused(err.as_ref()) => continue,
                        Err(err) => return Err(err),
                    }
                }
            }
            Ok(print(json!({"connections":connections})))
        }
        Command::Connect {
            name,
            listen,
            authorize,
            api_url,
        } => {
            let path = socket(name)?;
            if *listen {
                serve(name, &path, api_url).await?;
                return Ok(ExitCode::SUCCESS);
            }
            if *authorize {
                let mut permit = String::new();
                tokio::io::stdin()
                    .take(16384)
                    .read_to_string(&mut permit)
                    .await?;
                return Ok(print(
                    call(&path, Request::Authorize(permit.trim().into())).await?,
                ));
            }
            let mut child = std::process::Command::new(std::env::current_exe()?)
                .args(["connect", name, "--listen", "--api-url", api_url])
                .process_group(0)
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .spawn()?;
            let mut reader =
                std::io::BufReader::new(child.stdout.take().ok_or("No worker output")?);
            let mut line = String::new();
            std::io::BufRead::read_line(&mut reader, &mut line)?;
            if line.is_empty() {
                return Err("Dialer could not start. Check the API URL and run connections to inspect existing aliases".into());
            }
            Ok(print(serde_json::from_str(&line)?))
        }
        _ => {
            let name = match &mut command {
                Command::Upload { name, local, .. } | Command::Download { name, local, .. } => {
                    *local = std::path::absolute(&*local)?;
                    name
                }
                Command::Disconnect { name }
                | Command::Exec { name, .. }
                | Command::Jobs { name }
                | Command::Logs { name, .. }
                | Command::Kill { name, .. }
                | Command::Fs { name, .. }
                | Command::Pipe { name, .. }
                | Command::Terminal { name, .. }
                | Command::Agent { name, .. }
                | Command::Browser { name, .. }
                | Command::Resources { name } => name,
                _ => return Err("Invalid dialer command".into()),
            };
            Ok(print(call(&socket(name)?, Request::Run(command)).await?))
        }
    }
}

fn refused(error: &(dyn std::error::Error + Send + Sync + 'static)) -> bool {
    error.downcast_ref::<std::io::Error>().is_some_and(|e| {
        matches!(
            e.kind(),
            std::io::ErrorKind::ConnectionRefused | std::io::ErrorKind::NotFound
        )
    })
}

struct Worker {
    name: String,
    api: String,
    verifier: String,
    link: OnceCell<session::Link>,
    tasks: actions::Tasks,
    stop: CancellationToken,
}

impl Worker {
    fn status(&self) -> Value {
        if let Some(link) = self.link.get() {
            json!({"name":self.name,"deviceId":link.device_id,"service":link.service,"expiresAt":link.expires_at})
        } else {
            json!({"name":self.name,"challenge":hex::encode(Sha256::digest(self.verifier.as_bytes()))})
        }
    }

    async fn handle(&self, request: Request) -> Result<Value> {
        match request {
            Request::Status => Ok(self.status()),
            Request::Authorize(permit) => {
                if self.link.get().is_some() {
                    return Err("Already authorized".into());
                }
                let link = session::Link::authorize(&self.api, &self.verifier, permit).await?;
                self.link.set(link).map_err(|_| "Already authorized")?;
                Ok(self.status())
            }
            operation => {
                let link = self
                    .link
                    .get()
                    .ok_or("Run remote_connect and supply the permit with connect --authorize")?;
                self.tasks.run(link, operation).await
            }
        }
    }

    async fn respond(&self, mut stream: UnixStream) -> Result<()> {
        let request: Request = timeout(Duration::from_secs(5), async {
            let size = stream.read_u32().await?;
            if size > 2 * 1024 * 1024 {
                return Err("Invalid request size".into());
            }
            let mut bytes = vec![0; size as usize];
            stream.read_exact(&mut bytes).await?;
            Ok::<_, Box<dyn std::error::Error + Send + Sync>>(serde_json::from_slice(&bytes)?)
        })
        .await??;
        let stop = matches!(request, Request::Run(Command::Disconnect { .. }));
        let response = if stop {
            Ok(json!({"disconnected":self.name}))
        } else if let (Some(link), Some((op, target))) = (self.link.get(), request.viewer()) {
            let (mut input, mut output) = stream.split();
            // Dropping a local viewer must also close its remote subscription.
            tokio::select! {
                _ = input.read_u8() => return Ok(()),
                result = interactive::attach(link, op, target, &mut output) => result.map_err(|e| e.to_string()),
            }
        } else {
            self.handle(request).await.map_err(|err| err.to_string())
        };
        write_reply(&mut stream, response).await?;
        stream.shutdown().await?;
        if stop {
            self.stop.cancel()
        }
        Ok(())
    }
}

async fn serve(name: &str, path: &Path, api: &str) -> Result<()> {
    let url = url::Url::parse(api)?;
    if !(url.scheme() == "https" || (url.scheme() == "http" && url.host_str() == Some("127.0.0.1")))
        || url.path() != "/"
        || url.query().is_some()
        || url.fragment().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return Err("Expected a secure API origin".into());
    }
    if let Err(e) = UnixStream::connect(path).await
        && e.kind() == std::io::ErrorKind::ConnectionRefused
    {
        fs::remove_file(path)?;
    }
    let listener =
        UnixListener::bind(path).map_err(|err| -> Box<dyn std::error::Error + Send + Sync> {
            if err.kind() == std::io::ErrorKind::PermissionDenied {
                sandbox_access_error("socket", path, &err).into()
            } else {
                err.into()
            }
        })?;
    let worker = Arc::new(Worker {
        name: name.to_owned(),
        api: url.join("/api/mcp/remote/ticket")?.to_string(),
        verifier: format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple()),
        link: OnceCell::new(),
        tasks: Default::default(),
        stop: CancellationToken::new(),
    });
    println!("{}", worker.status());
    let pending = chrono::Utc::now().timestamp() + 300;
    loop {
        let deadline = worker.link.get().map_or(pending, |l| l.expires_at);
        if chrono::Utc::now().timestamp() >= deadline {
            break;
        }
        tokio::select! {
            accepted=listener.accept()=>{
                let (stream,_)=accepted?;
                let owner=Arc::clone(&worker);
                tokio::spawn(async move {let _=owner.respond(stream).await;});
            }
            ()=worker.stop.cancelled()=>break,
            ()=tokio::time::sleep(Duration::from_secs(1))=>{}
        }
    }
    fs::remove_file(path)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn ensure_directory_creates_missing_private_directory() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path().join(".okou-dialers");

        let resolved = ensure_directory(&dir).unwrap();
        assert_eq!(resolved, dir);

        let meta = fs::symlink_metadata(&dir).unwrap();
        assert!(meta.is_dir());
        assert_eq!(meta.mode() & 0o077, 0);
    }

    #[test]
    fn ensure_directory_reuses_existing_directory_under_readonly_parent() {
        let temp = tempfile::tempdir().unwrap();
        let parent = temp.path().join("home");
        let dir = parent.join(".okou-dialers");
        fs::create_dir_all(&parent).unwrap();
        fs::DirBuilder::new().mode(0o700).create(&dir).unwrap();
        fs::set_permissions(&parent, fs::Permissions::from_mode(0o500)).unwrap();

        let result = ensure_directory(&dir);
        fs::set_permissions(&parent, fs::Permissions::from_mode(0o700)).unwrap();

        assert_eq!(result.unwrap(), dir);
    }

    #[test]
    fn ensure_directory_rejects_non_directory_and_loose_permissions() {
        let temp = tempfile::tempdir().unwrap();

        let file = temp.path().join("as-file");
        fs::write(&file, b"not-a-dir").unwrap();
        let file_err = ensure_directory(&file).unwrap_err().to_string();
        assert_eq!(file_err, "Dialer directory must be private to this user");

        let loose = temp.path().join("loose-dir");
        fs::create_dir(&loose).unwrap();
        fs::set_permissions(&loose, fs::Permissions::from_mode(0o755)).unwrap();
        let loose_err = ensure_directory(&loose).unwrap_err().to_string();
        assert_eq!(loose_err, "Dialer directory must be private to this user");
    }

    #[test]
    fn ensure_directory_reports_sandbox_hint_on_permission_denied() {
        if nix::unistd::geteuid().as_raw() == 0 {
            return;
        }
        let temp = tempfile::tempdir().unwrap();
        let parent = temp.path().join("locked");
        let dir = parent.join(".okou-dialers");
        fs::create_dir(&parent).unwrap();
        fs::DirBuilder::new().mode(0o700).create(&dir).unwrap();
        fs::set_permissions(&parent, fs::Permissions::from_mode(0o000)).unwrap();

        let err = ensure_directory(&dir).unwrap_err().to_string();
        fs::set_permissions(&parent, fs::Permissions::from_mode(0o700)).unwrap();

        assert!(err.contains("Cannot access dialer directory"), "{err}");
        assert!(err.contains("~/.okou-dialers"), "{err}");
        assert!(err.contains("sandbox"), "{err}");
        assert!(!err.contains("File exists"), "{err}");
    }
}
