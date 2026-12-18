# Offline compact ext4 Home archive format and compatibility contract

Runner exports and restores inactive Guest Home cache images offline using a
single self-describing, versioned 2-entry `.tar.zst` archive
(`Content-Type: application/zstd`) implemented in
`crates/runner-storage/src/home_archive/` and integrated with `HomeImageCache`
in `crates/runner-lifecycle/src/home_image_cache/archive.rs`.

Both `full` and `session` backups ship a ready-to-use sparse ext4 image inside
the exact same container format so download and cache restore never need to
branch on backup kind or run `mkfs.ext4 -d` on import.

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

## 2. Unified 2-entry container framing and compatibility contract

Each archive is a single zstd frame wrapping a POSIX ustar/PAX tar stream with
exactly two entries:

| Position  | Tar path           | Type                     | Purpose                                                                           |
| --------- | ------------------ | ------------------------ | --------------------------------------------------------------------------------- |
| First #0  | `meta/header.json` | Plain `Regular`, no PAX  | Compatibility, `sourceRunId`, logical/stored sizes, `imageSha256`, optional proof |
| Second #1 | `home.ext4`        | PAX 1.0 sparse `Regular` | Sparse ext4 Home image streamed strictly over non-hole `SEEK_DATA` extents        |

### Framing and decoder invariants

- Single zstd frame with streaming decoder window capped at `window_log_max = 27` (`128 MiB`).
- Exact 2-block (`1024`-byte) zero tar trailer, zero trailing decompressed bytes,
  and zero trailing compressed bytes (rejects concatenated frames and trailing garbage).
- Compressed byte limit defaults to `5 GiB - 5 MiB` (aligned with R2 single-PutObject grants).
- Only POSIX PAX 1.0 sparse keys (`GNU.sparse.major=1`, `GNU.sparse.minor=0`,
  `GNU.sparse.realsize`, `GNU.sparse.name`, plus optional `size` when the sparse
  payload exceeds the 8 GiB ustar octal limit) are accepted on `home.ext4`, with
  the PAX extended header bounded to `4 KiB`.

### Version and identity header (`meta/header.json`)

```json
{
  "archiveVersion": 1,
  "homeLayout": "home-drive-v1",
  "homeFormatVersion": 4,
  "backupKind": "full",
  "sourceRunId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "logicalImageSizeBytes": 134217728,
  "storedImageBytes": 1048576,
  "imageSha256": "0123456789abcdef..."
}
```

For `session` backups, `meta/header.json` also includes `sessionProof`
(`source`, `relativePath`, `storedBytes`, `decodedBytes`, `sha256`).

Importers validate `meta/header.json` before writing any image bytes and fail
closed when:

- `archiveVersion != 1`, `homeLayout != "home-drive-v1"`, or `homeFormatVersion != 4` -> `HomeArchiveError::IncompatibleArchive`
- `sourceRunId != expected_source_run_id` -> `HomeArchiveError::SourceRunMismatch`
- `logicalImageSizeBytes != expected_image_size_bytes` -> `HomeArchiveError::ImageSizeMismatch`

Future incompatible Home layout or archive format versions must bump
`homeFormatVersion` (see [Home cache format version upgrade](./home-cache-format-version-upgrade.md))
or `archiveVersion` so older and newer readers never misinterpret each other's archives.

### Embedded `sourceRunId` and encoding independence

- `sourceRunId` is embedded in `meta/header.json` for both `full` and `session`
  backups. Even when two Runs produce identical ext4 images, their archive bytes
  and compressed SHA-256 digests differ.
- Changing compression settings (`ArchiveEncoding { zstd_level, zstd_workers }`)
  changes only the zstd stream framing; re-exporting the same snapshot decodes to
  identical `HomeArchiveHeader` and restored `home.ext4` bytes.

## 3. Export forms and volume compaction

- **`full` (`HomeBackupKind::Full`):** validates the 1 KiB ext4 superblock
  (magic, CRC32C, `!EXT4_ERROR_FS`, `!INCOMPAT_RECOVER`, exact geometry matching
  the image file size), compacts the isolated snapshot offline via unprivileged
  read-only `e2image -ra` (copying only blocks marked allocated in the ext4
  block bitmap so deleted and unallocated blocks become sparse zero holes), and
  streams only `SEEK_DATA` extents into `home.ext4`.
