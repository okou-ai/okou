# Offline Session Archive Format

This document defines the single-file `.tar.zst` Session archive contract
implemented in `crates/runner-storage/src/session_archive/` and integrated with
`HomeImageCache` in `crates/runner-lifecycle/src/home_image_cache/archive.rs`.

## 1. Design goals

- **Version- and capacity-independent archives:** each private R2 object stores
  only the validated native CLI Session file at its canonical
  `/home/user`-relative path, keeping remote storage independent of
  `HomeImageCache` `formatVersion` upgrades and configured Home disk sizes.
- **No host loopback mounts or running source Guest:** offline export reads only
  the selected canonical Session file (plus optional Antigravity SQLite
  sidecars) directly from an inactive ext4 image descriptor via pure-Rust
  read-only `ext4-view`, without `mount -o loop`.
- **Trust boundary at Guest ext4, not private R2:** source ext4 images are
  produced by untrusted Guests and are strictly validated on export (superblock,
  `ext4-view` metadata checksums, no symlink traversal, sparse-file size cap,
  and `SessionSource::copy_to`). Private R2 archives are uploaded by Okou itself
  with R2 `x-amz-checksum-sha256` integrity, so import performs lightweight
  single-pass streaming extraction without redundant adversarial tar/PAX checks
  or a second `SessionSource::copy_to` pass.
- **Cold-Home parity on restore:** import extracts the single canonical Session
  file, seeds `guest_contracts::home_mount::HOME_DEFAULTS` (`.bashrc`,
  `.profile`, `.bash_logout` at `0o644`) and an empty `workspace/` (`0o755`),
  formats a fresh sparse `home.ext4` via `mkfs.ext4 -d` at the target Run's
  configured disk size, and publishes atomically into `HomeImageCache`.
- **Single-source identity binding:** producing Run identity (`source-run-id`),
  object integrity (`x-amz-checksum-sha256`), and conditional ETag pinning
  (`If-None-Match` / `If-Match`) live in the R2 object contract rather than a
  duplicate container manifest.

## 2. Container format (`application/zstd`)

Each archive is a single zstd frame (`window_log_max <= 27`, 128 MiB max window)
wrapping a standard POSIX ustar tar stream (with standard PAX `path`/`size`
extensions emitted automatically when needed) containing **exactly one regular
file**:

- **Single regular file entry (`0o600`, preserved `mtime`):** path must match
  one of the four canonical Home-relative CLI Session layouts defined in
  `guest_contracts::session_files`:
  - Claude Code: `.claude/projects/-home-user-workspace/<session-id>.jsonl`
  - Codex: `.codex/sessions/<YYYY>/<MM>/<DD>/rollout-<timestamp>-<thread>[_<rollout>].jsonl[.zst]`
  - Pi: `.pi/agent/sessions/--home-user-workspace--/<file>.jsonl`
  - Antigravity: `.gemini/antigravity-cli/conversations/<uuid>.db` (SQLite WAL
    consolidated into a standalone rollback-free database)

Safety ceilings:

- `MAX_SESSION_ARCHIVE_COMPRESSED_BYTES`: `5 GiB - 5 MiB` (R2 single-`PutObject`
  limit, enforced on export)
- `DEFAULT_MAX_SESSION_BYTES`: `4 GiB` (default `max_session_bytes` on import
  and sparse-file extraction ceiling on export)
- `MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG`: `27` (128 MiB max zstd decode window)

Encoding independence: changing `ArchiveEncoding` (`zstd_level`, `zstd_workers`)
changes compressed framing only; decoding produces identical Session bytes and
metadata.

## 3. Lock-scoped extraction and export

1. **Short-lock extraction (`HomeImageCache::export_session_archive`):**
   acquires the entry lock non-blockingly (`EntryBusy` if an active Run,
   handoff, promotion, or GC holds it), validates canonical `metadata.json`
   (`formatVersion == 4`) and pinned generation identity, reads only the
   selected Session file (plus optional Antigravity `-wal`/`-journal`) directly
   from the pinned ext4 descriptor via `ext4-view` into a private `0o700`
   directory under `scratch_dir`, revalidates the pinned image path, and
   releases the entry lock immediately.
