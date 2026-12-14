use super::{Quarantine, SAMPLE_TARGETS, SLOW_SAMPLE, TARGET_READERS, WIDE_TARGET_COUNT};
use crate::cleanup_directory::CleanupDirectory;
use guest_contracts::storage_paths::normalize_path;
use std::collections::{HashMap, HashSet};
use std::ffi::OsStr;
use std::io;
use std::path::Path;
use std::thread;
use std::time::Instant;

impl Quarantine {
    /// A shallow move can precede many unrelated siblings. Check each wide
    /// group once, only after an actual whole-root move under that parent.
    pub(crate) fn sibling_read_ahead(
        &self,
        preserved: &[String],
        retained: &[String],
        can_move: impl Fn(&Path, u64) -> io::Result<bool>,
    ) -> impl FnMut(&Path) {
        let mut groups = HashMap::<&Path, Vec<&OsStr>>::new();
        if self.eligible.len() >= WIDE_TARGET_COUNT {
            let mut protected = HashSet::new();
            for path in preserved.iter().chain(retained) {
                for ancestor in normalize_path(Path::new(path)).ancestors() {
                    if let Some(root) = self.eligible.get(ancestor) {
                        protected.insert(root);
                    }
                }
            }
            for path in &self.eligible {
                if !protected.contains(path)
                    && let (Some(parent), Some(name)) = (path.parent(), path.file_name())
                {
                    groups.entry(parent).or_default().push(name);
                }
            }
            groups.retain(|_, names| names.len() >= WIDE_TARGET_COUNT);
        }
        move |moved| {
            if !groups.is_empty()
                && let Some(parent) = moved.parent()
                && let Some(names) = groups.remove(parent)
                && matches!(can_move(parent, self.device), Ok(true))
            {
                read_siblings(parent, &names);
            }
        }
    }
}

// Moving a directory across parents on ext4 needs its ".." block.
// Overlap those reads, never the renames. No result from this pass
// authorizes a move or replaces a check on the serial cleanup path.
fn read_siblings(parent: &Path, names: &[&OsStr]) {
    let Ok(directory) = CleanupDirectory::open(parent) else {
        return;
    };
    if !directory.is_ext() {
        return;
    }
    let warm = |names: &[&OsStr]| {
        for name in names {
            directory.read_child_start(name);
        }
    };
    // The manifest can start with an unrepresentative hot or cold prefix.
    // Sample actual reads in the eligible set's unordered iteration order.
    let (sample, names) = names.split_at(SAMPLE_TARGETS);
    let started = Instant::now();
    warm(sample);
    if started.elapsed() < SLOW_SAMPLE {
        return;
    }
    thread::scope(|scope| {
        let chunk_size = names.len().div_ceil(TARGET_READERS);
        let (first, rest) = names.split_at(chunk_size);
        for group in rest.chunks(chunk_size) {
            // Failure to start a reader just leaves those directories cold.
            let _ = thread::Builder::new().spawn_scoped(scope, move || warm(group));
        }
        warm(first);
    });
}
