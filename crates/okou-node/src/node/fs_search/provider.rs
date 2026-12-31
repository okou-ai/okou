//! Search over authorized directory handles. Handle numbers and ignore data are
//! valid only during a scan. The host retains only the resulting path snapshots.

#[cfg(all(test, not(target_os = "android")))]
mod tests;

use std::collections::VecDeque;
use std::sync::Mutex;

use base64::{Engine as _, engine::general_purpose::STANDARD};
use serde::Deserialize;

use super::rules::{Rules, Source};
use super::*;
use crate::node::files::{Error, Result};

#[derive(Deserialize)]
pub struct Scope {
    revision: u64,
    // A mounted workspace has one root (handle zero). At home the positions
    // of the currently readable mounts are their initial directory handles.
    mounts: Option<Vec<Mount>>,
    truncated: bool,
}

#[derive(Deserialize)]
struct Mount {
    mount: String,
    name: String,
}

#[derive(Deserialize)]
pub struct Directory {
    entries: Vec<Child>,
    rules: Vec<RuleFile>,
    truncated: bool,
}

#[derive(Deserialize)]
struct Child {
    name: String,
    directory: Option<usize>,
}

#[derive(Deserialize)]
struct RuleFile {
    // Ancestor rules can be supplied while resolving a nested workspace.
    distance: usize,
    git: bool,
    // Preserve the original bytes, including a malformed line among valid ones.
    base64: String,
}

fn scan(
    root: &Path,
    scope: &Scope,
    mut directory: impl FnMut(usize) -> Result<Option<Directory>>,
) -> Result<Arc<Snapshot>> {
    let mut files = Vec::new();
    let mut pending = VecDeque::new();
    if let Some(mounts) = &scope.mounts {
        for (id, mount) in mounts.iter().enumerate() {
            pending.push_back((id, mount.mount.clone(), Rules::default()));
        }
    } else {
        pending.push_back((0, String::new(), Rules::default()));
    }
    let mut truncated = scope.truncated;
    while let Some((id, relative, mut rules)) = pending.pop_front() {
        let Some(page) = directory(id)? else {
            // The provider exhausted its traversal budget.
            truncated = true;
            break;
        };
        truncated |= page.truncated;
        let base = root.join(&relative);
        for file in page.rules {
            let Some(dir) = base.ancestors().nth(file.distance) else {
                truncated = true;
                continue;
            };
            let source = if file.git {
                Source::GitIgnore
            } else {
                Source::Ignore
            };
            let bytes = STANDARD
                .decode(file.base64)
                .map_err(|_| Error::Internal("Invalid rule data".into()))?;
            rules.add(dir, source, bytes.as_slice(), &mut truncated);
        }
        for child in page.entries {
            if !rules.included(&base.join(&child.name), child.directory.is_some(), || None) {
                continue;
            }
            let path = if relative.is_empty() {
                child.name
            } else {
                format!("{relative}/{}", child.name)
            };
            match child.directory {
                Some(handle) => pending.push_back((handle, path, rules.clone())),
                None => files.push(path),
            }
        }
    }
    Ok(Arc::new(Snapshot::from_files(files, truncated)))
}

pub struct ProviderIndex {
    state: Mutex<(u64, Cache)>,
}

impl ProviderIndex {
    pub fn new(max_cached: usize) -> Self {
        Self {
            state: Mutex::new((
                0,
                Cache {
                    max_cached,
                    ..Cache::default()
                },
            )),
        }
    }

    pub fn retain_mounts(&self, independent: &[String]) {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .1
            .entries
            .retain(|path, _| crate::node::files::in_mounts(path, independent));
    }

    /// Run on the provider's blocking worker. Never hold the index lock over
    /// provider calls, ranking or grant validation.
    pub fn search(
        &self,
        workspace: &str,
        query: &str,
        limit: usize,
        scope: Scope,
        directory: impl FnMut(usize) -> Result<Option<Directory>>,
        validate: impl FnOnce() -> Result<()>,
    ) -> Result<SearchResult> {
        let path = workspace.strip_prefix('~').unwrap_or(workspace);
        let root = Path::new(if path.is_empty() { "/" } else { path });
        let lookup = {
            let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
            let (revision, cache) = &mut *state;
            if scope.revision < *revision {
                return Err(Error::PermissionDenied);
            }
            if scope.revision != *revision {
                cache.invalidate();
                *revision = scope.revision;
            }
            cache.lookup(root, None, Instant::now(), None)
        };
        let (snapshot, publish) = match lookup {
            Lookup::Hit(snapshot) => (snapshot, None),
            Lookup::Miss(id) => (scan(root, &scope, directory)?, Some(id)),
        };
        let labels = scope
            .mounts
            .unwrap_or_default()
            .into_iter()
            .map(|m| (m.mount, m.name))
            .collect();
        let result = rank(&snapshot.items, snapshot.truncated, query, limit, &labels);
        validate()?;
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if scope.revision != state.0 {
            return Err(Error::PermissionDenied);
        }
        if let Some(id) = publish {
            state.1.publish(root, id, snapshot);
        }
        Ok(result)
    }
}
