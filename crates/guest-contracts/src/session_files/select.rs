use super::{Dir, SessionSource, SourceFile, invalid, pi};
use crate::cli_agent_session_id::is_valid_cli_agent_session_id;
use crate::codex_thread_id::CodexThreadId;
use crate::session_source::pi_session_file_name;
use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR,
    CANONICAL_PI_SESSION_DIR, CANONICAL_WORKING_DIR,
};
use std::collections::BTreeMap;
use std::io::{self, BufReader};
use std::path::{Path, PathBuf};

fn relative(path: &str) -> io::Result<&Path> {
    Path::new(path)
        .strip_prefix(CANONICAL_GUEST_HOME_DIR)
        .map_err(|_| invalid())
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

fn optional_directory(root: &Dir, path: &Path) -> io::Result<Option<Dir>> {
    let mount = root.identity()?;
    let mut dir = root.try_clone()?;
    for name in path {
        match dir.open_child_dir(name) {
            Ok(child) => {
                child.identity()?.ensure_same_mount(mount)?;
                dir = child;
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error),
        }
    }
    Ok(Some(dir))
}

pub(super) fn path(root: &Dir, source: &SessionSource) -> io::Result<PathBuf> {
    let id = source.id()?;
    match source {
        SessionSource::ClaudeCode(_) => Ok(claude_project_dir()?.join(format!("{id}.jsonl"))),
        SessionSource::Pi { file, .. } => Ok(relative(CANONICAL_PI_SESSION_DIR)?
            .join(pi_session_file_name(file).ok_or_else(invalid)?)),
        SessionSource::Antigravity(_) => {
            uuid::Uuid::try_parse(id).map_err(|_| invalid())?;
            Ok(antigravity_conversations_dir().join(format!("{id}.db")))
        }
        SessionSource::Codex(_) => {
            let base = codex_sessions_dir()?;
            let mut scan = RolloutScan {
                thread: CodexThreadId::parse(id).ok_or_else(invalid)?,
                remaining: 16_384,
                found: None,
            };
            scan.visit(&directory(root, &base)?, &base, 0)?;
            scan.found.ok_or_else(invalid)
        }
    }
}

fn claude_project_dir() -> io::Result<PathBuf> {
    Ok(relative(CANONICAL_CLAUDE_CONFIG_DIR)?
        .join("projects")
        .join(CANONICAL_WORKING_DIR.replace('/', "-")))
}

fn codex_sessions_dir() -> io::Result<PathBuf> {
    Ok(relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions"))
}

fn antigravity_conversations_dir() -> &'static Path {
    Path::new(".gemini/antigravity-cli/conversations")
}

/// Discover every canonical Session source present across all four CLIs inside `root`.
///
/// Entries are sorted deterministically by their Home-relative path. Duplicate Codex
/// rollouts for the same thread ID or malformed canonical Pi headers fail closed.
pub(super) fn discover(root: &Dir) -> io::Result<Vec<(PathBuf, SessionSource)>> {
    let mount = root.identity()?;
    let mut found: BTreeMap<PathBuf, SessionSource> = BTreeMap::new();

    // 1. Claude Code
    let claude_dir = claude_project_dir()?;
    if let Some(dir) = optional_directory(root, &claude_dir)? {
        for entry in dir.read_dir()? {
            let leaf = entry?.file_name();
            let Some(name) = leaf.to_str() else { continue };
            let Some(stem) = name.strip_suffix(".jsonl") else {
                continue;
            };
            if !is_valid_cli_agent_session_id(stem) {
                continue;
            }
            let file = SourceFile::open(&dir, &leaf, mount)?;
            if file.stamp.len == 0 {
                return Err(invalid());
            }
            found.insert(
                claude_dir.join(name),
                SessionSource::ClaudeCode(stem.to_owned()),
            );
        }
    }

    // 2. Codex
    let codex_dir = codex_sessions_dir()?;
    if let Some(dir) = optional_directory(root, &codex_dir)? {
        let mut scan = AllRolloutsScan {
            remaining: 16_384,
            by_thread: BTreeMap::new(),
        };
        scan.visit(&dir, &codex_dir, 0)?;
        for (thread, rel_path) in scan.by_thread {
            found.insert(rel_path, SessionSource::Codex(thread));
        }
    }

    // 3. Pi
    let pi_dir = relative(CANONICAL_PI_SESSION_DIR)?;
    if let Some(dir) = optional_directory(root, pi_dir)? {
        for entry in dir.read_dir()? {
            let leaf = entry?.file_name();
            let canonical_file = Path::new(CANONICAL_PI_SESSION_DIR).join(&leaf);
            if pi_session_file_name(&canonical_file).is_none() {
                continue;
            }
            let file = SourceFile::open(&dir, &leaf, mount)?;
            if file.stamp.len == 0 {
                return Err(invalid());
            }
            let id = pi::read_session_id(BufReader::new(file.file))?;
            found.insert(
                pi_dir.join(&leaf),
                SessionSource::Pi {
                    id,
                    file: canonical_file,
                },
            );
        }
    }

    // 4. Antigravity
    let agy_dir = antigravity_conversations_dir();
    if let Some(dir) = optional_directory(root, agy_dir)? {
        for entry in dir.read_dir()? {
            let leaf = entry?.file_name();
            let Some(name) = leaf.to_str() else { continue };
            if let Some(stem) = name.strip_suffix(".db") {
                if uuid::Uuid::try_parse(stem).is_ok_and(|parsed| parsed.to_string() == stem) {
                    found.insert(
                        agy_dir.join(name),
                        SessionSource::Antigravity(stem.to_owned()),
                    );
                }
            } else if let Some(stem) = name.strip_suffix(".db-journal")
                && uuid::Uuid::try_parse(stem).is_ok_and(|parsed| parsed.to_string() == stem)
            {
                let journal = SourceFile::open(&dir, &leaf, mount)?;
                if journal.stamp.len != 0 {
                    return Err(invalid());
                }
            }
        }
    }

    Ok(found.into_iter().collect())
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

            if !is_codex_date_part(name, depth) {
                continue;
            }
            let child = dir.open_child_dir(&leaf)?;
            child.identity()?.ensure_same_mount(mount)?;
            self.visit(&child, &path.join(name), depth + 1)?;
        }
        Ok(())
    }
}