- **`session` (`HomeBackupKind::Session`):** consumes shared `#57033` Session
  validation (`guest-contracts` `session-files` feature, no size cap or pruning
  policy) across Claude Code, Codex (`.jsonl` and `.jsonl.zst`), Pi, and
  Antigravity (SQLite WAL consolidation):
  - From an inactive ext4 snapshot: verifies canonical ancestor directories and
    single-link regular target via read-only `debugfs`, dumps only the selected
    Session file (plus optional Antigravity `-wal`/`-journal`), validates via
    `SessionSource::copy_to`, seeds the shared public initial shell defaults
    (`guest_contracts::home_mount::HOME_DEFAULTS`: `.bashrc`, `.profile`,
    `.bash_logout` at `0o644`) and empty `workspace/` (`0o755`) to match a cold
    sandbox Home drive, and formats a clean sparse ext4 image via
    `mkfs.ext4 -F -q -d <copy.home> -E lazy_journal_init=1,root_owner=<uid>:<gid>,no_copy_xattrs`.
  - From a quiescent directory: validates directly via `SessionSource::copy_to`,
    seeds the same initial defaults and `workspace/`, and formats the same clean
    sparse ext4 image via `mkfs.ext4 -d`.

## 4. Unified atomic import and failure outcomes

Download and import do not distinguish between `full` and `session` backups.
`import_home_archive_to_ext4_image` unpacks sparse `home.ext4` directly into a
private `0o600` sibling temp file (`seek` + `write_all` + `set_len`), verifies
the exact rolling `imageSha256`, exact tar trailer, zero trailing bytes, and
restored ext4 superblock, `fsync`s the image, and publishes atomically via
`renameat2(RENAME_NOREPLACE)`.

`HomeImageCache::import_home_archive` runs offline decompression and
verification inside `target.scratch_dir` outside the entry lock, then briefly
acquires the entry lock to publish `image-{sourceRunId}.ext4` and commit
`metadata.json` with empty `storageFingerprints`. Re-importing an already
committed matching `sourceRunId` is idempotent; importing an older different
generation fails closed with `HomeSnapshotError::NewerGenerationPresent`
without touching the newer committed local Home. Any validation or publication
failure removes all staging artifacts via RAII guards and leaves **no partial
Home available for reuse**.

| Error type / variant                                     | Meaning                                                                                   | Side effects on target                    |
| -------------------------------------------------------- | ----------------------------------------------------------------------------------------- | ----------------------------------------- |
| `HomeSnapshotError::EntryBusy`                           | Entry lock held by an active Run, handoff, promotion, or GC                               | None                                      |
| `HomeSnapshotError::NotFound`                            | Cache metadata or backing generation image absent                                         | None                                      |
| `HomeSnapshotError::GenerationMismatch`                  | Cached `imageGeneration` does not match expected `sourceRunId`                            | None                                      |
| `HomeSnapshotError::NewerGenerationPresent`              | A newer (or equal-timestamp different) cached Home generation is already committed        | Staging removed; existing cache preserved |
| `HomeSnapshotError::IncompatibleFormat`                  | Cache `metadata.json` has `formatVersion != 4` on export or `formatVersion > 4` on import | Staging removed; existing cache preserved |
| `HomeSnapshotError::CloneUnsupported`                    | `CloneOnly` policy on a filesystem without `FICLONE`                                      | Temp snapshot removed                     |
| `HomeSnapshotError::CopyBudgetExceeded` / `CopyTimedOut` | Fallback sparse copy exceeded byte or time bound                                          | Temp snapshot removed                     |
| `HomeArchiveError::CorruptExt4`                          | Invalid ext4 superblock magic, CRC32C, `EXT4_ERROR_FS`, or geometry                       | None / temp image removed                 |
| `HomeArchiveError::DirtyExt4Journal`                     | Ext4 superblock has `INCOMPAT_RECOVER` set                                                | None                                      |
| `HomeArchiveError::IncompatibleArchive`                  | Unsupported `archiveVersion`, `homeLayout`, or `homeFormatVersion`                        | Temp image removed; target absent         |
| `HomeArchiveError::SourceRunMismatch`                    | Embedded `sourceRunId` != expected predecessor Run ID                                     | Temp image removed; target absent         |
| `HomeArchiveError::ImageSizeMismatch`                    | Archive `logicalImageSizeBytes` != expected destination image size                        | Temp image removed; target absent         |
| `HomeArchiveError::CorruptArchive`                       | Bad zstd/tar framing, PAX sparse map, `imageSha256`, extra entry, or trailing bytes       | Temp image removed; target absent         |
| `HomeArchiveError::SessionValidation`                    | Selected `#57033` Session extraction or source-format validation failed                   | Staging removed                           |
| `HomeArchiveError::LimitExceeded`                        | Archive exceeded compressed, decompressed, logical, or stored byte limits                 | Temp image removed; target absent         |
| `HomeArchiveError::ToolError`                            | `e2image`, `debugfs`, or `mkfs.ext4` exited non-zero or timed out                         | Staging removed                           |
