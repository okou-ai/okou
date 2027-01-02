//! Local filesystem traversal and desktop background refresh.

use super::rules::{Rules, Source};
use super::*;
use crate::node::files::local::FileVersion;
use ignore::gitignore::{Gitignore, GitignoreBuilder, gitconfig_excludes_path};
use std::fs::{File, FileType};
use std::io::{self, BufRead, BufReader, ErrorKind};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::sync::OnceLock;
use tokio::sync::{Mutex, MutexGuard};
use walkdir::WalkDir;

pub struct WorkspaceFileIndex {
    max_files: usize,
    cache: Mutex<Cache>,
    #[cfg(test)]
    scans: std::sync::atomic::AtomicUsize,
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
            #[cfg(test)]
            scans: Default::default(),
            cache: Mutex::new(Cache {
                max_cached,
                ..Cache::default()
            }),
        }
    }

    #[cfg(test)]
    pub(crate) fn scans(&self) -> usize {
        self.scans.load(std::sync::atomic::Ordering::Relaxed)
    }

    pub(crate) fn invalidate(&self) {
        self.cache.blocking_lock().invalidate();
    }

    pub(crate) async fn invalidate_async(&self) {
        self.cache.lock().await.invalidate();
    }

    pub(crate) fn invalidate_upload(&self, path: &Path, parent: (u64, u64)) {
        // Direct writes need no path lookup. Only resolve the parent if
        // another workspace could keep its index.
        {
            let mut cache = self.cache.blocking_lock();
            cache.entries.retain(|root, _| !path.starts_with(root));
            if cache.entries.is_empty() {
                return;
            }
        }
        let Some(destination) = path.parent().and_then(|dir| dir.canonicalize().ok()) else {
            return self.invalidate();
        };
        let mut cache = self.cache.blocking_lock();
        // Fence overlapping cold scans even for retained roots.
        cache.sequence += 1;
        let upload = cache.sequence;
        let check = Arc::new(UploadCheck::default());
        cache.entries.retain(|_, entry| {
            // A refresh may have discovered new dependencies. Discard its
            // expired snapshot too, or repeated uploads can keep it alive.
            if entry.refreshing {
                return false;
            }
            entry.min_scan = upload;
            entry.pending_check = Some(check.clone());
            entry
                .snapshot
                .as_ref()
                .and_then(|snapshot| snapshot.scope.as_ref())
                .zip(entry.directory.as_ref())
                .is_some_and(|(scope, directory)| {
                    // A new descendant may contain matches, and a replacement
                    // ancestor may supply rules even if the root inode is unchanged.
                    !destination.starts_with(&directory.target)
                        && !directory.target.starts_with(&destination)
                        && !scope.directories.contains_key(&parent)
                })
        });
    }

    async fn checked_cache(
        &self,
        root: &Path,
        directory: &WorkspaceDirectory,
    ) -> io::Result<MutexGuard<'_, Cache>> {
        let mut cache = self.cache.lock().await;
        // Check only the workspace being reused. Consecutive PUTs replace
        // the pending check, and retained workspaces share one Git config read.
        if let Some(entry) = cache.entries.get(root)
            && entry.directory.as_ref() == Some(directory)
            && let Some(check) = entry.pending_check.clone()
            && let Some(snapshot) = entry.snapshot.clone()
        {
            let upload = entry.min_scan;
            drop(cache);
            let valid = tokio::task::spawn_blocking(move || check.accepts(&snapshot)).await?;
            cache = self.cache.lock().await;
            cache.finish_check(root, upload, valid);
        }
        Ok(cache)
    }

    pub async fn search(
        self: &Arc<Self>,
        root: &Path,
        query: &str,
        limit: usize,
    ) -> io::Result<SearchResult> {
        let path = root.to_owned();
        let Some(directory) = tokio::task::spawn_blocking(move || open_workspace(&path)).await??
        else {
            // An unresolved workspace cannot be walked or matched to a cached scan.
            return Ok(SearchResult {
                items: Vec::new(),
                truncated: true,
            });
        };
        let limit = limit.clamp(1, 100);
        let lookup = self.checked_cache(root, &directory).await?.lookup(
            root,
            Some(&directory),
            Instant::now(),
            Some(&mut |scan_id| {
                let index = self.clone();
                let root = root.to_path_buf();
                let target = directory.target.clone();
                tokio::spawn(async move {
                    index.rebuild(&root, target, scan_id).await;
                });
            }),
        );
        let snapshot = match lookup {
            Lookup::Hit(snapshot) => snapshot,
            Lookup::Miss(scan_id) => self.rebuild(root, directory.target, scan_id).await,
        };
        Ok(rank(
            &snapshot.items,
            snapshot.truncated,
            query,
            limit,
            &HashMap::new(),
        ))
    }

    async fn rebuild(&self, root: &Path, target: PathBuf, scan_id: u64) -> Arc<Snapshot> {
        let path = root.to_owned();
        #[cfg(test)]
        self.scans
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let max_files = self.max_files;
        let snapshot = tokio::task::spawn_blocking(move || walk(&path, &target, max_files))
            .await
            .unwrap_or_else(|_| Arc::new(Snapshot::from_files(Vec::new(), true)));
        self.cache
            .lock()
            .await
            .publish(root, scan_id, snapshot.clone());
        snapshot
    }
}

