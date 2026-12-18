# Offline sanitized Home archive format and compatibility contract

Runner exports and restores inactive Guest Homes offline using self-describing,
versioned `.tar.zst` archives (`Content-Type: application/zstd`) implemented in
`crates/runner-storage/src/home_archive/` and integrated with `HomeImageCache`
in `crates/runner-lifecycle/src/home_image_cache/archive.rs`.

## 1. Snapshot isolation before export

A pinned file descriptor alone does not isolate an inactive cached Home image:
`HomeImageLease::home_drive_config()` removes `metadata.json` and hands the
underlying ext4 image to a Firecracker guest via `HomeDriveSeedImage::Move`,
allowing subsequent guest writes to mutate the same inode in place.

`HomeImageCache::capture_isolated_snapshot` therefore:

1. Acquires the entry lock non-blockingly (`TryLock::Busy` -> `HomeSnapshotError::EntryBusy`).
2. Revalidates canonical `metadata.json` (`formatVersion == 4`, scope, profile,
   reuse key, size, and optional expected `sourceRunId`) and pins the committed
   generation image (`PinnedImage`, single-link regular file matching `dev/ino/len/mtime`).
3. Isolates a private point-in-time ext4 snapshot while holding the entry lock:
   - **Preferred:** Linux kernel CoW reflink clone via `ioctl(FICLONE)` (`SnapshotIsolationMode::ReflinkClone`).
   - **Fallback (`HomeSnapshotPolicy::CloneOrBoundedCopy`):** when `FICLONE` is
     unavailable on the filesystem, runs a bounded `SEEK_DATA`/`SEEK_HOLE` sparse
     copy directly from the pinned descriptor, enforcing both `max_allocated_bytes`
     and a wall-clock `timeout`.
   - **Strict (`HomeSnapshotPolicy::CloneOnly`):** fails closed with
     `HomeSnapshotError::CloneUnsupported` if `FICLONE` is unavailable.
4. Revalidates the pinned source image and drops the entry lock immediately.

Offline archive export reads strictly from the isolated snapshot file, which is
deleted automatically when `IsolatedHomeSnapshot` drops.

## 2. Container framing and compatibility contract

Each archive is a single zstd frame wrapping a POSIX ustar/PAX tar stream with
deterministic entry ordering:

| Position         | Tar path               | Type                                                                | Purpose                                                                                                                     |
| ---------------- | ---------------------- | ------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| First (`#0`)     | `meta/header.json`     | Plain `Regular`, no PAX                                             | Leading compatibility & predecessor identity checked before any payload writes                                              |
| Middle (`#1..N`) | `home/<relative-path>` | `Directory`, `Regular`, PAX 1.0 sparse `Regular`, `Symlink`, `Link` | Sanitized live Home entries in deterministic lexicographical order (parents before children; primary file before hardlinks) |
| Final            | `meta/manifest.json`   | Plain `Regular`, no PAX                                             | Exact entry count, logical/stored byte totals, rolling `entriesSha256`, and offline Session proofs                          |

### Framing and decoder invariants

- Single zstd frame with streaming decoder window capped at `window_log_max = 27` (`128 MiB`).
- Exact 2-block (`1024`-byte) zero tar trailer, zero trailing decompressed bytes,
  and zero trailing compressed bytes (rejects concatenated frames and trailing garbage).
- Compressed byte limit defaults to `5 GiB - 5 MiB` (aligned with R2 single-PutObject grants).
- Only allowlisted PAX keys are accepted on payload entries: `path`, `linkpath`,
  `size`, `mtime`, `uid`, `gid`, `GNU.sparse.major=1`, `GNU.sparse.minor=0`,
  `GNU.sparse.realsize`, and `GNU.sparse.name`.

### Version and layout compatibility (`meta/header.json`)

```json
{
  "archiveVersion": 1,
  "homeLayout": "home-drive-v1",
  "homeFormatVersion": 4,
  "backupKind": "full",
  "sourceRunId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "logicalImageSizeBytes": 134217728
}
```

Importers fail closed before extracting any payload entry when:

- `archiveVersion != 1` -> `HomeArchiveError::IncompatibleArchive`
- `homeLayout != "home-drive-v1"` -> `HomeArchiveError::IncompatibleArchive`
- `homeFormatVersion != 4` -> `HomeArchiveError::IncompatibleArchive`
- `sourceRunId != expected_source_run_id` -> `HomeArchiveError::SourceRunMismatch`
- `expected_kind` is set and `backupKind != expected_kind` -> `HomeArchiveError::BackupKindMismatch`

