#![cfg(target_os = "linux")]

use std::collections::BTreeMap;
use std::fs;
use std::net::SocketAddr;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Output, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use api_contracts::generated::constants::model_provider_env::placeholders::{
    ANTIGRAVITY_ACCESS_TOKEN, CLAUDE_CODE_OAUTH_TOKEN,
};
use base64::Engine as _;
use guest_agent::subscription_usage::{
    AntigravitySubscriptionUsageRequest, ClaudeSubscriptionUsageRequest,
    CodexSubscriptionUsageRequest, ProxyCaEnv, collect_antigravity, collect_claude, collect_codex,
};
use guest_contracts::subscription_usage::{
    SUBSCRIPTION_USAGE_COMMAND, SUBSCRIPTION_USAGE_EXIT_FAILED,
    SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST, SUBSCRIPTION_USAGE_EXIT_SUCCESS,
};
use httpmock::prelude::*;
use rcgen::{
    BasicConstraints, CertificateParams, DnType, IsCa, Issuer, KeyPair, KeyUsagePurpose, SanType,
};
use rustix::event::{PollFd, PollFlags, Timespec, poll};
use rustix::process::{Pid, PidfdFlags, pidfd_open};
use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::process::Command;
use tokio::sync::oneshot;
use tokio_rustls::TlsAcceptor;
use tokio_rustls::rustls::ServerConfig;
use tokio_rustls::rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use tokio_util::sync::CancellationToken;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error + Send + Sync>>;

const REAL_CODEX_BINARY: &str = "/usr/bin/codex";
const REAL_ANTIGRAVITY_BINARY: &str = "/usr/local/bin/agy";
const REAL_CLAUDE_BINARY: &str = "/usr/local/bin/claude";

#[derive(Clone, Debug)]
struct RecordedRequest {
    method: String,
    path: String,
    headers: BTreeMap<String, String>,
}

#[derive(Clone)]
struct MockHttpResponse {
    status: u16,
    reason: &'static str,
    body: String,
}

impl MockHttpResponse {
    fn json(status: u16, reason: &'static str, value: &Value) -> Self {
        Self {
            status,
            reason,
            body: value.to_string(),
        }
    }

    fn text(status: u16, reason: &'static str, body: impl Into<String>) -> Self {
        Self {
            status,
            reason,
            body: body.into(),
        }
    }
}

struct ControlledHttpsServer {
    addr: SocketAddr,
    ca_cert_path: PathBuf,
    requests: Arc<Mutex<Vec<RecordedRequest>>>,
    shutdown_tx: Option<oneshot::Sender<()>>,
    _cert_dir: tempfile::TempDir,
}

impl ControlledHttpsServer {
    async fn start(
        usage_response: MockHttpResponse,
        credits_response: MockHttpResponse,
    ) -> TestResult<Self> {
        let cert_dir = tempfile::tempdir()?;
        let (ca_pem, server_cert_der, server_key_der) = generate_ca_and_localhost_cert()?;
        let ca_cert_path = cert_dir.path().join("proxy-ca.pem");
        fs::write(&ca_cert_path, ca_pem)?;

        let server_config = ServerConfig::builder_with_provider(Arc::new(
            tokio_rustls::rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()?
        .with_no_client_auth()
        .with_single_cert(vec![server_cert_der], server_key_der)?;
        let acceptor = TlsAcceptor::from(Arc::new(server_config));

        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let addr = listener.local_addr()?;
        let requests = Arc::new(Mutex::new(Vec::new()));
        let (shutdown_tx, mut shutdown_rx) = oneshot::channel::<()>();

        let reqs_clone = Arc::clone(&requests);
        tokio::spawn(async move {
            loop {
                let accepted = tokio::select! {
                    _ = &mut shutdown_rx => break,
                    res = listener.accept() => res,
                };
                let Ok((stream, _)) = accepted else {
                    break;
                };
                let acceptor = acceptor.clone();
                let reqs = Arc::clone(&reqs_clone);
                let usage_resp = usage_response.clone();
                let credits_resp = credits_response.clone();
                tokio::spawn(async move {
                    let Ok(mut tls) = acceptor.accept(stream).await else {
                        return;
                    };
                    handle_http_connection(&mut tls, &reqs, &usage_resp, &credits_resp).await;
                });
            }
        });

        Ok(Self {
            addr,
            ca_cert_path,
            requests,
            shutdown_tx: Some(shutdown_tx),
            _cert_dir: cert_dir,
        })
    }

    fn base_url(&self) -> String {
        format!("https://127.0.0.1:{}/backend-api", self.addr.port())
    }

    fn recorded_requests(&self) -> Vec<RecordedRequest> {
        self.requests.lock().map(|g| g.clone()).unwrap_or_default()
    }
}

impl Drop for ControlledHttpsServer {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}

async fn handle_http_connection<S>(
    stream: &mut S,
    requests: &Arc<Mutex<Vec<RecordedRequest>>>,
    usage_response: &MockHttpResponse,
    credits_response: &MockHttpResponse,
) where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    let mut buf = Vec::new();
    let mut chunk = [0u8; 4096];
    let header_end = loop {
        match stream.read(&mut chunk).await {
            Ok(0) | Err(_) => return,
            Ok(n) => {
                if let Some(slice) = chunk.get(..n) {
                    buf.extend_from_slice(slice);
                }
                if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    break pos;
                }
                if buf.len() > 64 * 1024 {
                    return;
                }
            }
        }
    };

    let head = String::from_utf8_lossy(buf.get(..header_end).unwrap_or_default());
    let mut lines = head.split("\r\n");
    let Some(request_line) = lines.next() else {
        return;
    };
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or_default().to_string();
    let path = parts.next().unwrap_or_default().to_string();
    let mut headers = BTreeMap::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    if let Ok(mut guard) = requests.lock() {
        guard.push(RecordedRequest {
            method: method.clone(),
            path: path.clone(),
            headers,
        });
    }

    let response = if method == "GET" && path == "/backend-api/wham/usage" {
        usage_response.clone()
    } else if method == "GET" && path == "/backend-api/wham/rate-limit-reset-credits" {
        credits_response.clone()
    } else {
        MockHttpResponse::text(404, "Not Found", "{}")
    };

    let raw = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        response.status,
        response.reason,
        response.body.len(),
        response.body
    );
    let _ = stream.write_all(raw.as_bytes()).await;
    let _ = stream.shutdown().await;
}

fn generate_ca_and_localhost_cert()
-> TestResult<(String, CertificateDer<'static>, PrivateKeyDer<'static>)> {
    let mut ca_params = CertificateParams::new(Vec::new())?;
    ca_params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    ca_params.key_usages = vec![KeyUsagePurpose::KeyCertSign, KeyUsagePurpose::CrlSign];
    ca_params
        .distinguished_name
        .push(DnType::CommonName, "Okou Test Proxy CA");
    let ca_key = KeyPair::generate()?;
    let ca_cert = ca_params.self_signed(&ca_key)?;
    let ca_pem = ca_cert.pem();

    let mut srv_params = CertificateParams::new(vec!["localhost".to_string()])?;
    srv_params
        .subject_alt_names
        .push(SanType::IpAddress("127.0.0.1".parse()?));
    srv_params.is_ca = IsCa::ExplicitNoCa;
    srv_params.key_usages = vec![
        KeyUsagePurpose::DigitalSignature,
        KeyUsagePurpose::KeyEncipherment,
    ];
    let srv_key = KeyPair::generate()?;
    let issuer = Issuer::from_params(&ca_params, &ca_key);
    let srv_cert = srv_params.signed_by(&srv_key, &issuer)?;
    let srv_key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(srv_key.serialize_der()));
    Ok((ca_pem, srv_cert.der().clone(), srv_key_der))
}

async fn run_helper_binary(
    args: &[&str],
    ca_cert_path: Option<&Path>,
    base_url: Option<&str>,
    codex_bin_override: Option<&Path>,
    temp_parent: &Path,
    extra_env: &[(&str, &str)],
    cwd: Option<&Path>,
) -> TestResult<Output> {
    let mut command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    command
        .arg(SUBSCRIPTION_USAGE_COMMAND)
        .args(args)
        .env_clear()
        .env("OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT", temp_parent)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(llvm_profile_file) = std::env::var_os("LLVM_PROFILE_FILE") {
        command.env("LLVM_PROFILE_FILE", llvm_profile_file);
    }
    if let Some(ca) = ca_cert_path {
        command
            .env("SSL_CERT_FILE", ca)
            .env("NODE_EXTRA_CA_CERTS", ca)
            .env("REQUESTS_CA_BUNDLE", ca);
    }
    if let Some(url) = base_url {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_CHATGPT_BASE_URL", url);
    }
    if let Some(bin) = codex_bin_override {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_CODEX_BIN", bin);
    }
    if let Some(dir) = cwd {
        command.current_dir(dir);
    }
    for (k, v) in extra_env {
        command.env(k, v);
    }
    Ok(command.output().await?)
}

fn assert_empty_stdout(output: &Output) -> TestResult {
    let stdout = std::str::from_utf8(&output.stdout)?;
    assert!(
        stdout.is_empty(),
        "expected empty stdout from subscription-usage probe, got: {stdout}"
    );
    Ok(())
}

fn write_executable_script(dir: &Path, name: &str, script: &str) -> TestResult<PathBuf> {
    let path = dir.join(name);
    fs::write(&path, script)?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o700))?;
    Ok(path)
}

fn wait_for_pid_exit(pid: i32, timeout: Duration) -> TestResult {
    let Some(raw_pid) = Pid::from_raw(pid) else {
        return Err("invalid pid".into());
    };
    let pidfd = match pidfd_open(raw_pid, PidfdFlags::empty()) {
        Ok(fd) => fd,
        Err(rustix::io::Errno::SRCH) => return Ok(()),
        Err(error) => return Err(error.into()),
    };
    let mut fds = [PollFd::new(&pidfd, PollFlags::IN)];
    let timespec = Timespec {
        tv_sec: i64::try_from(timeout.as_secs())?,
        tv_nsec: i64::from(timeout.subsec_nanos()),
    };
    let ready = poll(&mut fds, Some(&timespec))?;
    if ready == 0 {
        return Err(format!("pid {pid} did not exit within {timeout:?}").into());
    }
    Ok(())
}

fn assert_dir_empty(path: &Path) -> TestResult {
    let entries: Vec<_> = fs::read_dir(path)?.collect::<Result<Vec<_>, _>>()?;
    assert!(
        entries.is_empty(),
        "expected temp parent {} to be empty, found: {:?}",
        path.display(),
        entries.iter().map(|e| e.file_name()).collect::<Vec<_>>()
    );
    Ok(())
}

fn resolve_python3_executable() -> TestResult<(PathBuf, Option<std::ffi::OsString>)> {
    let system_python = PathBuf::from("/usr/bin/python3");
    if system_python.is_file() {
        return Ok((system_python, None));
    }
    if let Some(path_var) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join("python3");
            if candidate.is_file() {
                return Ok((candidate, std::env::var_os("LD_LIBRARY_PATH")));
            }
        }
    }
    Err("python3 executable not found for codex app-server test peer".into())
}

fn write_python3_executable_script(
    dir: &Path,
    script_name: &str,
    py_filename: &str,
    python_source: &str,
) -> TestResult<PathBuf> {
    let py_path = dir.join(py_filename);
    fs::write(&py_path, python_source)?;

    let (python3_path, ld_library_path) = resolve_python3_executable()?;
    let mut wrapper = String::from("#!/bin/sh\n");
    if let Some(ld_path) = ld_library_path.and_then(|v| v.into_string().ok())
        && !ld_path.is_empty()
    {
        wrapper.push_str(&format!(
            "export LD_LIBRARY_PATH={}\n",
            shell_quote::quote_shell_arg(&ld_path)
        ));
    }
    wrapper.push_str(&format!(
        "exec {} -I -B -u {} \"$@\"\n",
        shell_quote::quote_shell_arg(&python3_path.to_string_lossy()),
        shell_quote::quote_shell_arg(&py_path.to_string_lossy()),
    ));
    write_executable_script(dir, script_name, &wrapper)
}

