use super::{Dir, SessionSource, invalid, read_pi_session_id};
use crate::cli_agent_session_id::is_valid_cli_agent_session_id;
use crate::codex_thread_id::CodexThreadId;
use crate::session_source::pi_session_file_name;
use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR,
    CANONICAL_PI_SESSION_DIR, CANONICAL_WORKING_DIR,
};
use std::io;
use std::path::{Component, Path, PathBuf};

pub(crate) const ANTIGRAVITY_CONVERSATIONS_REL: &str = ".gemini/antigravity-cli/conversations";

/// Canonical session path classified before reading file contents.
pub enum ParsedSessionPath {
    /// Deterministic identity derived purely from the canonical relative path.
    Resolved(SessionSource),
    /// Canonical Pi session path whose SDK session ID must be read from its first JSONL record.
    Pi {
        /// Canonical absolute path inside `/home/user`.
        canonical_file: PathBuf,
    },
}

impl ParsedSessionPath {
    /// Resolve the final [`SessionSource`], reading Pi's header record when needed.
    pub fn into_source(self, extracted_file: &Path) -> io::Result<SessionSource> {
        match self {
            Self::Resolved(source) => Ok(source),
            Self::Pi { canonical_file } => Ok(SessionSource::Pi {
                id: read_pi_session_id(extracted_file)?,
                file: canonical_file,
            }),
        }
    }
}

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
        SessionSource::Antigravity(_) => {
            if !uuid::Uuid::try_parse(id).is_ok_and(|parsed| parsed.to_string() == id) {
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

/// Classify a normalized `/home/user`-relative archive path into a supported canonical CLI Session target.
pub fn parse_canonical_session_path(rel: &str) -> io::Result<ParsedSessionPath> {
    if rel.is_empty() || rel.starts_with('/') || rel.contains('\\') || rel.bytes().any(|b| b == 0) {
        return Err(invalid());
    }
    let path = Path::new(rel);
    let mut parts: Vec<&str> = Vec::new();
    for component in path.components() {
        match component {
            Component::Normal(part) => parts.push(part.to_str().ok_or_else(invalid)?),
            _ => return Err(invalid()),
        }
    }
    if parts.join("/") != rel {
        return Err(invalid());
    }

    let claude_prefix = relative(CANONICAL_CLAUDE_CONFIG_DIR)?
        .join("projects")
        .join(CANONICAL_WORKING_DIR.replace('/', "-"));
    if let Ok(rest) = path.strip_prefix(&claude_prefix)
        && rest.components().count() == 1
        && let Some(leaf) = rest.file_name().and_then(|n| n.to_str())
        && let Some(id) = leaf.strip_suffix(".jsonl")
        && is_valid_cli_agent_session_id(id)
    {
        return Ok(ParsedSessionPath::Resolved(SessionSource::ClaudeCode(
            id.to_owned(),
        )));
    }

    let codex_prefix = codex_sessions_relative_dir()?;
    if let Ok(rest) = path.strip_prefix(&codex_prefix) {
        let segs: Vec<&str> = rest
            .components()
            .filter_map(|c| match c {
                Component::Normal(p) => p.to_str(),
                _ => None,
            })
            .collect();
        if let [year, month, day, leaf] = segs.as_slice()
            && is_valid_codex_date_segment(0, year)
            && is_valid_codex_date_segment(1, month)
            && is_valid_codex_date_segment(2, day)
            && let Some(thread_id) = rollout_thread(leaf)
        {
            return Ok(ParsedSessionPath::Resolved(SessionSource::Codex(
                thread_id.into_string(),
            )));
        }
    }

    let pi_prefix = relative(CANONICAL_PI_SESSION_DIR)?;
    if let Ok(rest) = path.strip_prefix(pi_prefix)
        && rest.components().count() == 1
        && let Some(leaf) = rest.file_name()
    {
        let canonical_file = Path::new(CANONICAL_PI_SESSION_DIR).join(leaf);
        if pi_session_file_name(&canonical_file).is_some() {
            return Ok(ParsedSessionPath::Pi { canonical_file });
        }
    }

    let agy_prefix = Path::new(ANTIGRAVITY_CONVERSATIONS_REL);
    if let Ok(rest) = path.strip_prefix(agy_prefix)
        && rest.components().count() == 1
        && let Some(leaf) = rest.file_name().and_then(|n| n.to_str())
        && let Some(id) = leaf.strip_suffix(".db")
        && uuid::Uuid::try_parse(id).is_ok_and(|u| u.to_string() == id)
    {
        return Ok(ParsedSessionPath::Resolved(SessionSource::Antigravity(
            id.to_owned(),
        )));
    }

    Err(invalid())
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

// Codex discovers rollout-<timestamp>-<thread>[_<rollout>].jsonl[.zst].
// A revert keeps the thread ID but assigns a different rollout ID.
pub(crate) fn rollout_thread(name: &str) -> Option<CodexThreadId> {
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
                if rollout_thread(name).as_ref() == Some(&self.thread) {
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
