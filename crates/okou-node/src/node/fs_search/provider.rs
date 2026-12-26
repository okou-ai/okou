//! Search over authorized directory handles. Handle numbers and ignore data are
//! valid only during a scan. The host retains only the resulting path snapshots.

#[cfg(all(test, not(target_os = "android")))]
mod tests;

use std::collections::VecDeque;
use std::sync::Mutex;

use ignore::gitignore::{Gitignore, GitignoreBuilder};
use serde::Deserialize;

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
    text: String,
}

struct Rule {
    git: bool,
    matcher: Gitignore,
}

impl Rule {
    fn compile(base: &Path, file: RuleFile, truncated: &mut bool) -> Option<Self> {
        let mut builder = GitignoreBuilder::new(base.ancestors().nth(file.distance)?);
        for line in file.text.trim_start_matches('\u{feff}').lines() {
            if builder.add_line(None, line).is_err() {
                *truncated = true;
            }
        }
        match builder.build() {
            Ok(matcher) => Some(Self {
                git: file.git,
                matcher,
            }),
            Err(_) => {
                *truncated = true;
                None
            }
        }
    }
}

fn included(path: &Path, name: &str, directory: bool, rules: &[Arc<Rule>]) -> bool {
    if directory && skipped_directory(name.as_ref()) {
        return false;
    }
    // WalkBuilder gives .ignore priority over .gitignore, then the nearest
    // rule file wins. An explicit whitelist can also admit a hidden path.
    for git in [false, true] {
        for rule in rules.iter().rev().filter(|rule| rule.git == git) {
            let matched = rule.matcher.matched(path, directory);
            if !matched.is_none() {
                return matched.is_whitelist();
            }
        }
    }
    !name.starts_with('.')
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
            pending.push_back((id, mount.mount.clone(), Vec::new()));
        }
    } else {
        pending.push_back((0, String::new(), Vec::new()));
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
            if let Some(rule) = Rule::compile(&base, file, &mut truncated) {
                rules.push(Arc::new(rule));
            }
        }
        for child in page.entries {
            if !included(
                &base.join(&child.name),
                &child.name,
                child.directory.is_some(),
                &rules,
            ) {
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
    Ok(Snapshot::from_files(files, truncated))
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

    pub fn invalidate(&self) {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .1
            .invalidate();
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
            cache.lookup(root, Instant::now(), None)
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