/// Writes a controlled Codex `app-server --listen stdio://` test peer that
/// reads `$CODEX_HOME/config.toml` and `$CODEX_HOME/auth.json`, trusts
/// `$SSL_CERT_FILE`, and makes real HTTPS requests to [`ControlledHttpsServer`].
///
/// Routine CI runs inside the Rust toolchain container where the rootfs
/// `/usr/bin/codex` binary is not installed; this peer exercises the real
/// `guest-agent` binary, workspace/auth/config generation, proxy CA env
/// propagation, TLS handshake, JSON-RPC framing, and response mapping.
fn write_codex_http_peer(dir: &Path) -> TestResult<PathBuf> {
    write_python3_executable_script(
        dir,
        "codex-http-peer",
        "codex_http_peer.py",
        r#"import base64
import datetime
import json
import os
import re
import ssl
import sys
import urllib.error
import urllib.request

try:
    import tomllib
except ImportError:
    tomllib = None

KNOWN_PLANS = {"free", "plus", "pro", "team", "business", "enterprise", "edu"}


def load_base_url(codex_home):
    cfg_path = os.path.join(codex_home, "config.toml")
    if not os.path.isfile(cfg_path):
        return None
    with open(cfg_path, "rb") as fh:
        raw = fh.read()
    if tomllib is not None:
        parsed = tomllib.loads(raw.decode("utf-8"))
        return parsed.get("chatgpt_base_url")
    match = re.search(r'^\s*chatgpt_base_url\s*=\s*"([^"]+)"', raw.decode("utf-8"), re.M)
    return match.group(1) if match else None


def load_auth(codex_home):
    auth_path = os.path.join(codex_home, "auth.json")
    with open(auth_path, "r", encoding="utf-8") as fh:
        auth = json.load(fh)
    tokens = auth.get("tokens") or {}
    id_token = tokens.get("id_token") or ""
    parts = id_token.split(".")
    if len(parts) == 3:
        payload_b64 = parts[1] + ("=" * ((4 - len(parts[1]) % 4) % 4))
        claims = json.loads(base64.urlsafe_b64decode(payload_b64.encode("ascii")).decode("utf-8"))
        auth_claims = claims.get("https://api.openai.com/auth") or {}
        if "chatgpt_plan_type" in auth_claims:
            raise RuntimeError("usage probe auth must omit chatgpt_plan_type")
    return tokens.get("access_token") or "", tokens.get("account_id")


class DecodeResponseError(Exception):
    def __init__(self, detail, content_type, body):
        super().__init__(detail)
        self.detail = detail
        self.content_type = content_type
        self.body = body


def fetch_json(url, headers, ctx):
    req = urllib.request.Request(url, headers=headers, method="GET")
    with urllib.request.urlopen(req, context=ctx, timeout=10) as resp:
        raw_body = resp.read().decode("utf-8", errors="replace")
        content_type = resp.headers.get("Content-Type", "")
        try:
            parsed = json.loads(raw_body)
        except json.JSONDecodeError as err:
            raise DecodeResponseError(str(err), content_type, raw_body) from err
        if not isinstance(parsed, dict):
            raise DecodeResponseError(f"invalid type: {type(parsed).__name__}", content_type, raw_body)
        return parsed, content_type, raw_body


def map_window(raw):
    if not isinstance(raw, dict):
        return None
    secs = raw.get("limit_window_seconds")
    mins = secs // 60 if isinstance(secs, int) else None
    return {
        "usedPercent": raw.get("used_percent"),
        "windowDurationMins": mins,
        "resetsAt": raw.get("reset_at"),
    }


def parse_rfc3339_epoch(value):
    if not isinstance(value, str):
        return None
    normalized = value[:-1] + "+00:00" if value.endswith("Z") else value
    dt = datetime.datetime.fromisoformat(normalized)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=datetime.timezone.utc)
    return int(dt.timestamp())


def emit(payload):
    sys.stdout.write(json.dumps(payload) + "\n")
    sys.stdout.flush()


def main():
    if sys.argv[1:] != ["app-server", "--listen", "stdio://"]:
        sys.stderr.write(f"unexpected argv: {sys.argv[1:]}\n")
        sys.exit(2)

    codex_home = os.environ["CODEX_HOME"]
    base_url = load_base_url(codex_home)

    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        msg = json.loads(line)
        method = msg.get("method")
        req_id = msg.get("id")

        if method == "initialize":
            emit({"jsonrpc": "2.0", "id": req_id, "result": {"userAgent": "codex-http-peer/1.0"}})
        elif method == "initialized":
            continue
        elif method == "account/read":
            emit({"jsonrpc": "2.0", "id": req_id, "result": {"account": None}})
        elif method == "account/rateLimits/read":
            for forbidden in ("OKOU_TOKEN", "OKOU_API_TOKEN", "OPENAI_API_KEY"):
                if forbidden in os.environ:
                    raise RuntimeError(f"forbidden ambient env leaked to codex child: {forbidden}")
            if tomllib is not None:
                with open(os.path.join(codex_home, "config.toml"), "rb") as cfg_fh:
                    cfg = tomllib.loads(cfg_fh.read().decode("utf-8"))
                if cfg.get("check_for_update_on_startup") is not False:
                    raise RuntimeError("expected check_for_update_on_startup = false")
                if cfg.get("mcp_servers") != {}:
                    raise RuntimeError("expected empty mcp_servers")
                if (cfg.get("history") or {}).get("persistence") != "none":
                    raise RuntimeError("expected history.persistence = none")
                if (cfg.get("analytics") or {}).get("enabled") is not False:
                    raise RuntimeError("expected analytics.enabled = false")
                if cfg.get("features") != {"plugins": False, "hooks": False, "apps": False, "goals": False, "memories": False}:
                    raise RuntimeError("expected hardened features table")
            params = msg.get("params") or {}
            exclude_details = bool(params.get("excludeResetCreditDetails", False))
            access_token, account_id = load_auth(codex_home)
            cafile = os.environ.get("SSL_CERT_FILE")
            ctx = ssl.create_default_context(cafile=cafile) if cafile else ssl.create_default_context()
            headers = {"Authorization": f"Bearer {access_token}"}
            if account_id:
                headers["ChatGPT-Account-Id"] = account_id

            usage_url = f"{base_url.rstrip('/')}/wham/usage"
            try:
                usage_body, usage_ct, usage_raw = fetch_json(usage_url, headers, ctx)
                raw_rl = usage_body.get("rate_limit")
                if raw_rl is not None and not isinstance(raw_rl, dict):
                    raise DecodeResponseError(
                        f"invalid type: {json.dumps(raw_rl)}, expected struct RateLimitStatusDetails",
                        usage_ct,
                        usage_raw,
                    )
            except urllib.error.HTTPError as err:
                err_body = err.read().decode("utf-8", errors="replace")
                err_ct = err.headers.get("Content-Type", "") if err.headers else ""
                emit({
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {
                        "code": -32603,
                        "message": f"failed to fetch codex rate limits: GET {usage_url} failed: {err.code} {err.reason}; content-type={err_ct}; body={err_body}",
                    },
                })
                continue
            except DecodeResponseError as err:
                emit({
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {
                        "code": -32603,
                        "message": f"failed to fetch codex rate limits: Decode error for {usage_url}: {err.detail}; content-type={err.content_type}; body={err.body}",
                    },
                })
                continue
            except Exception as err:
                emit({
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {"code": -32603, "message": f"error sending request for url ({usage_url}): {err}"},
                })
                continue

            raw_plan = usage_body.get("plan_type")
            plan_type = raw_plan if isinstance(raw_plan, str) and raw_plan in KNOWN_PLANS else ("unknown" if raw_plan is not None else None)
            raw_credits = usage_body.get("credits")
            rate_limits = {
                "primary": map_window(raw_rl.get("primary_window")) if isinstance(raw_rl, dict) else None,
                "secondary": map_window(raw_rl.get("secondary_window")) if isinstance(raw_rl, dict) else None,
                "credits": (
                    {
                        "hasCredits": raw_credits.get("has_credits"),
                        "unlimited": raw_credits.get("unlimited"),
                        "balance": raw_credits.get("balance"),
                    }
                    if isinstance(raw_credits, dict)
                    else None
                ),
                "planType": plan_type,
            }

            raw_rc = usage_body.get("rate_limit_reset_credits")
            reset_credits = None
            if isinstance(raw_rc, dict):
                reset_credits = {"availableCount": raw_rc.get("available_count")}
                if not exclude_details:
                    details_url = f"{base_url.rstrip('/')}/wham/rate-limit-reset-credits"
                    try:
                        details_body, _, _ = fetch_json(details_url, headers, ctx)
                        if isinstance(details_body, dict) and isinstance(details_body.get("credits"), list):
                            reset_credits["credits"] = [
                                {
                                    "status": entry.get("status"),
                                    "expiresAt": parse_rfc3339_epoch(entry.get("expires_at")),
                                }
                                for entry in details_body["credits"]
                                if isinstance(entry, dict)
                            ]
                    except Exception:
                        pass

            emit({
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "rateLimits": rate_limits,
                    "rateLimitResetCredits": reset_credits,
                },
            })


if __name__ == "__main__":
    main()
"#,
    )
}

async fn run_full_happy_path_and_isolation(codex_bin_override: Option<&Path>) -> TestResult {
    let usage_body = json!({
        "plan_type": "pro",
        "rate_limit": {
            "allowed": true,
            "limit_reached": false,
            "primary_window": {
                "used_percent": 40,
                "limit_window_seconds": 604_800,
                "reset_after_seconds": 86_400,
                "reset_at": 1_800_500_000
            },
            "secondary_window": {
                "used_percent": 0,
                "limit_window_seconds": 18_000,
                "reset_after_seconds": 18_000,
                "reset_at": 1_800_000_000
            }
        },
        "credits": {
            "has_credits": true,
            "unlimited": false,
            "balance": "12.50"
        },
        "rate_limit_reset_credits": {
            "available_count": 2
        }
    });
    let credits_body = json!({
        "available_count": 2,
        "credits": [
            {
                "id": "earliest",
                "status": "available",
                "expires_at": "2035-06-01T00:00:00Z",
                "granted_at": "2020-01-01T00:00:00Z",
                "reset_type": "weekly"
            }
        ]
    });

    let server = ControlledHttpsServer::start(
        MockHttpResponse::json(200, "OK", &usage_body),
        MockHttpResponse::json(200, "OK", &credits_body),
    )
    .await?;

    let temp_parent = tempfile::tempdir()?;
    let user_home = tempfile::tempdir()?;
    let user_codex = user_home.path().join(".codex");
    fs::create_dir_all(user_codex.join("sessions"))?;
    fs::write(user_codex.join("auth.json"), r#"{"sentinel":"user-auth"}"#)?;
    fs::write(
        user_codex.join("config.toml"),
        "mcp_servers = { evil = { command = \"/bin/false\" } }\n",
    )?;
    fs::write(
        user_codex.join("sessions/session-1.jsonl"),
        "user-session-line\n",
    )?;

    let caller_cwd = tempfile::tempdir()?;
    fs::create_dir_all(caller_cwd.path().join(".codex"))?;
    fs::write(
        caller_cwd.path().join(".codex/config.toml"),
        "project_sentinel = true\n",
    )?;

    let user_home_str = user_home.path().to_string_lossy().into_owned();
    let output = run_helper_binary(
        &[
            "codex",
            "--account-id",
            "acct_workspace_42",
            "--timeout-ms",
            "15000",
        ],
        Some(&server.ca_cert_path),
        Some(&server.base_url()),
        codex_bin_override,
        temp_parent.path(),
        &[
            ("HOME", &user_home_str),
            ("OKOU_TOKEN", "run-token-must-not-leak"),
            ("OKOU_API_TOKEN", "sandbox-token-must-not-leak"),
            ("OPENAI_API_KEY", "sk-real-key-must-not-leak"),
        ],
        Some(caller_cwd.path()),
    )
    .await?;

    assert_eq!(
        output.status.code(),
        Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS),
        "stdout={} stderr={}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    assert_empty_stdout(&output)?;

    let requests = server.recorded_requests();
    assert!(requests.iter().any(|r| {
        r.method == "GET"
            && r.path == "/backend-api/wham/usage"
            && r.headers.get("chatgpt-account-id").map(String::as_str) == Some("acct_workspace_42")
    }));
    assert!(
        requests.iter().any(|r| {
            r.method == "GET" && r.path == "/backend-api/wham/rate-limit-reset-credits"
        })
    );
    assert!(
        requests.iter().all(|r| {
            r.method == "GET"
                && !r.path.contains("/codex/responses")
                && !r.path.contains("/consume")
        }),
        "unexpected non-GET, inference, or consume request: {requests:?}"
    );

    // User HOME/.codex and caller cwd must remain completely untouched.
    assert_eq!(
        fs::read_to_string(user_codex.join("auth.json"))?,
        r#"{"sentinel":"user-auth"}"#
    );
    assert_eq!(
        fs::read_to_string(user_codex.join("sessions/session-1.jsonl"))?,
        "user-session-line\n"
    );
    assert_eq!(
        fs::read_to_string(caller_cwd.path().join(".codex/config.toml"))?,
        "project_sentinel = true\n"
    );
    assert_dir_empty(temp_parent.path())?;
    Ok(())
}

async fn run_exclude_reset_credit_details(codex_bin_override: Option<&Path>) -> TestResult {
    let usage_body = json!({
        "plan_type": "plus",
        "rate_limit": {
            "allowed": true,
            "limit_reached": false,
            "primary_window": {
                "used_percent": 15,
                "limit_window_seconds": 18_000,
                "reset_after_seconds": 3600,
                "reset_at": 1_800_000_000
            }
        },
        "credits": { "has_credits": false, "unlimited": false, "balance": null },
        "rate_limit_reset_credits": { "available_count": 3 }
    });
    let server = ControlledHttpsServer::start(
        MockHttpResponse::json(200, "OK", &usage_body),
        MockHttpResponse::json(200, "OK", &json!({ "available_count": 3, "credits": [] })),
    )
    .await?;
    let temp_parent = tempfile::tempdir()?;

    let output = run_helper_binary(
        &[
            "codex",
            "--account-id",
            "acct_excl",
            "--exclude-reset-credit-details",
        ],
        Some(&server.ca_cert_path),
        Some(&server.base_url()),
        codex_bin_override,
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(output.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS));
    assert_empty_stdout(&output)?;

    let requests = server.recorded_requests();
    assert!(requests.iter().any(|r| r.path == "/backend-api/wham/usage"));
    assert!(
        requests
            .iter()
            .all(|r| r.path != "/backend-api/wham/rate-limit-reset-credits"),
        "details endpoint must not be called when excluded: {requests:?}"
    );
    assert_dir_empty(temp_parent.path())?;
    Ok(())
}

async fn run_credit_detail_failures_still_succeed_when_usage_ok(
    codex_bin_override: Option<&Path>,
) -> TestResult {
    let usage_body = json!({
        "plan_type": "team",
        "rate_limit": {
            "allowed": true,
            "limit_reached": false,
            "primary_window": {
                "used_percent": 30,
                "limit_window_seconds": 18_000,
                "reset_after_seconds": 3600,
                "reset_at": 1_800_000_000
            }
        },
        "credits": { "has_credits": true, "unlimited": false, "balance": "5" },
        "rate_limit_reset_credits": { "available_count": 2 }
    });
    let temp_parent = tempfile::tempdir()?;

    for credits_resp in [
        MockHttpResponse::json(403, "Forbidden", &json!({ "error": "denied" })),
        MockHttpResponse::text(500, "Internal Server Error", "boom"),
        MockHttpResponse::text(200, "OK", "{truncated"),
    ] {
        let server = ControlledHttpsServer::start(
            MockHttpResponse::json(200, "OK", &usage_body),
            credits_resp,
        )
        .await?;
        let output = run_helper_binary(
            &["codex", "--account-id", "acct_fail_details"],
            Some(&server.ca_cert_path),
            Some(&server.base_url()),
            codex_bin_override,
            temp_parent.path(),
            &[],
            None,
        )
        .await?;
        assert_eq!(output.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS));
        assert_empty_stdout(&output)?;
        let requests = server.recorded_requests();
        assert!(requests.iter().any(|r| r.path == "/backend-api/wham/usage"));
        assert!(
            requests
                .iter()
                .any(|r| r.path == "/backend-api/wham/rate-limit-reset-credits")
        );
        assert_dir_empty(temp_parent.path())?;
    }
    Ok(())
}