struct AllRolloutsScan {
    remaining: usize,
    by_thread: BTreeMap<String, PathBuf>,
}

impl AllRolloutsScan {
    fn visit(&mut self, dir: &Dir, path: &Path, depth: usize) -> io::Result<()> {
        let mount = dir.identity()?;
        for entry in dir.read_dir()? {
            self.remaining = self.remaining.checked_sub(1).ok_or_else(invalid)?;
            let leaf = entry?.file_name();
            let Some(name) = leaf.to_str() else { continue };
            if depth == 3 {
                if let Some(thread) = rollout_thread(name) {
                    let canonical = thread.into_string();
                    if self.by_thread.insert(canonical, path.join(name)).is_some() {
                        return Err(invalid());
                    }
                }
                continue;
            }

            if !is_codex_date_part(name, depth) {
                continue;
            }
            let child = dir.open_child_dir(&leaf)?;
            child.identity()?.ensure_same_mount(mount)?;
            self.visit(&child, &path.join(name), depth + 1)?;
        }
        Ok(())
    }
}

fn is_codex_date_part(name: &str, depth: usize) -> bool {
    let valid_range = match depth {
        0 => name.len() == 4,
        1 => name.len() == 2 && ("01"..="12").contains(&name),
        _ => name.len() == 2 && ("01"..="31").contains(&name),
    };
    valid_range && name.bytes().all(|b| b.is_ascii_digit())
}
