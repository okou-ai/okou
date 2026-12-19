# Offline Session Archive Format

This document defines the single-file `.tar.zst` Session archive contract
implemented in `crates/runner-storage/src/session_archive/` and integrated with
`HomeImageCache` in `crates/runner-lifecycle/src/home_image_cache/archive.rs`.

## 1. Design goals

- **Version- and capacity-independent archives:** each remote object stores only
  the validated native CLI Session file at its canonical `/home/user`-relative
  path, keeping remote storage independent of `HomeImageCache` `formatVersion`
  upgrades and configured Home disk sizes.
- **No host loopback mounts or running source Guest:** offline export inspects
  an isolated point-in-time ext4 snapshot through strictly read-only `debugfs`
  on a single allowlisted path, without `mount -o loop`.
- **Cold-Home parity on restore:** import re-validates the Session through
  shared `SessionSource::copy_to` validation (`guest-contracts` `session-files`
  feature), seeds `guest_contracts::home_mount::HOME_DEFAULTS` (`.bashrc`,
  `.profile`, `.bash_logout` at `0o644`) and an empty `workspace/` (`0o755`),
  formats a fresh sparse `home.ext4` via `mkfs.ext4 -d` at the target Run's
  configured disk size, and publishes atomically into `HomeImageCache`.
- **Single-source identity binding:** producing Run identity (`source-run-id`),
  object integrity (`x-amz-checksum-sha256`), and conditional ETag pinning
  (`If-None-Match` / `If-Match`) live in the R2 object contract rather than a
  duplicate container manifest.

## 2. Container format (`application/zstd`)

Each archive is a single zstd frame (`window_log_max <= 27`, 128 MiB max window)
wrapping a standard POSIX ustar tar stream containing **exactly one regular
file** followed by the exact two 512-byte zero EOF blocks and zero trailing
bytes:

- **Optional PAX extended header (`x`, `<= 4 KiB`):** emitted when the canonical
  path exceeds ustar `prefix`/`name` limits (such as long Pi filenames or
  reverted Codex rollout names), when file size exceeds 8 GiB, or when `mtime`
  exceeds octal bounds. Supports `path`, `size`, and `mtime`; rejects duplicate
  or unsupported PAX keys.
- **Single regular file entry (`0o600`, preserved `mtime`):** path must match
  one of the four canonical Home-relative CLI Session layouts:
  - Claude Code: `.claude/projects/-home-user-workspace/<session-id>.jsonl`
  - Codex: `.codex/sessions/<YYYY>/<MM>/<DD>/rollout-<timestamp>-<thread>[_<rollout>].jsonl[.zst]`
  - Pi: `.pi/agent/sessions/--home-user-workspace--/<file>.jsonl`
  - Antigravity: `.gemini/antigravity-cli/conversations/<uuid>.db` (SQLite WAL
    consolidated into a standalone rollback-free database)

Resource bounds enforced during import (`SessionArchiveLimits::default()`):

- `max_compressed_bytes`: `5 GiB - 5 MiB` (R2 single-`PutObject` limit)
- `max_session_bytes`: `4 GiB`
- `max_decompressed_bytes`: `4 GiB + 16 MiB` (tar framing headroom)
- `MAX_SESSION_ARCHIVE_PAX_BYTES`: `4 KiB`
- `MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG`: `27` (128 MiB)

Encoding independence: changing `ArchiveEncoding` (`zstd_level`, `zstd_workers`)
changes compressed framing only; decoding produces identical Session bytes and
metadata.

## 3. Snapshot isolation and export

1. **`HomeImageCache::capture_isolated_snapshot`:** acquires the entry lock
   non-blockingly (`EntryBusy` if an active Run, handoff, promotion, or GC holds
   it), validates canonical `metadata.json` (`formatVersion == 4`) and pinned
   generation identity, and isolates an immutable snapshot before releasing the
   lock:
   - Prefers Linux `ioctl(FICLONE)` CoW reflink cloning (`O(1)`).
   - Under `HomeSnapshotPolicy::CloneOrBoundedCopy` (default), falls back on
     non-reflink filesystems to a `SEEK_DATA`/`SEEK_HOLE` sparse copy bounded by
     `max_allocated_bytes` (default `512 MiB`) and `timeout` (default `30s`).
     Strict callers may select `HomeSnapshotPolicy::CloneOnly`.