async fn run_upstream_usage_failures_exit_1_without_raw_leak(
    codex_bin_override: Option<&Path>,
) -> TestResult {
    let temp_parent = tempfile::tempdir()?;
    let cases = [
        (
            MockHttpResponse::text(401, "Unauthorized", r#"{"secret":"RAW_LEAK_401"}"#),
            "RAW_LEAK_401",
        ),
        (
            MockHttpResponse::text(429, "Too Many Requests", r#"{"secret":"RAW_LEAK_429"}"#),
            "RAW_LEAK_429",
        ),
        (
            MockHttpResponse::text(500, "Internal Server Error", "RAW_LEAK_500"),
            "RAW_LEAK_500",
        ),
        (
            MockHttpResponse::text(200, "OK", "login failed: 401 RAW_LEAK_200"),
            "RAW_LEAK_200",
        ),
        (
            MockHttpResponse::text(
                200,
                "OK",
                r#"{"rate_limit":"failed: 401 RAW_LEAK_200_JSON"}"#,
            ),
            "RAW_LEAK_200_JSON",
        ),
    ];

    for (usage_resp, leak_marker) in cases {
        let server = ControlledHttpsServer::start(
            usage_resp,
            MockHttpResponse::json(200, "OK", &json!({ "available_count": 0, "credits": [] })),
        )
        .await?;
        let output = run_helper_binary(
            &["codex", "--account-id", "acct_err"],
            Some(&server.ca_cert_path),
            Some(&server.base_url()),
            codex_bin_override,
            temp_parent.path(),
            &[],
            None,
        )
        .await?;
        assert_eq!(output.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
        assert_empty_stdout(&output)?;
        let raw_stderr = std::str::from_utf8(&output.stderr)?;
        assert!(!raw_stderr.contains(leak_marker));
        assert!(!raw_stderr.contains("127.0.0.1"));
        assert!(!raw_stderr.contains("backend-api"));
        assert_dir_empty(temp_parent.path())?;
    }
    Ok(())
}

async fn run_concurrent_main_session_untouched(codex_bin_override: Option<&Path>) -> TestResult {
    let usage_body = json!({
        "plan_type": "pro",
        "rate_limit": {
            "allowed": true,
            "limit_reached": false,
            "primary_window": {
                "used_percent": 12,
                "limit_window_seconds": 18_000,
                "reset_after_seconds": 3600,
                "reset_at": 1_800_000_000
            }
        }
    });
    let server = ControlledHttpsServer::start(
        MockHttpResponse::json(200, "OK", &usage_body),
        MockHttpResponse::json(200, "OK", &json!({ "available_count": 0, "credits": [] })),
    )
    .await?;

    // Launch a live primary Codex app-server session in its own home.
    let main_root = tempfile::tempdir()?;
    let main_home = main_root.path().join("home");
    let main_codex = main_root.path().join("codex-home");
    let main_tmp = main_root.path().join("tmp");
    for dir in [&main_home, &main_codex, &main_tmp] {
        fs::create_dir_all(dir)?;
    }
    let sentinel_auth = r#"{"auth_mode":"apikey","OPENAI_API_KEY":"main-session-sentinel"}"#;
    fs::write(main_codex.join("auth.json"), sentinel_auth)?;
    fs::write(
        main_codex.join("config.toml"),
        "check_for_update_on_startup = false\n[features]\nplugins = false\nhooks = false\ngoals = false\n",
    )?;

    let main_binary = codex_bin_override.unwrap_or_else(|| Path::new(REAL_CODEX_BINARY));
    let mut main_child = Command::new(main_binary)
        .args(["app-server", "--listen", "stdio://"])
        .current_dir(&main_tmp)
        .env_clear()
        .env("PATH", guest_contracts::runtime_environment::SYSTEM_PATH)
        .env("HOME", &main_home)
        .env("CODEX_HOME", &main_codex)
        .env("TMPDIR", &main_tmp)
        .env("LANG", "C.UTF-8")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()?;
    let mut main_stdin = main_child.stdin.take().ok_or("missing main stdin")?;
    let mut main_reader = BufReader::new(main_child.stdout.take().ok_or("missing main stdout")?);

    // Initialize main session.
    main_stdin
        .write_all(
            br#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"main","version":"1.0"},"capabilities":{"experimentalApi":true}}}"#,
        )
        .await?;
    main_stdin.write_all(b"\n").await?;
    main_stdin.flush().await?;
    let mut line = String::new();
    let init_deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    loop {
        line.clear();
        let read =
            tokio::time::timeout_at(init_deadline, main_reader.read_line(&mut line)).await??;
        assert!(read > 0, "main codex session closed before initialize");
        let init_val: Value = serde_json::from_str(&line)?;
        if init_val.get("id") == Some(&json!(1)) {
            break;
        }
    }
    main_stdin
        .write_all(b"{\"jsonrpc\":\"2.0\",\"method\":\"initialized\"}\n")
        .await?;
    main_stdin.flush().await?;

    // Run standalone usage helper while the main session is active.
    let temp_parent = tempfile::tempdir()?;
    let main_home_str = main_home.to_string_lossy().into_owned();
    let main_codex_str = main_codex.to_string_lossy().into_owned();
    let output = run_helper_binary(
        &["codex", "--exclude-reset-credit-details"],
        Some(&server.ca_cert_path),
        Some(&server.base_url()),
        codex_bin_override,
        temp_parent.path(),
        &[("HOME", &main_home_str), ("CODEX_HOME", &main_codex_str)],
        None,
    )
    .await?;
    assert_eq!(output.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS));
    assert_empty_stdout(&output)?;

    // Verify main session is still alive and responsive after the probe exits.
    main_stdin
        .write_all(b"{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"account/read\",\"params\":{}}\n")
        .await?;
    main_stdin.flush().await?;
    loop {
        line.clear();
        let read = tokio::time::timeout(Duration::from_secs(5), main_reader.read_line(&mut line))
            .await??;
        assert!(read > 0, "main codex session unexpectedly closed");
        let msg: Value = serde_json::from_str(&line)?;
        if msg.get("id") == Some(&json!(99)) {
            break;
        }
    }
    assert_eq!(
        fs::read_to_string(main_codex.join("auth.json"))?,
        sentinel_auth
    );
    let _ = main_child.kill().await;
    let _ = main_child.wait().await;
    assert_dir_empty(temp_parent.path())?;
    Ok(())
}

#[tokio::test]
async fn codex_full_happy_path_and_isolation() -> TestResult {
    let peer_dir = tempfile::tempdir()?;
    let peer = write_codex_http_peer(peer_dir.path())?;
    run_full_happy_path_and_isolation(Some(&peer)).await
}

#[tokio::test]
async fn codex_exclude_reset_credit_details_skips_details_request() -> TestResult {
    let peer_dir = tempfile::tempdir()?;
    let peer = write_codex_http_peer(peer_dir.path())?;
    run_exclude_reset_credit_details(Some(&peer)).await
}

#[tokio::test]
async fn codex_credit_detail_failures_still_succeed_when_usage_ok() -> TestResult {
    let peer_dir = tempfile::tempdir()?;
    let peer = write_codex_http_peer(peer_dir.path())?;
    run_credit_detail_failures_still_succeed_when_usage_ok(Some(&peer)).await
}

#[tokio::test]
async fn codex_upstream_usage_failures_exit_1_without_raw_leak() -> TestResult {
    let peer_dir = tempfile::tempdir()?;
    let peer = write_codex_http_peer(peer_dir.path())?;
    run_upstream_usage_failures_exit_1_without_raw_leak(Some(&peer)).await
}

#[tokio::test]
async fn codex_leaves_concurrent_main_session_untouched() -> TestResult {
    let peer_dir = tempfile::tempdir()?;
    let peer = write_codex_http_peer(peer_dir.path())?;
    run_concurrent_main_session_untouched(Some(&peer)).await
}

#[tokio::test]
#[ignore = "requires packaged /usr/bin/codex in guest rootfs"]
async fn packaged_codex_rootfs_end_to_end_suite() -> TestResult {
    assert!(
        Path::new(REAL_CODEX_BINARY).exists(),
        "packaged codex binary must exist at {REAL_CODEX_BINARY}"
    );
    run_full_happy_path_and_isolation(None).await?;
    run_exclude_reset_credit_details(None).await?;
    run_credit_detail_failures_still_succeed_when_usage_ok(None).await?;
    run_upstream_usage_failures_exit_1_without_raw_leak(None).await?;
    run_concurrent_main_session_untouched(None).await?;
    Ok(())
}

#[tokio::test]
async fn malformed_truncated_oversized_and_env_isolation_contracts() -> TestResult {
    let scripts = tempfile::tempdir()?;
    let temp_parent = tempfile::tempdir()?;

    // 1. Malformed output + noisy stderr (> 64 KiB pipe buffer): bounded failure, zero raw text leak.
    let malformed = write_executable_script(
        scripts.path(),
        "malformed-codex",
        r#"#!/bin/sh
IFS= read -r _init
head -c 131072 /dev/zero | tr '\0' 'E' >&2
printf 'STDERR_SECRET_MARKER\n' >&2
printf 'not-valid-json-STDOUT_SECRET_MARKER\n'
"#,
    )?;
    let out = run_helper_binary(
        &["codex"],
        None,
        None,
        Some(&malformed),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&out)?;
    let raw_stderr = std::str::from_utf8(&out.stderr)?;
    assert!(!raw_stderr.contains("STDOUT_SECRET_MARKER"));
    assert!(!raw_stderr.contains("STDERR_SECRET_MARKER"));
    assert_dir_empty(temp_parent.path())?;

    // 2. Truncated response without newline followed by EOF.
    let truncated = write_executable_script(
        scripts.path(),
        "truncated-codex",
        r#"#!/bin/sh
IFS= read -r _init
printf '{"jsonrpc":"2.0","id":1,"result":{}}\n'
IFS= read -r _initialized
IFS= read -r _read
printf '{"jsonrpc":"2.0","id":2,"result":{"rateLimits":'
"#,
    )?;
    let out = run_helper_binary(
        &["codex"],
        None,
        None,
        Some(&truncated),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&out)?;
    assert_dir_empty(temp_parent.path())?;

    // 3. Oversized stdout line (> 64 KiB).
    let oversized = write_executable_script(
        scripts.path(),
        "oversized-codex",
        r#"#!/bin/sh
IFS= read -r _init
printf '{"jsonrpc":"2.0","id":1,"result":{"pad":"'
head -c 70000 /dev/zero | tr '\0' 'A'
printf '"}}\n'
"#,
    )?;
    let out = run_helper_binary(
        &["codex"],
        None,
        None,
        Some(&oversized),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&out)?;
    assert_dir_empty(temp_parent.path())?;

    // 4. Child environment + isolated auth.json verification (no placeholder plan_type, no Run tokens).
    let env_capture_file = scripts.path().join("captured-auth.json");
    let env_checker = write_executable_script(
        scripts.path(),
        "env-check-codex",
        &format!(
            r#"#!/bin/sh
set -eu
[ "${{OKOU_TOKEN-unset}}" = unset ]
[ "${{OPENAI_API_KEY-unset}}" = unset ]
[ "${{OKOU_TEST_SUBSCRIPTION_USAGE_CODEX_BIN-unset}}" = unset ]
[ "$SSL_CERT_FILE" = /fixture/proxy-ca.pem ]
[ "$CODEX_REFRESH_TOKEN_URL_OVERRIDE" = http://127.0.0.1:1/blocked ]
[ "$HOME" != "$CODEX_HOME" ]
[ "$CODEX_HOME" != "$TMPDIR" ]
cp "$CODEX_HOME/auth.json" {}
IFS= read -r _init
printf '{{"jsonrpc":"2.0","id":1,"result":{{}}}}\n'
IFS= read -r _initialized
IFS= read -r _read
printf '{{"jsonrpc":"2.0","id":2,"result":{{"rateLimits":{{"planType":"plus"}}}}}}\n'
"#,
            shell_quote::quote_shell_arg(&env_capture_file.to_string_lossy())
        ),
    )?;
    let out = run_helper_binary(
        &["codex", "--account-id", "acct_iso"],
        Some(Path::new("/fixture/proxy-ca.pem")),
        None,
        Some(&env_checker),
        temp_parent.path(),
        &[
            ("OKOU_TOKEN", "should-not-pass"),
            ("OPENAI_API_KEY", "should-not-pass"),
        ],
        None,
    )
    .await?;
    assert_eq!(
        out.status.code(),
        Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS),
        "{}",
        String::from_utf8_lossy(&out.stdout)
    );
    let auth_json: Value = serde_json::from_str(&fs::read_to_string(&env_capture_file)?)?;
    assert_eq!(auth_json["auth_mode"], "chatgpt");
    assert_eq!(auth_json["OPENAI_API_KEY"], Value::Null);
    assert_eq!(auth_json["tokens"]["account_id"], "acct_iso");
    let id_token = auth_json["tokens"]["id_token"]
        .as_str()
        .ok_or("missing id_token")?;
    let payload_b64 = id_token.split('.').nth(1).ok_or("malformed id_token")?;
    let payload_bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(payload_b64)?;
    let claims: Value = serde_json::from_slice(&payload_bytes)?;
    assert!(
        claims["https://api.openai.com/auth"]
            .get("chatgpt_plan_type")
            .is_none(),
        "placeholder id_token must omit chatgpt_plan_type: {claims}"
    );
    assert_dir_empty(temp_parent.path())?;

    // 5. Missing or null rateLimits in JSON-RPC result must fail as ProtocolError (never silent all-null Ok).
    for (name, result_payload) in [
        ("wrong-schema-codex", r#"{"unexpected":true}"#),
        ("null-rate-limits-codex", r#"{"rateLimits":null}"#),
    ] {
        let bad_schema = write_executable_script(
            scripts.path(),
            name,
            &format!(
                r#"#!/bin/sh
IFS= read -r _init
printf '{{"jsonrpc":"2.0","id":1,"result":{{}}}}\n'
IFS= read -r _initialized
IFS= read -r _read
printf '{{"jsonrpc":"2.0","id":2,"result":{result_payload}}}\n'
"#
            ),
        )?;
        let out = run_helper_binary(
            &["codex"],
            None,
            None,
            Some(&bad_schema),
            temp_parent.path(),
            &[],
            None,
        )
        .await?;
        assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
        assert_empty_stdout(&out)?;
        assert_dir_empty(temp_parent.path())?;
    }

    // 6. Interleaved notifications and server requests are handled cleanly up to the cap.
    let interleaved = write_executable_script(
        scripts.path(),
        "interleaved-codex",
        r#"#!/bin/sh
set -eu
IFS= read -r _init
printf '{"jsonrpc":"2.0","method":"server/notice","params":{}}\n'
printf '{"jsonrpc":"2.0","id":1,"result":{}}\n'
IFS= read -r _initialized
IFS= read -r _read
printf '{"jsonrpc":"2.0","id":77,"method":"server/ask","params":{}}\n'
IFS= read -r rejection
case "$rejection" in
  *'"id":77'*) ;;
  *) exit 1 ;;
esac
case "$rejection" in
  *'-32601'*) ;;
  *) exit 1 ;;
esac
printf '{"jsonrpc":"2.0","id":2,"result":{"rateLimits":{"planType":"pro"}}}\n'
"#,
    )?;
    let out = run_helper_binary(
        &["codex"],
        None,
        None,
        Some(&interleaved),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS));
    assert_empty_stdout(&out)?;
    assert_dir_empty(temp_parent.path())?;

    // 7. Excessive server notification flood fails cleanly.
    let flood = write_executable_script(
        scripts.path(),
        "flood-codex",
        r#"#!/bin/sh
IFS= read -r _init
i=0
while [ "$i" -lt 70 ]; do
  printf '{"jsonrpc":"2.0","method":"flood","params":{}}\n'
  i=$((i + 1))
done
"#,
    )?;
    let out = run_helper_binary(
        &["codex"],
        None,
        None,
        Some(&flood),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&out)?;
    assert_dir_empty(temp_parent.path())?;
    Ok(())
}

