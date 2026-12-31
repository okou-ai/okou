//! Workspace file search with a bounded, ignore-aware index.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use nucleo_matcher::{Config, Matcher, Utf32Str};
use serde::Serialize;

#[cfg(not(target_os = "android"))]
mod native;
#[cfg(not(target_os = "android"))]
pub use native::WorkspaceFileIndex;
pub mod provider;
mod rules;

// A developer's core.excludesFile can hide fixture files or prevent cache
// retention. Run the same test with its own Git settings and a clean HOME.
#[cfg(test)]
#[cfg(not(target_os = "android"))]
pub(super) fn search_test_home() -> Option<PathBuf> {
    const CHILD: &str = "OKOU_NODE_UPLOAD_SEARCH_HOME";
    if let Some(home) = std::env::var_os(CHILD) {
        std::fs::create_dir(&home).unwrap();
        return Some(home.into());
    }

    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path().join("home");
    let test = std::thread::current();
    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .args(["--exact", test.name().unwrap()])
        .env(CHILD, &home)
        .env("HOME", &home)
        .env_remove("XDG_CONFIG_HOME")
        .env_remove("GIT_CONFIG_GLOBAL")
        .env("GIT_CONFIG_SYSTEM", tmp.path().join("system.gitconfig"))
        .status()
        .unwrap();
    assert!(status.success());
    assert!(home.is_dir(), "the child must run the selected test");
    None
}

#[cfg(test)]
#[cfg(not(target_os = "android"))]
pub(super) fn search_test_dir() -> Option<tempfile::TempDir> {
    search_test_home()?;
    Some(tempfile::tempdir().unwrap())
}

pub const DEFAULT_MAX_FILES: usize = 100_000;
pub const DEFAULT_MAX_CACHED_WORKSPACES: usize = 5;
/// FSEvents invalidated the Swift index; the node refreshes a cached index in
/// the background once it is older than this.
const STALE_AFTER: Duration = Duration::from_secs(30);
const SKIPPED_DIRS: &[&str] = &[
    ".git",
    "node_modules",
    ".next",
    "dist",
    "build",
    "target",
    ".turbo",
];

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct SearchItem {
    pub path: String,
    pub kind: &'static str,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct SearchResult {
    pub items: Vec<SearchItem>,
    pub truncated: bool,
}

struct Snapshot {
    items: Vec<SearchItem>,
    truncated: bool,
    built_at: Instant,
    #[cfg(not(target_os = "android"))]
    scope: Option<native::Scope>,
}

impl Snapshot {
    fn from_files(files: Vec<String>, truncated: bool) -> Self {
        Self {
            items: build_items(files),
            truncated,
            built_at: Instant::now(),
            #[cfg(not(target_os = "android"))]
            scope: None,
        }
    }
}

// The same directory can move under different rules, and the same path
// can be replaced by a different directory. Providers use a grant revision.
#[derive(Clone, PartialEq)]
struct WorkspaceDirectory {
    identity: (u64, u64),
    target: PathBuf,
}

struct Entry {
    directory: Option<WorkspaceDirectory>,
    snapshot: Option<Arc<Snapshot>>,
    last_accessed: Instant,
    // Starts at admission and advances on publication or refresh ownership.
    // An older scan must never publish, even if this path was evicted and reused.
    min_scan: u64,
    refreshing: bool,
}

enum Lookup {
    Hit(Arc<Snapshot>),
    Miss(u64),
}

#[derive(Default)]
struct Cache {
    entries: HashMap<PathBuf, Entry>,
    max_cached: usize,
    sequence: u64,
    // Retained native snapshots share this scan boundary until their first reuse.
    #[cfg(not(target_os = "android"))]
    pending_upload: Option<u64>,
}

impl Cache {
    // Keep scan IDs monotonic across all evictions so a late scan cannot
    // publish into a newly admitted root.
    fn invalidate(&mut self) {
        self.entries.clear();
        #[cfg(not(target_os = "android"))]
        {
            self.pending_upload = None;
        }
    }

    fn lookup(
        &mut self,
        root: &Path,
        directory: Option<&WorkspaceDirectory>,
        now: Instant,
        refresh: Option<&mut dyn FnMut(u64)>,
    ) -> Lookup {
        self.sequence += 1;
        if let Some(entry) = self.entries.get_mut(root)
            && entry.directory.as_ref() == directory
        {
            entry.last_accessed = now;
            let Some(snapshot) = &entry.snapshot else {
                // Overlapping cold scans can each answer their own request.
                return Lookup::Miss(self.sequence);
            };
            if !entry.refreshing && now.duration_since(snapshot.built_at) > STALE_AFTER {
                entry.min_scan = self.sequence;
                if let Some(schedule) = refresh {
                    entry.refreshing = true;
                    schedule(self.sequence);
                    return Lookup::Hit(snapshot.clone());
                }
                // A provider scan must finish within this request's grant.
                entry.snapshot = None;
                return Lookup::Miss(self.sequence);
            }
            return Lookup::Hit(snapshot.clone());
        }

        // Reserve before scanning so eviction also invalidates in-flight work.
        if self.entries.len() >= self.max_cached
            && !self.entries.contains_key(root)
            && let Some(victim) = self
                .entries
                .iter()
                .min_by_key(|(_, entry)| entry.last_accessed)
                .map(|(path, _)| path.clone())
        {
            self.entries.remove(&victim);
        }
        self.entries.insert(
            root.to_path_buf(),
            Entry {
                directory: directory.cloned(),
                snapshot: None,
                last_accessed: now,
                min_scan: self.sequence,
                refreshing: false,
            },
        );
        Lookup::Miss(self.sequence)
    }