impl Cache {
    fn finish_check(&mut self, root: &Path, upload: u64, valid: bool) {
        // Another request may have checked or rebuilt the entry. If a PUT
        // overtook our check, a still-unverified snapshot needs a fresh scan.
        if let Some(entry) = self.entries.get_mut(root)
            && entry.pending_check.is_some()
        {
            if valid && entry.min_scan == upload {
                entry.pending_check = None;
            } else {
                self.entries.remove(root);
            }
        }
    }
}

// Check live read access even on a hit. Resolve once for both the cache
// comparison and the walk so they use the same chain of ancestor rules.
fn open_workspace(root: &Path) -> io::Result<Option<WorkspaceDirectory>> {
    let meta = File::options()
        .read(true)
        .custom_flags(libc::O_DIRECTORY)
        .open(root)?
        .metadata()?;
    Ok(root.canonicalize().ok().map(|target| WorkspaceDirectory {
        identity: (meta.dev(), meta.ino()),
        target,
    }))
}

// A PUT replaces a directory entry. Record the identities of directories
// visited by the walk or consulted for rules, including ancestors. An alias
// or a bind mount then matches the same pinned parent. Empty directories
// don't count against the file limit, so bound this evidence separately.
pub(super) struct Scope {
    directories: HashMap<(u64, u64), DirectoryDependency>,
    global: GlobalExcludes,
}

const GIT_EXCLUDE: &str = "info/exclude";

impl Source {
    // A cold walk can follow a Git pointer. Reuse requires a local Git directory.
    fn entry_name(self) -> &'static str {
        match self {
            Self::Ignore => ".ignore",
            Self::GitIgnore => ".gitignore",
            Self::Exclude => ".git",
        }
    }
}

struct DirectoryDependency {
    path: PathBuf,
    version: FileVersion,
    // Ancestors supply rules only. For a directory we listed, also track
    // subdirectory creation on filesystems where timestamps can share a tick.
    listing_links: Option<u64>,
    check_names: bool,
    // At most one file per source. Most directories have no rules.
    rules: Box<[(Source, FileVersion)]>,
}

#[derive(Default)]
pub(super) struct UploadCheck {
    global: OnceLock<Option<GlobalExcludes>>,
}

impl UploadCheck {
    fn accepts(&self, snapshot: &Snapshot) -> bool {
        snapshot.scope.as_ref().is_some_and(|scope| {
            self.global.get_or_init(GlobalExcludes::current).as_ref() == Some(&scope.global)
                && scope
                    .directories
                    .iter()
                    .all(|(&id, dir)| dir.still_valid(id))
        })
    }
}

impl DirectoryDependency {
    fn still_valid(&self, id: (u64, u64)) -> bool {
        let Ok(meta) = self.path.symlink_metadata() else {
            return false;
        };
        if (meta.dev(), meta.ino()) != id {
            return false;
        }
        // A new subtree can receive an upload through a bind mount. Neither
        // its parent identity nor that alias was necessarily in the walk.
        let unchanged = FileVersion::from(&meta) == self.version;
        if let Some(links) = self.listing_links
            && (!unchanged || links != meta.nlink())
        {
            return false;
        }
        // An in-place edit can expose a previously skipped subtree without
        // changing its parent's metadata. Always verify files we read.
        let check_names = !unchanged || self.check_names;
        Source::PRECEDENCE.into_iter().all(|source| {
            let previous = self.rules.iter().find(|(s, _)| *s == source).map(|r| r.1);
            if !check_names && previous.is_none() {
                return true;
            }
            let mut path = self.path.join(source.entry_name());
            if source == Source::Exclude {
                match path.symlink_metadata() {
                    Ok(meta) if meta.is_dir() => path.push(GIT_EXCLUDE),
                    Ok(_) => return false,
                    Err(e) => return e.kind() == ErrorKind::NotFound && previous.is_none(),
                }
            }
            match path.symlink_metadata() {
                Ok(meta) => meta.is_file() && previous == Some(FileVersion::from(&meta)),
                Err(e) => e.kind() == ErrorKind::NotFound && previous.is_none(),
            }
        })
    }
}

struct Dependencies<'a> {
    root: &'a Path,
    directories: Option<HashMap<(u64, u64), DirectoryDependency>>,
    path_bytes: usize,
    started: i64,
}

impl Dependencies<'_> {
    fn directory(
        &mut self,
        path: &Path,
        meta: Option<std::fs::Metadata>,
        has_git: bool,
        rules: Vec<(Source, FileVersion)>,
    ) {
        let Some(directories) = &mut self.directories else {
            return;
        };
        self.path_bytes += path.as_os_str().len();
        match meta {
            Some(meta) if directories.len() < 4096 && self.path_bytes <= 1024 * 1024 => {
                let id = (meta.dev(), meta.ino());
                let directory = DirectoryDependency {
                    path: path.to_owned(),
                    version: FileVersion::from(&meta),
                    listing_links: path.starts_with(self.root).then_some(meta.nlink()),
                    // Repository exclusions live below .git/info. Recent or
                    // coarse timestamps can also hide a change to a rule link.
                    check_names: has_git || meta.ctime_nsec() == 0 || meta.ctime() >= self.started,
                    rules: rules.into_boxed_slice(),
                };
                if directories.insert(id, directory).is_some() {
                    // One path cannot represent two different mount locations.
                    self.directories = None;
                }
            }
            _ => self.directories = None,
        }
    }
}