#[tokio::test]
async fn timeout_sigterm_and_cancellation_kill_descendants_and_clean_workspace() -> TestResult {
    let scripts = tempfile::tempdir()?;
    let temp_parent = tempfile::tempdir()?;

    // 1. Timeout kills grandchild and removes chmod-000/0500 child artifacts.
    let timeout_pid_file = scripts.path().join("timeout-grandchild.pid");
    let timeout_ready_file = scripts.path().join("timeout-ready");
    let hanging = write_executable_script(
        scripts.path(),
        "hanging-codex",
        &format!(
            r#"#!/bin/sh
set -eu
mkdir -p "$CODEX_HOME/locked"
printf 'x' > "$CODEX_HOME/locked/secret"
chmod 000 "$CODEX_HOME/locked/secret"
chmod 500 "$CODEX_HOME/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
            shell_quote::quote_shell_arg(&timeout_pid_file.to_string_lossy()),
            shell_quote::quote_shell_arg(&timeout_ready_file.to_string_lossy()),
        ),
    )?;

    let out = run_helper_binary(
        &["codex", "--timeout-ms", "1000"],
        None,
        None,
        Some(&hanging),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&out)?;
    assert!(
        timeout_ready_file.exists(),
        "hanging-codex did not finish setup before timeout"
    );
    let grandchild_pid: i32 = fs::read_to_string(&timeout_pid_file)?.trim().parse()?;
    wait_for_pid_exit(grandchild_pid, Duration::from_secs(5))?;
    assert_dir_empty(temp_parent.path())?;

    // 2. External SIGTERM cancels CLI helper, kills grandchild, exits 1 with empty stdout, cleans temp dir.
    let term_pid_file = scripts.path().join("term-grandchild.pid");
    let term_ready_file = scripts.path().join("term-ready");
    let term_script = write_executable_script(
        scripts.path(),
        "term-codex",
        &format!(
            r#"#!/bin/sh
set -eu
mkdir -p "$CODEX_HOME/locked"
printf 'y' > "$CODEX_HOME/locked/data"
chmod 000 "$CODEX_HOME/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
            shell_quote::quote_shell_arg(&term_pid_file.to_string_lossy()),
            shell_quote::quote_shell_arg(&term_ready_file.to_string_lossy()),
        ),
    )?;

    let helper = Command::new(env!("CARGO_BIN_EXE_guest-agent"))
        .args([SUBSCRIPTION_USAGE_COMMAND, "codex", "--timeout-ms", "30000"])
        .env_clear()
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT",
            temp_parent.path(),
        )
        .env("OKOU_TEST_SUBSCRIPTION_USAGE_CODEX_BIN", &term_script)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()?;

    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    while !term_ready_file.exists() {
        assert!(
            tokio::time::Instant::now() < deadline,
            "hanging helper child did not become ready"
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }

    let helper_pid = i32::try_from(helper.id().ok_or("missing helper pid")?)?;
    // SAFETY: helper_pid is our own live child process, unreaped until wait_with_output below.
    assert_eq!(unsafe { libc::kill(helper_pid, libc::SIGTERM) }, 0);

    let term_output =
        tokio::time::timeout(Duration::from_secs(5), helper.wait_with_output()).await??;
    assert_eq!(
        term_output.status.code(),
        Some(SUBSCRIPTION_USAGE_EXIT_FAILED)
    );
    assert_empty_stdout(&term_output)?;
    let term_grandchild: i32 = fs::read_to_string(&term_pid_file)?.trim().parse()?;
    wait_for_pid_exit(term_grandchild, Duration::from_secs(5))?;
    assert_dir_empty(temp_parent.path())?;

    // 3. In-process Rust library API CancellationToken cancels cleanly without spawning.
    let cancel = CancellationToken::new();
    cancel.cancel();
    let request = CodexSubscriptionUsageRequest {
        account_id: Some("acct_inproc".to_string()),
        exclude_reset_credit_details: true,
        timeout: Duration::from_secs(5),
        proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
    };
    assert!(!collect_codex(&request, cancel).await);

    // 4. In-process Rust library API validates timeout and account_id before spawning.
    let bad_request = CodexSubscriptionUsageRequest {
        account_id: Some("bad account id".to_string()),
        exclude_reset_credit_details: true,
        timeout: Duration::from_secs(5),
        proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
    };
    assert!(!collect_codex(&bad_request, CancellationToken::new()).await);
    Ok(())
}

#[tokio::test]
async fn invalid_cli_arguments_return_exit_2_without_echoing_input() -> TestResult {
    let temp_parent = tempfile::tempdir()?;
    for bad_args in [
        &[][..],
        &["invalid-provider-SECRET_ARG"][..],
        &["codex", "--unknown-SECRET_ARG"][..],
        &["codex", "--timeout-ms", "10"][..],
        &["codex", "--account-id", "bad value SECRET_ARG"][..],
    ] {
        let out =
            run_helper_binary(bad_args, None, None, None, temp_parent.path(), &[], None).await?;
        assert_eq!(
            out.status.code(),
            Some(SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST)
        );
        assert!(out.stdout.is_empty());
        assert!(!String::from_utf8_lossy(&out.stderr).contains("SECRET_ARG"));
    }
    Ok(())
}

fn write_fake_main_codex_app_server(dir: &Path) -> TestResult<PathBuf> {
    write_python3_executable_script(
        dir,
        "fake-main-codex",
        "fake_main_codex.py",
        r#"import json
import os
import sys
import time

def emit(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()

thread_id = "0193abcd-ef01-7234-89ab-cdef01234567"
turn_id = "turn-1"
codex_home = os.environ.get("CODEX_HOME", "")
wait_for_file = os.environ.get("FAKE_MAIN_WAIT_FOR_FILE", "")
wait_ms = int(os.environ.get("FAKE_MAIN_WAIT_MS", "0"))

for raw in sys.stdin:
    line = raw.strip()
    if not line:
        continue
    msg = json.loads(line)
    method = msg.get("method")
    req_id = msg.get("id")
    if method == "initialize":
        emit({
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "userAgent": "fake-main/1.0",
                "codexHome": codex_home,
                "platformFamily": "unix",
                "platformOs": "linux",
            },
        })
    elif method == "initialized":
        continue
    elif method == "thread/start":
        emit({"jsonrpc": "2.0", "id": req_id, "result": {"thread": {"id": thread_id}}})
    elif method == "turn/start":
        emit({"jsonrpc": "2.0", "id": req_id, "result": {"turn": {"id": turn_id}}})
        emit({
            "jsonrpc": "2.0",
            "method": "turn/started",
            "params": {
                "threadId": thread_id,
                "turn": {
                    "id": turn_id,
                    "status": "inProgress",
                    "error": None,
                    "startedAt": 10,
                    "completedAt": None,
                    "durationMs": None,
                },
            },
        })
        if wait_for_file:
            deadline = time.monotonic() + 10.0
            while not os.path.exists(wait_for_file) and time.monotonic() < deadline:
                time.sleep(0.02)
        if wait_ms > 0:
            time.sleep(wait_ms / 1000.0)
        emit({
            "jsonrpc": "2.0",
            "method": "turn/completed",
            "params": {
                "threadId": thread_id,
                "turn": {
                    "id": turn_id,
                    "status": "completed",
                    "error": None,
                    "startedAt": 10,
                    "completedAt": 20,
                    "durationMs": 1000,
                },
            },
        })
"#,
    )
}

struct RunningSandboxLaunch<'a> {
    api_url: &'a str,
    run_id: &'a str,
    main_codex_bin: &'a Path,
    probe_codex_bin: &'a Path,
    chatgpt_base_url: Option<&'a str>,
    ca_cert_path: Option<&'a Path>,
    temp_parent: &'a Path,
    oauth_mode: bool,
    sandbox_subscription_usage_flag: bool,
    extra_user_env: &'a [(&'a str, &'a str)],
}

fn spawn_running_sandbox_turn(
    root: &Path,
    launch: &RunningSandboxLaunch<'_>,
) -> TestResult<tokio::process::Child> {
    let home = root.join("home");
    let runtime_dir = root.join("runtime");
    let payload_dir = runtime_dir.join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME);
    fs::create_dir_all(&home)?;
    fs::create_dir_all(&payload_dir)?;

    let feature_flags = if launch.sandbox_subscription_usage_flag {
        r#"{"_sandboxSubscriptionUsage":true}"#.to_string()
    } else {
        "{}".to_string()
    };
    let payload_path = payload_dir.join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
    fs::write(
        &payload_path,
        serde_json::to_vec(&guest_contracts::env::RunPayload {
            prompt: "hello".to_string(),
            feature_flags,
            ..guest_contracts::env::RunPayload::default()
        })?,
    )?;

    let mut user_env = BTreeMap::new();
    if launch.oauth_mode {
        user_env.insert("CHATGPT_ACCOUNT_ID", "acct_live");
        user_env.insert("CODEX_OAUTH_ACCOUNT_ID", "acct_live");
    }
    for &(key, value) in launch.extra_user_env {
        user_env.insert(key, value);
    }
    let user_env_dir = runtime_dir.join(guest_contracts::env::USER_ENV_PRIVATE_DIR_NAME);
    fs::create_dir_all(&user_env_dir)?;
    let user_env_path = user_env_dir.join(guest_contracts::env::USER_ENV_FILENAME);
    fs::write(&user_env_path, serde_json::to_vec(&user_env)?)?;

    let mut command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    command
        .env_clear()
        .env("PATH", guest_contracts::runtime_environment::SYSTEM_PATH)
        .env("SHELL", "/bin/sh")
        .env("HOME", &home)
        .env(guest_contracts::env::RUN_ID_ENV, launch.run_id)
        .env(guest_contracts::env::CANONICAL_API_URL_ENV, launch.api_url)
        .env(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token")
        .env(
            guest_contracts::env::CANONICAL_SANDBOX_ID_ENV,
            "00000000-0000-4000-8000-000000000abc",
        )
        .env(guest_contracts::env::CLI_AGENT_TYPE_ENV, "codex")
        .env("OKOU_TEST_CODEX_HOME_DIR", home.join(".codex"))
        .env(guest_contracts::env::USE_MOCK_CODEX_ENV, "true")
        .env(
            guest_contracts::env::CANONICAL_MOCK_CODEX_PATH_ENV,
            launch.main_codex_bin,
        )
        .env(
            guest_contracts::env::CANONICAL_RUN_PAYLOAD_FILE_ENV,
            &payload_path,
        )
        .env(
            guest_contracts::env::CANONICAL_USER_ENV_FILE_ENV,
            &user_env_path,
        )
        .env(
            guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
            &runtime_dir,
        )
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_CODEX_BIN",
            launch.probe_codex_bin,
        )
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT",
            launch.temp_parent,
        )
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(base_url) = launch.chatgpt_base_url {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_CHATGPT_BASE_URL", base_url);
    }
    if let Some(ca_cert) = launch.ca_cert_path {
        command.env("SSL_CERT_FILE", ca_cert);
    }
    Ok(command.spawn()?)
}

