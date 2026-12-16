use super::{Dir, SessionSource, invalid};
use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR,
    CANONICAL_PI_SESSION_DIR, CANONICAL_WORKING_DIR,
};
use guest_contracts::codex_thread_id::codex_thread_id_filename_key;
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
            .join(crate::session_metadata::pi_session_file_name(file).ok_or_else(invalid)?)),
        SessionSource::Antigravity(_) => {
            uuid::Uuid::try_parse(id).map_err(|_| invalid())?;
            Ok(Path::new(".gemini/antigravity-cli/conversations").join(format!("{id}.db")))
        }
        SessionSource::Codex(_) => {
            let key = codex_thread_id_filename_key(id).ok_or_else(invalid)?;
            let base = relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions");
            let mut scan = RolloutScan {
                key,
                remaining: 16_384,
                found: None,
            };
            scan.visit(&directory(root, &base)?, &base, 0)?;
            scan.found.ok_or_else(invalid)
        }
    }
}

// One shared lookup budget for the YYYY/MM/DD tree, independent of file size.
struct RolloutScan {
    key: String,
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
                let Some(stem) = name
                    .strip_suffix(".jsonl")
                    .or_else(|| name.strip_suffix(".jsonl.zst"))
                else {
                    continue;
                };
                if stem
                    .replace('-', "")
                    .to_ascii_lowercase()
                    .contains(&self.key)
                {
                    if self.found.is_some() {
                        return Err(invalid());
                    }
                    self.found = Some(path.join(name));
                }
                continue;
            }

            let date_part = match depth {
                0 => name.len() == 4,
                1 => name.len() == 2 && ("01"..="12").contains(&name),
                _ => name.len() == 2 && ("01"..="31").contains(&name),
            };
            if !date_part || !name.bytes().all(|b| b.is_ascii_digit()) {
                continue;
            }
            let child = dir.open_child_dir(&leaf)?;
            child.identity()?.ensure_same_mount(mount)?;
            self.visit(&child, &path.join(name), depth + 1)?;
        }
        Ok(())
    }
}
