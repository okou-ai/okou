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
- **Trust boundary at Guest ext4:** source ext4 images are produced by untrusted
  Guests and are strictly validated on export (superblock flags, `ext4-view`
  metadata checksums, no symlink traversal, sparse-file size cap, and
  `SessionSource::copy_to`).
- **Guest-side restore without Host ext4 materialization:** cold-start restore
  downloads the `.tar.zst` directly into a fresh Guest whose pristine
  `/home/user` (with shell defaults and `workspace/` owned by `user:user`) is
  already mounted by `guest-home-mount`, avoiding Host `mkfs.ext4 -d` or
  `HomeImageCache` import coupling.
- **Single-source identity binding:** producing Run identity (`source-run-id`),
  object integrity (`x-amz-checksum-sha256`), and conditional ETag pinning
  (`If-None-Match` / `If-Match`) live in the R2 object contract rather than a
  duplicate container manifest.

## 2. Container format (`application/zstd`)

Each archive is a single zstd frame (level 3) wrapping a standard POSIX ustar
tar stream (emitting a PAX `path` extension automatically when the path exceeds
ustar limits) containing **exactly one regular file**:

- **Single regular file entry (`0o600`, preserved `mtime`):** path matches one
  of the canonical Home-relative CLI Session layouts defined in
  `guest_contracts::session_files`:
  - Claude Code: `.claude/projects/-home-user-workspace/<session-id>.jsonl`
  - Codex:
    `.codex/sessions/<YYYY>/<MM>/<DD>/rollout-<timestamp>-<thread>[_<rollout>].jsonl[.zst]`
  - Pi: `.pi/agent/sessions/--home-user-workspace--/<file>.jsonl`
  - Grok: `.grok/okou-session.jsonl` (a `sessionId` header with an optional
    `partial` flag followed by native conversation records, without the
    previous Run's system prefix or login)
  - Antigravity: `.gemini/antigravity-cli/conversations/<uuid>.db` (SQLite WAL
    consolidated into a standalone rollback-free database)

Export safety ceilings:

- Uncompressed single Session file limit: `256 MiB`
  (`guest_contracts::session_source::SESSION_BACKUP_MAX_EXTRACTED_BYTES`,
  shared between Host offline export and Guest cold restore; enforced in
  `pack_extracted_session_archive` after `SessionSource::copy_to`). This is the
  stored size of the single native file inside the tar, including Codex's own
  zstd encoding when present.
- Compressed `.tar.zst` archive limit: `5 GiB - 5 MiB` (R2 single-`PutObject`
  platform limit; no separate compressed cap below the platform ceiling)
- Raw ext4 extraction ceiling: `min(image_len, 4 GiB)` (guards against hostile
  sparse files inside an untrusted ext4 image while allowing `> 256 MiB`
  Sessions to be staged for offline pruning)

## 3. Lock-scoped extraction and export

1. **Short-lock extraction (`HomeImageCache::export_session_archive`):**
   acquires the entry lock non-blockingly (`EntryBusy` if an active Run,
   handoff, promotion, or GC holds it), validates canonical `metadata.json`
   (`formatVersion == 4`) and pinned generation identity, reads only the
   selected Session file (plus optional Antigravity `-wal`/`-journal`) directly
   from the pinned ext4 descriptor via `ext4-view` into a private `0o700`
   directory under `scratch_dir`, revalidates the pinned image path, and
   releases the entry lock immediately.
2. **Unlocked validation and streaming (`extract_ext4_session_files` +
   `pack_extracted_session_archive`):**
   - Rejects ext4 images with `EXT4_ERROR_FS`, `INCOMPAT_RECOVER`, or unbounded
     superblock geometry (block size > 64 KiB, filesystem length > image length,
     or > 65,536 block groups) before `ext4-view` validates magic, features, and
     metadata CRC32C checksums; verifies canonical ancestor directories and
     regular target without following symlinks, rejects non-empty Antigravity
     rollback journals and files exceeding `min(image_len, 4 GiB)` before
     copying to host scratch, and preserves `mtime`.
   - Validates and consolidates the Session via `SessionSource::copy_to`.
     Files at or below the limit pass through without a pruning scan. Larger
     files are eligible only after offline pruning and revalidation.
   - Streams the accepted file into the `.tar.zst` output while computing
     `compressed_bytes` and `compressed_sha256`. The stored file length and
     `session_sha256` always describe the exact bytes in the tar.

## 4. Oversized Sessions

Pruning operates on the private validated copy after releasing the cache lock.
The original Home, Run finalization and local disk recovery remain unchanged.
The exporter keeps the canonical filename, native encoding, identity and mtime.
It repeats `SessionSource::copy_to` on the result and checks the limit before
emitting archive bytes.

- Claude Code retains the latest compact boundary, the linked attachments and
  summary, and subsequent history. When the boundary references earlier
  messages, the cut starts at the first required record and keeps all bytes
  through EOF. References must resolve after the preceding compact boundary.
  Even a boundary without a UUID can reset the history Claude loads.
  Claude relinks the ordered `preservedMessages.uuids` at the
  summary or boundary. Without that list, the exporter follows `parentUuid`
  from the `preservedSegment` tail back to its head. Messages can be written
  out of order. A `progress` record can link two messages in a legacy segment
  only if it precedes the record that references it. It cannot be a segment
  endpoint or an entry in the ordered list. Interleaved siblings stay in the
  file but are outside the preserved chain.
  When the summary is the anchor, a resumed turn can point directly to the
  last preserved message. When the boundary is the anchor, the exporter
  rejects that link because it would skip the summary. Each tool result
  must descend from its matching call in the resumed history. Missing
  references, broken ancestry, incomplete tool pairs or a span outside the
  byte limit prevent export.
- Codex retains the canonical header, the entire turn containing the latest
  native replacement history and all subsequent records. Native zstd rollouts
  are decoded and re-encoded as streams.
- Grok keeps the longest sequence of complete turns that fits through EOF,
  including the original UUID and `"partial":true` in the header. An indexed
  user prompt starts a turn. Prompts queued before the assistant answers
  stay with that turn, including all tool calls and their results. The last
  record must be an assistant reply without outstanding calls. Skip export
  if the latest turn is incomplete or cannot fit.
  Grok rewrites its history during compaction and the summary falls outside
  the managed transcript. Prompt indices can repeat and a `compaction_meta`
  record does not reset history on resume. The Guest therefore requests
  [Thread recovery](home-history-restore-telemetry.md) even when it resumes
  the marked UUID. Older readers reject the extended header as a miss.
- Pi v3 retains the active branch from the latest compaction's first kept
  entry, carrying forward model, thinking and name state. A cut that loses
  extension data, labels or required targets is ineligible.
- Antigravity requires the supported SQLite v1 schema and a standalone
  trajectory. The exporter clears generation and executor metadata and vacuums
  the copy. Only if it still exceeds the limit may it remove steps preceding
  the latest completed native checkpoint. Step indices stay unchanged. Each
  vacuum requires a successful integrity check and no sidecars.

Grok streams records, including large tool results and images. Other JSONL
selectors bound individual records at 16 MiB and Pi's entry index at
100,000 entries. An unsupported or incomplete cut skips export. The exporter
never falls back to an older boundary or generates a summary. Pruning telemetry
reports the framework, sizes, elapsed time and outcome without Session content,
paths or identifiers.

## 5. Failure outcomes

| Error variant                          | Meaning                                                                   | Published state                |
| -------------------------------------- | ------------------------------------------------------------------------- | ------------------------------ |
| `SessionArchiveError::Invalid`         | Corrupt/dirty ext4 image, invalid canonical path, or validation failure   | Temp files removed             |
| `SessionArchiveError::LimitExceeded`   | Extraction or archive limit exceeded, or no safe in-budget Session exists | Temp files removed             |
| `SessionArchiveError::Io`              | Host filesystem I/O error                                                 | Temp files removed             |
| `HomeArchiveError::EntryBusy`          | Entry lock held by active Run, handoff, promotion, or GC                  | Existing cache entry untouched |
| `HomeArchiveError::NotFound`           | Cached Home metadata or backing generation image does not exist           | Existing cache entry untouched |
| `HomeArchiveError::GenerationMismatch` | Cached `imageGeneration` does not match expected `sourceRunId`            | Existing cache entry untouched |

## 6. Cold-start restore

Keep the normal finalizing-predecessor handoff, Sandbox lookup and local Home
checkout. The API evaluates `sessionRestore` at Run admission. Unless
`featureFlags.sessionRestore` is true, the Runner skips both the grant request
and the download. Only a continuation with a reuse key and a local Home miss
on a cold or blank Sandbox can request a backup. The official Runner sends one
`read` to `POST /api/runners/session-backups` with the current Run, profile,
Runner ID and heartbeat generation. The API resolves the predecessor from
the active Run and Thread and compares it with the committed object's metadata.
The Runner also checks any source required by its local handoff. A pending PUT
does not block the read. No listing or older generation is involved.

The grant request has a two-second budget. The Runner passes the grant on
stdin to the unprivileged Guest helper. Its single HTTPS GET uses the signed
`If-Match`, a six-second deadline and no redirects. Require HTTP 200, matching
`x-amz-meta-source-run-id` (ETags can repeat) and a complete bounded body.
The helper streams one frame with a maximum window log of 27 to private staging
on the mounted Home. It checks the tar end, canonical path, mode and native
file, restores mtime and installs without replacing a file or following links.
The normal terminal path can later promote the whole Home.

Missing, unauthorized, stale (including 412), timed-out or invalid objects
leave the Guest fresh after staging cleanup. User cancellation drains accepted
writes. The outer ten-second helper timeout also covers native validation and
cleanup. If the Guest report is missing or invalid, continue on the same
Sandbox and mounted Home without retrying. The CLI may find a complete
Session if the atomic install finished before the report was lost. An
interrupted helper can leave private staging files outside the CLI's
Session directory. See [Runner operations](../../crates/runner/README.md#execution-transports)
for rollout and rollback.

## 7. Pressure eviction

The Guest keeps the current Run's native Session identity in its existing
`/dev/shm/.okou-current-session` recovery record. Parking and direct Sandbox
handoff need no extra Guest call. When saving a Home image, the existing
`prepare-for-cache` helper reads at most 4 KiB, checks the Run ID and returns
the validated identity in its private cleanup report. The official Runner
records the native ID in `business.sessionSource` in local v4 `metadata.json`
alongside the image. Pi also needs its exact filename. Older readers ignore
the [optional business data](home-cache-format-version-upgrade.md#optional-business-data).
Missing, stale or malformed observations leave Home reuse and
physical collection intact. Run completion performs no archive or R2 I/O.

The Supervisor separates [space recovery from count maintenance](runner-reactor-progress.md#routine-gc-and-promotion-capacity).
Dry runs never export. Routine GC inventories clean Homes without taking
their entry locks. Before cleaning staging files, orphan images or an
unusable commit, it locks and rescans the entry. A nonblocking probe skips
busy Homes before they consume an extraction attempt.

### Local capture and eviction

The collector selects one exact generation, releases the entry and collector
guards and reads the chosen file from a pinned image into private scratch.
Checkout can still revoke the commit and move the image. An identity change
invalidates the copy. After extraction, GC releases the pin and reacquires
both guards to check the live target, lifecycle, metadata, Session identity,
generation, inode and last use. A lost race, satisfied target or failed
removal discards the copy. Only a successful removal transfers the private
copy to the publisher. The next victim can proceed immediately.

The sweep keeps its observed order and high watermark across extractions.
Count-only routine maintenance attempts at most four extractions per pass.
If none result in eviction, the next pass resumes at the first deferred
generation if still present. A restart discards this cursor.

### Capacity and failures

One process at a time owns the shared cache's `.session-backup` scratch
directory. The first owner clears abandoned copies under the host flock.
Each live job keeps that ownership through cleanup of its own private
directory. The owner admits one extraction and one publisher concurrently.
GC never queues behind a publisher. Admission charges each raw snapshot,
including any WAL, in 128 MiB units rounded up. The shared limit of 64 units
allows at most 8 GiB of raw files and at most 64 jobs. Verification, SQLite
processing and the compressed archive use additional temporary space for a
single active publisher. Before extraction, free space must cover four times
the raw file ceiling plus 1 GiB.

When all slots are occupied, background GC skips the entry lock probe for
Homes awaiting a snapshot and keeps scanning for Homes that need no backup.
If the owner is busy or the selected files exceed the remaining slots,
GC leaves the Home in place and continues to smaller candidates. It checks
the combined database and WAL size before copying either file. A temporary
capacity shortage never counts as a failed extraction. If checkout moves
the pinned image or changes its identity during extraction, GC discards
the private copy without warning or backing off.

Ordinary extraction failure retains the Home for checkout. Each collector
remembers up to 128 recent failures in memory. If the required file is
missing or empty, or a selected file is not a regular file, GC skips further
staging attempts for the same producer, image identity and Session source
after revalidating the pinned image. A changed selection or image, history
eviction or process restart allows another attempt. Other failures retain
the 60-second producer backoff.

A failed extraction below the reserve or an urgent foreground allocation
can allow a necessary unprotected eviction. Each such eviction emits an error.

### Asynchronous publication

Only the private copy enters native validation, [oversized Session
pruning](#4-oversized-sessions), compression and upload. The original image
may already have a successor. The publisher never accesses its cache entry.
It requests `upload` at `POST /api/runners/session-backups` with the current
collector's Runner ID and heartbeat generation, the captured Thread, profile
and producing Run, and the archive byte count and SHA-256. This requires no
heartbeat inventory hit. The API selects the single private key
`session-backups/<orgId>/<userId>/<lowercase-thread-uuid>.tar.zst`.
An `exists` response confirms the producer. A live official collector can
receive HTTP 404 with `SESSION_BACKUP_OBSOLETE` when the Thread is gone or
a different Run is now the producer, including on the replacement check
after HEAD. This ends publication without confirming a backup or issuing
another PUT. Other 404 responses remain failures. Older API or Runner
versions keep the generic failure behavior during a mixed rollout.

With an upload grant the publisher streams a conditional HTTPS PUT with
signed length, type, checksum, source Run and
ETag condition. The object client carries no Runner credential and follows
no redirects.

Each grant has a two-second timeout and each PUT has 15 seconds. A lost
acknowledgment permits one fresh grant and at most one more conditional
PUT. A 412 ends the job. The 45-second delivery budget starts at handoff
and includes time waiting for the publisher. Accepted blocking work is
always joined. Teardown waits for accepted jobs and their scratch cleanup.
A crash can lose pending jobs. A cold continuation can miss an unfinished
upload. A rejected archive, expired job or failed transfer is reported after
eviction and cannot restore the removed Home. See the [Runner operations
guide](../../crates/runner/README.md#session-backup-operations).
