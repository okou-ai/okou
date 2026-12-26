//! Local filesystem traversal and desktop background refresh.

use super::*;
use std::fs::{File, metadata};
use std::io::{self, BufRead, BufReader, ErrorKind};
use std::sync::atomic::{AtomicBool, Ordering::Relaxed};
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

fn open_rule(path: &Path) -> io::Result<BufReader<File>> {
    use std::os::unix::fs::OpenOptionsExt;

    File::options()
        .read(true)
        .custom_flags(libc::O_NONBLOCK)
        .open(path)
        .map(BufReader::new)
}

// The walker opens these paths itself before yielding a directory. A special
// file can block that open even when our own read uses O_NONBLOCK.
fn safe_to_open(path: &Path) -> io::Result<bool> {
    let meta = metadata(path)?;
    if meta.is_dir() {
        return Err(ErrorKind::IsADirectory.into());
    }
    Ok(meta.is_file())
}

fn safe_rule(path: &Path, check_text: bool) -> io::Result<bool> {
    let safe = safe_to_open(path)?;
    // WalkBuilder reports malformed globs but suppresses I/O errors,
    // including invalid UTF-8 lines. Leave matching to the walker.
    if safe && check_text {
        let mut reader = open_rule(path)?;
        let mut line = String::new();
        while reader.read_line(&mut line)? != 0 {
            line.clear();
        }
    }
    Ok(safe)
}

fn safe_git_exclude(dir: &Path, check_text: bool) -> io::Result<bool> {
    let git = dir.join(".git");
    if !metadata(&git)?.is_file() {
        return safe_rule(&git.join("info/exclude"), check_text);
    }

    // A linked worktree has a .git file. Follow the same two pointers as
    // ignore's walker, including a dot-relative commondir such as "../..".
    let Some(line) = open_rule(&git)?.lines().next().transpose()? else {
        return Ok(true);
    };
    let Some(git_dir) = line.strip_prefix("gitdir: ") else {
        return Ok(true);
    };
    let marker = Path::new(git_dir).join("commondir");
    if !safe_to_open(&marker)? {
        return Ok(false);
    }
    let Some(common) = open_rule(&marker)?.lines().next().transpose()? else {
        return Ok(true);
    };
    let common = if common.starts_with('.') {
        Path::new(git_dir).join(common)
    } else {
        PathBuf::from(common)
    };
    safe_rule(&common.join("info/exclude"), check_text)
}

fn can_visit(dir: &Path, incomplete: &AtomicBool) -> bool {
    let visit = |result: io::Result<bool>| match result {
        Ok(true) => true,
        Ok(false) => {
            incomplete.store(true, Relaxed);
            false
        }
        Err(e) => {
            // Missing rules are normal. Keep partial results on read errors.
            if !matches!(e.kind(), ErrorKind::NotFound | ErrorKind::NotADirectory) {
                incomplete.store(true, Relaxed);
            }
            true
        }
    };
    let check_text = || !incomplete.load(Relaxed);
    visit(safe_rule(&dir.join(".ignore"), check_text()))
        && visit(safe_rule(&dir.join(".gitignore"), check_text()))
        && visit(safe_git_exclude(dir, check_text()))
}

fn scan_with_walker(root: &Path, max_files: usize) -> Arc<Snapshot> {
    let mut files = Vec::new();
    // The filter only sees descendants. Check the root and the same resolved
    // ancestors that WalkBuilder uses before it reads any rules.
    let incomplete = Arc::new(AtomicBool::new(false));
    let Ok(target) = root.canonicalize() else {
        return Snapshot::from_files(files, true);
    };
    if !target.ancestors().all(|dir| can_visit(dir, &incomplete)) {
        return Snapshot::from_files(files, true);
    }
    let child_incomplete = incomplete.clone();
    let walker = ignore::WalkBuilder::new(root)
        .require_git(false)
        .filter_entry(move |entry| {
            entry.depth() == 0
                || !entry.file_type().is_some_and(|kind| kind.is_dir())
                || (!skipped_directory(entry.file_name())
                    && can_visit(entry.path(), &child_incomplete))
        })
        .build();
    for entry in walker {
        let Ok(entry) = entry else {
            incomplete.store(true, Relaxed);
            continue;
        };
        if entry.error().is_some() {
            incomplete.store(true, Relaxed);
        }
        if entry.file_type().is_some_and(|kind| kind.is_file())
            && let Ok(relative) = entry.path().strip_prefix(root)
        {
            if files.len() == max_files {
                incomplete.store(true, Relaxed);
                break;
            }
            if let Some(path) = relative.to_str() {
                files.push(path.to_owned());
            } else {
                incomplete.store(true, Relaxed);
            }
        }
    }
    Snapshot::from_files(files, incomplete.load(Relaxed))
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
    async fn linked_worktrees_check_the_shared_git_exclude_file() {
        use std::fs;
        use std::os::unix::{fs::symlink, net::UnixListener};

        let dir = tempfile::tempdir().unwrap();
        let common = dir.path().join(".git-common");
        let admin = common.join("worktrees/topic");
        let exclude = common.join("info/exclude");
        let project = dir.path().join("topic");
        let src = project.join("src");
        fs::create_dir_all(&admin).unwrap();
        fs::create_dir_all(common.join("info")).unwrap();
        fs::create_dir_all(&src).unwrap();
        fs::write(
            project.join(".git"),
            format!("gitdir: {}\n", admin.display()),
        )
        .unwrap();
        let marker = admin.join("commondir");
        fs::write(&marker, "../..\n").unwrap();
        fs::write(src.join("note"), "").unwrap();
        fs::write(src.join("skip.log"), "").unwrap();

        for (rules, partial) in [(b"*.log\n".as_slice(), false), (b"\xff\n*.log\n", true)] {
            fs::write(&exclude, rules).unwrap();
            let index = Arc::new(WorkspaceFileIndex::default());
            let result = index.search(&src, "", 10).await;
            assert_eq!(result.items, [item("note", "file")]);
            assert_eq!(result.truncated, partial);
        }

        let socket = dir.path().join("rules.sock");
        let _listener = UnixListener::bind(&socket).unwrap();
        for path in [exclude, marker] {
            fs::remove_file(&path).unwrap();
            symlink(&socket, &path).unwrap();
            let index = Arc::new(WorkspaceFileIndex::default());
            let result = index.search(&project, "", 10).await;
            assert!(
                result.items.is_empty() && result.truncated,
                "{path:?}: {result:?}"
            );
        }
    }

    #[tokio::test]
    async fn special_rule_files_skip_only_the_affected_subtree() {
        use std::os::unix::{fs::symlink, net::UnixListener};

        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let project = root.join("project");
        let src = project.join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(root.join("visible"), "").unwrap();
        std::fs::write(src.join("note"), "").unwrap();
        // A socket exercises the same non-regular file check as a named pipe
        // without hanging the test process if the walker opens it.
        let socket = root.join("rules.sock");
        let _listener = UnixListener::bind(&socket).unwrap();
        symlink(&socket, project.join(".gitignore")).unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let result = index.search(root, "", 10).await;
        assert_eq!(result.items, [item("visible", "file")]);
        assert!(result.truncated);
        for workspace in [&project, &src] {
            let result = index.search(workspace, "", 10).await;
            assert!(result.items.is_empty() && result.truncated, "{result:?}");
        }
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