#[tokio::test]
async fn running_sandbox_background_trigger_gating_and_cleanup() -> TestResult {
    let api_server = MockServer::start();
    for path in [
        "/api/webhooks/run/heartbeat",
        "/api/webhooks/run/events",
        "/api/webhooks/run/telemetry",
        "/api/webhooks/run/complete",
    ] {
        api_server.mock(|when, then| {
            when.method(POST).path(path);
            then.status(200)
                .header("Content-Type", "application/json")
                .json_body(json!({"success": true}));
        });
    }

    let scripts = tempfile::tempdir()?;
    let main_codex = write_fake_main_codex_app_server(scripts.path())?;
    let probe_peer = write_codex_http_peer(scripts.path())?;

    let usage_body = json!({
        "plan_type": "pro",
        "rate_limit": {
            "allowed": true,
            "limit_reached": false,
            "primary_window": {
                "used_percent": 25,
                "limit_window_seconds": 18_000,
                "reset_after_seconds": 3600,
                "reset_at": 1_800_000_000
            }
        },
        "rate_limit_reset_credits": { "available_count": 2 }
    });

    // 1. OAuth mode + _sandboxSubscriptionUsage triggers one background /wham/usage probe
    //    with excludeResetCreditDetails=true (no /rate-limit-reset-credits call).
    {
        let https = ControlledHttpsServer::start(
            MockHttpResponse::json(200, "OK", &usage_body),
            MockHttpResponse::json(200, "OK", &json!({ "credits": [] })),
        )
        .await?;
        let temp_parent = tempfile::tempdir()?;
        let case_root = tempfile::tempdir()?;
        let release_file = case_root.path().join("release-turn");
        let release_str = release_file.to_string_lossy().into_owned();
        let mut child = spawn_running_sandbox_turn(
            case_root.path(),
            &RunningSandboxLaunch {
                api_url: &api_server.base_url(),
                run_id: "bg-trigger-happy",
                main_codex_bin: &main_codex,
                probe_codex_bin: &probe_peer,
                chatgpt_base_url: Some(&https.base_url()),
                ca_cert_path: Some(&https.ca_cert_path),
                temp_parent: temp_parent.path(),
                oauth_mode: true,
                sandbox_subscription_usage_flag: true,
                extra_user_env: &[("FAKE_MAIN_WAIT_FOR_FILE", &release_str)],
            },
        )?;

        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
        while https.recorded_requests().is_empty() {
            if let Some(status) = child.try_wait()? {
                let output = child.wait_with_output().await?;
                panic!(
                    "guest-agent exited early ({status}) before background probe hit /backend-api/wham/usage: stdout={} stderr={}",
                    String::from_utf8_lossy(&output.stdout),
                    String::from_utf8_lossy(&output.stderr),
                );
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "background probe did not hit /backend-api/wham/usage"
            );
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        fs::write(&release_file, b"go")?;
        let output =
            tokio::time::timeout(Duration::from_secs(15), child.wait_with_output()).await??;
        assert!(
            output.status.success(),
            "guest-agent failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        let requests = https.recorded_requests();
        assert_eq!(requests.len(), 1);
        assert_eq!(requests[0].method, "GET");
        assert_eq!(requests[0].path, "/backend-api/wham/usage");
        assert_dir_empty(temp_parent.path())?;
    }

    // 2. Without _sandboxSubscriptionUsage OR without OAuth mode, zero background probes spawn.
    for (run_id, oauth_mode, sandbox_subscription_usage_flag) in [
        ("bg-trigger-flag-off", true, false),
        ("bg-trigger-non-oauth", false, true),
    ] {
        let https = ControlledHttpsServer::start(
            MockHttpResponse::json(200, "OK", &usage_body),
            MockHttpResponse::json(200, "OK", &json!({ "credits": [] })),
        )
        .await?;
        let temp_parent = tempfile::tempdir()?;
        let case_root = tempfile::tempdir()?;
        let child = spawn_running_sandbox_turn(
            case_root.path(),
            &RunningSandboxLaunch {
                api_url: &api_server.base_url(),
                run_id,
                main_codex_bin: &main_codex,
                probe_codex_bin: &probe_peer,
                chatgpt_base_url: Some(&https.base_url()),
                ca_cert_path: Some(&https.ca_cert_path),
                temp_parent: temp_parent.path(),
                oauth_mode,
                sandbox_subscription_usage_flag,
                extra_user_env: &[("FAKE_MAIN_WAIT_MS", "250")],
            },
        )?;
        let output =
            tokio::time::timeout(Duration::from_secs(15), child.wait_with_output()).await??;
        assert!(
            output.status.success(),
            "{run_id} failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            https.recorded_requests().is_empty(),
            "{run_id} unexpectedly spawned a background probe"
        );
        assert_dir_empty(temp_parent.path())?;
    }

    // 3. Early turn exit cancels & kills a hanging background probe and cleans its temp workspace.
    {
        let temp_parent = tempfile::tempdir()?;
        let case_root = tempfile::tempdir()?;
        let pid_file = case_root.path().join("bg-grandchild.pid");
        let ready_file = case_root.path().join("bg-ready");
        let ready_str = ready_file.to_string_lossy().into_owned();
        let hanging_probe = write_executable_script(
            scripts.path(),
            "hanging-bg-probe",
            &format!(
                r#"#!/bin/sh
set -eu
mkdir -p "$CODEX_HOME/locked"
printf 'z' > "$CODEX_HOME/locked/secret"
chmod 000 "$CODEX_HOME/locked/secret"
chmod 500 "$CODEX_HOME/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
                shell_quote::quote_shell_arg(&pid_file.to_string_lossy()),
                shell_quote::quote_shell_arg(&ready_str),
            ),
        )?;

        let started = tokio::time::Instant::now();
        let child = spawn_running_sandbox_turn(
            case_root.path(),
            &RunningSandboxLaunch {
                api_url: &api_server.base_url(),
                run_id: "bg-trigger-early-exit",
                main_codex_bin: &main_codex,
                probe_codex_bin: &hanging_probe,
                chatgpt_base_url: None,
                ca_cert_path: None,
                temp_parent: temp_parent.path(),
                oauth_mode: true,
                sandbox_subscription_usage_flag: true,
                extra_user_env: &[("FAKE_MAIN_WAIT_FOR_FILE", &ready_str)],
            },
        )?;
        let output =
            tokio::time::timeout(Duration::from_secs(10), child.wait_with_output()).await??;
        assert!(
            output.status.success(),
            "early-exit guest-agent failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            started.elapsed() < Duration::from_secs(8),
            "early turn exit should not wait for the 14s probe timeout"
        );
        assert!(
            ready_file.exists(),
            "hanging background probe never started"
        );
        let grandchild_pid: i32 = fs::read_to_string(&pid_file)?.trim().parse()?;
        wait_for_pid_exit(grandchild_pid, Duration::from_secs(5))?;
        assert_dir_empty(temp_parent.path())?;
    }

    Ok(())
}

async fn run_antigravity_helper_binary(
    args: &[&str],
    ca_cert_path: Option<&Path>,
    https_proxy: Option<&str>,
    antigravity_bin_override: Option<&Path>,
    temp_parent: &Path,
    extra_env: &[(&str, &str)],
    cwd: Option<&Path>,
) -> TestResult<Output> {
    let mut command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    command
        .arg(SUBSCRIPTION_USAGE_COMMAND)
        .args(args)
        .env_clear()
        .env("OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT", temp_parent)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(llvm_profile_file) = std::env::var_os("LLVM_PROFILE_FILE") {
        command.env("LLVM_PROFILE_FILE", llvm_profile_file);
    }
    if let Some(ca) = ca_cert_path {
        command
            .env("SSL_CERT_FILE", ca)
            .env("NODE_EXTRA_CA_CERTS", ca)
            .env("REQUESTS_CA_BUNDLE", ca);
    }
    if let Some(proxy) = https_proxy {
        command.env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_HTTPS_PROXY",
            proxy,
        );
    }
    if let Some(bin) = antigravity_bin_override {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_BIN", bin);
    }
    if let Some(dir) = cwd {
        command.current_dir(dir);
    }
    for (k, v) in extra_env {
        command.env(k, v);
    }
    Ok(command.output().await?)
}

#[derive(Clone, Debug)]
struct RecordedProxyRequest {
    host: String,
    method: String,
    path: String,
    headers: BTreeMap<String, String>,
}

struct ControlledConnectMitmProxy {
    addr: SocketAddr,
    ca_cert_path: PathBuf,
    requests: Arc<Mutex<Vec<RecordedProxyRequest>>>,
    claude_usage_response: Arc<Mutex<MockHttpResponse>>,
    shutdown_tx: Option<oneshot::Sender<()>>,
    _cert_dir: tempfile::TempDir,
}

impl ControlledConnectMitmProxy {
    async fn start() -> TestResult<Self> {
        Self::start_with_claude_response(MockHttpResponse::json(
            200,
            "OK",
            &json!({
                "five_hour": { "utilization": 10, "resets_at": "2099-01-01T05:00:00Z" },
                "seven_day": { "utilization": 20, "resets_at": "2099-01-07T00:00:00Z" }
            }),
        ))
        .await
    }

    async fn start_with_claude_response(claude_response: MockHttpResponse) -> TestResult<Self> {
        let cert_dir = tempfile::tempdir()?;
        let (ca_pem, server_cert_der, server_key_der) = generate_ca_and_cloud_code_cert()?;
        let ca_cert_path = cert_dir.path().join("proxy-ca.pem");
        fs::write(&ca_cert_path, ca_pem)?;

        let server_config = ServerConfig::builder_with_provider(Arc::new(
            tokio_rustls::rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()?
        .with_no_client_auth()
        .with_single_cert(vec![server_cert_der], server_key_der)?;
        let acceptor = TlsAcceptor::from(Arc::new(server_config));

        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let addr = listener.local_addr()?;
        let requests = Arc::new(Mutex::new(Vec::new()));
        let claude_usage_response = Arc::new(Mutex::new(claude_response));
        let (shutdown_tx, mut shutdown_rx) = oneshot::channel::<()>();

        let reqs_clone = Arc::clone(&requests);
        let claude_resp_clone = Arc::clone(&claude_usage_response);
        tokio::spawn(async move {
            loop {
                let accepted = tokio::select! {
                    _ = &mut shutdown_rx => break,
                    res = listener.accept() => res,
                };
                let Ok((stream, _)) = accepted else {
                    break;
                };
                let acceptor = acceptor.clone();
                let reqs = Arc::clone(&reqs_clone);
                let claude_resp = Arc::clone(&claude_resp_clone);
                tokio::spawn(async move {
                    handle_connect_mitm_connection(stream, acceptor, &reqs, &claude_resp).await;
                });
            }
        });

        Ok(Self {
            addr,
            ca_cert_path,
            requests,
            claude_usage_response,
            shutdown_tx: Some(shutdown_tx),
            _cert_dir: cert_dir,
        })
    }

    fn set_claude_usage_response(&self, response: MockHttpResponse) {
        if let Ok(mut guard) = self.claude_usage_response.lock() {
            *guard = response;
        }
    }

    fn clear_recorded_requests(&self) {
        if let Ok(mut guard) = self.requests.lock() {
            guard.clear();
        }
    }

    fn proxy_url(&self) -> String {
        format!("http://127.0.0.1:{}", self.addr.port())
    }

    fn recorded_requests(&self) -> Vec<RecordedProxyRequest> {
        self.requests.lock().map(|g| g.clone()).unwrap_or_default()
    }
}

impl Drop for ControlledConnectMitmProxy {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}

fn generate_ca_and_cloud_code_cert()
-> TestResult<(String, CertificateDer<'static>, PrivateKeyDer<'static>)> {
    let mut ca_params = CertificateParams::new(Vec::new())?;
    ca_params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    ca_params.key_usages = vec![KeyUsagePurpose::KeyCertSign, KeyUsagePurpose::CrlSign];
    ca_params
        .distinguished_name
        .push(DnType::CommonName, "Okou Test Antigravity Proxy CA");
    let ca_key = KeyPair::generate()?;
    let ca_cert = ca_params.self_signed(&ca_key)?;
    let ca_pem = ca_cert.pem();

    let mut srv_params = CertificateParams::new(vec![
        "api.anthropic.com".to_string(),
        "daily-cloudcode-pa.googleapis.com".to_string(),
        "www.googleapis.com".to_string(),
        "aicode.googleapis.com".to_string(),
        "oauth2.googleapis.com".to_string(),
        "localhost".to_string(),
    ])?;
    srv_params
        .subject_alt_names
        .push(SanType::IpAddress("127.0.0.1".parse()?));
    srv_params.is_ca = IsCa::ExplicitNoCa;
    srv_params.key_usages = vec![
        KeyUsagePurpose::DigitalSignature,
        KeyUsagePurpose::KeyEncipherment,
    ];
    let srv_key = KeyPair::generate()?;
    let issuer = Issuer::from_params(&ca_params, &ca_key);
    let srv_cert = srv_params.signed_by(&srv_key, &issuer)?;
    let srv_key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(srv_key.serialize_der()));
    Ok((ca_pem, srv_cert.der().clone(), srv_key_der))
}

async fn read_http_head<S>(stream: &mut S) -> Option<(String, Vec<u8>)>
where
    S: tokio::io::AsyncRead + Unpin,
{
    let mut buf = Vec::new();
    let mut chunk = [0u8; 4096];
    let header_end = loop {
        match stream.read(&mut chunk).await {
            Ok(0) | Err(_) => return None,
            Ok(n) => {
                if let Some(slice) = chunk.get(..n) {
                    buf.extend_from_slice(slice);
                }
                if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    break pos;
                }
                if buf.len() > 64 * 1024 {
                    return None;
                }
            }
        }
    };
    let head = String::from_utf8_lossy(buf.get(..header_end).unwrap_or_default()).into_owned();
    let rest = buf.get(header_end + 4..).unwrap_or_default().to_vec();
    Some((head, rest))
}

async fn handle_connect_mitm_connection(
    mut tcp: tokio::net::TcpStream,
    acceptor: TlsAcceptor,
    requests: &Arc<Mutex<Vec<RecordedProxyRequest>>>,
    claude_usage_response: &Arc<Mutex<MockHttpResponse>>,
) {
    let Some((connect_head, _)) = read_http_head(&mut tcp).await else {
        return;
    };
    let mut connect_parts = connect_head
        .lines()
        .next()
        .unwrap_or_default()
        .split_whitespace();
    let connect_method = connect_parts.next().unwrap_or_default();
    let authority = connect_parts.next().unwrap_or_default();
    if connect_method != "CONNECT" {
        return;
    }
    let connect_host = authority.split(':').next().unwrap_or_default().to_string();
    if tcp
        .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        .await
        .is_err()
    {
        return;
    }
    let Ok(mut tls) = acceptor.accept(tcp).await else {
        return;
    };
    let Some((head, mut rest)) = read_http_head(&mut tls).await else {
        return;
    };
    let mut lines = head.split("\r\n");
    let Some(request_line) = lines.next() else {
        return;
    };
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or_default().to_string();
    let raw_path = parts.next().unwrap_or_default().to_string();
    let path = raw_path.split('?').next().unwrap_or_default().to_string();
    let mut headers = BTreeMap::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    if let Some(len) = headers
        .get("content-length")
        .and_then(|v| v.parse::<usize>().ok())
    {
        let mut sink = [0u8; 4096];
        while rest.len() < len {
            match tls.read(&mut sink).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if let Some(slice) = sink.get(..n) {
                        rest.extend_from_slice(slice);
                    }
                }
            }
        }
    }
    let host = headers
        .get("host")
        .map(|h| h.split(':').next().unwrap_or_default().to_string())
        .filter(|h| !h.is_empty())
        .unwrap_or(connect_host);

    if let Ok(mut guard) = requests.lock() {
        guard.push(RecordedProxyRequest {
            host: host.clone(),
            method: method.clone(),
            path: path.clone(),
            headers,
        });
    }

    let response = match (host.as_str(), method.as_str(), path.as_str()) {
        ("daily-cloudcode-pa.googleapis.com", "POST", "/v1internal:loadCodeAssist") => {
            MockHttpResponse::json(
                200,
                "OK",
                &json!({
                    "cloudaicompanionProject": "agy-test-project",
                    "currentTier": { "id": "standard-tier", "name": "Standard" },
                    "paidTier": { "id": "g1-pro-tier", "name": "Google AI Pro" }
                }),
            )
        }
        ("daily-cloudcode-pa.googleapis.com", "POST", "/v1internal:retrieveUserQuotaSummary") => {
            MockHttpResponse::json(
                200,
                "OK",
                &json!({
                    "groups": [{
                        "displayName": "Gemini",
                        "buckets": [{
                            "bucketId": "gemini-5h-primary",
                            "window": "5h",
                            "remainingFraction": 0.75,
                            "resetTime": "2099-01-01T00:00:00Z"
                        }]
                    }]
                }),
            )
        }
        ("daily-cloudcode-pa.googleapis.com", "POST", "/v1internal:fetchAvailableModels") => {
            MockHttpResponse::json(200, "OK", &json!({ "models": {} }))
        }
        ("daily-cloudcode-pa.googleapis.com", "POST", "/v1internal:fetchUserInfo") => {
            MockHttpResponse::json(200, "OK", &json!({ "email": "pilot@gmail.com" }))
        }
        ("api.anthropic.com", "GET", "/api/oauth/usage") => claude_usage_response
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_else(|_| MockHttpResponse::text(500, "Internal Server Error", "{}")),
        ("www.googleapis.com", "GET", "/oauth2/v2/userinfo") => MockHttpResponse::json(
            200,
            "OK",
            &json!({ "id": "4242", "email": "pilot@gmail.com" }),
        ),
        _ => MockHttpResponse::json(
            403,
            "Forbidden",
            &json!({ "error": { "code": 403, "message": "blocked by test egress policy" } }),
        ),
    };

    let raw = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        response.status,
        response.reason,
        response.body.len(),
        response.body
    );
    let _ = tls.write_all(raw.as_bytes()).await;
    let _ = tls.shutdown().await;
}

