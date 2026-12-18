//! Workspace file search with a bounded, ignore-aware index.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use nucleo_matcher::{Config, Matcher, Utf32Str};
use serde::Serialize;
use tokio::sync::Mutex;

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
}

struct Entry {
    snapshot: Option<Arc<Snapshot>>,
    last_accessed: Instant,
    // Starts at admission and advances on publication or refresh ownership.
    // An older scan must never publish, even if this path was evicted and reused.
    min_scan: u64,
    refreshing: bool,
}

enum Lookup {
    Hit(Arc<Snapshot>),
    Refresh(Arc<Snapshot>, u64),
    Miss(u64),
}

#[derive(Default)]
struct Cache {
    entries: HashMap<PathBuf, Entry>,
    max_cached: usize,
    sequence: u64,
}

impl Cache {
    fn lookup(&mut self, root: &Path, now: Instant) -> Lookup {
        self.sequence += 1;
        if let Some(entry) = self.entries.get_mut(root) {
            entry.last_accessed = now;
            let Some(snapshot) = &entry.snapshot else {
                // Overlapping cold scans can each answer their own request.
                return Lookup::Miss(self.sequence);
            };
            if !entry.refreshing && now.duration_since(snapshot.built_at) > STALE_AFTER {
                entry.refreshing = true;
                entry.min_scan = self.sequence;
                return Lookup::Refresh(snapshot.clone(), self.sequence);
            }
            return Lookup::Hit(snapshot.clone());
        }

        // Reserve before scanning so eviction also invalidates in-flight work.
        if self.entries.len() >= self.max_cached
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

pub struct WorkspaceFileIndex {
    max_files: usize,
    cache: Mutex<Cache>,
}

impl Default for WorkspaceFileIndex {
    fn default() -> Self {
        Self::new(DEFAULT_MAX_FILES, DEFAULT_MAX_CACHED_WORKSPACES)
    }
}

impl WorkspaceFileIndex {
    pub fn new(max_files: usize, max_cached: usize) -> Self {
        Self {
            max_files,
            cache: Mutex::new(Cache {
                max_cached,
                ..Cache::default()
            }),
        }
    }

    pub async fn search(
        self: &Arc<Self>,
        workspace: &Path,
        query: &str,
        limit: usize,
    ) -> SearchResult {
        let root = normalize(workspace);
        let limit = limit.clamp(1, 100);
        let lookup = self.cache.lock().await.lookup(&root, Instant::now());
        let snapshot = match lookup {
            Lookup::Hit(snapshot) => snapshot,
            Lookup::Refresh(snapshot, scan_id) => {
                let index = self.clone();
                tokio::spawn(async move {
                    index.rebuild(&root, scan_id).await;
                });
                snapshot
            }
            Lookup::Miss(scan_id) => self.rebuild(&root, scan_id).await,
        };
        rank(&snapshot.items, snapshot.truncated, query, limit)
    }

    async fn rebuild(&self, root: &Path, scan_id: u64) -> Arc<Snapshot> {
        let snapshot = scan(root, self.max_files).await;
        self.cache
            .lock()
            .await
            .publish(root, scan_id, snapshot.clone());
        snapshot
    }
}

fn normalize(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for component in path.components() {
        match component {
            std::path::Component::ParentDir => {
                out.pop();
            }
            std::path::Component::CurDir => {}
            other => out.push(other.as_os_str()),
        }
    }
    out
}

async fn scan(root: &Path, max_files: usize) -> Arc<Snapshot> {
    let (items, truncated) = scan_files(root, max_files).await;
    Arc::new(Snapshot {
        items,
        truncated,
        built_at: Instant::now(),
    })
}

async fn scan_files(root: &Path, max_files: usize) -> (Vec<SearchItem>, bool) {
    let root = root.to_path_buf();
    tokio::task::spawn_blocking(move || scan_with_walker(&root, max_files))
        .await
        .unwrap_or_default()
}

fn scan_with_walker(root: &Path, max_files: usize) -> (Vec<SearchItem>, bool) {
    let mut files = Vec::new();
    let walker = ignore::WalkBuilder::new(root)
        .require_git(false)
        .filter_entry(|entry| {
            entry.depth() == 0
                || !entry.file_type().is_some_and(|kind| kind.is_dir())
                || !SKIPPED_DIRS.iter().any(|name| entry.file_name() == *name)
        })
        .build();
    for entry in walker.flatten() {
        if entry.file_type().is_some_and(|kind| kind.is_file())
            && let Ok(relative) = entry.path().strip_prefix(root)
        {
            files.push(relative.to_string_lossy().into_owned());
            if files.len() >= max_files {
                return (build_items(files), true);
            }
        }
    }
    (build_items(files), false)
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

fn rank(items: &[SearchItem], truncated: bool, query: &str, limit: usize) -> SearchResult {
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
            let path = item.path.to_lowercase();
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

#[cfg(test)]
mod tests {
    use super::*;

    fn item(path: &str, kind: &'static str) -> SearchItem {
        SearchItem {
            path: path.to_string(),
            kind,
        }
    }

    #[tokio::test]
    async fn late_cold_scan_keeps_the_newer_workspace_snapshot() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let index = Arc::new(WorkspaceFileIndex::default());
        std::fs::write(root.join("old.txt"), "").unwrap();

        // Pause the first real scan at the publication boundary.
        let Lookup::Miss(first) = index.cache.lock().await.lookup(root, Instant::now()) else {
            panic!("expected a cold workspace");
        };
        let old = scan(root, index.max_files).await;
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        let newer = index.search(root, "", 10).await;
        assert_eq!(newer.items, [item("new.txt", "file")]);

        index.cache.lock().await.publish(root, first, old);
        // A cold rescan would see this additional file.
        std::fs::write(root.join("later.txt"), "").unwrap();
        assert_eq!(index.search(root, "", 10).await, newer);
    }

    async fn begin_refresh(index: &Arc<WorkspaceFileIndex>, root: &Path) -> u64 {
        std::fs::write(root.join("old.txt"), "").unwrap();
        index.search(root, "", 10).await;
        let stale = Instant::now() + STALE_AFTER + Duration::from_secs(1);
        let Lookup::Refresh(_, scan_id) = index.cache.lock().await.lookup(root, stale) else {
            panic!("expected a background refresh");
        };
        scan_id
    }

    #[tokio::test]
    async fn refresh_cannot_publish_into_a_reinserted_workspace() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::new(10, 1));
        let first = begin_refresh(&index, root).await;
        let old = scan(root, index.max_files).await;
        std::fs::write(other.path().join("other.txt"), "").unwrap();
        assert_eq!(
            index.search(other.path(), "", 10).await.items,
            [item("other.txt", "file")]
        );
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        let newer = index.search(root, "", 10).await;
        assert_eq!(newer.items, [item("new.txt", "file")]);

        index.cache.lock().await.publish(root, first, old);
        std::fs::write(root.join("later.txt"), "").unwrap();
        assert_eq!(index.search(root, "", 10).await, newer);
    }

    #[tokio::test]
    async fn a_refresh_can_publish_after_another_workspace_finishes() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let refresh = begin_refresh(&index, root).await;
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        index.search(other.path(), "", 10).await;
        index.rebuild(root, refresh).await;
        std::fs::write(root.join("later.txt"), "").unwrap();
        assert_eq!(
            index.search(root, "", 10).await.items,
            [item("new.txt", "file")]
        );
    }