    fn publish(&mut self, root: &Path, scan_id: u64, snapshot: Arc<Snapshot>) {
        if let Some(entry) = self.entries.get_mut(root)
            && scan_id >= entry.min_scan
        {
            entry.min_scan = scan_id;
            entry.snapshot = Some(snapshot);
            entry.refreshing = false;
        }
    }
}

fn skipped_directory(name: &std::ffi::OsStr) -> bool {
    SKIPPED_DIRS.iter().any(|skip| name == *skip)
}

fn build_items(files: Vec<String>) -> Vec<SearchItem> {
    let mut directories: HashSet<String> = HashSet::new();
    let mut items = Vec::with_capacity(files.len());
    for file in files {
        let mut cursor = file.as_str();
        while let Some(slash) = cursor.rfind('/') {
            let dir = cursor.get(..slash).unwrap_or_default();
            if dir.is_empty() || !directories.insert(dir.to_string()) {
                break;
            }
            cursor = dir;
        }
        items.push(SearchItem {
            path: file,
            kind: "file",
        });
    }
    items.extend(directories.into_iter().map(|path| SearchItem {
        path,
        kind: "directory",
    }));
    items.sort_by(|a, b| {
        depth(&a.path)
            .cmp(&depth(&b.path))
            .then_with(|| a.path.cmp(&b.path))
    });
    items
}

fn depth(path: &str) -> usize {
    path.bytes().filter(|b| *b == b'/').count()
}

fn rank(
    items: &[SearchItem],
    truncated: bool,
    query: &str,
    limit: usize,
    labels: &HashMap<String, String>,
) -> SearchResult {
    let needle = query.trim().to_lowercase();
    if needle.is_empty() {
        return SearchResult {
            items: items.iter().take(limit).cloned().collect(),
            truncated,
        };
    }
    let mut matcher = Matcher::new(Config::DEFAULT.match_paths());
    let mut query_chars = Vec::new();
    let pattern = Utf32Str::new(&needle, &mut query_chars);
    let mut path_chars = Vec::new();
    let mut scored: Vec<_> = items
        .iter()
        .filter_map(|item| {
            // Home paths keep opaque, unique mount IDs. Match only their display names.
            let (mount, rest) = item.path.split_once('/').unwrap_or((&item.path, ""));
            let path = match labels.get(mount) {
                Some(label) if rest.is_empty() => label.to_lowercase(),
                Some(label) => format!("{label}/{rest}").to_lowercase(),
                None => item.path.to_lowercase(),
            };
            let score = if let Some(score) = literal_score(&path, &needle) {
                (true, score)
            } else {
                let score = matcher.fuzzy_match(Utf32Str::new(&path, &mut path_chars), pattern)?;
                (false, i64::from(score))
            };
            Some((item, score))
        })
        .collect();
    scored.sort_by(|(a, sa), (b, sb)| {
        sb.cmp(sa)
            .then_with(|| a.path.chars().count().cmp(&b.path.chars().count()))
            .then_with(|| a.path.cmp(&b.path))
    });
    SearchResult {
        items: scored
            .into_iter()
            .take(limit)
            .map(|(item, _)| item.clone())
            .collect(),
        truncated,
    }
}

fn len(text: &str) -> i64 {
    i64::try_from(text.chars().count()).unwrap_or(i64::MAX)
}

fn literal_score(lower_path: &str, needle: &str) -> Option<i64> {
    let base_name = lower_path.rsplit('/').next().unwrap_or(lower_path);
    if base_name == needle {
        return Some(10_000);
    }
    if base_name.starts_with(needle) {
        return Some(8_000 - len(base_name));
    }
    if lower_path.starts_with(needle) {
        return Some(7_000 - len(lower_path));
    }
    if let Some(byte_offset) = base_name.find(needle) {
        let offset = len(base_name.get(..byte_offset).unwrap_or_default());
        return Some(6_000 - offset * 10 - len(base_name));
    }
    if let Some(byte_offset) = lower_path.find(needle) {
        let offset = len(lower_path.get(..byte_offset).unwrap_or_default());
        return Some(4_000 - offset * 2 - len(lower_path));
    }
    None
}