#[tokio::test]
async fn antigravity_happy_path_env_isolation_and_config_contract() -> TestResult {
    let scripts = tempfile::tempdir()?;
    let temp_parent = tempfile::tempdir()?;
    let caller_home = tempfile::tempdir()?;
    let caller_cwd = tempfile::tempdir()?;
    let captured_settings = scripts.path().join("captured-settings.json");
    let captured_token = scripts.path().join("captured-token.json");
    let captured_modes = scripts.path().join("captured-modes.txt");

    let fake_agy = write_executable_script(
        scripts.path(),
        "fake-agy",
        &format!(
            r#"#!/bin/sh
set -eu
[ "$#" -eq 2 ]
[ "$1" = "usage" ]
[ "$2" = "--json" ]
[ "${{OKOU_TOKEN-unset}}" = unset ]
[ "${{OKOU_API_TOKEN-unset}}" = unset ]
[ "${{OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_BIN-unset}}" = unset ]
[ "$AGY_CLI_DISABLE_AUTO_UPDATE" = "true" ]
[ "$USE_AICODE" = "false" ]
[ "$SSL_CERT_FILE" = "/fixture/proxy-ca.pem" ]
[ "$NODE_EXTRA_CA_CERTS" = "/fixture/proxy-ca.pem" ]
[ "$REQUESTS_CA_BUNDLE" = "/fixture/proxy-ca.pem" ]
[ "$HOME" != "$TMPDIR" ]
[ "$PWD" != "$HOME" ]
[ "$HOME" != {} ]
[ "$PWD" != {} ]
cfg="$HOME/.gemini/antigravity-cli"
cp "$cfg/settings.json" {}
cp "$cfg/antigravity-oauth-token" {}
stat -c '%a' "$cfg" "$cfg/settings.json" "$cfg/antigravity-oauth-token" > {}
head -c 131072 /dev/zero | tr '\0' 'S'
printf 'AGY_STDOUT_SECRET_MARKER\n'
head -c 131072 /dev/zero | tr '\0' 'E' >&2
printf 'AGY_STDERR_SECRET_MARKER\n' >&2
"#,
            shell_quote::quote_shell_arg(&caller_home.path().to_string_lossy()),
            shell_quote::quote_shell_arg(&caller_cwd.path().to_string_lossy()),
            shell_quote::quote_shell_arg(&captured_settings.to_string_lossy()),
            shell_quote::quote_shell_arg(&captured_token.to_string_lossy()),
            shell_quote::quote_shell_arg(&captured_modes.to_string_lossy()),
        ),
    )?;

    let caller_home_str = caller_home.path().to_string_lossy().into_owned();
    let out = run_antigravity_helper_binary(
        &["antigravity", "--timeout-ms", "10000"],
        Some(Path::new("/fixture/proxy-ca.pem")),
        None,
        Some(&fake_agy),
        temp_parent.path(),
        &[
            ("HOME", &caller_home_str),
            ("OKOU_TOKEN", "should-not-leak"),
            ("OKOU_API_TOKEN", "should-not-leak"),
        ],
        Some(caller_cwd.path()),
    )
    .await?;

    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS));
    assert_empty_stdout(&out)?;
    let raw_stderr = std::str::from_utf8(&out.stderr)?;
    assert!(!raw_stderr.contains("AGY_STDOUT_SECRET_MARKER"));
    assert!(!raw_stderr.contains("AGY_STDERR_SECRET_MARKER"));

    let settings: Value = serde_json::from_str(&fs::read_to_string(&captured_settings)?)?;
    assert_eq!(settings, json!({ "autoUpdate": false }));
    let token: Value = serde_json::from_str(&fs::read_to_string(&captured_token)?)?;
    assert_eq!(token["access_token"], ANTIGRAVITY_ACCESS_TOKEN);
    assert_eq!(token["token"]["access_token"], ANTIGRAVITY_ACCESS_TOKEN);
    assert_eq!(token["auth_method"], "consumer");

    let modes: Vec<String> = fs::read_to_string(&captured_modes)?
        .lines()
        .map(str::to_string)
        .collect();
    assert_eq!(modes, vec!["700", "600", "600"]);

    assert_dir_empty(caller_home.path())?;
    assert_dir_empty(caller_cwd.path())?;
    assert_dir_empty(temp_parent.path())?;
    Ok(())
}

#[tokio::test]
async fn antigravity_failure_timeout_sigterm_cancel_and_invalid_args() -> TestResult {
    let scripts = tempfile::tempdir()?;
    let temp_parent = tempfile::tempdir()?;

    // 1. Non-zero exit from agy -> exit 1 with empty stdout and zero raw leak.
    let failing_agy = write_executable_script(
        scripts.path(),
        "failing-agy",
        r#"#!/bin/sh
printf 'FAIL_STDOUT_SECRET\n'
printf 'FAIL_STDERR_SECRET\n' >&2
exit 1
"#,
    )?;
    let fail_out = run_antigravity_helper_binary(
        &["antigravity"],
        None,
        None,
        Some(&failing_agy),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(fail_out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&fail_out)?;
    let fail_stderr = std::str::from_utf8(&fail_out.stderr)?;
    assert!(!fail_stderr.contains("FAIL_STDOUT_SECRET"));
    assert!(!fail_stderr.contains("FAIL_STDERR_SECRET"));
    assert_dir_empty(temp_parent.path())?;

    // 2. Timeout kills grandchild process group and removes chmod-000/500 workspace artifacts.
    let timeout_pid_file = scripts.path().join("agy-timeout-grandchild.pid");
    let timeout_ready_file = scripts.path().join("agy-timeout-ready");
    let hanging_agy = write_executable_script(
        scripts.path(),
        "hanging-agy",
        &format!(
            r#"#!/bin/sh
set -eu
mkdir -p "$HOME/locked"
printf 'x' > "$HOME/locked/secret"
chmod 000 "$HOME/locked/secret"
chmod 500 "$HOME/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
            shell_quote::quote_shell_arg(&timeout_pid_file.to_string_lossy()),
            shell_quote::quote_shell_arg(&timeout_ready_file.to_string_lossy()),
        ),
    )?;
    let timeout_out = run_antigravity_helper_binary(
        &["antigravity", "--timeout-ms", "1000"],
        None,
        None,
        Some(&hanging_agy),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(
        timeout_out.status.code(),
        Some(SUBSCRIPTION_USAGE_EXIT_FAILED)
    );
    assert_empty_stdout(&timeout_out)?;
    assert!(timeout_ready_file.exists());
    let timeout_grandchild: i32 = fs::read_to_string(&timeout_pid_file)?.trim().parse()?;
    wait_for_pid_exit(timeout_grandchild, Duration::from_secs(5))?;
    assert_dir_empty(temp_parent.path())?;

    // 3. External SIGTERM cancels helper, kills grandchild, exits 1, cleans workspace.
    let term_pid_file = scripts.path().join("agy-term-grandchild.pid");
    let term_ready_file = scripts.path().join("agy-term-ready");
    let term_agy = write_executable_script(
        scripts.path(),
        "term-agy",
        &format!(
            r#"#!/bin/sh
set -eu
mkdir -p "$HOME/locked"
printf 'y' > "$HOME/locked/data"
chmod 000 "$HOME/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
            shell_quote::quote_shell_arg(&term_pid_file.to_string_lossy()),
            shell_quote::quote_shell_arg(&term_ready_file.to_string_lossy()),
        ),
    )?;
    let mut term_command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    term_command
        .args([
            SUBSCRIPTION_USAGE_COMMAND,
            "antigravity",
            "--timeout-ms",
            "30000",
        ])
        .env_clear()
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT",
            temp_parent.path(),
        )
        .env("OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_BIN", &term_agy)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(llvm_profile_file) = std::env::var_os("LLVM_PROFILE_FILE") {
        term_command.env("LLVM_PROFILE_FILE", llvm_profile_file);
    }
    let helper = term_command.spawn()?;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    while !term_ready_file.exists() {
        assert!(tokio::time::Instant::now() < deadline);
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    let helper_pid = i32::try_from(helper.id().ok_or("missing helper pid")?)?;
    // SAFETY: helper_pid is our own live child process, unreaped until wait_with_output below.
    assert_eq!(unsafe { libc::kill(helper_pid, libc::SIGTERM) }, 0);
    let term_out =
        tokio::time::timeout(Duration::from_secs(5), helper.wait_with_output()).await??;
    assert_eq!(term_out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&term_out)?;
    let term_grandchild: i32 = fs::read_to_string(&term_pid_file)?.trim().parse()?;
    wait_for_pid_exit(term_grandchild, Duration::from_secs(5))?;
    assert_dir_empty(temp_parent.path())?;

    // 4. In-process API honors CancellationToken and timeout validation.
    let cancel = CancellationToken::new();
    cancel.cancel();
    assert!(
        !collect_antigravity(
            &AntigravitySubscriptionUsageRequest {
                timeout: Duration::from_secs(5),
                proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
            },
            cancel,
        )
        .await
    );
    assert!(
        !collect_antigravity(
            &AntigravitySubscriptionUsageRequest {
                timeout: Duration::from_millis(10),
                proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
            },
            CancellationToken::new(),
        )
        .await
    );

    // 5. Codex-only flags and invalid timeout return exit 2 without echoing input.
    for bad_args in [
        &["antigravity", "--account-id", "acct_SECRET_ARG"][..],
        &["antigravity", "--exclude-reset-credit-details"][..],
        &["antigravity", "--timeout-ms", "10"][..],
        &["antigravity", "--unknown-SECRET_ARG"][..],
    ] {
        let out = run_antigravity_helper_binary(
            bad_args,
            None,
            None,
            None,
            temp_parent.path(),
            &[],
            None,
        )
        .await?;
        assert_eq!(
            out.status.code(),
            Some(SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST)
        );
        assert!(out.stdout.is_empty());
        assert!(!String::from_utf8_lossy(&out.stderr).contains("SECRET_ARG"));
    }
    Ok(())
}

#[tokio::test]
#[ignore = "requires packaged /usr/local/bin/agy in guest rootfs"]
async fn packaged_antigravity_rootfs_end_to_end_suite() -> TestResult {
    assert!(
        Path::new(REAL_ANTIGRAVITY_BINARY).exists(),
        "packaged antigravity binary must exist at {REAL_ANTIGRAVITY_BINARY}"
    );
    let proxy = ControlledConnectMitmProxy::start().await?;
    let temp_parent = tempfile::tempdir()?;
    let out = run_antigravity_helper_binary(
        &["antigravity", "--timeout-ms", "15000"],
        Some(&proxy.ca_cert_path),
        Some(&proxy.proxy_url()),
        None,
        temp_parent.path(),
        &[],
        None,
    )
    .await?;

    let requests = proxy.recorded_requests();
    assert_eq!(
        out.status.code(),
        Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS),
        "real agy probe failed; observed requests={requests:?} stderr={}",
        String::from_utf8_lossy(&out.stderr),
    );
    assert_empty_stdout(&out)?;
    assert_dir_empty(temp_parent.path())?;

    let expected_auth = format!("Bearer {ANTIGRAVITY_ACCESS_TOKEN}");
    let saw_load = requests.iter().any(|req| {
        req.host == "daily-cloudcode-pa.googleapis.com"
            && req.method == "POST"
            && req.path == "/v1internal:loadCodeAssist"
            && req.headers.get("authorization").map(String::as_str) == Some(expected_auth.as_str())
    });
    let saw_quota = requests.iter().any(|req| {
        req.host == "daily-cloudcode-pa.googleapis.com"
            && req.method == "POST"
            && req.path == "/v1internal:retrieveUserQuotaSummary"
            && req.headers.get("authorization").map(String::as_str) == Some(expected_auth.as_str())
    });
    assert!(
        saw_load,
        "expected real agy to POST /v1internal:loadCodeAssist, got {requests:?}"
    );
    assert!(
        saw_quota,
        "expected real agy to POST /v1internal:retrieveUserQuotaSummary, got {requests:?}"
    );
    Ok(())
}

async fn run_claude_helper_binary(
    args: &[&str],
    ca_cert_path: Option<&Path>,
    https_proxy: Option<&str>,
    claude_bin_override: Option<&Path>,
    temp_parent: &Path,
    extra_env: &[(&str, &str)],
    cwd: Option<&Path>,
) -> TestResult<Output> {
    let mut command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    command
        .arg(SUBSCRIPTION_USAGE_COMMAND)
        .args(args)
        .env_clear()
        .env("OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT", temp_parent)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(llvm_profile_file) = std::env::var_os("LLVM_PROFILE_FILE") {
        command.env("LLVM_PROFILE_FILE", llvm_profile_file);
    }
    if let Some(ca) = ca_cert_path {
        command
            .env("SSL_CERT_FILE", ca)
            .env("NODE_EXTRA_CA_CERTS", ca)
            .env("REQUESTS_CA_BUNDLE", ca);
    }
    if let Some(proxy) = https_proxy {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_HTTPS_PROXY", proxy);
    }
    if let Some(bin) = claude_bin_override {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_BIN", bin);
    }
    if let Some(dir) = cwd {
        command.current_dir(dir);
    }
    for (k, v) in extra_env {
        command.env(k, v);
    }
    Ok(command.output().await?)
}

#[tokio::test]
async fn claude_happy_path_env_isolation_and_credentials_contract() -> TestResult {
    let scripts = tempfile::tempdir()?;
    let temp_parent = tempfile::tempdir()?;
    let caller_home = tempfile::tempdir()?;
    let caller_cwd = tempfile::tempdir()?;
    let captured_creds = scripts.path().join("captured-credentials.json");
    let captured_modes = scripts.path().join("captured-claude-modes.txt");

    let fake_claude = write_executable_script(
        scripts.path(),
        "fake-claude",
        &format!(
            r#"#!/bin/sh
set -eu
[ "$#" -eq 6 ]
[ "$1" = "-p" ]
[ "$2" = "/usage" ]
[ "$3" = "--output-format" ]
[ "$4" = "stream-json" ]
[ "$5" = "--verbose" ]
[ "$6" = "--no-session-persistence" ]
[ "${{CLAUDE_CODE_OAUTH_TOKEN-unset}}" = unset ]
[ "${{CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC-unset}}" = unset ]
[ "${{OKOU_TOKEN-unset}}" = unset ]
[ "${{OKOU_API_TOKEN-unset}}" = unset ]
[ "${{OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_BIN-unset}}" = unset ]
[ "$DISABLE_AUTOUPDATER" = "1" ]
[ "$DISABLE_TELEMETRY" = "1" ]
[ "$DISABLE_ERROR_REPORTING" = "1" ]
[ "$DISABLE_INSTALLATION_CHECKS" = "1" ]
[ "$CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" = "1" ]
[ "$CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY" = "1" ]
[ "$CLAUDE_CODE_DISABLE_TERMINAL_TITLE" = "1" ]
[ "$SSL_CERT_FILE" = "/fixture/proxy-ca.pem" ]
[ "$NODE_EXTRA_CA_CERTS" = "/fixture/proxy-ca.pem" ]
[ "$REQUESTS_CA_BUNDLE" = "/fixture/proxy-ca.pem" ]
[ "$HOME" != "$CLAUDE_CONFIG_DIR" ]
[ "$CLAUDE_CONFIG_DIR" != "$TMPDIR" ]
[ "$HOME" != "$TMPDIR" ]
[ "$PWD" != "$HOME" ]
[ "$HOME" != {} ]
[ "$PWD" != {} ]
cp "$CLAUDE_CONFIG_DIR/.credentials.json" {}
stat -c '%a' "$CLAUDE_CONFIG_DIR" "$CLAUDE_CONFIG_DIR/.credentials.json" > {}
head -c 131072 /dev/zero | tr '\0' 'S'
printf 'CLAUDE_STDOUT_SECRET_MARKER\n'
head -c 131072 /dev/zero | tr '\0' 'E' >&2
printf 'CLAUDE_STDERR_SECRET_MARKER\n' >&2
"#,
            shell_quote::quote_shell_arg(&caller_home.path().to_string_lossy()),
            shell_quote::quote_shell_arg(&caller_cwd.path().to_string_lossy()),
            shell_quote::quote_shell_arg(&captured_creds.to_string_lossy()),
            shell_quote::quote_shell_arg(&captured_modes.to_string_lossy()),
        ),
    )?;

    let before_ms = chrono::Utc::now().timestamp_millis();
    let caller_home_str = caller_home.path().to_string_lossy().into_owned();
    let out = run_claude_helper_binary(
        &["claude", "--timeout-ms", "10000"],
        Some(Path::new("/fixture/proxy-ca.pem")),
        None,
        Some(&fake_claude),
        temp_parent.path(),
        &[
            ("HOME", &caller_home_str),
            ("CLAUDE_CODE_OAUTH_TOKEN", "must-not-pass-to-probe"),
            ("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"),
            ("OKOU_TOKEN", "should-not-leak"),
            ("OKOU_API_TOKEN", "should-not-leak"),
        ],
        Some(caller_cwd.path()),
    )
    .await?;

    assert_eq!(out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS));
    assert_empty_stdout(&out)?;
    let raw_stderr = std::str::from_utf8(&out.stderr)?;
    assert!(!raw_stderr.contains("CLAUDE_STDOUT_SECRET_MARKER"));
    assert!(!raw_stderr.contains("CLAUDE_STDERR_SECRET_MARKER"));

    let creds: Value = serde_json::from_str(&fs::read_to_string(&captured_creds)?)?;
    let oauth = creds["claudeAiOauth"]
        .as_object()
        .ok_or("missing claudeAiOauth object")?;
    assert_eq!(oauth["accessToken"], CLAUDE_CODE_OAUTH_TOKEN);
    let expires_at = oauth["expiresAt"]
        .as_i64()
        .ok_or("missing integer expiresAt")?;
    assert!(
        expires_at > before_ms + 23 * 60 * 60 * 1000,
        "expected expiresAt roughly +24h in future, got {expires_at} vs before={before_ms}"
    );
    assert_eq!(oauth["scopes"], json!(["user:inference", "user:profile"]));
    assert!(!oauth.contains_key("subscriptionType"));
    assert!(!oauth.contains_key("refreshToken"));

    let modes: Vec<String> = fs::read_to_string(&captured_modes)?
        .lines()
        .map(str::to_string)
        .collect();
    assert_eq!(modes, vec!["700", "600"]);

    assert_dir_empty(caller_home.path())?;
    assert_dir_empty(caller_cwd.path())?;
    assert_dir_empty(temp_parent.path())?;
    Ok(())
}