    #[test]
    fn builds_files_and_parent_directories_in_depth_order() {
        let items = build_items(vec![
            "src/lib/a.ts".into(),
            "README.md".into(),
            "src/b.ts".into(),
        ]);
        assert_eq!(
            items,
            vec![
                item("README.md", "file"),
                item("src", "directory"),
                item("src/b.ts", "file"),
                item("src/lib", "directory"),
                item("src/lib/a.ts", "file"),
            ]
        );
    }

    #[test]
    fn ranks_exact_basename_before_prefix_and_subsequence_matches() {
        let items = build_items(vec![
            "docs/package.json.md".into(),
            "package.json".into(),
            "apps/pkg/a.json".into(),
        ]);
        let result = rank(&items, false, "package.json", 10);
        assert_eq!(
            result.items.first().map(|i| i.path.as_str()),
            Some("package.json")
        );
        assert_eq!(
            result.items.get(1).map(|i| i.path.as_str()),
            Some("docs/package.json.md")
        );
        assert!(rank(&items, false, "zzz", 10).items.is_empty());
    }

    #[tokio::test]
    async fn searches_ignored_workspaces_and_non_utf8_names_consistently() {
        use std::os::unix::ffi::OsStrExt;
        let dir = tempfile::tempdir().unwrap();
        for (name, text) in [
            (".gitignore", "*.log"),
            ("out.log", ""),
            (".hidden", ""),
            ("last.txt", ""),
            ("中文测试.md", ""),
        ] {
            std::fs::write(dir.path().join(name), text).unwrap();
        }
        std::fs::write(
            dir.path().join(std::ffi::OsStr::from_bytes(b"caf\xe9.txt")),
            "",
        )
        .unwrap();
        let index = Arc::new(WorkspaceFileIndex::new(100, 5));
        let result = index.search(dir.path(), "", 100).await;
        assert_eq!(
            result.items,
            vec![
                item("caf\u{FFFD}.txt", "file"),
                item("last.txt", "file"),
                item("中文测试.md", "file")
            ]
        );
        assert_eq!(
            index.search(dir.path(), "中测", 10).await.items,
            vec![item("中文测试.md", "file")]
        );
    }

    #[tokio::test]
    async fn walker_skips_ignored_directories() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("node_modules/x")).unwrap();
        std::fs::create_dir_all(dir.path().join("src")).unwrap();
        std::fs::write(dir.path().join("node_modules/x/i.js"), "").unwrap();
        std::fs::write(dir.path().join("src/main.rs"), "").unwrap();
        let (items, truncated) = scan_with_walker(dir.path(), 10);
        assert!(!truncated);
        assert_eq!(
            items,
            vec![item("src", "directory"), item("src/main.rs", "file")]
        );
    }
}