// A config sync can redirect core.excludesFile between the walk and a PUT.
// A missing file is a known input. Other metadata errors prevent reuse.
#[derive(PartialEq)]
struct GlobalExcludes {
    path: PathBuf,
    version: Option<FileVersion>,
}

impl GlobalExcludes {
    fn current() -> Option<Self> {
        let path = gitconfig_excludes_path()?;
        let version = match path.metadata() {
            Ok(meta) if meta.is_file() => Some(FileVersion::from(&meta)),
            Err(e) if e.kind() == ErrorKind::NotFound => None,
            _ => return None,
        };
        Some(Self { path, version })
    }
}

// Use the same resolved path for the matcher and the snapshot. Like
// Gitignore::global, retain valid patterns even after a parse error.
fn global_rules() -> (Gitignore, Option<GlobalExcludes>) {
    let (Ok(cwd), Some(input)) = (std::env::current_dir(), GlobalExcludes::current()) else {
        return (Gitignore::empty(), None);
    };
    if input.version.is_none() {
        return (Gitignore::empty(), Some(input));
    }
    let mut builder = GitignoreBuilder::new(cwd);
    let error = builder.add(&input.path);
    match builder.build() {
        Ok(rules) => (rules, error.is_none().then_some(input)),
        Err(_) => (Gitignore::empty(), None),
    }
}

enum RuleError {
    Unreadable,
    Special,
}

impl From<io::Error> for RuleError {
    fn from(_: io::Error) -> Self {
        Self::Unreadable
    }
}

// A missing rule is normal. Once the entry exists, a broken link or a
// failure opening the file makes the scan incomplete.
fn rule_type(path: &Path, deps: &mut Dependencies<'_>) -> io::Result<Option<FileType>> {
    match path.symlink_metadata() {
        Err(e) if e.kind() == ErrorKind::NotFound => Ok(None),
        Ok(meta) if meta.is_symlink() => {
            // The link target may be replaced through an unrelated path.
            deps.directories = None;
            Ok(Some(path.metadata()?.file_type()))
        }
        result => result.map(|meta| Some(meta.file_type())),
    }
}

struct RuleFile {
    reader: BufReader<File>,
    version: FileVersion,
}

impl RuleFile {
    fn first_line(self) -> Result<Option<String>, RuleError> {
        Ok(self.reader.lines().next().transpose()?)
    }
}

fn open_regular(path: &Path, kind: FileType) -> Result<RuleFile, RuleError> {
    if kind.is_dir() {
        return Err(RuleError::Unreadable);
    }
    if !kind.is_file() {
        return Err(RuleError::Special);
    }
    // Don't open a known device. A pipe can also replace the file between
    // stat and open, so check the descriptor before reading from it.
    let file = File::options()
        .read(true)
        .custom_flags(libc::O_NONBLOCK | libc::O_NOCTTY)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        return Err(RuleError::Special);
    }
    Ok(RuleFile {
        reader: BufReader::new(file),
        version: FileVersion::from(&meta),
    })
}

fn open_rule(path: &Path, deps: &mut Dependencies<'_>) -> Result<Option<RuleFile>, RuleError> {
    rule_type(path, deps)?
        .map(|kind| open_regular(path, kind))
        .transpose()
}

fn git_exclude(
    dir: &Path,
    git: &Path,
    kind: FileType,
    deps: &mut Dependencies<'_>,
) -> Result<Option<RuleFile>, RuleError> {
    if kind.is_dir() {
        return open_rule(&git.join(GIT_EXCLUDE), deps);
    }

    deps.directories = None;
    // Each Git pointer is relative to its containing directory. A separate
    // gitdir owns its own exclusions unless a worktree names a common one.
    let Some(line) = open_regular(git, kind)?.first_line()? else {
        return Ok(None);
    };
    let Some(git_dir) = line.strip_prefix("gitdir: ") else {
        return Ok(None);
    };
    let git_dir = dir.join(git_dir);
    let common = match open_rule(&git_dir.join("commondir"), deps)? {
        Some(marker) => git_dir.join(marker.first_line()?.ok_or(RuleError::Unreadable)?),
        None => git_dir,
    };
    open_rule(&common.join(GIT_EXCLUDE), deps)
}