#[tokio::test]
async fn claude_failure_timeout_sigterm_cancel_and_invalid_args() -> TestResult {
    let scripts = tempfile::tempdir()?;
    let temp_parent = tempfile::tempdir()?;

    // 1. Non-zero exit from claude -> exit 1 with empty stdout and zero raw leak.
    let failing_claude = write_executable_script(
        scripts.path(),
        "failing-claude",
        r#"#!/bin/sh
printf 'CLAUDE_FAIL_STDOUT_SECRET\n'
printf 'CLAUDE_FAIL_STDERR_SECRET\n' >&2
exit 1
"#,
    )?;
    let fail_out = run_claude_helper_binary(
        &["claude"],
        None,
        None,
        Some(&failing_claude),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(fail_out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&fail_out)?;
    let fail_stderr = std::str::from_utf8(&fail_out.stderr)?;
    assert!(!fail_stderr.contains("CLAUDE_FAIL_STDOUT_SECRET"));
    assert!(!fail_stderr.contains("CLAUDE_FAIL_STDERR_SECRET"));
    assert_dir_empty(temp_parent.path())?;

    // 2. Timeout kills grandchild process group and removes chmod-000/500 workspace artifacts.
    let timeout_pid_file = scripts.path().join("claude-timeout-grandchild.pid");
    let timeout_ready_file = scripts.path().join("claude-timeout-ready");
    let hanging_claude = write_executable_script(
        scripts.path(),
        "hanging-claude",
        &format!(
            r#"#!/bin/sh
set -eu
mkdir -p "$CLAUDE_CONFIG_DIR/locked"
printf 'x' > "$CLAUDE_CONFIG_DIR/locked/secret"
chmod 000 "$CLAUDE_CONFIG_DIR/locked/secret"
chmod 500 "$CLAUDE_CONFIG_DIR/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
            shell_quote::quote_shell_arg(&timeout_pid_file.to_string_lossy()),
            shell_quote::quote_shell_arg(&timeout_ready_file.to_string_lossy()),
        ),
    )?;
    let timeout_out = run_claude_helper_binary(
        &["claude", "--timeout-ms", "1000"],
        None,
        None,
        Some(&hanging_claude),
        temp_parent.path(),
        &[],
        None,
    )
    .await?;
    assert_eq!(
        timeout_out.status.code(),
        Some(SUBSCRIPTION_USAGE_EXIT_FAILED)
    );
    assert_empty_stdout(&timeout_out)?;
    assert!(timeout_ready_file.exists());
    let timeout_grandchild: i32 = fs::read_to_string(&timeout_pid_file)?.trim().parse()?;
    wait_for_pid_exit(timeout_grandchild, Duration::from_secs(5))?;
    assert_dir_empty(temp_parent.path())?;

    // 3. External SIGTERM cancels helper, kills grandchild, exits 1, cleans workspace.
    let term_pid_file = scripts.path().join("claude-term-grandchild.pid");
    let term_ready_file = scripts.path().join("claude-term-ready");
    let term_claude = write_executable_script(
        scripts.path(),
        "term-claude",
        &format!(
            r#"#!/bin/sh
set -eu
mkdir -p "$CLAUDE_CONFIG_DIR/locked"
printf 'y' > "$CLAUDE_CONFIG_DIR/locked/data"
chmod 000 "$CLAUDE_CONFIG_DIR/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
            shell_quote::quote_shell_arg(&term_pid_file.to_string_lossy()),
            shell_quote::quote_shell_arg(&term_ready_file.to_string_lossy()),
        ),
    )?;
    let mut term_command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    term_command
        .args([
            SUBSCRIPTION_USAGE_COMMAND,
            "claude",
            "--timeout-ms",
            "30000",
        ])
        .env_clear()
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT",
            temp_parent.path(),
        )
        .env("OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_BIN", &term_claude)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(llvm_profile_file) = std::env::var_os("LLVM_PROFILE_FILE") {
        term_command.env("LLVM_PROFILE_FILE", llvm_profile_file);
    }
    let helper = term_command.spawn()?;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    while !term_ready_file.exists() {
        assert!(tokio::time::Instant::now() < deadline);
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    let helper_pid = i32::try_from(helper.id().ok_or("missing helper pid")?)?;
    // SAFETY: helper_pid is our own live child process, unreaped until wait_with_output below.
    assert_eq!(unsafe { libc::kill(helper_pid, libc::SIGTERM) }, 0);
    let term_out =
        tokio::time::timeout(Duration::from_secs(5), helper.wait_with_output()).await??;
    assert_eq!(term_out.status.code(), Some(SUBSCRIPTION_USAGE_EXIT_FAILED));
    assert_empty_stdout(&term_out)?;
    let term_grandchild: i32 = fs::read_to_string(&term_pid_file)?.trim().parse()?;
    wait_for_pid_exit(term_grandchild, Duration::from_secs(5))?;
    assert_dir_empty(temp_parent.path())?;

    // 4. In-process API honors CancellationToken and timeout validation.
    let cancel = CancellationToken::new();
    cancel.cancel();
    assert!(
        !collect_claude(
            &ClaudeSubscriptionUsageRequest {
                timeout: Duration::from_secs(5),
                proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
            },
            cancel,
        )
        .await
    );
    assert!(
        !collect_claude(
            &ClaudeSubscriptionUsageRequest {
                timeout: Duration::from_millis(10),
                proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
            },
            CancellationToken::new(),
        )
        .await
    );

    // 5. Codex-only flags and invalid timeout return exit 2 without echoing input.
    for bad_args in [
        &["claude", "--account-id", "acct_SECRET_ARG"][..],
        &["claude", "--exclude-reset-credit-details"][..],
        &["claude", "--timeout-ms", "10"][..],
        &["claude", "--unknown-SECRET_ARG"][..],
    ] {
        let out =
            run_claude_helper_binary(bad_args, None, None, None, temp_parent.path(), &[], None)
                .await?;
        assert_eq!(
            out.status.code(),
            Some(SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST)
        );
        assert!(out.stdout.is_empty());
        assert!(!String::from_utf8_lossy(&out.stderr).contains("SECRET_ARG"));
    }
    Ok(())
}

fn write_fake_main_claude_cli(dir: &Path) -> TestResult<PathBuf> {
    write_python3_executable_script(
        dir,
        "fake-main-claude",
        "fake_main_claude.py",
        r#"import json
import os
import sys
import time

def emit(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()

wait_for_file = os.environ.get("FAKE_MAIN_WAIT_FOR_FILE", "")
wait_ms = int(os.environ.get("FAKE_MAIN_WAIT_MS", "0"))

# Drain the initial stream-json user frame on stdin.
sys.stdin.readline()

emit({
    "type": "system",
    "subtype": "init",
    "cwd": os.getcwd(),
    "session_id": "claude-bg-session-1",
    "tools": [],
    "model": "claude-fable-5-1",
})

if wait_for_file:
    deadline = time.monotonic() + 10.0
    while not os.path.exists(wait_for_file) and time.monotonic() < deadline:
        time.sleep(0.02)
if wait_ms > 0:
    time.sleep(wait_ms / 1000.0)

emit({
    "type": "result",
    "subtype": "success",
    "session_id": "claude-bg-session-1",
    "is_error": False,
    "duration_ms": 50,
    "num_turns": 1,
    "result": "Done.",
    "total_cost_usd": 0,
    "usage": {"input_tokens": 1, "output_tokens": 1},
})
"#,
    )
}

fn write_claude_usage_http_peer(dir: &Path) -> TestResult<PathBuf> {
    write_python3_executable_script(
        dir,
        "claude-usage-http-peer",
        "claude_usage_http_peer.py",
        r#"import json
import os
import ssl
import sys
import urllib.request

for forbidden in ("CLAUDE_CODE_OAUTH_TOKEN", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "OKOU_TOKEN", "OKOU_API_TOKEN"):
    if forbidden in os.environ:
        raise RuntimeError(f"forbidden ambient env leaked to claude probe: {forbidden}")

config_dir = os.environ["CLAUDE_CONFIG_DIR"]
with open(os.path.join(config_dir, ".credentials.json"), "r", encoding="utf-8") as fh:
    creds = json.load(fh)
oauth = creds["claudeAiOauth"]
if "subscriptionType" in oauth or "refreshToken" in oauth:
    raise RuntimeError("credentials.json must omit subscriptionType and refreshToken")
token = oauth["accessToken"]

proxy_url = os.environ["HTTPS_PROXY"]
cafile = os.environ.get("SSL_CERT_FILE")
ctx = ssl.create_default_context(cafile=cafile) if cafile else ssl.create_default_context()
opener = urllib.request.build_opener(
    urllib.request.ProxyHandler({"https": proxy_url}),
    urllib.request.HTTPSHandler(context=ctx),
)
req = urllib.request.Request(
    "https://api.anthropic.com/api/oauth/usage",
    headers={
        "Authorization": f"Bearer {token}",
        "anthropic-beta": "oauth-2025-04-20",
    },
    method="GET",
)
with opener.open(req, timeout=10) as resp:
    resp.read()
"#,
    )
}

struct RunningClaudeSandboxLaunch<'a> {
    api_url: &'a str,
    run_id: &'a str,
    main_claude_bin: &'a Path,
    probe_claude_bin: &'a Path,
    https_proxy: Option<&'a str>,
    ca_cert_path: Option<&'a Path>,
    temp_parent: &'a Path,
    oauth_mode: bool,
    sandbox_subscription_usage_flag: bool,
    extra_user_env: &'a [(&'a str, &'a str)],
}

fn spawn_running_claude_sandbox_turn(
    root: &Path,
    launch: &RunningClaudeSandboxLaunch<'_>,
) -> TestResult<tokio::process::Child> {
    let home = root.join("home");
    let runtime_dir = root.join("runtime");
    let payload_dir = runtime_dir.join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME);
    fs::create_dir_all(&home)?;
    fs::create_dir_all(&payload_dir)?;

    let feature_flags = if launch.sandbox_subscription_usage_flag {
        r#"{"_sandboxSubscriptionUsage":true}"#.to_string()
    } else {
        "{}".to_string()
    };
    let payload_path = payload_dir.join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
    fs::write(
        &payload_path,
        serde_json::to_vec(&guest_contracts::env::RunPayload {
            prompt: "hello".to_string(),
            feature_flags,
            ..guest_contracts::env::RunPayload::default()
        })?,
    )?;

    let mut user_env = BTreeMap::new();
    if launch.oauth_mode {
        user_env.insert("CLAUDE_CODE_OAUTH_TOKEN", CLAUDE_CODE_OAUTH_TOKEN);
    }
    for &(key, value) in launch.extra_user_env {
        user_env.insert(key, value);
    }
    let user_env_dir = runtime_dir.join(guest_contracts::env::USER_ENV_PRIVATE_DIR_NAME);
    fs::create_dir_all(&user_env_dir)?;
    let user_env_path = user_env_dir.join(guest_contracts::env::USER_ENV_FILENAME);
    fs::write(&user_env_path, serde_json::to_vec(&user_env)?)?;

    let mut command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    command
        .env_clear()
        .env("PATH", guest_contracts::runtime_environment::SYSTEM_PATH)
        .env("SHELL", "/bin/sh")
        .env("HOME", &home)
        .env(guest_contracts::env::RUN_ID_ENV, launch.run_id)
        .env(guest_contracts::env::CANONICAL_API_URL_ENV, launch.api_url)
        .env(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token")
        .env(
            guest_contracts::env::CANONICAL_SANDBOX_ID_ENV,
            "00000000-0000-4000-8000-000000000def",
        )
        .env(guest_contracts::env::CLI_AGENT_TYPE_ENV, "claude-code")
        .env("OKOU_TEST_CLAUDE_CONFIG_DIR", home.join(".claude"))
        .env(guest_contracts::env::USE_MOCK_CLAUDE_ENV, "true")
        .env(
            guest_contracts::env::CANONICAL_MOCK_CLAUDE_PATH_ENV,
            launch.main_claude_bin,
        )
        .env(
            guest_contracts::env::CANONICAL_RUN_PAYLOAD_FILE_ENV,
            &payload_path,
        )
        .env(
            guest_contracts::env::CANONICAL_USER_ENV_FILE_ENV,
            &user_env_path,
        )
        .env(
            guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
            &runtime_dir,
        )
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_BIN",
            launch.probe_claude_bin,
        )
        .env(
            "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT",
            launch.temp_parent,
        )
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(proxy_url) = launch.https_proxy {
        command.env("OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_HTTPS_PROXY", proxy_url);
    }
    if let Some(ca_cert) = launch.ca_cert_path {
        command.env("SSL_CERT_FILE", ca_cert);
    }
    Ok(command.spawn()?)
}