Future incompatible Home layout or archive format versions must bump
`homeFormatVersion` (see [Home cache format version upgrade](./home-cache-format-version-upgrade.md))
or `archiveVersion` so older and newer readers never misinterpret each other's archives.

### Embedded `sourceRunId` and encoding independence

- `sourceRunId` is embedded in both `meta/header.json` and `meta/manifest.json`
  for both `full` and `session` backups. Even when two Runs produce identical
  files and keep the same native CLI Session ID, their archive bytes and
  compressed SHA-256 digests differ.
- Changing compression settings (`ArchiveEncoding { zstd_level, zstd_workers }`)
  changes only the zstd stream framing; re-exporting the same snapshot decodes to
  identical `HomeArchiveHeader`, `HomeArchiveManifest` (`entriesSha256`, `sessions`),
  and restored files.

## 3. Sanitization, live-file streaming, and supported metadata

Offline ext4 export uses a pure-Rust, read-only ext4 reader (`crates/runner-storage/src/home_archive/ext4.rs`)
that validates the superblock CRC32C checksum, fails closed on `EXT4_ERROR_FS`,
`INCOMPAT_RECOVER`, or an uncheckpointed JBD2 journal (`s_start != 0`), and walks
only live inodes reachable from root inode `2`. It never reads raw ext4 blocks,
unallocated space, deleted directory slots (`inode == 0`), or unlinked inodes,
and never uses host `mount -o loop` or `debugfs -w`.

### Excluded paths (never exported; rejected on import)

- `lost+found`
- `.vm0/guest-agent/runs` (private runtime inputs)
- `.codex/auth.json` (managed Codex credentials)
- `.gemini/antigravity-cli/antigravity-oauth-token` (managed Antigravity credentials)
- Caller-specified excluded mount paths and unrelated mount crossings (different
  device or Linux `mount_id` during directory export)

### Preserved user data and fail-closed entry rules

- **Preserved:** regular files, sparse regular files (streamed as POSIX PAX 1.0
  sparse without expanding holes), directories (including read-only directories),
  in-Home hardlinks, relative symlinks staying within Home, absolute symlinks
  lexically contained inside `/home/user` (such as managed v4
  `.codex/memories -> /home/user/.agents/memory`), POSIX permissions (`0o1777`),
  UID/GID ownership matching `HomeOwnerPolicy`
  (`1000:1000` in production), and nanosecond modification times (archived via
  PAX `mtime` and restored to nanosecond precision in staged/clean directories;
  note `e2fsprogs 1.47` `mkfs.ext4 -d` stores whole-second precision on formatted
  ext4 images).
- **Rejected (never silently dropped):** FIFOs, character/block devices, Unix
  sockets, `setuid`/`setgid` mode bits, legacy `GNUSparse` headers, unknown PAX
  extensions, ext4 inline/encrypted inodes, escaping symlinks/hardlinks, links
  targeting forbidden managed paths, duplicate paths, path traversal, and
  ownership mismatches.

## 4. Backup forms and offline Session proofs

Both backup forms consume the shared Session handling in
`guest-contracts` (`session-files` feature) with **no size cap and no pruning policy**:

- **`full` (`HomeBackupKind::Full`):** archives all live non-excluded entries and
  discovers and validates every canonical Session across Claude Code, Codex
  (`.jsonl` and `.jsonl.zst`), Pi, and Antigravity. Multi-CLI histories are
  preserved across CLI switches without requiring a matching destination framework.
- **`session` (`HomeBackupKind::Session`):** archives only the selected validated
  Session file and its ancestor directories. Importers reject links, sparse files,
  stray files, or extra directories inside a `session` archive.

Each entry in `manifest.sessions` records a `SessionProof`:

- `source`: native CLI identity (`claudeCode`, `codex`, `pi`, `antigravity`)
- `relativePath`: Home-relative path of the primary Session file
- `storedBytes`: exact byte length stored in the archive
- `decodedBytes`: exact decoded byte length verified during source-format parsing
  (exceeds `storedBytes` for `.jsonl.zst` Codex rollouts)
- `sha256`: lowercase hex SHA-256 of the stored Session bytes
- `sidecars`: optional explicit sidecar proofs (`relativePath`, `storedBytes`, `sha256`)

Antigravity SQLite databases with active `-wal` frames are consolidated into a
verified standalone `.db` via `SessionSource::copy_to` during export (omitting transient `-wal`
and `-shm` files and failing closed on non-empty rollback `-journal` files).