fn add_rules(
    dir: &Path,
    rules: &mut Rules,
    truncated: &mut bool,
    deps: &mut Dependencies<'_>,
) -> bool {
    // Observe the directory before inspecting any of its rule paths.
    let meta = deps.directories.as_ref().and_then(|_| dir.metadata().ok());
    let mut has_git = false;
    let mut versions = Vec::new();
    for source in Source::PRECEDENCE {
        let path = dir.join(source.entry_name());
        let result = match rule_type(&path, deps) {
            Ok(None) => continue,
            Ok(Some(kind)) if source == Source::Exclude => {
                has_git = true;
                git_exclude(dir, &path, kind, deps)
            }
            Ok(Some(kind)) => open_regular(&path, kind).map(Some),
            Err(_) => Err(RuleError::Unreadable),
        };
        match result {
            Ok(Some(file)) => {
                if deps.directories.is_some() {
                    versions.push((source, file.version));
                }
                rules.add(dir, source, file.reader, truncated);
            }
            Ok(None) => {}
            Err(RuleError::Special) => {
                *truncated = true;
                return false;
            }
            Err(RuleError::Unreadable) => *truncated = true,
        }
    }
    deps.directory(dir, meta, has_git, versions);
    true
}

fn walk(root: &Path, target: &Path, max_files: usize) -> Arc<Snapshot> {
    let mut files = Vec::new();
    let mut truncated = false;
    let mut rules = Rules::default();
    let mut deps = Dependencies {
        root: target,
        directories: Some(HashMap::new()),
        path_bytes: 0,
        started: chrono::Utc::now().timestamp(),
    };
    let parents: Vec<_> = target.ancestors().skip(1).collect();
    for dir in parents.into_iter().rev() {
        if !add_rules(dir, &mut rules, &mut truncated, &mut deps) {
            return Arc::new(Snapshot::from_files(files, true));
        }
    }
    let (global, input) = global_rules();
    // Match global rules against the original path relative to the CWD,
    // even when the workspace itself is a link.
    let linked = root != target;
    let global_match = |path: &Path, relative: &Path, directory: bool| {
        if global.is_empty() {
            return None;
        }
        let matched = if linked {
            global.matched(root.join(relative), directory)
        } else {
            global.matched(path, directory)
        };
        (!matched.is_none()).then(|| matched.is_whitelist())
    };
    let mut before_dir = Vec::new();
    // Keep the walkdir 2 descriptor budget even in deeply nested workspaces.
    let mut walker = WalkDir::new(target).max_open(10).into_iter();
    while let Some(result) = walker.next() {
        let Ok(entry) = result else {
            truncated = true;
            continue;
        };
        // WalkDir is depth first. Restore the parent's rules before checking
        // the next sibling, even when we skipped the previous directory.
        let depth = entry.depth();
        if let Some(&len) = before_dir.get(depth) {
            rules.truncate(len);
            before_dir.truncate(depth);
        }
        let path = entry.path();
        let directory = entry.file_type().is_dir();
        let Ok(relative) = path.strip_prefix(target) else {
            truncated = true;
            continue;
        };
        if depth > 0
            && (entry
                .file_name()
                .to_str()
                .is_some_and(crate::node::files::staging)
                || !rules.included(path, directory, || global_match(path, relative, directory)))
        {
            if directory {
                walker.skip_current_dir();
            }
            continue;
        }
        if directory {
            before_dir.push(rules.len());
            if !add_rules(path, &mut rules, &mut truncated, &mut deps) {
                walker.skip_current_dir();
            }
        } else if entry.file_type().is_file() {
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
    let mut snapshot = Snapshot::from_files(files, truncated);
    if !truncated {
        snapshot.scope = deps
            .directories
            .zip(input)
            .map(|(directories, global)| Scope {
                directories,
                global,
            });
    }
    Arc::new(snapshot)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scan_with_walker(root: &Path, max_files: usize) -> Arc<Snapshot> {
        walk(root, &root.canonicalize().unwrap(), max_files)
    }

    fn item(path: &str, kind: &'static str) -> SearchItem {
        SearchItem {
            path: path.to_string(),
            kind,
        }
    }

    #[tokio::test]
    async fn late_cold_scan_keeps_the_newer_workspace_snapshot() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        let index = Arc::new(WorkspaceFileIndex::default());
        std::fs::write(root.join("old.txt"), "").unwrap();

        // Pause the first real scan at the publication boundary.
        let directory = open_workspace(root).unwrap().unwrap();
        let Lookup::Miss(first) =
            index
                .cache
                .lock()
                .await
                .lookup(root, Some(&directory), Instant::now(), None)
        else {
            panic!("expected a cold workspace");
        };
        let old = scan_with_walker(root, index.max_files);
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        let newer = index.search(root, "", 10).await.unwrap();
        assert_eq!(newer.items, [item("new.txt", "file")]);

        index.cache.lock().await.publish(root, first, old);
        // A cold rescan would see this additional file.
        std::fs::write(root.join("later.txt"), "").unwrap();
        assert_eq!(index.search(root, "", 10).await.unwrap(), newer);
    }

    async fn begin_refresh(index: &Arc<WorkspaceFileIndex>, root: &Path) -> u64 {
        std::fs::write(root.join("old.txt"), "").unwrap();
        index.search(root, "", 10).await.unwrap();
        // Keep the entry stale for subsequent real searches as well.
        let mut cache = index.cache.lock().await;
        let entry = cache.entries.get_mut(root).unwrap();
        Arc::get_mut(entry.snapshot.as_mut().unwrap())
            .unwrap()
            .built_at -= STALE_AFTER + Duration::from_secs(1);
        let mut refresh = None;
        let directory = entry.directory.clone();
        cache.lookup(
            root,
            directory.as_ref(),
            Instant::now(),
            Some(&mut |id| refresh = Some(id)),
        );
        refresh.expect("expected a background refresh")
    }

    async fn commit_upload(index: &Arc<WorkspaceFileIndex>, dir: &Path, name: &str, text: &str) {
        let path = dir.join(name);
        std::fs::write(&path, text).unwrap();
        let meta = dir.metadata().unwrap();
        let writer = index.clone();
        tokio::task::spawn_blocking(move || {
            writer.invalidate_upload(&path, (meta.dev(), meta.ino()))
        })
        .await
        .unwrap();
    }

    // A switched link models the same missing path evidence as a bind mount.
    // The upload is published under the original parent before invalidation.
    async fn upload_through_alias(index: &Arc<WorkspaceFileIndex>, target: &Path) {
        use std::fs;
        use std::os::unix::fs::symlink;

        let tmp = tempfile::tempdir().unwrap();
        let alias = tmp.path().join("alias");
        symlink(target, &alias).unwrap();
        let path = alias.join("note");
        let parent = alias.metadata().unwrap();
        fs::write(&path, "").unwrap();
        let switch = tmp.path().join("switch");
        symlink(tmp.path(), &switch).unwrap();
        fs::rename(switch, alias).unwrap();
        let writer = index.clone();
        tokio::task::spawn_blocking(move || {
            writer.invalidate_upload(&path, (parent.dev(), parent.ino()))
        })
        .await
        .unwrap();
    }

    async fn cold_search(root: &Path) -> SearchResult {
        Arc::new(WorkspaceFileIndex::default())
            .search(root, "note", 10)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn search_sees_a_new_subtree_when_the_upload_link_switches_after_publication() {
        use std::fs;

        let Some(tmp) = search_test_dir() else { return };
        let project = tmp.path().join("project");
        let other = tmp.path().join("other");
        fs::create_dir_all(project.join("src")).unwrap();
        fs::create_dir(&other).unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let search = async |root: &Path| index.search(root, "note", 10).await.unwrap();
        assert!(search(&project).await.items.is_empty());
        assert!(search(&other).await.items.is_empty());

        let new = project.join("src/new");
        fs::create_dir(&new).unwrap();
        upload_through_alias(&index, &new).await;
        let warm = search(&project).await;
        assert_eq!(warm.items, [item("src/new/note", "file")]);
        assert_eq!(warm, cold_search(&project).await);
        let scans = index.scans();
        assert!(search(&other).await.items.is_empty());
        assert_eq!(index.scans(), scans);
    }

    #[tokio::test]
    async fn warm_search_matches_a_cold_walk_after_rule_changes_and_aliased_uploads() {
        use std::fs;

        let Some(tmp) = search_test_dir() else { return };
        let other = tmp.path().join("other");
        fs::create_dir(&other).unwrap();
        fs::write(other.join("note"), "").unwrap();
        // Exercise each source above, at and below the search root.
        for location in ["", "project", "project/src"] {
            for name in [".ignore", ".gitignore", ".git/info/exclude"] {
                let dir = tempfile::tempdir_in(tmp.path()).unwrap();
                let root = dir.path().join("project");
                let skipped = root.join("src/generated");
                let rule = dir.path().join(location).join(name);
                fs::create_dir_all(&skipped).unwrap();
                fs::create_dir_all(rule.parent().unwrap()).unwrap();
                fs::write(&rule, "generated/\n").unwrap();
                let index = Arc::new(WorkspaceFileIndex::default());
                let search = async |path: &Path| index.search(path, "note", 10).await.unwrap();
                assert!(search(&root).await.items.is_empty());
                let independent = search(&other).await;
                assert_eq!(independent.items, [item("note", "file")]);
                let check = async |expected: &[SearchItem]| {
                    let warm = search(&root).await;
                    assert!(!warm.truncated, "{rule:?}");
                    assert_eq!(warm.items, expected, "{rule:?}");
                    assert_eq!(warm, cold_search(&root).await, "{rule:?}");
                    let before = index.scans();
                    assert_eq!(search(&other).await, independent, "{rule:?}");
                    assert_eq!(index.scans(), before, "{rule:?}");
                };

                let before = index.scans();
                upload_through_alias(&index, &skipped).await;
                check(&[]).await;
                assert_eq!(index.scans(), before, "{rule:?}");

                // An editor can change the rule without changing its parent directory.
                fs::write(&rule, "").unwrap();
                upload_through_alias(&index, &skipped).await;
                let visible = [item("src/generated/note", "file")];
                check(&visible).await;

                // Restore the rule before a direct write, then remove it before
                // another upload through the alias.
                fs::write(&rule, "generated/\n").unwrap();
                commit_upload(&index, &skipped, "note", "updated").await;
                check(&[]).await;
                fs::remove_file(&rule).unwrap();
                upload_through_alias(&index, &skipped).await;
                check(&visible).await;
            }
        }
    }

    #[tokio::test]
    async fn a_late_global_check_cannot_clear_a_newer_upload() {
        let Some(dir) = search_test_dir() else { return };
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let [a, b] = ["a", "b"].map(|name| dir.path().join(name));
        for root in [&a, &b] {
            std::fs::create_dir(root).unwrap();
            index.search(root, "note", 10).await.unwrap();
        }
        commit_upload(&index, other.path(), "one", "").await;
        let (first, check, old) = {
            let cache = index.cache.lock().await;
            let entry = &cache.entries[&a];
            (
                entry.min_scan,
                entry.pending_check.clone().unwrap(),
                entry.snapshot.clone().unwrap(),
            )
        };
        let valid = check.accepts(&old);
        assert!(valid);

        // Pause A's check after reading Git config. A second PUT arrives
        // before this search can use its result.
        commit_upload(&index, other.path(), "two", "").await;
        index.cache.lock().await.finish_check(&a, first, valid);
        for root in [&a, &b] {
            std::fs::write(root.join("note"), "").unwrap();
        }
        let note = [item("note", "file")];
        assert_eq!(index.search(&a, "note", 10).await.unwrap().items, note);

        // The second check cannot verify B. Its failure must not evict
        // the fresh scan of A, which read its own rules after both PUTs.
        std::os::unix::fs::symlink(a.join("note"), b.join(".ignore")).unwrap();
        std::fs::write(a.join("other-note"), "").unwrap();
        for root in [&b, &a] {
            assert_eq!(index.search(root, "note", 10).await.unwrap().items, note);
        }
    }

    #[tokio::test]
    async fn unrelated_uploads_cannot_keep_an_expired_snapshot_alive() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let refresh = begin_refresh(&index, root).await;
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        let fresh = scan_with_walker(root, index.max_files);

        // Each upload can land between a background scan and publication.
        // If publication is fenced, the next search must get a fresh view.
        commit_upload(&index, other.path(), "upload", "").await;
        index.cache.lock().await.publish(root, refresh, fresh);
        assert_eq!(
            index.search(root, "", 10).await.unwrap().items,
            [item("new.txt", "file")]
        );
    }

    #[tokio::test]
    async fn a_refresh_cannot_publish_after_an_upload_into_a_new_subdirectory() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        let index = Arc::new(WorkspaceFileIndex::default());
        let refresh = begin_refresh(&index, root).await;
        // This directory was absent from the warm snapshot. Only the pending
        // refresh has seen it.
        let sub = root.join("sub");
        std::fs::create_dir(&sub).unwrap();
        std::fs::write(sub.join("note"), "").unwrap();
        let old = scan_with_walker(root, index.max_files);
        commit_upload(&index, &sub, ".ignore", "note").await;
        index.cache.lock().await.publish(root, refresh, old);
        assert_eq!(
            index.search(root, "", 10).await.unwrap().items,
            [item("old.txt", "file")]
        );
    }

    #[tokio::test]
    async fn refresh_cannot_publish_into_a_reinserted_workspace() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::new(10, 1));
        let first = begin_refresh(&index, root).await;
        let old = scan_with_walker(root, index.max_files);
        std::fs::write(other.path().join("other.txt"), "").unwrap();
        assert_eq!(
            index.search(other.path(), "", 10).await.unwrap().items,
            [item("other.txt", "file")]
        );
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        let newer = index.search(root, "", 10).await.unwrap();
        assert_eq!(newer.items, [item("new.txt", "file")]);

        index.cache.lock().await.publish(root, first, old);
        std::fs::write(root.join("later.txt"), "").unwrap();
        assert_eq!(index.search(root, "", 10).await.unwrap(), newer);
    }

    #[tokio::test]
    async fn replacing_a_workspace_reuses_its_slot_and_rejects_the_old_refresh() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path().join("work");
        std::fs::create_dir(&root).unwrap();
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::new(10, 2));
        let warm = index.search(other.path(), "", 10).await.unwrap();
        let refresh = begin_refresh(&index, &root).await;
        let old = scan_with_walker(&root, index.max_files);

        // The older independent entry would see this file if it lost its slot.
        std::fs::write(other.path().join("later.txt"), "").unwrap();
        std::fs::rename(&root, dir.path().join("old")).unwrap();
        std::fs::create_dir(&root).unwrap();
        std::fs::write(root.join("new.txt"), "").unwrap();
        let current = index.search(&root, "", 10).await.unwrap();
        assert_eq!(current.items, [item("new.txt", "file")]);
        index.cache.lock().await.publish(&root, refresh, old);
        assert_eq!(index.search(&root, "", 10).await.unwrap(), current);
        assert_eq!(index.search(other.path(), "", 10).await.unwrap(), warm);
    }

    #[tokio::test]
    async fn a_refresh_can_publish_after_another_workspace_finishes() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        let other = tempfile::tempdir().unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let refresh = begin_refresh(&index, root).await;
        std::fs::rename(root.join("old.txt"), root.join("new.txt")).unwrap();
        index.search(other.path(), "", 10).await.unwrap();
        index
            .rebuild(root, root.canonicalize().unwrap(), refresh)
            .await;
        std::fs::write(root.join("later.txt"), "").unwrap();
        assert_eq!(
            index.search(root, "", 10).await.unwrap().items,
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
        let Some(dir) = search_test_dir() else { return };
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
        // APFS rejects this name. Where it exists, lossy decoding would
        // report the real U+FFFD name twice.
        let raw_name = std::ffi::OsStr::from_bytes(b"caf\xe9.txt");
        let has_non_utf8_name = match std::fs::write(dir.path().join(raw_name), "") {
            Ok(()) => true,
            Err(err) if err.raw_os_error() == Some(libc::EILSEQ) => false,
            Err(err) => panic!("failed to create non-UTF-8 file: {err}"),
        };
        let index = Arc::new(WorkspaceFileIndex::new(100, 5));
        let result = index.search(dir.path(), "", 100).await.unwrap();
        assert_eq!(result.truncated, has_non_utf8_name);
        assert_eq!(
            result.items,
            vec![
                item("caf\u{FFFD}.txt", "file"),
                item("last.txt", "file"),
                item("中文测试.md", "file")
            ]
        );
        assert_eq!(
            index.search(dir.path(), "中测", 10).await.unwrap().items,
            vec![item("中文测试.md", "file")]
        );
    }

    #[tokio::test]
    async fn search_follows_the_filesystem_parent_of_a_linked_home() {
        let Some(dir) = search_test_dir() else { return };
        let actual = dir.path().join("actual");
        std::fs::create_dir_all(actual.join("nested")).unwrap();
        std::fs::write(actual.join("note"), "").unwrap();
        std::os::unix::fs::symlink(actual.join("nested"), dir.path().join("link")).unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let result = index
            .search(&dir.path().join("link/.."), "note", 10)
            .await
            .unwrap();
        assert_eq!(result.items, [item("note", "file")]);
    }

    #[tokio::test]
    async fn linked_workspaces_check_the_rules_used_by_the_walker() {
        use std::os::unix::fs::symlink;

        let Some(dir) = search_test_dir() else { return };
        let project = dir.path().join("project");
        let src = project.join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("note"), "").unwrap();
        std::fs::write(project.join(".ignore"), b"\xff\n").unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        for (name, target, expected) in [("root", &project, "src/note"), ("nested", &src, "note")] {
            let link = dir.path().join(name);
            symlink(target, &link).unwrap();
            let result = index.search(&link, "note", 10).await.unwrap();
            assert_eq!(result.items, [item(expected, "file")]);
            assert!(result.truncated, "{name}: {result:?}");
        }
        let clean = dir.path().join("clean");
        std::fs::create_dir(&clean).unwrap();
        let link = project.join("outside");
        symlink(clean, &link).unwrap();
        assert!(!index.search(&link, "", 10).await.unwrap().truncated);
    }

    #[test]
    fn native_rules_preserve_walker_precedence_and_directory_scope() {
        use std::fs;

        let Some(dir) = search_test_dir() else { return };
        let root = dir.path().join("project");
        for folder in [".git/info", "left", "right"] {
            fs::create_dir_all(root.join(folder)).unwrap();
        }
        for (name, text) in [
            ("../.ignore", "/project/parent-only\n*.tmp\n"),
            (".git/info/exclude", "local\nkeep\n"),
            (".gitignore", "\u{feff}*.log\n!keep\n!.shown\n"),
            ("left/.gitignore", "!*.tmp\n!important.log\n"),
            ("left/.ignore", "/only-here\n"),
            ("right/.ignore", "/only-there\n"),
            ("parent-only", ""),
            ("local", ""),
            ("keep", ""),
            (".hidden", ""),
            (".shown", ""),
            ("left/important.log", ""),
            ("right/important.log", ""),
            ("left/data.tmp", ""),
            ("left/only-here", ""),
            ("right/only-here", ""),
            ("left/only-there", ""),
            ("right/only-there", ""),
        ] {
            fs::write(root.join(name), text).unwrap();
        }
        let expected = ignore::WalkBuilder::new(&root)
            .require_git(false)
            .build()
            .map(Result::unwrap)
            .filter(|entry| entry.file_type().unwrap().is_file())
            .map(|entry| {
                entry
                    .path()
                    .strip_prefix(&root)
                    .unwrap()
                    .to_str()
                    .unwrap()
                    .to_owned()
            })
            .collect();
        let scan = scan_with_walker(&root, 100);
        assert!(!scan.truncated);
        assert_eq!(scan.items, build_items(expected));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn cold_scan_opens_each_project_rule_and_worktree_pointer_once() {
        use rustix::fs::inotify::{self, CreateFlags, ReadFlags, WatchFlags};
        use std::fs;
        use std::mem::MaybeUninit;

        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        let common = root.join(".common");
        let admin = common.join("worktrees/topic");
        fs::create_dir_all(&admin).unwrap();
        fs::create_dir_all(common.join("info")).unwrap();
        fs::write(root.join("note"), "").unwrap();
        let queue = inotify::init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK).unwrap();
        let mut watches = HashMap::new();
        for (path, text) in [
            (root.join(".ignore"), "*.tmp".into()),
            (root.join(".gitignore"), "*.bak".into()),
            (root.join(".git"), format!("gitdir: {}\n", admin.display())),
            (admin.join("commondir"), "../..".into()),
            (common.join("info/exclude"), "*.log".into()),
        ] {
            fs::write(&path, text).unwrap();
            // Subscribe to closes as well so consecutive opens cannot coalesce.
            let wd =
                inotify::add_watch(&queue, &path, WatchFlags::OPEN | WatchFlags::CLOSE_NOWRITE)
                    .unwrap();
            watches.insert(wd, (path, 0));
        }
        let snapshot = scan_with_walker(root, 100);
        assert_eq!(snapshot.items, [item("note", "file")]);
        assert!(!snapshot.truncated);
        let mut buf = [MaybeUninit::uninit(); 1024];
        let mut reader = inotify::Reader::new(queue, &mut buf);
        loop {
            match reader.next() {
                Ok(event) if event.events().contains(ReadFlags::OPEN) => {
                    watches.get_mut(&event.wd()).unwrap().1 += 1;
                }
                Ok(_) => {}
                Err(rustix::io::Errno::AGAIN) => break,
                Err(error) => panic!("{error}"),
            }
        }
        assert!(
            watches.values().all(|(_, opens)| *opens == 1),
            "{watches:?}"
        );
    }

    #[test]
    fn separate_git_directory_owns_exclusions_without_a_commondir_file() {
        use std::fs;

        let Some(dir) = search_test_dir() else { return };
        let project = dir.path().join("project");
        let git = dir.path().join("private");
        fs::create_dir(&project).unwrap();
        fs::create_dir_all(git.join("info")).unwrap();
        fs::write(project.join(".git"), format!("gitdir: {}\n", git.display())).unwrap();
        fs::write(git.join("info/exclude"), "*.log\n").unwrap();
        fs::write(project.join("note"), "").unwrap();
        fs::write(project.join("skip.log"), "").unwrap();

        let scan = scan_with_walker(&project, 10);
        assert_eq!(scan.items, [item("note", "file")]);
        assert!(!scan.truncated);
    }

    #[test]
    fn dangling_rule_link_keeps_matches_but_marks_the_scan_incomplete() {
        use std::os::unix::fs::symlink;

        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        std::fs::write(root.join("note"), "").unwrap();
        assert!(!scan_with_walker(root, 10).truncated);
        symlink("missing", root.join(".ignore")).unwrap();
        let scan = scan_with_walker(root, 10);
        assert_eq!(scan.items, [item("note", "file")]);
        assert!(scan.truncated);
    }

    #[tokio::test]
    async fn linked_worktrees_check_the_shared_git_exclude_file() {
        use std::fs;
        use std::os::unix::{fs::symlink, net::UnixListener};

        let Some(dir) = search_test_dir() else { return };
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
            "gitdir: ../.git-common/worktrees/topic\n",
        )
        .unwrap();
        let marker = admin.join("commondir");
        fs::write(&marker, "../..\n").unwrap();
        fs::write(src.join("note"), "").unwrap();
        fs::write(src.join("skip.log"), "").unwrap();

        for (rules, partial) in [(b"*.log\n".as_slice(), false), (b"\xff\n*.log\n", true)] {
            fs::write(&exclude, rules).unwrap();
            let index = Arc::new(WorkspaceFileIndex::default());
            let result = index.search(&src, "", 10).await.unwrap();
            assert_eq!(result.items, [item("note", "file")]);
            assert_eq!(result.truncated, partial);
        }

        let socket = dir.path().join("rules.sock");
        let _listener = UnixListener::bind(&socket).unwrap();
        for path in [exclude, marker] {
            fs::remove_file(&path).unwrap();
            symlink(&socket, &path).unwrap();
            let index = Arc::new(WorkspaceFileIndex::default());
            let result = index.search(&project, "", 10).await.unwrap();
            assert!(
                result.items.is_empty() && result.truncated,
                "{path:?}: {result:?}"
            );
        }
    }

    #[tokio::test]
    async fn special_rule_files_skip_only_the_affected_subtree() {
        use std::os::unix::{fs::symlink, net::UnixListener};

        let Some(dir) = search_test_dir() else { return };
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
        let result = index.search(root, "", 10).await.unwrap();
        assert_eq!(result.items, [item("visible", "file")]);
        assert!(result.truncated);
        for workspace in [&project, &src] {
            let result = index.search(workspace, "", 10).await.unwrap();
            assert!(result.items.is_empty() && result.truncated, "{result:?}");
        }
    }

    #[tokio::test]
    async fn incomplete_walk_survives_a_hit_but_a_full_page_can_be_complete() {
        let Some(dir) = search_test_dir() else { return };
        let root = dir.path();
        std::fs::write(root.join("first"), "").unwrap();
        assert!(!scan_with_walker(root, 1).truncated);
        std::fs::write(root.join("second"), "").unwrap();
        assert!(scan_with_walker(root, 1).truncated);

        std::fs::write(root.join(".ignore"), b"\xff\nsecond\n").unwrap();
        let index = Arc::new(WorkspaceFileIndex::default());
        let result = index.search(root, "", 10).await.unwrap();
        assert_eq!(result.items, [item("first", "file")]);
        assert!(result.truncated);
        std::fs::remove_file(root.join(".ignore")).unwrap();
        let cached = index.search(root, "second", 1).await.unwrap();
        assert!(cached.items.is_empty() && cached.truncated);
    }

    #[tokio::test]
    async fn walker_skips_ignored_directories() {
        let Some(dir) = search_test_dir() else { return };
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