2. **Offline extraction and validation (`export_ext4_session_archive` /
   `export_directory_session_archive`):**
   - For ext4 input: validates the 1 KiB ext4 superblock (magic, CRC32C,
     `!EXT4_ERROR_FS`, `!INCOMPAT_RECOVER`, exact geometry matching file size),
     verifies canonical ancestor directories and single-link regular target via
     read-only `debugfs`, and extracts only the selected Session file (plus
     optional Antigravity `-wal`/`-journal`) with `dump -p` preserving `mtime`.
   - Validates and consolidates the Session via `SessionSource::copy_to` (no
     size cap or pruning policy), then streams the single file into the
     `.tar.zst` output while computing `compressed_bytes` and
     `compressed_sha256`.

## 4. Validated restore and atomic cache publication

`import_session_archive_to_ext4_image` decodes the bounded `.tar.zst` stream,
rejects non-regular entries, path traversal, extra entries, bad checksums,
non-zero padding, and trailing bytes, infers `SessionSource` from the canonical
path (plus Pi's first nonblank JSONL header record), re-validates through
`SessionSource::copy_to`, seeds `HOME_DEFAULTS` and empty `workspace/`, formats
a clean sparse ext4 image via `mkfs.ext4 -F -q -d <staged> -E lazy_journal_init=1,root_owner=<uid>:<gid>,no_copy_xattrs`,
verifies the superblock, `fsync`s the image, and publishes atomically via
`renameat2(RENAME_NOREPLACE)`.

`HomeImageCache::import_session_archive` runs all decoding, validation, and
`mkfs.ext4 -d` work outside the entry lock inside `target.scratch_dir`, then
acquires the entry lock briefly to commit `image-{sourceRunId}.ext4` and
`metadata.json` with empty `storageFingerprints` (idempotent on matching
committed `sourceRunId`; fails closed with `NewerGenerationPresent`,
`IncompatibleFormat` on `formatVersion > 4`, or unreadable metadata; clears
uncommitted regular orphan images on retry; handles cross-device `EXDEV` via a
lock-protected sparse copy and `fsync`).

## 5. Failure outcomes

| Error variant                               | Meaning                                                                             | Published state                   |
| ------------------------------------------- | ----------------------------------------------------------------------------------- | --------------------------------- |
| `SessionArchiveError::InvalidInput`         | Invalid target size, missing parent directory, or unprivileged UID mismatch         | None                              |
| `SessionArchiveError::CorruptExt4`          | Bad ext4 magic, geometry mismatch, `EXT4_ERROR_FS`, or superblock CRC32C failure    | None                              |
| `SessionArchiveError::DirtyExt4Journal`     | Source ext4 superblock has `INCOMPAT_RECOVER` set                                   | None                              |
| `SessionArchiveError::CorruptArchive`       | Bad zstd/tar framing, non-regular or extra entry, bad checksum/padding, or trailing | Temp files removed; target absent |
| `SessionArchiveError::SessionValidation`    | Non-canonical path, unsafe target, or source-format validation failure              | Temp files removed; target absent |
| `SessionArchiveError::LimitExceeded`        | Stream exceeded compressed, decompressed, or Session byte limits                    | Temp files removed; target absent |
| `SessionArchiveError::ToolError`            | `debugfs` or `mkfs.ext4` exited non-zero, reported error, or timed out              | Staging removed                   |
| `HomeSnapshotError::EntryBusy`              | Entry lock held by active Run, handoff, promotion, or GC                            | Existing cache entry untouched    |
| `HomeSnapshotError::GenerationMismatch`     | Cached `imageGeneration` does not match expected `sourceRunId`                      | Existing cache entry untouched    |
| `HomeSnapshotError::NewerGenerationPresent` | Local cache already commits a newer or equal-timestamp different generation         | Existing cache entry preserved    |
| `HomeSnapshotError::IncompatibleFormat`     | Cached `metadata.json` uses a different `formatVersion`                             | Existing cache entry preserved    |