2. **Unlocked validation and streaming (`pack_extracted_session_archive` /
   `export_ext4_session_archive`):**
   - Pre-validates the 1 KiB ext4 superblock (regular file, aligned length,
     magic, `!EXT4_ERROR_FS`, `!INCOMPAT_RECOVER`, exact geometry matching file
     size) before `ext4-view` loads and verifies metadata CRC32C checksums,
     verifies canonical ancestor directories and regular target without
     following symlinks, rejects non-empty Antigravity rollback journals and
     files exceeding `min(image_len, DEFAULT_MAX_SESSION_BYTES)` before copying
     to host scratch, and preserves `mtime`.
   - Validates and consolidates the Session via `SessionSource::copy_to` (no
     size cap or pruning policy), then streams the single file into the
     `.tar.zst` output while computing `compressed_bytes` and
     `compressed_sha256`.

## 4. Restore and atomic cache publication

`import_session_archive_to_ext4_image` decodes the single-frame `.tar.zst`
stream with `tar::Archive`, checks that the archive contains exactly one
non-empty regular file matching
`guest_contracts::session_files::parse_canonical_session_path` within
`max_session_bytes`, streams it directly into the staging directory while
hashing `session_sha256` and restoring `mtime`, verifies zstd frame completion,
resolves `SessionSource` via `ParsedSessionPath::into_source` (reading Pi's
first nonblank JSONL header record), seeds `HOME_DEFAULTS` and empty
`workspace/`, formats a clean sparse ext4 image via
`mkfs.ext4 -F -q -d <staged> -E lazy_journal_init=1,root_owner=<uid>:<gid>,no_copy_xattrs`,
verifies the superblock and size, `fsync`s the image, and publishes atomically
via `renameat2(RENAME_NOREPLACE)`.

`HomeImageCache::import_session_archive` runs all decoding and `mkfs.ext4 -d`
work outside the entry lock inside a private `0o700` staging directory under
`target.scratch_dir`, then acquires the entry lock briefly to commit
`image-{sourceRunId}.ext4` (reusing `HomeImageCache`'s pinned-image
`move_noreplace` and `EXDEV` `sparse_copy_pinned` primitives) and
`metadata.json` with empty `storageFingerprints` and UTC millisecond-normalized
RFC 3339 `lastCompletedAt` (idempotent on matching committed `sourceRunId`;
compares parsed RFC 3339 instants and fails closed with
`NewerGenerationPresent`, `IncompatibleFormat` on `formatVersion > 4`, or
unreadable metadata; clears uncommitted regular orphan images and metadata
staging files on retry).

## 5. Failure outcomes

| Error variant                              | Meaning                                                                                    | Published state                   |
| ------------------------------------------ | ------------------------------------------------------------------------------------------ | --------------------------------- |
| `SessionArchiveError::InvalidInput`        | Invalid target size, missing parent directory, relative path, or unprivileged UID mismatch | None                              |
| `SessionArchiveError::CorruptExt4`         | Bad ext4 magic, geometry mismatch, `EXT4_ERROR_FS`, or metadata/checksum failure           | None                              |
| `SessionArchiveError::DirtyExt4Journal`    | Source ext4 superblock has `INCOMPAT_RECOVER` set                                          | None                              |
| `SessionArchiveError::CorruptArchive`      | Bad/truncated zstd or tar framing, non-regular, empty, or extra tar entry                  | Temp files removed; target absent |
| `SessionArchiveError::SessionValidation`   | Non-canonical path, unsafe ext4 target, or source-format validation failure                | Temp files removed; target absent |
| `SessionArchiveError::LimitExceeded`       | Export exceeded R2 object limit, or Session file exceeded `max_session_bytes`              | Temp files removed; target absent |
| `SessionArchiveError::ToolError`           | `mkfs.ext4` exited non-zero, timed out, or produced mismatched image size                  | Staging removed                   |
| `HomeArchiveError::EntryBusy`              | Entry lock held by active Run, handoff, promotion, or GC                                   | Existing cache entry untouched    |
| `HomeArchiveError::GenerationMismatch`     | Cached `imageGeneration` does not match expected `sourceRunId`                             | Existing cache entry untouched    |
| `HomeArchiveError::NewerGenerationPresent` | Local cache already commits a newer or equal-timestamp different generation                | Existing cache entry preserved    |
| `HomeArchiveError::IncompatibleFormat`     | Cached `metadata.json` uses a different `formatVersion`                                    | Existing cache entry preserved    |
