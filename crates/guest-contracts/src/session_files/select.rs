use super::{Dir, SessionSource, invalid};
use crate::codex_thread_id::CodexThreadId;
use crate::session_source::pi_session_file_name;
use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR,
    CANONICAL_PI_SESSION_DIR, CANONICAL_WORKING_DIR,
};
use std::io;
use std::path::{Path, PathBuf};

const ANTIGRAVITY_CONVERSATIONS_REL: &str = ".gemini/antigravity-cli/conversations";

fn relative(path: &str) -> io::Result<&Path> {
    Path::new(path)
        .strip_prefix(CANONICAL_GUEST_HOME_DIR)
        .map_err(|_| invalid())
}

/// Canonical `/home/user`-relative Codex sessions root directory.
pub fn codex_sessions_relative_dir() -> io::Result<PathBuf> {
    Ok(relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions"))
}

/// Return the canonical `/home/user`-relative session file path for deterministic CLI frameworks,
/// or `None` for Codex (whose dated rollout path must be scanned under `codex_sessions_relative_dir`).
pub fn canonical_session_relative_path(source: &SessionSource) -> io::Result<Option<PathBuf>> {
    let id = source.id()?;
    match source {
        SessionSource::ClaudeCode(_) => Ok(Some(
            relative(CANONICAL_CLAUDE_CONFIG_DIR)?
                .join("projects")
                .join(CANONICAL_WORKING_DIR.replace('/', "-"))
                .join(format!("{id}.jsonl")),
        )),
        SessionSource::Pi { file, .. } => Ok(Some(
            relative(CANONICAL_PI_SESSION_DIR)?
                .join(pi_session_file_name(file).ok_or_else(invalid)?),
        )),
        SessionSource::Grok(_) if source.is_valid() => Ok(Some(super::grok::relative_path())),
        SessionSource::Grok(_) => Err(invalid()),
        SessionSource::Antigravity(_) => {
            if !source.is_valid() {
                return Err(invalid());
            }
            Ok(Some(
                Path::new(ANTIGRAVITY_CONVERSATIONS_REL).join(format!("{id}.db")),
            ))
        }
        SessionSource::Codex(_) => {
            CodexThreadId::parse(id).ok_or_else(invalid)?;
            Ok(None)
        }
    }
}

/// Return whether `name` is a valid numeric Codex `YYYY` (depth 0), `MM` (depth 1), or `DD` (depth 2) segment.
#[must_use]
pub fn is_valid_codex_date_segment(depth: usize, name: &str) -> bool {
    let valid_range = match depth {
        0 => name.len() == 4,
        1 => name.len() == 2 && ("01"..="12").contains(&name),
        2 => name.len() == 2 && ("01"..="31").contains(&name),
        _ => false,
    };
    valid_range && name.bytes().all(|b| b.is_ascii_digit())
}

pub(super) fn directory(root: &Dir, path: &Path) -> io::Result<Dir> {
    let mount = root.identity()?;
    let mut dir = root.try_clone()?;
    for name in path {
        dir = dir.open_child_dir(name)?;
        dir.identity()?.ensure_same_mount(mount)?;
    }
    Ok(dir)
}

pub(super) fn path(root: &Dir, source: &SessionSource) -> io::Result<PathBuf> {
    if let Some(fixed) = canonical_session_relative_path(source)? {
        return Ok(fixed);
    }
    let id = source.id()?;
    let base = codex_sessions_relative_dir()?;
    let mut scan = RolloutScan {
        thread: CodexThreadId::parse(id).ok_or_else(invalid)?,
        remaining: 16_384,
        found: None,
    };
    scan.visit(&directory(root, &base)?, &base, 0)?;
    scan.found.ok_or_else(invalid)
}

/// Parse a Codex rollout filename (`rollout-<timestamp>-<thread>[_<rollout>].jsonl[.zst]`)
/// and return its canonical thread ID if it matches.
// A revert keeps the thread ID but assigns a different rollout ID.
#[must_use]
pub fn codex_rollout_thread_id(name: &str) -> Option<CodexThreadId> {
    let plain = name.strip_suffix(".zst").unwrap_or(name);
    let stem = plain.strip_prefix("rollout-")?.strip_suffix(".jsonl")?;
    let (timestamp, suffix) = stem.split_at_checked(19)?;
    chrono::NaiveDateTime::parse_from_str(timestamp, "%Y-%m-%dT%H-%M-%S").ok()?;
    let ids = suffix.strip_prefix('-')?;
    let thread = if let Some((thread, rollout)) = ids.split_once('_') {
        CodexThreadId::parse(rollout)?;
        thread
    } else {
        ids
    };
    CodexThreadId::parse(thread)
}

// One shared lookup budget for the YYYY/MM/DD tree, independent of file size.
struct RolloutScan {
    thread: CodexThreadId,
    remaining: usize,
    found: Option<PathBuf>,
}

impl RolloutScan {
    fn visit(&mut self, dir: &Dir, path: &Path, depth: usize) -> io::Result<()> {
        let mount = dir.identity()?;
        for entry in dir.read_dir()? {
            self.remaining = self.remaining.checked_sub(1).ok_or_else(invalid)?;
            let leaf = entry?.file_name();
            let Some(name) = leaf.to_str() else { continue };
            if depth == 3 {
                if codex_rollout_thread_id(name).as_ref() == Some(&self.thread) {
                    if self.found.is_some() {
                        return Err(invalid());
                    }
                    self.found = Some(path.join(name));
                }
                continue;
            }

            if !is_valid_codex_date_segment(depth, name) {
                continue;
            }
            let child = dir.open_child_dir(&leaf)?;
            child.identity()?.ensure_same_mount(mount)?;
            self.visit(&child, &path.join(name), depth + 1)?;
        }
        Ok(())
    }
}