On import, every declared `SessionProof` (and every canonical Session discovered
on disk inside the staged tree) is verified offline using its source format via
`SessionSource::copy_to`, independent of R2 custom metadata or destination
framework.

## 5. Atomic import and failure outcomes

Import always unpacks into a private `0o700` staging directory using Linux
fd-based no-follow traversal (`guest_contracts::nofollow_fs::Dir`), verifies all
entries, trailer bytes, rolling `entriesSha256`, and Session proofs,
and only then formats a sibling temporary ext4 image via unprivileged
`mkfs.ext4 -F -q -d <staged> -E lazy_journal_init=1,root_owner=<uid>:<gid>,no_copy_xattrs`.
Publication uses `fsync` + `renameat2(RENAME_NOREPLACE)` and commits
`metadata.json` with empty `storageFingerprints`. Re-importing an already
committed matching `sourceRunId` is idempotent; importing an older different
generation fails closed with `HomeSnapshotError::NewerGenerationPresent`
without touching the newer committed local Home.

Any validation, formatting, or publication error deletes staging artifacts via
RAII guards and leaves **no partial Home available for reuse**.

| Error type / variant                                              | Meaning                                                                                    | Side effects on target                      |
| ----------------------------------------------------------------- | ------------------------------------------------------------------------------------------ | ------------------------------------------- |
| `HomeSnapshotError::EntryBusy`                                    | Entry lock held by an active Run, handoff, promotion, or GC                                | None                                        |
| `HomeSnapshotError::NotFound`                                     | Cache metadata or backing generation image absent                                          | None                                        |
| `HomeSnapshotError::GenerationMismatch`                           | Cached `imageGeneration` does not match expected `sourceRunId`                             | None                                        |
| `HomeSnapshotError::NewerGenerationPresent`                       | A newer (or equal-timestamp different) cached Home generation is already committed         | Staging removed; existing cache preserved   |
| `HomeSnapshotError::IncompatibleFormat`                           | Cache `metadata.json` has `formatVersion != 4`                                             | None                                        |
| `HomeSnapshotError::CloneUnsupported`                             | `CloneOnly` policy on a filesystem without `FICLONE`                                       | Temp snapshot removed                       |
| `HomeSnapshotError::CopyBudgetExceeded` / `CopyTimedOut`          | Fallback sparse copy exceeded byte or time bound                                           | Temp snapshot removed                       |
| `HomeArchiveError::CorruptExt4`                                   | Invalid ext4 superblock/CRC32C/features/structure                                          | None                                        |
| `HomeArchiveError::DirtyExt4Journal`                              | Ext4 has `INCOMPAT_RECOVER` or JBD2 `s_start != 0`                                         | None                                        |
| `HomeArchiveError::IncompatibleArchive`                           | Unsupported `archiveVersion`, `homeLayout`, or `homeFormatVersion`                         | Staging removed; target absent              |
| `HomeArchiveError::SourceRunMismatch`                             | Embedded `sourceRunId` != expected predecessor Run ID                                      | Staging removed; target absent              |
| `HomeArchiveError::BackupKindMismatch`                            | Embedded `backupKind` != expected kind                                                     | Staging removed; target absent              |
| `HomeArchiveError::InvalidPath` / `ForbiddenPath` / `InvalidLink` | Traversal, duplicate, excluded managed path, or escaping/forbidden link                    | Staging removed; target absent              |
| `HomeArchiveError::OwnershipMismatch`                             | Entry UID/GID violates `HomeOwnerPolicy`                                                   | Staging removed; target absent              |
| `HomeArchiveError::UnsupportedEntry`                              | FIFO/device/socket, setuid/setgid, legacy `GNUSparse`, unknown PAX, unsupported ext4 inode | Staging removed; target absent              |
| `HomeArchiveError::CorruptArchive`                                | Bad zstd/tar framing, sparse map, digest/count mismatch, or trailing bytes                 | Staging removed; target absent              |
| `HomeArchiveError::SessionValidation`                             | Source-format check, `decodedBytes`, digest, sidecar, or stray-file check failed           | Staging removed; target absent              |
| `HomeArchiveError::LimitExceeded`                                 | Archive exceeded compressed, decompressed, logical, stored, or entry limits                | Staging removed; target absent              |
| `HomeArchiveError::FormatTool`                                    | `mkfs.ext4 -d` exited non-zero or timed out                                                | Temp image & staging removed; target absent |
