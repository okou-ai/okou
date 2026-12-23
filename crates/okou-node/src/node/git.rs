//! Read-only project snapshots over the existing desktop FS capability.
use std::path::{Component, Path};
use std::process::Stdio;
use std::time::Duration;

use hyper::StatusCode;
use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};
use tokio::process::Command;

use super::http::{self, Request, Response};

const MAX_BYTES: u64 = 512 * 1024;
const MAX_FILES: usize = 1000;
type Result<T> = std::result::Result<T, &'static str>;

pub(super) async fn read(req: &Request) -> Response {
    let query = |name| http::query_param(req.uri(), name).unwrap_or_default();
    let path = query("path");
    let file = query("file");
    let kind = query("kind");
    let root = Path::new(&path);
    let work = async {
        if !root.is_absolute() || path.contains('\0') {
            return Err("invalid_path");
        }
        let root = tokio::fs::canonicalize(root)
            .await
            .map_err(|_| "invalid_path")?;
        if req.uri().path().ends_with("/file") {
            return file_text(&root, &file).await;
        }
        // A repository-specified filter could otherwise execute a command
        // just by looking at a project's status.
        if !git(
            &root,
            &[
                "config",
                "--name-only",
                "--get-regexp",
                r"^filter\..*\.(clean|process)$",
            ],
            true,
        )
        .await?
        .is_empty()
        {
            return Err("unsafe_filter");
        }
        if req.uri().path().ends_with("/summary") {
            status(&root, false).await
        } else if req.uri().path().ends_with("/status") {
            status(&root, true).await
        } else {
            diff(&root, &file, &kind).await
        }
    };
    match tokio::time::timeout(Duration::from_secs(10), work).await {
        Ok(Ok(body)) => http::json_response(StatusCode::OK, &body),
        Ok(Err(code)) => http::error_response(
            StatusCode::UNPROCESSABLE_ENTITY,
            code,
            "Cannot read Git project",
        ),
        Err(_) => {
            http::error_response(StatusCode::REQUEST_TIMEOUT, "timeout", "Git read timed out")
        }
    }
}

fn spawn_git(root: &Path, args: &[&str]) -> Result<tokio::process::Child> {
    Command::new("git")
        .current_dir(root)
        .env("GIT_CONFIG_NOSYSTEM", "1")
        .env("GIT_CONFIG_GLOBAL", "/dev/null")
        .env("GIT_NO_LAZY_FETCH", "1")
        .env("GIT_TERMINAL_PROMPT", "0")
        .args([
            "--no-optional-locks",
            "--literal-pathspecs",
            "-c",
            "core.fsmonitor=false",
            "-c",
            "core.hooksPath=/dev/null",
            "-c",
            "core.untrackedCache=false",
        ])
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .map_err(|_| "git_unavailable")
}

async fn git(root: &Path, args: &[&str], allow_one: bool) -> Result<String> {
    let mut child = spawn_git(root, args)?;
    let out = child.stdout.take().ok_or("git_failed")?;
    let mut bytes = Vec::new();
    out.take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)
        .await
        .map_err(|_| "git_failed")?;
    if bytes.len() as u64 > MAX_BYTES {
        return Err("too_large");
    }
    let exit = child.wait().await.map_err(|_| "git_failed")?;
    if !exit.success() && !(allow_one && exit.code() == Some(1)) {
        return Err("git_failed");
    }
    String::from_utf8(bytes).map_err(|_| "unsupported_encoding")
}

async fn status(root: &Path, include_files: bool) -> Result<Value> {
    let prefix = git(root, &["rev-parse", "--show-prefix"], false)
        .await
        .map_err(|code| {
            if code == "git_failed" {
                "not_repository"
            } else {
                code
            }
        })?;
    let mut child = spawn_git(
        root,
        &[
            "status",
            "--porcelain=v2",
            "-z",
            "--branch",
            "--no-renames",
            "--untracked-files=all",
            "--ignore-submodules=all",
            "--",
            ".",
        ],
    )?;
    // Keep counting even when the optional line totals exceed their budget.
    // Only paths outside HEAD's diff need individual reads.
    let mut new_files = Vec::new();
    let mut can_count_lines = !include_files;
    let mut records = BufReader::new(child.stdout.take().ok_or("git_failed")?).split(0);
    let mut count = 0;
    let mut files = Vec::new();
    let mut bytes = 0;
    let mut branch = None;
    let mut oid = None;
    while let Some(record) = records.next_segment().await.map_err(|_| "git_failed")? {
        if matches!(record.first(), Some(b'?' | b'1' | b'u')) {
            count += 1;
            bytes += record.len() + 1;
            if count > MAX_FILES || bytes as u64 > MAX_BYTES {
                if include_files {
                    return Err("too_large");
                }
                can_count_lines = false;
            }
            if !include_files {
                can_count_lines &= !record.starts_with(b"u ");
                if !can_count_lines || (oid.is_some() && !record.starts_with(b"? ")) {
                    continue;
                }
            }
        }
        let row = match std::str::from_utf8(&record) {
            Ok(row) => row,
            Err(_) if !include_files && !record.starts_with(b"# ") => {
                can_count_lines = false;
                continue;
            }
            Err(_) => return Err("unsupported_encoding"),
        };
        if let Some(name) = row.strip_prefix("# branch.head ") {
            if name != "(detached)" {
                branch = Some(name.to_owned());
            }
            continue;
        }
        if let Some(hash) = row.strip_prefix("# branch.oid ") {
            if hash != "(initial)" {
                oid = hash.get(..8).map(str::to_owned);
            }
            continue;
        }
        let (xy, path) = if let Some(file) = row.strip_prefix("? ") {
            ("??", file)
        } else if row.starts_with("1 ") || row.starts_with("u ") {
            let fields = if row.starts_with("1 ") { 9 } else { 11 };
            (
                row.get(2..4).ok_or("git_failed")?,
                row.splitn(fields, ' ')
                    .nth(fields - 1)
                    .ok_or("git_failed")?,
            )
        } else {
            continue;
        };
        let file = path
            .strip_prefix(prefix.trim_end_matches('\n'))
            .ok_or("invalid_path")?;
        if include_files {
            files.push(json!({"path":file,"xy":xy}));
        } else if !xy.ends_with('D') {
            new_files.push(file.to_owned());
        }
    }
    if !child.wait().await.map_err(|_| "git_failed")?.success() {
        return Err("git_failed");
    }
    if include_files {
        return Ok(json!({"branch":branch,"oid":oid,"files":files}));
    }
    if can_count_lines && count > 0 {
        let tracked = oid.is_some() && count > new_files.len();
        let totals = line_totals(root, tracked, &new_files);
        if let Ok(Ok(lines)) = tokio::time::timeout(Duration::from_secs(1), totals).await {
            return Ok(json!({"branch":branch,"oid":oid,"count":count,"lines":lines}));
        }
    }
    Ok(json!({"branch":branch,"oid":oid,"count":count}))
}

