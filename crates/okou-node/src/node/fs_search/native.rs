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

    /// Called on the blocking worker that commits the upload.
    pub(crate) fn invalidate(&self) {
        self.cache.blocking_lock().invalidate();
    }

    pub async fn search(self: &Arc<Self>, root: &Path, query: &str, limit: usize) -> SearchResult {
        // Use the same path that passed the workspace access check. Lexically
        // folding a parent component in HOME can cross a directory link.
        let limit = limit.clamp(1, 100);
        let lookup = self.cache.lock().await.lookup(
            root,
            Instant::now(),
            Some(&mut |scan_id| {
                let index = self.clone();
                let root = root.to_path_buf();
                tokio::spawn(async move {
                    index.rebuild(&root, scan_id).await;
                });
            }),
        );
        let snapshot = match lookup {
            Lookup::Hit(snapshot) => snapshot,
            Lookup::Miss(scan_id) => self.rebuild(root, scan_id).await,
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

async fn scan(root: &Path, max_files: usize) -> Arc<Snapshot> {
    let root = root.to_path_buf();
    tokio::task::spawn_blocking(move || scan_with_walker(&root, max_files))
        .await
        .unwrap_or_else(|_| Snapshot::from_files(Vec::new(), true))
}

// WalkBuilder reports malformed globs but suppresses I/O errors when loading
// project rules, including invalid UTF-8 lines. Check readability separately
// without reimplementing its matching, precedence or Git exclusions.
fn incomplete_rules(dir: &Path) -> bool {
    use std::io::{BufRead, BufReader, ErrorKind};
    use std::os::unix::fs::OpenOptionsExt;

    [".ignore", ".gitignore"].iter().any(|name| {
        let file = std::fs::File::options()
            .read(true)
            .custom_flags(libc::O_NONBLOCK)
            .open(dir.join(name));
        match file {
            Ok(file) => {
                if !file.metadata().is_ok_and(|meta| meta.is_file()) {
                    return true;
                }
                let mut reader = BufReader::new(file);
                let mut line = String::new();
                loop {
                    line.clear();
                    match reader.read_line(&mut line) {
                        Ok(0) => return false,
                        Ok(_) => {}
                        Err(_) => return true,
                    }
                }
            }
            Err(error) => error.kind() != ErrorKind::NotFound,
        }
    })
}

fn scan_with_walker(root: &Path, max_files: usize) -> Arc<Snapshot> {
    let mut files = Vec::new();
    // WalkBuilder loads ancestor rules from the resolved workspace, which
    // can have different parents from the link selected in the picker.
    let mut truncated = match root.canonicalize() {
        Ok(target) => target.ancestors().skip(1).any(incomplete_rules),
        Err(_) => true,
    };
    let walker = ignore::WalkBuilder::new(root)
        .require_git(false)
        .filter_entry(|entry| {
            entry.depth() == 0
                || !entry.file_type().is_some_and(|kind| kind.is_dir())
                || !skipped_directory(entry.file_name())
        })
        .build();
    for entry in walker {
        let Ok(entry) = entry else {
            truncated = true;
            continue;
        };
        // The walker enters a symlinked root but reports its type as a link.
        if !truncated && (entry.depth() == 0 || entry.file_type().is_some_and(|kind| kind.is_dir()))
        {
            truncated = entry.error().is_some() || incomplete_rules(entry.path());
        }
        if entry.file_type().is_some_and(|kind| kind.is_file())
            && let Ok(relative) = entry.path().strip_prefix(root)
        {
            if files.len() == max_files {
                truncated = true;
                break;
            }
            if let Some(path) = relative.to_str() {
                files.push(path.to_owned());
            } else {
                truncated = true;
            }
        }
    }
    Snapshot::from_files(files, truncated)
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
            ("caf\u{FFFD}.txt", ""),
            ("last.txt", ""),
            ("中文测试.md", ""),
        ] {
            std::fs::write(dir.path().join(name), text).unwrap();
        }
        // Lossy decoding would report the real U+FFFD name twice.
        std::fs::write(
            dir.path().join(std::ffi::OsStr::from_bytes(b"caf\xe9.txt")),
            "",
        )
        .unwrap();
        let index = Arc::new(WorkspaceFileIndex::new(100, 5));
        let result = index.search(dir.path(), "", 100).await;
        assert!(result.truncated);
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
    async fn search_follows_the_filesystem_parent_of_a_linked_home() {
        let dir = tempfile::tempdir().unwrap();
        let actual = dir.path().join("actual");
        std::fs::create_dir_all(actual.join("nested")).unwrap();
        std::fs::write(actual.join("note"), "").unwrap();
        std::os::unix::fs::symlink(actual.join("nested"), dir.path().join("link")).unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let result = index.search(&dir.path().join("link/.."), "note", 10).await;
        assert_eq!(result.items, [item("note", "file")]);
    }

    #[tokio::test]
    async fn linked_workspaces_check_the_rules_used_by_the_walker() {
        use std::os::unix::fs::symlink;

        let dir = tempfile::tempdir().unwrap();
        let project = dir.path().join("project");
        let src = project.join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("note"), "").unwrap();
        std::fs::write(project.join(".ignore"), b"\xff\n").unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        for (name, target, expected) in [("root", &project, "src/note"), ("nested", &src, "note")] {
            let link = dir.path().join(name);
            symlink(target, &link).unwrap();
            let result = index.search(&link, "note", 10).await;
            assert_eq!(result.items, [item(expected, "file")]);
            assert!(result.truncated, "{name}: {result:?}");
        }
        let clean = dir.path().join("clean");
        std::fs::create_dir(&clean).unwrap();
        let link = project.join("outside");
        symlink(clean, &link).unwrap();
        assert!(!index.search(&link, "", 10).await.truncated);
    }

    #[tokio::test]
    async fn incomplete_walk_survives_a_hit_but_a_full_page_can_be_complete() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        std::fs::write(root.join("first"), "").unwrap();
        assert!(!scan_with_walker(root, 1).truncated);
        std::fs::write(root.join("second"), "").unwrap();
        assert!(scan_with_walker(root, 1).truncated);

        std::fs::write(root.join(".ignore"), b"\xff\nsecond\n").unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let result = index.search(root, "", 10).await;
        assert_eq!(result.items, [item("first", "file")]);
        assert!(result.truncated);
        std::fs::remove_file(root.join(".ignore")).unwrap();
        let cached = index.search(root, "second", 1).await;
        assert!(cached.items.is_empty() && cached.truncated);
    }

    #[tokio::test]
    async fn walker_skips_ignored_directories() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("node_modules/x")).unwrap();
        std::fs::create_dir_all(dir.path().join("src")).unwrap();
        std::fs::write(dir.path().join("node_modules/x/i.js"), "").unwrap();
        std::fs::write(dir.path().join("src/main.rs"), "").unwrap();
        let scan = scan_with_walker(dir.path(), 10);
        assert!(!scan.truncated);
        assert_eq!(
            scan.items,
            vec![item("src", "directory"), item("src/main.rs", "file")]
        );
    }
}