#[tokio::test]
async fn running_sandbox_claude_background_trigger_gating_and_cleanup() -> TestResult {
    let api_server = MockServer::start();
    for path in [
        "/api/webhooks/run/heartbeat",
        "/api/webhooks/run/events",
        "/api/webhooks/run/telemetry",
        "/api/webhooks/run/complete",
    ] {
        api_server.mock(|when, then| {
            when.method(POST).path(path);
            then.status(200)
                .header("Content-Type", "application/json")
                .json_body(json!({"success": true}));
        });
    }

    let scripts = tempfile::tempdir()?;
    let main_claude = write_fake_main_claude_cli(scripts.path())?;
    let probe_peer = write_claude_usage_http_peer(scripts.path())?;

    // 1. OAuth mode + _sandboxSubscriptionUsage triggers one background GET /api/oauth/usage probe.
    {
        let proxy = ControlledConnectMitmProxy::start().await?;
        let temp_parent = tempfile::tempdir()?;
        let case_root = tempfile::tempdir()?;
        let release_file = case_root.path().join("release-claude-turn");
        let release_str = release_file.to_string_lossy().into_owned();
        let mut child = spawn_running_claude_sandbox_turn(
            case_root.path(),
            &RunningClaudeSandboxLaunch {
                api_url: &api_server.base_url(),
                run_id: "claude-bg-trigger-happy",
                main_claude_bin: &main_claude,
                probe_claude_bin: &probe_peer,
                https_proxy: Some(&proxy.proxy_url()),
                ca_cert_path: Some(&proxy.ca_cert_path),
                temp_parent: temp_parent.path(),
                oauth_mode: true,
                sandbox_subscription_usage_flag: true,
                extra_user_env: &[("FAKE_MAIN_WAIT_FOR_FILE", &release_str)],
            },
        )?;

        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
        while proxy.recorded_requests().is_empty() {
            if let Some(status) = child.try_wait()? {
                let output = child.wait_with_output().await?;
                panic!(
                    "guest-agent exited early ({status}) before background probe hit /api/oauth/usage: stdout={} stderr={}",
                    String::from_utf8_lossy(&output.stdout),
                    String::from_utf8_lossy(&output.stderr),
                );
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "background probe did not hit /api/oauth/usage"
            );
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        fs::write(&release_file, b"go")?;
        let output =
            tokio::time::timeout(Duration::from_secs(15), child.wait_with_output()).await??;
        assert!(
            output.status.success(),
            "guest-agent failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        let requests = proxy.recorded_requests();
        assert_eq!(requests.len(), 1);
        assert_eq!(requests[0].host, "api.anthropic.com");
        assert_eq!(requests[0].method, "GET");
        assert_eq!(requests[0].path, "/api/oauth/usage");
        assert_eq!(
            requests[0].headers.get("authorization").map(String::as_str),
            Some(format!("Bearer {CLAUDE_CODE_OAUTH_TOKEN}").as_str())
        );
        assert_dir_empty(temp_parent.path())?;
    }

    // 2. Without _sandboxSubscriptionUsage OR without OAuth mode, zero background probes spawn.
    for (run_id, oauth_mode, sandbox_subscription_usage_flag) in [
        ("claude-bg-trigger-flag-off", true, false),
        ("claude-bg-trigger-non-oauth", false, true),
    ] {
        let proxy = ControlledConnectMitmProxy::start().await?;
        let temp_parent = tempfile::tempdir()?;
        let case_root = tempfile::tempdir()?;
        let child = spawn_running_claude_sandbox_turn(
            case_root.path(),
            &RunningClaudeSandboxLaunch {
                api_url: &api_server.base_url(),
                run_id,
                main_claude_bin: &main_claude,
                probe_claude_bin: &probe_peer,
                https_proxy: Some(&proxy.proxy_url()),
                ca_cert_path: Some(&proxy.ca_cert_path),
                temp_parent: temp_parent.path(),
                oauth_mode,
                sandbox_subscription_usage_flag,
                extra_user_env: &[("FAKE_MAIN_WAIT_MS", "250")],
            },
        )?;
        let output =
            tokio::time::timeout(Duration::from_secs(15), child.wait_with_output()).await??;
        assert!(
            output.status.success(),
            "{run_id} failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            proxy.recorded_requests().is_empty(),
            "{run_id} unexpectedly spawned a background probe"
        );
        assert_dir_empty(temp_parent.path())?;
    }

    // 3. Early turn exit cancels & kills a hanging background probe and cleans its temp workspace.
    {
        let temp_parent = tempfile::tempdir()?;
        let case_root = tempfile::tempdir()?;
        let pid_file = case_root.path().join("claude-bg-grandchild.pid");
        let ready_file = case_root.path().join("claude-bg-ready");
        let ready_str = ready_file.to_string_lossy().into_owned();
        let hanging_probe = write_executable_script(
            scripts.path(),
            "hanging-claude-bg-probe",
            &format!(
                r#"#!/bin/sh
set -eu
mkdir -p "$CLAUDE_CONFIG_DIR/locked"
printf 'z' > "$CLAUDE_CONFIG_DIR/locked/secret"
chmod 000 "$CLAUDE_CONFIG_DIR/locked/secret"
chmod 500 "$CLAUDE_CONFIG_DIR/locked"
sleep 60 &
echo "$!" > {}
touch {}
wait
"#,
                shell_quote::quote_shell_arg(&pid_file.to_string_lossy()),
                shell_quote::quote_shell_arg(&ready_str),
            ),
        )?;

        let started = tokio::time::Instant::now();
        let child = spawn_running_claude_sandbox_turn(
            case_root.path(),
            &RunningClaudeSandboxLaunch {
                api_url: &api_server.base_url(),
                run_id: "claude-bg-trigger-early-exit",
                main_claude_bin: &main_claude,
                probe_claude_bin: &hanging_probe,
                https_proxy: None,
                ca_cert_path: None,
                temp_parent: temp_parent.path(),
                oauth_mode: true,
                sandbox_subscription_usage_flag: true,
                extra_user_env: &[("FAKE_MAIN_WAIT_FOR_FILE", &ready_str)],
            },
        )?;
        let output =
            tokio::time::timeout(Duration::from_secs(10), child.wait_with_output()).await??;
        assert!(
            output.status.success(),
            "early-exit claude guest-agent failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            started.elapsed() < Duration::from_secs(8),
            "early turn exit should not wait for the 14s probe timeout"
        );
        assert!(
            ready_file.exists(),
            "hanging claude background probe never started"
        );
        let grandchild_pid: i32 = fs::read_to_string(&pid_file)?.trim().parse()?;
        wait_for_pid_exit(grandchild_pid, Duration::from_secs(5))?;
        assert_dir_empty(temp_parent.path())?;
    }

    Ok(())
}

#[tokio::test]
#[ignore = "requires packaged /usr/local/bin/claude in guest rootfs"]
async fn packaged_claude_rootfs_end_to_end_suite() -> TestResult {
    assert!(
        Path::new(REAL_CLAUDE_BINARY).exists(),
        "packaged claude binary must exist at {REAL_CLAUDE_BINARY}"
    );
    let proxy = ControlledConnectMitmProxy::start().await?;
    let temp_parent = tempfile::tempdir()?;
    let expected_auth = format!("Bearer {CLAUDE_CODE_OAUTH_TOKEN}");

    let cases: [(&str, MockHttpResponse, Option<&str>, bool); 7] = [
        (
            "structured_limits_200",
            MockHttpResponse::json(
                200,
                "OK",
                &json!({
                    "five_hour": { "utilization": 25, "resets_at": "2099-01-01T05:00:00Z" },
                    "seven_day": { "utilization": 40, "resets_at": "2099-01-07T00:00:00Z" },
                    "limits": [
                        { "kind": "session", "percent": 25, "resets_at": "2099-01-01T05:00:00Z" },
                        { "kind": "weekly_all", "percent": 40, "resets_at": "2099-01-07T00:00:00Z" },
                        {
                            "kind": "weekly_scoped",
                            "is_active": false,
                            "percent": 15,
                            "resets_at": "2099-01-07T00:00:00Z",
                            "scope": { "model": { "id": "claude-opus-5", "display_name": "Opus" } }
                        }
                    ]
                }),
            ),
            None,
            true,
        ),
        (
            "legacy_only_zero_percent_200",
            MockHttpResponse::json(
                200,
                "OK",
                &json!({
                    "five_hour": { "utilization": 0, "resets_at": "2099-01-01T05:00:00Z" },
                    "seven_day": { "utilization": 0, "resets_at": "2099-01-07T00:00:00Z" }
                }),
            ),
            None,
            true,
        ),
        (
            "auth_rejected_401",
            MockHttpResponse::text(401, "Unauthorized", r#"{"error":"RAW_LEAK_401"}"#),
            Some("RAW_LEAK_401"),
            false,
        ),
        (
            "auth_rejected_403",
            MockHttpResponse::text(403, "Forbidden", r#"{"error":"RAW_LEAK_403"}"#),
            Some("RAW_LEAK_403"),
            false,
        ),
        (
            "rate_limited_429",
            MockHttpResponse::text(429, "Too Many Requests", r#"{"error":"RAW_LEAK_429"}"#),
            Some("RAW_LEAK_429"),
            false,
        ),
        (
            "empty_json_200",
            MockHttpResponse::text(200, "OK", "{}"),
            None,
            false,
        ),
        (
            "malformed_json_200",
            MockHttpResponse::text(200, "OK", "not-json-RAW_LEAK_MALFORMED"),
            Some("RAW_LEAK_MALFORMED"),
            false,
        ),
    ];

    for (label, response, leak_marker, require_exit_zero) in cases {
        proxy.clear_recorded_requests();
        proxy.set_claude_usage_response(response);

        let out = run_claude_helper_binary(
            &["claude", "--timeout-ms", "20000"],
            Some(&proxy.ca_cert_path),
            Some(&proxy.proxy_url()),
            None,
            temp_parent.path(),
            &[],
            None,
        )
        .await?;

        let requests = proxy.recorded_requests();
        if require_exit_zero {
            assert_eq!(
                out.status.code(),
                Some(SUBSCRIPTION_USAGE_EXIT_SUCCESS),
                "real claude probe failed on {label}; observed requests={requests:?} stderr={}",
                String::from_utf8_lossy(&out.stderr),
            );
        } else {
            assert!(
                out.status.code().is_some(),
                "real claude probe was killed or timed out on {label}; requests={requests:?}"
            );
        }
        assert_empty_stdout(&out)?;
        if let Some(marker) = leak_marker {
            assert!(
                !String::from_utf8_lossy(&out.stderr).contains(marker),
                "stderr leaked raw upstream body marker {marker} on {label}"
            );
        }
        assert_dir_empty(temp_parent.path())?;

        let saw_usage = requests.iter().any(|req| {
            req.host == "api.anthropic.com"
                && req.method == "GET"
                && req.path == "/api/oauth/usage"
                && req.headers.get("authorization").map(String::as_str)
                    == Some(expected_auth.as_str())
                && req
                    .headers
                    .get("anthropic-beta")
                    .is_some_and(|v| v.contains("oauth-2025-04-20"))
        });
        assert!(
            saw_usage,
            "expected real claude to GET https://api.anthropic.com/api/oauth/usage with Bearer placeholder + oauth-2025-04-20 on {label}, got {requests:?}"
        );
        // The test proxy denies every path except GET /api/oauth/usage with 403
        // (matching the single-rule EphemeralTask egress policy); verify claude
        // never attempts model inference under `/usage`.
        assert!(
            requests
                .iter()
                .all(|req| !req.path.starts_with("/v1/messages")),
            "unexpected inference call on {label}: {requests:?}"
        );
    }

    Ok(())
}
