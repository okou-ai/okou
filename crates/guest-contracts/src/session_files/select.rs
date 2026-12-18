use super::{Dir, SessionSource, invalid};
use crate::codex_thread_id::CodexThreadId;
use crate::session_source::pi_session_file_name;
use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR,
    CANONICAL_PI_SESSION_DIR, CANONICAL_WORKING_DIR,
};
use std::io;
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

pub(super) fn path(root: &Dir, source: &SessionSource) -> io::Result<PathBuf> {
    let id = source.id()?;
    match source {
        SessionSource::ClaudeCode(_) => Ok(relative(CANONICAL_CLAUDE_CONFIG_DIR)?
            .join("projects")
            .join(CANONICAL_WORKING_DIR.replace('/', "-"))
            .join(format!("{id}.jsonl"))),
        SessionSource::Pi { file, .. } => Ok(relative(CANONICAL_PI_SESSION_DIR)?
            .join(pi_session_file_name(file).ok_or_else(invalid)?)),
        SessionSource::Antigravity(_) => {
            uuid::Uuid::try_parse(id).map_err(|_| invalid())?;
            Ok(Path::new(".gemini/antigravity-cli/conversations").join(format!("{id}.db")))
        }
        SessionSource::Codex(_) => {
            let base = relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions");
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

            let valid_part = match depth {
                0 => name.len() == 4,
                1 => name.len() == 2 && ("01"..="12").contains(&name),
                _ => name.len() == 2 && ("01"..="31").contains(&name),
            };
            if !valid_part || !name.bytes().all(|b| b.is_ascii_digit()) {
                continue;
            }
            let child = dir.open_child_dir(&leaf)?;
            child.identity()?.ensure_same_mount(mount)?;
            self.visit(&child, &path.join(name), depth + 1)?;
        }
        Ok(())
    }
}
