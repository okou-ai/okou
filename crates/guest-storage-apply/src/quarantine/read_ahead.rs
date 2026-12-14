use super::{Quarantine, SAMPLE_TARGETS, SLOW_SAMPLE, TARGET_READERS, WIDE_TARGET_COUNT};
use crate::cleanup_directory::CleanupDirectory;
use guest_contracts::storage_paths::normalize_path;
use std::collections::HashSet;
use std::ffi::OsStr;
use std::io;
use std::path::Path;
use std::thread;
use std::time::Instant;

impl Quarantine {
    // Moving a directory across parents on ext4 needs its ".." block.
    // Overlap those reads, never the renames. No result from this pass
    // authorizes a move or replaces a check on the serial cleanup path.
    pub(crate) fn read_ahead_siblings(
        &self,
        moved: &Path,
        preserved: &[String],
        retained: &[String],
        can_move: impl FnOnce(&Path, u64) -> io::Result<bool>,
    ) {
        if self.eligible.len() < WIDE_TARGET_COUNT {
            return;
        }
        let moved = normalize_path(moved);
        let Some(parent) = moved.parent() else {
            return;
        };
        if !matches!(can_move(parent, self.device), Ok(true)) {
            return;
        }
        let protected = preserved
            .iter()
            .chain(retained)
            .filter_map(|path| {
                let path = normalize_path(Path::new(path));
                Some(path.strip_prefix(parent).ok()?.iter().next()?.to_owned())
            })
            .collect::<HashSet<_>>();
        let names = self
            .eligible
            .iter()
            .filter(|path| path.parent() == Some(parent))
            .filter_map(|path| path.file_name())
            .filter(|name| !protected.contains(*name))
            .collect::<Vec<_>>();
        if names.len() < WIDE_TARGET_COUNT {
            return;
        }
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
}
