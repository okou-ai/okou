//! Workspace `@` file search. Ported from the Desktop `WorkspaceFileIndex.swift`:
//! `rg --files` (or a bounded walker), files plus their parent directories,
//! depth-then-path ordering, and the same fuzzy ranking.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::Serialize;
use tokio::io::{AsyncBufReadExt, BufReader};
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

fn ripgrep_path() -> Option<PathBuf> {
    let mut candidates = Vec::new();
    // Desktop bundles `rg` next to the node binary in Contents/Helpers.
    if let Ok(exe) = std::env::current_exe()
        && let Some(dir) = exe.parent()
    {
        candidates.push(dir.join("rg"));
    }
    for path in ["/opt/homebrew/bin/rg", "/usr/local/bin/rg", "/usr/bin/rg"] {
        candidates.push(PathBuf::from(path));
    }
    candidates
        .into_iter()
        .find(|candidate| is_executable(candidate))
}

fn is_executable(path: &Path) -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::fs::metadata(path)
        .is_ok_and(|meta| meta.is_file() && meta.permissions().mode() & 0o111 != 0)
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
    if let Some(rg) = ripgrep_path()
        && let Some(result) = scan_with_ripgrep(&rg, root, max_files).await
    {
        return result;
    }
    let root = root.to_path_buf();
    tokio::task::spawn_blocking(move || scan_with_walker(&root, max_files))
        .await
        .unwrap_or_default()
}

async fn scan_with_ripgrep(
    rg: &Path,
    root: &Path,
    max_files: usize,
) -> Option<(Vec<SearchItem>, bool)> {
    let mut child = tokio::process::Command::new(rg)
        .args([
            "--files",
            "--color=never",
            "--glob",
            "!.git",
            "--glob",
            "!.git/**",
        ])
        .current_dir(root)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .ok()?;
    let stdout = child.stdout.take()?;
    // `rg` prints raw path bytes. Decode each line lossily, as the walker
    // does, so a name that is not UTF-8 neither ends the scan early nor drops
    // the files after it.
    let mut lines = BufReader::new(stdout).split(b'\n');
    let mut files = Vec::new();
    let mut truncated = false;
    while let Ok(Some(raw)) = lines.next_segment().await {
        let line = String::from_utf8_lossy(&raw);
        let line = line.strip_suffix('\r').unwrap_or(&line);
        let line = line.strip_prefix("./").unwrap_or(line);
        if line.is_empty() {
            continue;
        }
        files.push(line.to_string());
        if files.len() >= max_files {
            truncated = true;
            let _ = child.start_kill();
            break;
        }
    }
    // Close the pipe before waiting: after a read error `rg` could otherwise
    // block on a full pipe and never exit.
    drop(lines);
    let _ = child.wait().await;
    Some((build_items(files), truncated))
}

fn scan_with_walker(root: &Path, max_files: usize) -> (Vec<SearchItem>, bool) {
    let mut files = Vec::new();
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let name = entry.file_name();
            if SKIPPED_DIRS.iter().any(|skip| name == *skip) {
                continue;
            }
            let Ok(file_type) = entry.file_type() else {
                continue;
            };
            if file_type.is_symlink() {
                continue;
            }
            let path = entry.path();
            if file_type.is_dir() {
                stack.push(path);
                continue;
            }
            if let Ok(relative) = path.strip_prefix(root) {
                files.push(relative.to_string_lossy().into_owned());
                if files.len() >= max_files {
                    return (build_items(files), true);
                }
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
    let mut scored: Vec<(&SearchItem, i64)> = items
        .iter()
        .filter_map(|item| fuzzy_score(&item.path, &needle).map(|score| (item, score)))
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

fn fuzzy_score(path: &str, needle: &str) -> Option<i64> {
    let lower_path = path.to_lowercase();
    let base_name = lower_path.rsplit('/').next().unwrap_or(&lower_path);
    if base_name == needle {
        return Some(10_000);
    }
    if base_name.starts_with(needle) {
        return Some(8_000 - len(base_name));
    }
    if lower_path.starts_with(needle) {
        return Some(7_000 - len(&lower_path));
    }
    if let Some(byte_offset) = base_name.find(needle) {
        let offset = len(base_name.get(..byte_offset).unwrap_or_default());
        return Some(6_000 - offset * 10 - len(base_name));
    }
    if let Some(byte_offset) = lower_path.find(needle) {
        let offset = len(lower_path.get(..byte_offset).unwrap_or_default());
        return Some(4_000 - offset * 2 - len(&lower_path));
    }
    // Subsequence fuzzy match across path segments.
    let chars: Vec<char> = lower_path.chars().collect();
    let mut score: i64 = 1_000;
    let mut index = 0usize;
    let mut consecutive: i64 = 0;
    for needle_char in needle.chars() {
        let found = chars
            .get(index..)?
            .iter()
            .position(|c| *c == needle_char)
            .map(|pos| pos + index)?;
        if found == index {
            consecutive += 1;
            score += 20 + consecutive * 10;
        } else {
            consecutive = 0;
            if found == 0 {
                score += 30;
            } else if let Some(prev) = found.checked_sub(1).and_then(|i| chars.get(i))
                && matches!(prev, '/' | '-' | '_' | '.')
            {
                score += 25;
            }
        }
        index = found + 1;
    }
    Some(score - len(&lower_path))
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
    async fn ripgrep_scan_keeps_names_that_are_not_utf8_and_the_files_after_them() {
        use std::os::unix::fs::PermissionsExt;
        let dir = std::env::temp_dir().join(format!("okou-rg-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        // Stands in for `rg --files`: a Latin-1 name, then more output than a
        // pipe buffer holds, then one last file.
        let rg = dir.join("rg");
        std::fs::write(
            &rg,
            "#!/bin/sh\nprintf 'caf\\351.txt\\n'\ni=0\nwhile [ $i -lt 4000 ]; do \
             printf 'dir/file-%05d-padding-padding.txt\\n' $i; i=$((i+1)); done\n\
             printf 'last.txt\\n'\n",
        )
        .unwrap();
        std::fs::set_permissions(&rg, std::fs::Permissions::from_mode(0o700)).unwrap();

        let (items, truncated) = tokio::time::timeout(
            Duration::from_secs(10),
            scan_with_ripgrep(&rg, &dir, 10_000),
        )
        .await
        .expect("the scan finishes")
        .expect("rg runs");
        std::fs::remove_dir_all(&dir).unwrap();

        assert!(!truncated);
        let paths: HashSet<&str> = items.iter().map(|item| item.path.as_str()).collect();
        assert!(paths.contains("caf\u{FFFD}.txt"));
        assert!(paths.contains("dir/file-03999-padding-padding.txt"));
        assert!(paths.contains("last.txt"));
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