async fn line_totals(root: &Path, tracked: bool, new_files: &[String]) -> Result<Value> {
    let mut additions = 0_u64;
    let mut deletions = 0_u64;
    if tracked {
        // Compare the final working tree once, even for partially staged files.
        let stats = git(
            root,
            &[
                "diff",
                "--numstat",
                "-z",
                "--no-ext-diff",
                "--no-textconv",
                "--no-renames",
                "--ignore-submodules=all",
                "HEAD",
                "--",
                ".",
            ],
            false,
        )
        .await?;
        for record in stats.split_terminator('\0') {
            let mut fields = record.splitn(3, '\t');
            let added = fields.next().ok_or("git_failed")?;
            let deleted = fields.next().ok_or("git_failed")?;
            if (added, deleted) == ("-", "-") {
                continue;
            }
            additions += added.parse::<u64>().map_err(|_| "git_failed")?;
            deletions += deleted.parse::<u64>().map_err(|_| "git_failed")?;
        }
    }
    // Untracked files (and every file before the first commit) are all
    // additions. Share one read budget instead of spawning Git per path.
    let mut remaining = MAX_BYTES;
    for file in new_files {
        let bytes = file_bytes(root, file, remaining).await?;
        remaining -= bytes.len() as u64;
        if !bytes.contains(&0) {
            additions += bytes.iter().filter(|&&b| b == b'\n').count() as u64;
            if !bytes.is_empty() && !bytes.ends_with(b"\n") {
                additions += 1;
            }
        }
    }
    Ok(json!({"additions": additions, "deletions": deletions}))
}

async fn checked_path(root: &Path, file: &str) -> Result<()> {
    if file.is_empty()
        || file.contains('\0')
        || file
            .split('/')
            .any(|part| part.is_empty() || part == "." || part == ".git")
    {
        return Err("invalid_path");
    }
    let mut target = root.to_owned();
    for part in Path::new(file).components() {
        let Component::Normal(part) = part else {
            return Err("invalid_path");
        };
        target.push(part);
        let meta = tokio::fs::symlink_metadata(&target)
            .await
            .map_err(|_| "invalid_path")?;
        if !meta.is_file() && !meta.is_dir() {
            return Err("invalid_path");
        }
        if meta.is_file() && meta.len() > MAX_BYTES {
            return Err("too_large");
        }
    }
    Ok(())
}

async fn file_bytes(root: &Path, file: &str, limit: u64) -> Result<Vec<u8>> {
    checked_path(root, file).await?;
    let mut bytes = Vec::new();
    tokio::fs::File::open(root.join(file))
        .await
        .map_err(|_| "invalid_path")?
        .take(limit + 1)
        .read_to_end(&mut bytes)
        .await
        .map_err(|_| "invalid_path")?;
    if bytes.len() as u64 > limit {
        return Err("too_large");
    }
    Ok(bytes)
}

async fn file_text(root: &Path, file: &str) -> Result<Value> {
    let bytes = file_bytes(root, file, MAX_BYTES).await?;
    if bytes.contains(&0) {
        return Err("unsupported_encoding");
    }
    let text = String::from_utf8(bytes).map_err(|_| "unsupported_encoding")?;
    Ok(json!({"text":text}))
}
async fn diff(root: &Path, file: &str, kind: &str) -> Result<Value> {
    if file.is_empty()
        || file.contains('\0')
        || file
            .split('/')
            .any(|p| matches!(p, "." | ".." | "" | ".git"))
    {
        return Err("invalid_path");
    }
    let mut args = vec![
        "diff",
        "--no-ext-diff",
        "--no-textconv",
        "--no-color",
        "--no-renames",
        "--ignore-submodules=all",
        "--relative",
    ];
    match kind {
        "staged" => args.push("--cached"),
        "unstaged" => {}
        "untracked" => {
            checked_path(root, file).await?;
            if !tokio::fs::metadata(root.join(file))
                .await
                .is_ok_and(|m| m.is_file())
            {
                return Err("invalid_path");
            }
            args.extend(["--no-index", "--", "/dev/null", file]);
        }
        _ => return Err("invalid_path"),
    }
    if kind != "untracked" {
        args.extend(["--", file]);
    }
    let text = git(root, &args, kind == "untracked").await?;
    Ok(json!({"text":text}))
}
