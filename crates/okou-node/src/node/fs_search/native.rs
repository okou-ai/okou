//! Local filesystem traversal and desktop background refresh.

use super::*;
use tokio::sync::Mutex;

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
        let lookup = self.cache.lock().await.lookup(
            &root,
            Instant::now(),
            Some(&mut |scan_id| {
                let index = self.clone();
                let root = root.clone();
                tokio::spawn(async move {
                    index.rebuild(&root, scan_id).await;
                });
            }),
        );
        let snapshot = match lookup {
            Lookup::Hit(snapshot) => snapshot,
            Lookup::Miss(scan_id) => self.rebuild(&root, scan_id).await,
        };
        rank(
            &snapshot.items,
            snapshot.truncated,
            query,
            limit,
            &HashMap::new(),
        )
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
                || !skipped_directory(entry.file_name())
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
        let Lookup::Miss(first) = index.cache.lock().await.lookup(root, Instant::now(), None)
        else {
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
        let mut refresh = None;
        index
            .cache
            .lock()
            .await
            .lookup(root, stale, Some(&mut |id| refresh = Some(id)));
        refresh.expect("expected a background refresh")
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
        let result = rank(&items, false, "package.json", 10, &HashMap::new());
        assert_eq!(
            result.items.first().map(|i| i.path.as_str()),
            Some("package.json")
        );
        assert_eq!(
            result.items.get(1).map(|i| i.path.as_str()),
            Some("docs/package.json.md")
        );
        assert!(
            rank(&items, false, "zzz", 10, &HashMap::new())
                .items
                .is_empty()
        );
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
