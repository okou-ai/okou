# Okou for Android

Native Kotlin/Jetpack Compose client shell inside the Okou monorepo. Open this
directory in Android Studio, or use the checked-in Gradle Wrapper. No pnpm,
database, API service, account credentials, or local Web server is needed.

The [Mobile design specification](../mobile/design/README.md) defines intended product
behavior, native components, and acceptance scenarios. This README describes
the current implementation and how to build, test, and release it.

Signed-out launches open the native sign-in flow backed by the Clerk Android API
(falling back to Clerk's `AuthView` only for additional verification or password
help). A restored active session with a selected workspace opens the native
conversation list while Clerk verifies access. If the workspace permissions
are already known, Android can show matching cached conversations and Projects.
Local filters and Settings are usable during verification. Online confirmation
enables chat actions and starts synchronization. The full membership check and
organization gate still apply when selected permissions are unavailable.

The inbox header shows the workspace switcher and `Filter`. In single-pane
layouts, it also shows `Back to chat`. The bottom bar contains the account
avatar, `New Message`, and `Search`. If there isn't enough room to pin the
bar at the bottom, scroll to the top of the list to find it. Tap the account
avatar to open Settings. A dot on the avatar signals an optional update.
For 24 hours after an app update, the avatar dot stays hidden. Settings still
shows available updates. The first install does not start this interval.

The workspace chat list uses single-line rows, indented
Project chats, and separators within groups that have pins and ordinary chats.
Collapsed Projects summarize unread or running chats. Selecting a chat opens
its conversation, and Back restores the same list position, filter
and expanded Projects. When you close Settings, you return to the same list,
chat or new-chat draft. Windows at least 840dp wide and 480dp tall show the
same list alongside the current chat or new-chat entry. Resizing keeps the
current destination and the list state. Settings groups the member's
display mode, palette and language in the active workspace. Android and Web
use the same member preference API. Follow system uses each device's system
appearance and is the default when the workspace has no saved mode. Settings
shows saving, refresh and retry states. Workspace settings offer the eight Web
palettes and languages in `supportedLocales`, including distinct
Simplified and Traditional Chinese.

Android restores the last applied display mode and palette and the last confirmed
language and time zone while the identified workspace loads.
The cache is scoped to the API origin, account and workspace and is read off the
main thread. Earlier appearance-only records still restore the display mode and
palette. Settings shows local values or product defaults until server preferences
take precedence, enable the controls, and refresh the cache. Remote workspace
content and operations require verified workspace access.
After the initial read, Android refreshes member preferences every ten minutes
in the foreground outside Settings. Opening Settings pauses this refresh for the
whole visit and invalidates an outstanding ordinary read. A due refresh resumes
after leaving Settings or returning to the foreground, once active writes and
their immediate readback have settled. Pausing keeps an automatic retry's
deadline and remaining attempts. A later read can resolve an unconfirmed save
or clear an obsolete timezone schedule repair.
Temporary workspace metadata and preference failures after authorization retry
while the app is in the foreground. Cached chats stay usable, and the workspace
row in Settings shows preparation and temporary failures in its subtitle.

My Okou in Settings reads and edits the signed-in user's personal Instructions
for the selected workspace through the canonical Instructions API. Loading
Instructions leaves chat and Appearance available.
Opening the editor displays a confirmed snapshot less than 10 minutes old and
refreshes it in the background. A cold or expired open reserves the editor space
through bounded read retries. A final failure shows the load-failure illustration
in that space, or a Snackbar if confirmed content is already open. Content stays
usable when the cache expires during an open session. Another window joining the
session immediately shows the current text. A refresh updates the saved value
and preserves any edited text, selection, and composition. The latest confirmed
value determines whether Save is available and what to restore on discard.
Discard still requires confirmation.
The Material 3 text field keeps raw Markdown and native selection together.
Output styling leaves the document and its offsets intact.
Saving keeps the panel and its edit visible with a disabled saving action until
the request settles. The panel closes after the save is confirmed. Field
validation and save failures share the field's supporting line. A rejected or
lost response ends that attempt and restores the editor with its text and the
last confirmed value. Each explicit Save can send one conditional write. If
the previous attempt invalidated the version, the next explicit Save first
reads the current version. Normal background reads also update the confirmed
value. Clearing the field and saving clears Instructions.

Activities for the same API origin/user/workspace share one editing transaction
while retaining their own native selection and session authorization. Request
progress, read failures and persisted intent are separate facts. Preparation
must acknowledge that exact frozen intent before HTTP; a superseded queued write
is not a durability receipt. Cancelling or failing preparation restores the
editable intent, while cancellation after dispatch preserves the unknown attempt.
Only the active authorized request settles its result. Retiring a controller
cancels its own network work. The shared editor is released after the last
controller detaches, and accepted local IO remains application-owned.

Ordinary edits live in the open editor. A separate application-owned AtomicFile
journal under `noBackupFilesDir/personal-instructions` retains unresolved save
attempts. Format 1 remains readable, including older unsubmitted drafts; these
are recovered for the user to save or discard. The journal uses normalized API
origin/user/workspace identity and contains no credentials. A failed save
preparation retains editable text and prevents remote submission. Malformed files
are never silently reset.
Activity saved state carries only the native selection, keeping large text out of
the size-limited Binder bundle.
Feature-local 403/404 does not sign out the workspace. An open foreground
Instructions panel refreshes on member changes and reconnect. The shared
editor preserves edits while updating the confirmed version used by Save.

The workspace presentation owner retains chat-list state across navigation and
configuration changes. Switching account/workspace or signing out retires that owner.
Authentication, native connector OAuth (Google Play Services and Strava app), and canonical
preferences/member-memory bootstrap use production by default; see
[native authentication](AUTHENTICATION.md) for public staging overrides, provider setup and
verification boundaries.
Session-bound FCM push registrations and the one-time Android 13+ notification
permission prompt flag live in a separate DataStore under `noBackupFilesDir`.
Notification taps route through an in-memory `NotificationTapInbox` gated on the
authenticated session and verified workspace membership, open the target chat
and run anchor, and return to the workspace list on Back.

<a name="notification-reconciliation"></a>
Active status-bar notifications reconcile against
`/api/android-notifications/reconcile` on foreground resume, local
read/mute/archive/delete confirmations, and debounced Ably updates.
They clear locally on sign-out or account switch. Required updates stop
registration and reconciliation, including pending and in-flight work.
Local notification cleanup remains active while the update screen is shown.
`Settings → On this device → Notifications` shows `On`, `Off`, or `Unavailable`
across all 12 locales without bespoke error banners. Store publication remains
later delivery.
Debug uses `ai.okou.android.debug`; the application namespace is `ai.okou.android`.

Confirmed chat and Project navigation follows Web's snapshot/event-log model using an
application-owned Room/SQLite database under `noBackupFilesDir/chat-list`, excluded
from backups. AndroidX's bundled SQLite driver avoids CursorWindow's single-row
limit. Chat threads and Projects have independent snapshots, event tails and
cursors. Snapshots are stored per entity, and confirmed tail events append through
transactions with their synchronization position. Changed chat lists await the
write transaction before publication and read back from disk if it kept a newer
checkpoint. Changed Projects await persistence and readback. An unchanged
catch-up reuses the confirmed chat rows and renews the cached confirmation time
asynchronously. Local cache failures leave confirmed in-memory content usable
without a storage notice. A later successful sync retries unsaved data even
with no new events. If SQLite reports database corruption, the app recreates
the rebuildable cache and retries the operation once.
Data is scoped to API origin/user/workspace and the current authorization snapshot;
an older synchronization cannot replace a newer persisted tail. Last-confirmed
chat and Project data keep the scoped list usable after a process restart while
the network is unavailable. Cache display precedes network catch-up;
chat tails over 100 events check the server's snapshot cursor in the background
after publishing the incremental result. An advancing cursor triggers a download
and replay. The workspace list worker applies that snapshot and its tail if a newer
read has not superseded the operation. A pending local edit defers a snapshot
that would cover events Android has yet to read. Server errors during the
optional rebase leave the synchronized result usable.
Project tails retain their event identities. Chat's absent cursor refreshes its
snapshot; Project's valid zero cursor continues through events. An expired cursor
rebuilds from the server and resumes catch-up. A freshly loaded
snapshot that immediately expires or a page that makes no progress fails the read.
There are no fixed response-byte, row-count, page-count or per-scope disk limits.
JSON decoding and Room work run off Main; canonical responses and signed archives
are decoded from streams without a full response byte-array/String copy.
The versioned database contains only rebuildable server-confirmed data;
unsupported local schemas may be recreated, never migrated together with drafts
or credentials. Room exports its schema under `core/database/schemas` through its Gradle/KSP
integration.

At startup, the app restores the last confirmed unread snapshot from the
private chat cache only if the account, workspace and authorization scope
match. Even offline, it immediately uses a snapshot of any age for unread
dots, the Unread filter and counts on collapsed Projects. A confirmed empty
snapshot is valid. Without a snapshot, the Unread filter waits for a result
before showing an empty state. A successful indicators read replaces the snapshot.
Running indicators and run controls still require live responses. See the
[Inbox read rules](../mobile/design/features/inbox.md#reads-and-local-state).

Signed archive URLs are confined to a snapshot fetch, and credentials belong to
the authentication owner. Personal Instructions saves use the separate intent
journal described above.

Pin, pin reorder, rename, mute, archive and delete project their visible result
from memory before the request completes. Definitive refusals remove their
local edits immediately, including any unsent reorder steps. A rejected chat
deletion restores the row and shows one Snackbar in the chat list. Deleting a
chat opened from a workflow returns feedback to that workflow.
Canonical event IDs settle submitted changes, including events observed before
a snapshot rebase. Chat list reads retry while the foreground needs the list,
after 3, 3, 6, 12, 24, and then every 48 seconds. A valid server `Retry-After`
sets the wait for the next automatic attempt. A first read with no available
list shows the skeleton after 250 ms.
The independent running and unread indicator read follows the same foreground
backoff across all filters. Switching filters preserves its retry schedule.
Chat list, project and unread refreshes keep their last confirmed results,
including empty results, without posting failure notices. Check each resource
separately. A readable chat list can still need first-load recovery for
Projects or unread status. The inline Retry reloads only the missing resource
for the active filter. Other reads keep their pending requests and server
deadlines. Preserve feedback for failed actions and their confirmation reads.
If a write stays unconfirmed, Refresh chats reads back the list and clears
the unresolved projection once that read succeeds.

A definitively failed Undo keeps the confirmed row state and closes its offer.
An uncertain Undo keeps its receipt check available.

Sending a first message adds a provisional inbox row that opens its pending
conversation. The list adopts the confirmed row by thread ID. Sending in an
existing chat updates its visible recency in memory while preserving pin and
Project ordering. The list sort event confirms the move independently of the
message receipt. Foreground reconciliation uses canonical order for completed
attempts whose sort event is unavailable.

Mark read and Mark unread immediately update chat list
unread markers, filters, and collapsed Project counts. A pending read hides
unread activity through its observed server watermark. A pending read on a
locally marked unread chat without a server watermark displays as read until
its own readback. The read endpoint chooses the receipt watermark. A definitive
rejection removes the failed intent. An indicators refresh reconciles unread
activity after the write, and an ambiguous receipt can require the thread's
authoritative read cursor.

Mark all as read sends one workspace command and refreshes indicators to
update the badges. After a successful command, a terminal failure or three
consecutive indicator failures offer one Retry in the originating pane.
Switching filters or pausing the Activity preserves the action and its
feedback in the same pane. An interrupted Retry restores the offer and
foreground reads still respect the server wait. Leaving the list retires
the feedback.
Retry checks only indicators through the same read queue. It preserves the
chat list's `Retry-After` deadline and leaves Projects alone. If this check
fails, offer Retry again immediately. If the command fails, show its error
once and reconcile indicators silently in case the response was lost.

Conversation history shares this cache and its workspace authorization lease.
The Kotlin/JVM `:core:chat` module decodes history events, validates checkpoints
and batches, and synchronizes a snapshot with its event pages. Its reader
only needs the snapshot descriptor, archive and event pages. Core groups events
by run and derives queue state, read boundaries and follow-up keys from confirmed
history. Run controls use the same event identities to check interrupt and skip
requests without building a transcript.

`:feature:conversation` renders messages and uses the read boundary of the
displayed history to decide when to mark the chat as read. `:app` shares one
`:core:chat` read coordinator per workspace. It orders manual and automatic
writes per chat and schedules automatic retries. `:feature:chat-list` submits
the writes and reconciles receipts with unread indicators.

The workspace retains the confirmed checkpoint and projected timeline for the
active conversation and up to three recent inactive conversations. The
history dispatcher prepares display turns for each confirmed revision,
including live runs and queued inputs. Local previews and new output blocks
reuse earlier rows up to a delivered prompt that starts a run. An earlier
unclaimed prompt or retained partial reply can extend the range to regroup.
Later text updates overlay the same rows. Grouping locates the queue status
from the newest message, so adding earlier rows leaves its position intact.
The timeline reads the rows in reverse with an activity or completion row.
Visible action rows identify the runs eligible for usage lookup. A revisit can
display retained rows before Room or network work. If a background sync
changed the history, the reader reloads the committed rows. When opening a
chat during its warm write, the reader also checks for the commit alongside
the foreground request, so an offline refresh can still show the new rows.
Each request uses the cursor of its own checkpoint. Cached display alone
never marks the conversation read.
Room stores thread authorization, event format, paired cursor and confirmation
time in `history_scopes`, and lossless raw event JSON, identity and sequence in
`history_events`. Version 2 caches upgrade in place. Rebuildable v1 databases
are recreated. Snapshot replacement and tail appends commit atomically.
A save that confirms the full history prefix returns the checkpoint directly.
If Room may hold a different prefix or a newer cursor, the reader reloads it
before publication. A failed write keeps the confirmed network result
available for retry. Reuse it until the stored history changes. A later
commit can supersede it by advancing the cursor or rebuilding the history
at that same cursor. A partial catch-up cannot roll the conversation back.

Warming requests register each chat before reading the cache, even for a
chat with no stored rows. A successful catch-up retires older requests for
that chat even when it returns no events. When rebuilding, register the
snapshot and each subsequent event page separately as each request starts.
A new page can confirm or deny access without reviving a superseded write.
The batch cursor still guards the write. Push and foreground warming can
start from the same cursor. A missing history and an empty history both
start at zero. If one write advances the cursor, the other response must
contain the stored event ID at the stored sequence. A batch appends only
the remaining rows. A full snapshot can also rebuild the prefix.

A foreground network confirmation retires all outstanding warming requests
for the chat even if the cursor and timestamp stay the same or the save
fails. Finishing a local save cannot override a later denial. A local read
failure only invalidates the incremental cursor. Selecting a chat does not
reconfirm access.

Confirmed deletion and thread-local 403/404 retire earlier requests and
clear the timeline and reading position together. This includes chat detail
reads when recovering accepted sends and checking ambiguous read receipts.
Order detail reads by the start of each request, including retries.
A successful detail read can satisfy an older pending foreground request
or supersede an older background denial for the same chat. A denial from
a pending history read still applies.

Checks for stop, skip and assistant recovery read the same history endpoint.
Each snapshot or event page participates in access ordering, even when the
caller only needs the result to decide whether to retry. Rejection of a
command, a model lookup or a subscription check alone keeps the chat available.

A successful DELETE takes effect before list readback.
A DELETE that returns 404 or loses its response
requires confirmation from the list. A new `deleted` event also clears
history when another device deleted the chat or a local response was lost
and the first readback was inconclusive. A snapshot alone can omit hidden
chats. The cache blocks reads before queuing
the delete. It records an empty file under `history-removals/` in private
storage before the database transaction. The marker stays until the old
position is cleared and Room has deleted or fully replaced the history.
Reopening the store after either step fails keeps old data hidden.
If the marker cannot be written, protection for any remaining data lasts until
the application-owned store closes. Older app builds ignore these markers.

Chat resource catalogs and related chats have separate pending removal records
under the same private chat cache directory. Before deleting Room rows, the
store records the affected workspace, chat or artifact IDs. A failed delete
keeps matching snapshots out of subsequent reads, including after a restart.
An unreadable record blocks its workspace dataset until cleanup. A confirmed
save removes any affected old pages in the same transaction before the store
retires the record. Unaffected chats keep their normal warm reopen path.
If neither the record nor the Room deletion can be committed, protection lasts
only for the lifetime of the open store. Older builds ignore these records.

The missing screen remembers a denial across navigation. On reopen,
check the cache for fresh history saved by a later authorized background
sync. Show it immediately, refresh from its cursor and keep it visible
if that refresh fails.

History cache reads page by sequence within one transaction. Write-ahead logging
lets readers see committed data during a background write. Writes serialize
and insert records in batches within one transaction. A replacement workspace
waits for the previous writer to finish rollback or cleanup. Database recovery
and close drain active operations before replacing or closing the database.

The reader streams gzip NDJSON snapshots and follows canonical paired-cursor raw
rows, including valid zero cold start, missing snapshot fallback, gap-tolerant
sequences, an extra cold confirmation page and expired-cursor rebuild. Malformed
or truncated data never publishes a partial checkpoint. Projection preserves
revocation/rejection and queued/running/stopped/failure facts.

The history projection retains the internal JSON for references and unsupported
parts. The transcript shows each reference's title or a fallback label and a
notice for unsupported content. JSON sent as message text or included in a
reply stays visible.

The CommonMark reader renders replies as selectable native text and code with
horizontally scrolling tables. It renders safe inline HTML such as `<br>` and
`<strong>…</strong>` as line breaks and bold text. Unknown, unsafe or malformed
tags stay literal. See [Markdown formatting](../mobile/design/features/conversation-content.md#markdown-formatting).

Thumbnails can load while reading. Links and viewers open on user action.
Tap an attachment to open it and page through that message's attachments.
Tap a rendered [Mermaid diagram](../mobile/design/features/conversation-content.md#code-and-diagrams)
to pan and zoom in a single-image viewer. The viewer shows the preview while
it renders a larger image and keeps the preview if rendering fails. Back
returns to the conversation from either viewer.

An authorized, resumed conversation marks read after the latest confirmed content
is visible at the reading edge and has a confirmed terminal boundary. The
workspace immediately projects that read through the displayed terminal timestamp
for the unread dot, Unread filter and Project summary. The projection lives in
memory while confirmed indicators and their cache continue to update. A rejected
or uncertain write silently withdraws the projection to reveal the latest
confirmed state. An earlier manual read can settle independently, and a manual
unread action takes precedence.

The visible visit owns admission and deduplication. Hidden navigation,
background visits, locally read cache and stale cache cannot initiate a read.
When an unread chat renders cached history whose terminal boundary already
covers its known unread timestamp at the reading edge, the visible visit
initiates that bounded read immediately without waiting for history
synchronization to finish, and deduplicates the subsequent network confirmation
on the same boundary. When indicators report a newer unread terminal, the
client waits for that history to be displayed. A
newer displayed terminal can update the projection while an earlier submission
is pending. Submissions for that chat stay ordered. An admitted read can settle
with bounded retries in its originating workspace after navigation. Its
`throughEventId` comes from the displayed history and stays fixed across attempts.
Refreshing the same terminal keeps the current retry budget. Newer synchronized
terminal history stops an older retry. A later terminal covered by the same
timestamp withdraws the earlier projection as soon as its history arrives.
A success applies the server's receipt for the requested terminal's sequence
prefix and refreshes independent indicators.

Each workspace keeps up to 200 recently used reading positions in one private
file. Each position stores a message identifier and viewport offset. Returning
to the latest content, a confirmed deletion or loss of access clears that
position. Startup removes older per-thread position files, so the first visit
after upgrading can start at the default position.

## Prerequisites and Setup

Use JDK 21, Python 3.9+, curl and unzip on Linux/macOS. The build targets JVM 17.
Versions are pinned in `gradle/libs.versions.toml` and
`gradle/wrapper/gradle-wrapper.properties`: Gradle 9.9.4, Kotlin/Compose compiler
2.5.0, AGP 9.5.3 with built-in Kotlin, Compose BOM 2026.12.00 and Clerk 1.5.3.
Compile SDK is 37.2 and build tools are 37.0.0. The app targets API 37 and supports API 28
(Android 9). Java 21 runs the build; app bytecode targets JVM 17.
These pins align with the Clerk SDK release and are validated together.

Palette verification uses Python 3 and the two Web stylesheets. For local
Android builds on a workstation or host, install the pinned SDK
from the repository root (sandboxes without a preinstalled Android SDK do not
need to install it—see
[Local Sandbox Verification](../docs/android/android-testing.md#local-sandbox-verification)):

```bash
# Review/accept the Android SDK terms through sdkmanager interactively:
bash android/scripts/setup-sdk.sh

# Or explicitly authorize non-interactive license acceptance:
bash android/scripts/setup-sdk.sh --accept-licenses
```

The script downloads checksum-verified command-line tools `17093898` and installs
`platforms;android-37.2`, `build-tools;37.0.0`, and platform-tools. It installs no
emulator, system image, NDK, IDE, Java, or global shell-profile changes. Set
`ANDROID_HOME` for an existing/custom SDK; otherwise setup/check default to
`${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk`.

For direct Gradle and adb commands, export that path:

```bash
export ANDROID_HOME="${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
```

APK assembly requires rustup, Python 3 and the NDK version pinned in
`android/ndk-version.txt`. `scripts/build-node.py` adds the Android targets to
the repository's pinned Rust toolchain. Run once online to fetch the toolchain,
targets and locked dependencies. Kotlin compilation and JVM tests do not need
the native build.

```bash
"$ANDROID_HOME/cmdline-tools/17093898/bin/sdkmanager" --sdk_root="$ANDROID_HOME" "ndk;$(tr -d '[:space:]' < android/ndk-version.txt)"
```

The computer viewer and the restricted Node host use one
`libokou_node_android.so` per ABI. Local Gradle builds compile only `arm64-v8a`
for Release. Debug and Play also build `armeabi-v7a` and `x86_64`.
Keep the JVM verifier coordinate in
`gradle/libs.versions.toml` aligned with `rustls-platform-verifier-android`
in `crates/Cargo.lock` and pin the verifier's Maven archive in settings.
The application context must reach both iroh DNS and rustls before opening
endpoints. Keep viewer identities, streams and network callbacks session scoped.

In Debug, the website APK and the Play build, open Computers → This phone
to start a bounded Node session.
The visible app binds a private special-use service and posts its foreground
notification before registration. If notifications are blocked, an explicit
in-app session uses the last-window stop path. No session starts at boot or
resumes after process death. The host does not forward LAN traffic.

Under **This phone → File access**, select a tree with the Android system
picker and confirm access. Workspace selections live in a local preferences
DataStore under `noBackupFilesDir`. The last workspace to remove a tree
releases its persisted URI permission. Unlinking clears that workspace's
selection. The phone never requests all-files access.

The embedded V3 `svc:fs` handler requires an authorized session. Its home
directory exposes opaque mounts for confirmed trees. Searching `~` or `/`
returns paths relative to that directory, including the mount. All mounts
share a single search budget per request. Paths allow 32 components
including the mount. Listings and searches report truncation when the
depth limit hides children. Search also omits paths over 4,096 UTF-16 code
units before ranking matches and reports truncation. This limit applies to
the returned relative path, so the mount counts only for home searches.
The picker and search omit ambiguous siblings detected during traversal,
skip their subtrees and report truncation. A duplicate outside the scan
budget can still make a result ambiguous. Direct access checks all siblings
and returns `409` for ambiguous names. Search uses the shared Rust matcher
and scans up to 4,096 entries and 128 directories.

Use `stat` for metadata and `entries` for a paginated directory listing,
including hidden files and empty folders. Each request checks live access.
The host checks names across the full provider cursor in batches. A partial
cursor cannot establish uniqueness and yields an incomplete result. Reads
support a single byte range when the opened descriptor reports a length.
Otherwise a full read streams to EOF and a range request returns `416`. Local
regular files expose an opaque `X-Okou-File-Version` based on `Os.fstat` on
the open descriptor. With `fileVersion`, use `expectedVersion` for later
ranges and saves. Provider streams without a local version omit the header
and reject version-bound reads. File metadata reports read-only access when
either the selection or the document's write flag disallows editing.

Read and write access is enabled whenever the persisted SAF grant includes
write permission and the selected root advertises `FLAG_DIR_SUPPORTS_CREATE`.
Writes operate directly through SAF without requesting all-files access or
pinning POSIX directory descriptors: single-file uploads and large transfer files
stage in app-private cache so cancelled or revoked transfers never truncate
existing files or leave temporary files in user folders, and commits create
exact-named SAF documents (guarding against provider ` (1)` collision renames
and MIME extension drift) or overwrite existing files in place (`wt`, or `rw`
with `Os.fstat` verification before truncation when `expectedVersion` is set).
Directory creation (`mkdir`), deletion (`remove`, checking that directories
are empty before non-recursive `deleteDocument`), same-tree rename/move
(`rename` with `overwrite=false`), and `POST /v1/fs/transfer` uploads all use SAF.
Android omits `renameOverwrite` from `fsFeatures` and returns `501` for
`rename(overwrite=true)` and cross-tree moves. Creation of missing parents and
recursive deletion each require an explicit request; failures after a
confirmed change report `error.partial: true`. Each request checks the
persisted grant once at startup, selection changes cancel affected transfers,
and recursive removal verifies each child's delete flag. The host has no
shell. See the [V3 file service](../docs/node-tunnel-protocol.md#svcfs) for
feature negotiation.

On hardware, verify the picker, persisted grants, removal from another
workspace and renewal after revocation. On a writable shared folder, verify
that cancelling or revoking a PUT preserves the previous file with no temp
files left behind, and that completed PUTs handle extensionless files
(`Makefile`), dotfiles (`.gitignore`), and overwrites cleanly. Save with the
version from a read and compare the returned version with the next read. Reuse
the old `expectedVersion` for a range and another PUT; both should return
`412` and preserve the first save. Also check that `If-None-Match: *` never
replaces an existing file, `remove` refuses non-empty directories unless
`recursive=true`, and repeat `transfer` uploads skip rewriting unchanged files.
Change a file during a search; the search should finish without a permission
error and a new search from both home and the mount should reflect the change.
Exercise a read-only provider and removable storage, including unmounting
during a transfer.

Before distribution, verify cutoff enforcement at native request
and stream boundaries, sleep and network transitions, power and data costs
on hardware, and foreground-service eligibility.

Android uses iroh's bundled WebPKI roots for relay TLS. The platform verifier
is still needed for other native clients, including Ably. To test relay TLS,
use a staged relay-only session with a publicly trusted certificate that has
an HTTP CRL distribution point and no OCSP responder. Keep cleartext traffic
blocked. Confirm the viewer receives the first frame over the relay, then
check that a relay with a mismatched certificate name fails to connect.

From the repository root, run
`cargo test --locked --profile local --manifest-path crates/Cargo.toml -p okou-node-android`
for local V3 and relay fixtures. On a connected test device, run
`bash android/scripts/gradle.sh :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=ai.okou.android.NativeNodeTest`
to exercise JNI cancellation and repeated restricted-host shutdown. Only Debug
declares the loopback probe. It has no trusted keys or operation handlers.
Before enabling hosting, independently exercise ticket-key HTTPS, Ably WSS and
authenticated relay TLS with staged credentials on hardware. Verify network
switches and simultaneous playback, terminal, metrics and clipboard use in a
shrunk build. Record the ABI, APK size and memory measurements for that build.

Android Studio's ignored `local.properties` can select another SDK for IDE
builds. Keep SDKs, local paths, keystores, and build outputs out of Git. Windows
users can install the same platform/build-tools through Android Studio and use
`gradlew.bat`; the shell bootstrap is Linux/macOS only.

## Verification

From the repository root:

```bash
bash android/scripts/check.sh
```

This audits source-manifest entry points, Kotlin/Gradle formatting,
state-holder tests, Robolectric Compose/lifecycle interactions, Android lint, and debug APK
assembly. Kotlin compiler warnings fail the build in every Android subproject,
including local and instrumented test compilations. Android Lint treats warnings
as errors on production sources (skipping unit-test, `androidTest`, and
`testFixtures` sources via `lint.ignoreTestSources` and
`lint.ignoreTestFixturesSources`, since test sources are guarded by `kotlinc`
`-Werror`, Spotless, `:checks:test`, and `scripts/check-resources.py`) and
reports newer dependency and Gradle toolchain versions as informational hints. `gradle.properties` sets two Gradle
workers, a 2304 MB baseline build heap, and in-process Kotlin compilation for
small sandboxes. Local runs through `bash android/scripts/gradle.sh` (used by `check.sh`)
reuse the local Gradle daemon and size the daemon heap to available host/cgroup memory
(`< 6 GiB` -> `2304m`, `6 GiB .. < 12 GiB` -> `3072m`, `>= 12 GiB` -> `4g`). Set
`OKOU_ANDROID_GRADLE_HEAP` (for example `OKOU_ANDROID_GRADLE_HEAP=3g`) or pass an explicit
`-Dorg.gradle.jvmargs=...` argument to override it, and run `bash android/scripts/gradle.sh --stop`
before switching to unrelated heavy toolchains in a small sandbox. CI passes `--no-daemon`
explicitly, sets a 6 GiB workflow heap with `-Dorg.gradle.parallel=true` and
`-Dorg.gradle.workers.max=4` via `GRADLE_OPTS` across all Android CI and Release APK builds
(`:app` sets `lint.checkReleaseBuilds = false` so `assembleRelease` skips redundant fatal-only
release lint and R8 runs without lint contention, while `check.sh --ci-lint` enforces full Debug
lint with `warningsAsErrors = true` across every Android module).

Only `release-smoke-apk` and `release-smoke-aab` enable Parallel GC and set
`-XX:ReservedCodeCacheSize=768m` in the Gradle JVM. Kotlin compilation and R8 share
this JVM. The larger code cache leaves room for the JIT to compile R8 methods
after a cold Kotlin build. This cache is separate from the Java heap (`6 GiB` and
four workers on 16 GiB 4-core `pull_request` / `push` runners; `8 GiB` and eight
workers on 32 GiB `ubuntu-latest-8-cores` `merge_group` runners). Publishing and
local builds keep their default collector and code cache settings.

CI runs `check.sh --ci-module-tests`,
three `check.sh --ci-feature-tests --shard <0|1|2>` shards, and `check.sh --ci-lint` on separate runners,
so core tests, feature tests, and Debug lint analysis run in parallel. `lint` uses
`ubuntu-latest-8-cores` (`-Xmx8g`, eight workers) on `merge_group` and keeps the
4-core `ubuntu-latest` runner (`-Xmx6g`, four workers) on `pull_request` and `push`.
The default local `check.sh` still runs the full suite in one Gradle invocation.

If no Android SDK is installed locally, do not install it just to run local checks: skip
`check.sh`, Android Gradle verification tasks, and SDK-backed script tests such as
`android/scripts/release-signing.test.py`, run any applicable SDK-free script/policy or theme
checks, and let CI (`ci-gate-android`) run the Android SDK and Gradle checks. When a local
Android SDK is installed in a memory-constrained sandbox (~4 GiB RAM, no swap), scope iterative
runs to formatting, relevant script/policy checks, and targeted JVM tests or lint rather than
repeating the full unsharded `check.sh` suite; see
[Local Sandbox Verification](../docs/android/android-testing.md#local-sandbox-verification).

Run the app's local JVM tests (plus the `:core:api` / `:core:api-artifacts` / `:core:api-browser` / `:core:api-common` / `:core:api-composer` / `:core:api-connectors` / `:core:api-mail` / `:core:api-push` / `:core:api-remote-devices` / `:core:api-settings` / `:core:api-updates` / `:core:api-workflows` contract bindings,
`:core:action-cards` card tracking, follow-up receipts and approval sheets, `:core:auth` authentication, `:core:chat` list synchronization, local edits, history replay and run controls, `:core:chat-cache` confirmed storage, `:core:markdown` Markdown/math/Mermaid/syntax/HTML-viewport, `:core:media` image/video/audio/presentation media-cache/viewer/export, `:core:network` HTTP transport/retry/transfer/version, `:core:push` Firebase messaging/notification diagnostics, `:core:realtime` Ably realtime transport/lifecycle, `:core:ui` design-system/UI-foundation, `:core:workspace-cache` authorized snapshots, `:feature:artifacts` artifact catalog, Chat resources directory, previews and PDF, `:feature:authenticated-web` signed-in web policy and rendering, `:feature:browser` browser sessions and input actions, `:feature:chat-list` chat list and projects, `:feature:composer` chat composer, drafts, attachments, mentions, templates and voice input, `:feature:connectors` connectors, `:feature:conversation` conversation history, timeline, markdown rendering, run controls, find, sharing, feedback and built-in options/elicitation cards, `:feature:for-you` suggestion cards, responses and page state, `:feature:home-screen` shortcut and widget publishing, `:feature:mail` mail review/drafts, `:feature:remote-devices` remote-device settings, `:feature:settings` workspace settings/preferences/instructions, `:feature:account` native sign-in, registration, profile and strict reverification, `:feature:updates` self-update discovery/download/views, `:feature:play-updates` store updates, `:feature:workflows` workflows, and `:feature:workspace-selection` discovery, entry, actions, chooser and logo suites) with the configured Android SDK; no emulator is needed:

```bash
cd android
bash scripts/gradle.sh :core:action-cards:testDebugUnitTest :core:api:test :core:api-artifacts:test :core:api-browser:test :core:api-common:test :core:api-composer:test :core:api-connectors:test :core:api-mail:test :core:api-push:test :core:api-remote-devices:test :core:api-settings:test :core:api-updates:test :core:api-workflows:test :core:auth:testDebugUnitTest :core:chat:test :core:chat-cache:testDebugUnitTest :core:markdown:testDebugUnitTest :core:media:testDebugUnitTest :core:network:test :core:push:testDebugUnitTest :core:realtime:testDebugUnitTest :core:ui:testDebugUnitTest :core:workspace-cache:testDebugUnitTest :feature:artifacts:testDebugUnitTest :feature:authenticated-web:testDebugUnitTest :feature:browser:testDebugUnitTest :feature:chat-list:testDebugUnitTest :feature:composer:testDebugUnitTest :feature:connectors:testDebugUnitTest :feature:conversation:testDebugUnitTest :feature:for-you:testDebugUnitTest :feature:home-screen:testDebugUnitTest :feature:mail:testDebugUnitTest :feature:play-updates:testDebugUnitTest :feature:remote-devices:testDebugUnitTest :feature:settings:testDebugUnitTest :feature:account:testDebugUnitTest :feature:updates:testDebugUnitTest :feature:workflows:testDebugUnitTest :feature:workspace-selection:testDebugUnitTest :app:testDebugUnitTest
```

The chat suites exercise real disk reopening, the generated canonical HTTP/codec
boundary, cursor/replay recovery and retired-owner publication. The chat-list
Compose suites hold real HTTP responses while exercising native navigation. `NativeChatListTest`
verifies hardware-rendered first paint from pre-seeded cache, workspace search IME, adaptive
two-pane display overrides, and swipe-to-archive with Undo on the API 35 managed device.
History tests cover real gzip transport, malformed archives, paired
cursors, disk reopen, dirty retry, retired results and visible read confirmation.
The shared test fixture closes the store before saving or restoring the entire
cache directory, including outstanding removal markers. The next open reads
the restored markers together with the restored data.

Instructions suites exercise conditional HTTP saves, owner validation, durable
draft reopening/isolation, local IO failures and uncertain-write reconciliation.
They also cover shared controllers, superseded preparation receipts and retirement
before dispatch without incorrectly freezing an editable draft.
`PersonalInstructionsSettingsTest` holds the actual HTTP read while Settings stays
usable and checks native selection through conflicts. `NativeInstructionsTest`
uses the API 35 device for multiline input, IME/system Back, Activity recreation,
platform `InputConnection` composing across external refresh, and save. These tests use isolated fake server content;
they do not modify production Instructions or establish OEM keyboard coverage.

The plain Kotlin state-holder tests do not themselves use Android APIs. An
independent Kotlin/JVM test entry could compile those same sources without an
SDK, without splitting production modules. The command above uses the app's
standard Android build configuration; the project maintains one test entry.

Text composer suites exercise the real private journal, shared controllers, frozen
submission identity, duplicate taps, newer edits, disconnected acceptance and
automatic original-ID recovery. `ChatComposerApiTest` uses the installed generated
201 methods and bounded input-status read; `ChatComposerRootTest` holds default
availability and write responses through the actual native route.
`NativeTextSendTest` covers new/existing sends, IME/Back and Activity recreation
on API 35. Its synthetic HTTP content and private temporary journal do not use
production credentials or establish physical/OEM keyboard coverage.

`:core:api`'s `ApiClientTest` verifies that `GET /api/realtime/token` fetches a fresh JWT
with a bearer token, Android client headers, and an empty body. It also covers shared
426 upgrade enforcement alongside `:core:network`'s `ApiTransportTest`.
`:core:realtime`'s `RealtimeTokenBridgeTest` verifies initial/renewal bridging and
cancellable shutdown. `:core:realtime`'s `AblyRealtimeConnectionTest` starts/closes
the real Android SDK with held or failed authentication. `RealtimeRoutingTest` keeps
canonical history held while list changes and status failures remain independent.
The same foreground SDK connection carries the visible conversation's confirmed active-run
output channel. `RunOutputModelTest` covers Web-compatible transient output, ownership,
retention and persisted-ID replacement; real-SDK protocol tests cover decoding and run-channel
cleanup. Chunks never
enter the durable cache. Chunk zero starts a block, later payloads append in arrival order,
and a missing first chunk waits for canonical history. Cached active runs can subscribe before
HTTP catch-up; reconnects and thread navigation preserve received blocks. Native output adds no
message, character or callback-queue limits that would discard data Web accepts. Persistence
reconciles matching IDs, and the workspace owner releases remaining transient text on close.
Its external SDK observations are controlled; this is not provider-live evidence.

Run controls use the same authenticated event endpoint and generated request union.
Stop freezes the displayed run, and Skip targets one original automation trigger.
The workspace control owner checks canonical control and target evidence
after HTTP acceptance or an uncertain result. A recovered conversation sync can
trigger a read-only outcome check for the original pending intent.
Controllers of the same authorized workspace attach to one shared command owner,
including target deduplication, in-memory pending intents and request phases.
Retiring one controller cancels only its network requests. Peers retain unresolved
commands and verify the original identity before allowing an explicit retry.
After the workspace owner or app process ends, task and queue states recover
from confirmed conversation history.
Cancellation metadata reuses the conversation history owner's independent detail
request and typed phase. Control outcome reads never take over that request's
loading/completion state or create a second metadata producer.
Both paths fail independently of ordinary history.

Meaningful drafts and recovery reset state live in `noBackupFilesDir/chat-input`,
scoped by origin/user/workspace, separately from the rebuildable confirmed cache.
The editor accepts typing while it reads the journal. If reading fails, the session
continues in memory with any text already typed. Local writes retain their latest
value in memory on failure. Pending chat messages live in process memory until
confirmation or process exit. Selection and composition stay with the text control.
Unacknowledged new-chat creation results remain with their original draft target
until native navigation opens the authoritative thread. Parallel targets cannot
replace each other's handoff; late text before that handoff follows its created
thread instead of becoming an unrelated new-chat draft.

### Test wait check

`check.sh` runs the [test wait policy](../docs/android/android-testing.md#choosing-a-test-wait),
the [MainActivity startup policy](../docs/android/android-testing.md#configure-mainactivity-before-launch)
and their regression tests in the JVM-only `:checks` module. With the Android
build environment configured, run these checks from the repository root.

```bash
bash android/scripts/gradle.sh :checks:test
```

The wait check uses the project's Kotlin compiler to parse syntax trees (PSI)
in `test`, `testFixtures`, `sharedTest` and `androidTest` across app, core and feature modules. It reports
the file and line of direct calls to `Thread.sleep`, `SystemClock.sleep` and
`TimeUnit.SECONDS.sleep` (including other units), and zero-argument `takeRequest()`
calls. It flags `runOnIdle`, `waitForIdle` and `awaitIdle` in the same block
before a direct `setContent` on that rule or after moving its Activity to
`STARTED`, `CREATED` or `DESTROYED`. During a known pause the check also covers
the immediate condition of that rule's `waitUntil`.

It recognizes `rule.activityRule.scenario` and local
`val` aliases, using the last state in a chain of `moveToState` calls. A move
to a dynamic state clears the known pause. Local functions and lambdas stored
in local properties track lifecycle moves separately. A local declaration or
explicit parameter can shadow a rule or scenario without changing the outer
binding. The check visits calls in string templates and ignores literal text.
It matches call names without resolving types and does not trace setup through helpers.
Review those transitions manually.

`MainActivityStartupTest` checks app JVM test methods and helpers for keyboard
and fixed-scale setup that recreates the Activity. Use `@KeyboardInput` with
the app's launch fixtures and set fixed font sizes on Robolectric's `@Config`.
The check also flags `@KeyboardInput` on helpers, lifecycle methods, or tests
whose fixtures do not apply it. Only the JUnit test method selects the mode.
It recognizes whole-body wrappers, including earlier parameterless local helpers
and default-on recreation inside them. It can look past literals, an application
cast and fixture callback assignments before the restart. It stops at a scenario
action such as opening the editor. Review other helper chains and mid-test
transitions manually.

For AndroidX UI Automator, the check reports `UiSelector` and `UiObject` at
the import (including aliases) or the fully qualified reference. With
`import androidx.test.uiautomator.*`, it flags each use of either short name
unless an explicit import binds that name. Use explicit imports to avoid
ambiguity with local declarations. `By`, `BySelector` and `UiObject2`, including
`scroll()` and `scrollUntil()`, remain supported.

`NativeTestChecksTest` in `:checks:test` additionally audits `androidTest` sources,
rejecting `waitForIdle()`, `waitForWindowUpdate()`, and non-capture
`waitForStableInActiveWindow()`, forbidding `writeToTestStorage()` outside
`NativeCaseScope.captureFailure` and `ScreenCapture` outside `ScreenCapture.kt`,
forbidding raw `wm size`/`wm density`/`font_scale` shell commands outside
`NativeCaseScope.withDisplayOverrides`, and limiting each device test function or
helper to at most one `withDisplayOverrides` block.

### Saved-state policy

Reviewed `ai.okou.android.state` boundary files own first-party Bundle metadata and both
journal-backed editor adapters: `app/src/main/kotlin/ai/okou/android/state/SavedUiState.kt` for
app-shell/feature metadata, `app/src/debug/kotlin/ai/okou/android/state/CatalogSavedState.kt` for
debug-only catalog page history (`rememberCatalogPages`),
`core/media/src/main/kotlin/ai/okou/android/state/MediaSavedState.kt`
for shared media viewer restoration metadata (`ArtifactImageViewpoint`,
`ArtifactImageViewerState`, `rememberArtifactImageViewerState`),
`core/ui/src/main/kotlin/ai/okou/android/state/CoreUiSavedState.kt`
for shared bounded scalar/enum/key primitives (`rememberSavedBoolean`,
`rememberSavedNullableBoolean`, `rememberSavedInt`, `rememberSavedLong`, `rememberSavedFloat`,
`rememberSavedEnum`, `rememberSavedNullableEnum`, `rememberSavedKey`, `rememberPageStateHolder`,
`RecentPageState`, `rememberRecentPageState`)
and directory return focus (`rememberDirectoryOpeningRow`, `rememberDirectoryReturnFocus`),
`feature/artifacts/src/main/kotlin/ai/okou/android/state/ArtifactsSavedState.kt` for artifacts
catalog and preview metadata (`ArtifactCatalogOpening`, `ArtifactPageState`,
`rememberArtifactPageState`, `ArtifactPreviewPageHistory`,
`restoreArtifactPreviewMode`),
`feature/composer/src/main/kotlin/ai/okou/android/state/ComposerSavedState.kt` for composer
metadata and journal text-field restoration (`UploadedAttachmentReturn`,
`AttachmentPickerSelection`, `PendingCameraCapture`, `ComposerOptionsPage`,
`ComposerOptionsPresentation`, `rememberComposerOptions`, `rememberDismissedComposerOptions`,
`JournalEditor`, `rememberJournalEditor`),
`feature/connectors/src/main/kotlin/ai/okou/android/state/ConnectorsSavedState.kt` for
connectors UI metadata (`ConnectorDirectoryState`, `rememberConnectorDirectory`),
`feature/conversation/src/main/kotlin/ai/okou/android/state/ConversationSavedState.kt` for
conversation share/code/link/find restoration (`ConversationSharePosition`,
`rememberConversationSharePosition`, `rememberConversationCodeVisit`,
`rememberConversationLinkPosition`, `ConversationFindHost`, `rememberConversationFindHost`),
`feature/remote-devices/src/main/kotlin/ai/okou/android/state/RemoteDevicesSavedState.kt` for
Computers directory metadata (`ComputersDirectoryScope`, `ComputersDirectoryState`,
`rememberComputersDirectory`),
`feature/settings/src/main/kotlin/ai/okou/android/state/SettingsSavedState.kt` for settings
destinations, open-source license metadata, and the Personal Instructions journal text-field
adapter (`SettingsDestination`, `rememberLicenseSearchInput`, `rememberJournalTextField`), and
`feature/workflows/src/main/kotlin/ai/okou/android/state/WorkflowsSavedState.kt` for workflows
UI metadata (`WorkflowTab`, `WorkflowScope`, `WorkflowDraftAction`, `WorkflowDraftReturn`,
`WorkflowConnectorVisit`, `rememberWorkflowConnectorVisit`). Text stays in its existing private
journal; native selection is restored only after that body is available. Raw saveable APIs and
provider writes outside the explicit reviewed per-module `BOUNDARIES` allowlist—as well as stale
`BOUNDARIES` entries that no longer exist or no longer reference restricted APIs—fail
`scripts/check-saved-state.py`, including handle creation factories, aliases and qualified
references. Future `:feature:*` modules that need custom `Saver`s add their own single
reviewed `<Feature>SavedState.kt` path to `BOUNDARIES` in code review; simple scalar, enum, and
capped-key UI flags reuse the bounded primitives in `CoreUiSavedState.kt`. This source-policy check
does not infer arbitrary Kotlin data flow or inspect dependencies' internal providers.

`MainActivity` checks the entire app-owned saved Bundle after its superclass
collects Jetpack providers on every Debug save (including entries saved from `:core:media`,
`:core:ui`, and feature modules). The shared budget is **less than
50,000 bytes**, following Android's below-50-KB guidance, with room below the
process-shared Binder buffer. This is not a platform success guarantee or a
document-size limit. Release performs no additional serialization; excess Debug
state reports byte counts and never discards data.

Activity saved state keeps native scroll positions for up to **32 recently
opened conversations**. Reopening a conversation refreshes its recency.
Evicting a scroll position leaves draft text, pending sends and confirmed
history intact. `ProjectExpansionStore` saves expanded Project IDs separately
in Preferences DataStore, keyed by API origin, account and workspace.

Robolectric runs `SavedStateBudgetTest` on APIs 28 and 35 to verify that Jetpack
collects and restores provider state. `ComposerSavedStateTest` covers delayed
journal hydration and composer saved-state restoration. `ConversationSavedStateTest`
covers conversation share/code/link/find saved-state restoration and caps.
`SavedUiStateTest` checks that recent scroll positions survive restoration
and that opening another conversation at the limit evicts the oldest position.
Long-text Activity recreation tests use the same Debug budget check. There
is no separate 64-KiB assertion per feature.

### Multi-module UI resources and localization

Non-transitive `R` classes (`android.nonTransitiveRClass=true`) apply across all Android modules:

- Shared UI chrome resources (drawables and strings owned by `:core:ui` composables, including
  `app_name` and shared navigation/dialog/feedback labels) live in `core/ui/src/main/res/` under
  namespace `ai.okou.android.core.ui`. Other modules reference them via
  `import ai.okou.android.core.ui.R as UiR`. Shared `:core:ui` drawables use the `okou_` prefix
  (`okou_ic_*`, `okou_wordmark`, `okou_thinking_texture`) so flat Android
  resource merging cannot collide with third-party AAR drawables (such as `clerk-android-ui`).
- Shared conversation action and approval strings live in `core/action-cards/src/main/res/`.
  Other modules reference them via `import ai.okou.android.core.actioncards.R as CardsR`.
- Shared media viewer/export resources (`okou_ic_*` viewer icons, export/playback strings, and
  `artifact_share_paths.xml`) live in `core/media/src/main/res/` under namespace
  `ai.okou.android.core.media`. Other modules reference them via
  `import ai.okou.android.core.media.R as MediaR`. Like `:core:ui`, `:core:media` drawables use the
  `okou_ic_*` prefix so flat Android resource merging cannot collide with third-party AAR drawables
  (such as `androidx.media3`).
- Shared Markdown/code/Mermaid viewer resources live in `core/markdown/src/main/res/` under
  namespace `ai.okou.android.core.markdown`. Other modules reference them via
  `import ai.okou.android.core.markdown.R as MarkdownR`.
- Notification tray resources (status-bar icon, accent color, and localized notification channel
  strings) live in `core/push/src/main/res/` under namespace `ai.okou.android.core.push`.
- Feature-specific resources stay in the owning module's `src/main/res/` (`:app` or the owning
  `:feature:*` module such as `:feature:artifacts`, `:feature:authenticated-web`, `:feature:browser`, `:feature:chat-list`, `:feature:composer`, `:feature:connectors`, `:feature:conversation`, `:feature:for-you`, `:feature:mail`, `:feature:remote-devices`, `:feature:settings`, `:feature:account`, `:feature:updates`,
  `:feature:workflows`, and `:feature:workspace-selection`), with zero duplicate
  resource names across modules.
- Every translatable string in `:core:action-cards`, `:core:markdown`, `:core:media`, `:core:push`, `:core:ui`, `:feature:artifacts`,
  `:feature:authenticated-web`, `:feature:browser`, `:feature:chat-list`, `:feature:composer`, `:feature:connectors`, `:feature:conversation`, `:feature:for-you`, `:feature:mail`, `:feature:remote-devices`, `:feature:settings`, `:feature:account`, `:feature:updates`, `:feature:workflows`, `:feature:workspace-selection`, `:app`, and future `:feature:*`
  modules
  must be provided across all 12 supported app locales (`values`, `values-b+zh+Hans`, `values-b+zh+Hant`,
  `values-de`, `values-es`, `values-fr`, `values-hi`, `values-in`, `values-it`, `values-ja`,
  `values-ko`, `values-pt`). AGP merges every module's resource tables into `:app` (filtering
  third-party locales via `androidResources.localeFilters`), and `:app`'s
  `LocalizedResourcesTest` verifies all 12 locales end-to-end.

### Module layering policy

`scripts/check-module-layers.py` runs locally through `check.sh` and in CI's `lint` job.
The script needs no SDK. It enforces Android Gradle module dependency direction and full declared-graph
acyclicity across all configurations (including `testImplementation`, `androidTestImplementation`,
and `ksp`):

- `:app` (composition root) may depend only on `:core:*` and `:feature:*`.
- `:feature:<name>` modules may depend only on `:core:*` (no feature-to-feature dependencies and
  no dependencies on `:app` or `:checks`).
- `:core:<name>` modules may depend only on `:core:*` with no direct, transitive, or
  cross-configuration (main + test) cycles. Within `:core:api*`, `:core:api-common` declares zero
  project dependencies, `:core:api-<domain>` contract modules may depend only on `:core:api-common`,
  and `:core:api` must not depend directly or transitively on any `:core:api-<domain>` module.
- `:checks` is an isolated verification module with zero project dependencies in either direction.
- Unclassified module paths in `settings.gradle.kts`, orphan un-included `build.gradle.kts` files,
  Groovy `.gradle` scripts, and dynamic or unsupported `project(...)` / `include(...)` forms fail
  closed so layer boundaries cannot be bypassed.

### Other focused commands

From `android/`:

```bash
bash scripts/gradle.sh spotlessApply
bash scripts/gradle.sh :app:testDebugUnitTest --tests ai.okou.android.BuildMetadataTest
bash scripts/gradle.sh :app:lintDebug :app:assembleDebug
bash scripts/gradle.sh --stop
python3 scripts/sync-design-tokens.py --check
python3 scripts/gradle.test.py
python3 scripts/ci-changed.test.py
python3 scripts/ci-reuse.test.py
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Install and launch on an
authorized connected device or emulator:

```bash
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n ai.okou.android.debug/ai.okou.android.MainActivity
```

Check the intended device before installing; select it with `adb -s <serial>`
when several are connected. Device appearance, keyboard/IME, accessibility,
system back, background execution, performance and actual installation require
native acceptance. Robolectric exercises host-side Compose interactions and
does not establish those device properties. Linux sandboxes without `/dev/kvm`
are useful for compilation/tests but do not provide accelerated emulator evidence.

### Debug Device Integration Tests

The `androidTest` suite runs against Debug. It covers native navigation, the
keyboard and system Back, Activity recreation, appearance, locale, and other
interactions that need a device. The JVM and Robolectric tests cover the broader
state and error matrix. The device suite and the
[PR capture recipes](capture/README.md) use Debug fixtures, including a
test-process trust provider for the local HTTPS fixtures.

On a Linux x64 host with read/write access to `/dev/kvm`, run from `android/`:

```bash
./gradlew :app:pixel2Api35DebugAndroidTest --no-daemon \
  -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect
```

Gradle configures the Pixel 2 API 35 device and owns its lifecycle. Use
`:app:assembleDebugAndroidTest` to compile without starting the device. CI runs
three `instrumentation` shards on separate runners and verifies the combined
JUnit results at `ci-gate-android`. JUnit, Test Storage, and logcat diagnostics
are in `android-instrumentation-api35-<revision>-shard-<index>` artifacts, with an
attempt suffix on reruns.

On a failed run, `scripts/run-native-tests.py` reports an infrastructure error
if logcat shows a System UI startup ANR whose dialog held input focus from
before the first test through a test failure. Otherwise, if the latest
test-bearing logcat stream stops mid-test (`TestRunner: started:`) without a
terminal `TestRunner` event (`finished:`, `failed:`, or `run finished:`) and
without a recorded crash, ANR, or process death for that test PID, it reports
lost instrumentation to separate emulator/ADB failures from app or assertion
failures. The runner checks each logcat connection separately and reports at
most once per emulator. It leaves the dialog, test results and exit status
intact. Check the emulator log and failure captures alongside the original
assertions. An incomplete log can omit the diagnosis.

Device shard 2 requests
`:app:assembleDebug` alongside its managed tests to audit the merged authentication
manifest and reuse the application APK that the tests already package.

On hosted CI, `bash android/scripts/test-instrumentation.sh --install-emulator`
installs `emulator` and `system-images;android-35;default;x86_64` in a temporary
SDK and restores a clean R2 Quick Boot snapshot for `pixel2Api35` (`dev35_default_x86_64_Pixel_2`
under `$ANDROID_AVD_HOME/gradle-managed/`) in parallel with Debug and AndroidTest
APK assembly, moves the SDK packages into `ANDROID_HOME` once both finish, and
reuses the warm Gradle daemon for `:app:pixel2Api35DebugAndroidTest`. A separate
`instrumentation-avd` job on clean `main` pushes builds and publishes the snapshot
via `:app:pixel2Api35Setup` (`android-gradle-dependencies/gmd-avd-v1/pixel2-api35-<script-hash>.tar.zst`,
14-day expiry, 7-day refresh) without installing Okou. Fork and Dependabot PRs, or
any incompatible/missing snapshot, fall back cleanly to AGP's standard cold setup.
After verifying the snapshot response headers and extracting the archive, CI records the
inode, size and modification time of `default_boot/ram.bin` on that runner.
Rewriting or replacing the RAM file during device setup requests a refresh.
A warm boot can update load counters in `snapshot.pb` without triggering one.
Both snapshot jobs check their test jobs' success directly. A prebuilt native
library hit can skip the upstream `node` job without blocking a requested refresh
on a successful main push.

If `sdkmanager` exits 1 with `Error on ZipFile unknown archive` for the
Android Emulator or API 35 system image, CI names the package and reports the
size of any retained ZIP for that package. It retries the install once with a
clean temporary SDK while APK assembly continues. Other setup errors or a
failed retry stop the shard.

The `module-tests` job runs Spotless, `:checks:test`, `:core:action-cards:testDebugUnitTest`,
`:core:api-artifacts:test`,
`:core:api-browser:test`, `:core:api-common:test`, `:core:api-composer:test`, `:core:api-connectors:test`, `:core:api-mail:test`, `:core:api-push:test`,
`:core:api-remote-devices:test`, `:core:api-settings:test`, `:core:api-updates:test`, `:core:api-workflows:test`, `:core:api:test`, `:core:auth:testDebugUnitTest`,
`:core:chat:test`, `:core:chat-cache:testDebugUnitTest`, `:core:markdown:testDebugUnitTest`, `:core:media:testDebugUnitTest`, `:core:network:test`,
`:core:push:testDebugUnitTest`, `:core:realtime:testDebugUnitTest`, `:core:ui:testDebugUnitTest` and `:core:workspace-cache:testDebugUnitTest`,
along with dependency discovery and the core test-count checks. The parallel `feature-tests` job
runs across three balanced shards (`shard: [0, 1, 2]`, driven by `android/scripts/check.sh --ci-feature-tests --shard <index>`)
covering `:feature:artifacts:testDebugUnitTest`, `:feature:authenticated-web:testDebugUnitTest`,
`:feature:browser:testDebugUnitTest`, `:feature:chat-list:testDebugUnitTest`,
`:feature:composer:testDebugUnitTest`, `:feature:connectors:testDebugUnitTest`,
`:feature:conversation:testDebugUnitTest`, `:feature:for-you:testDebugUnitTest`,
`:feature:home-screen:testDebugUnitTest`, `:feature:mail:testDebugUnitTest`,
`:feature:play-updates:testDebugUnitTest`,
`:feature:remote-devices:testDebugUnitTest`, `:feature:settings:testDebugUnitTest`,
`:feature:account:testDebugUnitTest`, `:feature:updates:testDebugUnitTest`, `:feature:workflows:testDebugUnitTest` and
`:feature:workspace-selection:testDebugUnitTest`, along with each
shard's feature test-count checks. Both `module-tests` and `feature-tests` pass
`-Pokou.moduleUnitTestForks=2` (capped by Gradle's four-worker pool) on CI and run `--rerun-tests`
on `push` to `refs/heads/main` so main always executes uncached flake verification while still
publishing fresh Build Cache entries. The `detect` job checks the generated palettes against Web
before selecting or reusing Android jobs. A CSS-only edit can fail that check without starting
Gradle. The parallel `lint` job runs the source checks with JDK 21 and the Android SDK, then Debug lint for
the app and all Android libraries. All three jobs must pass when Android checks are selected.
CI also runs ten `app-jvm-tests` shards on separate runners with three test JVMs each.
All ten run the same command with different shard indices; `:app:compileDebugUnitTestKotlin`
compiles shared test support files plus only the `*Test.kt` files assigned to that shard via
deterministic longest-processing-time (LPT) partitioning using
`android/app/unit-test-shard-weights.properties`.
Each shard retains its XML in `android-jvm-results-<revision>-shard-<index>`, and
`ci-gate-android` runs `android/scripts/check-app-test-sharding.py --verify-junit` across all ten
shards to confirm every top-level `@Test` class passed once with zero omissions or duplicates.
The local commands above run the full suites by default. See
[test runtime and CI sharding](../docs/android/android-testing.md#test-runtime-and-ci-sharding)
for case budgets, leaf `*Test.kt` isolation rules, and class boundaries.

After running the full JVM suites, check the JVM class size limit from
`android/` with
`python3 scripts/check-jvm-test-counts.py core/action-cards/build/test-results/testDebugUnitTest core/api-artifacts/build/test-results/test core/api-browser/build/test-results/test core/api-common/build/test-results/test core/api-composer/build/test-results/test core/api-connectors/build/test-results/test core/api-mail/build/test-results/test core/api-push/build/test-results/test core/api-remote-devices/build/test-results/test core/api-settings/build/test-results/test core/api-updates/build/test-results/test core/api-workflows/build/test-results/test core/api/build/test-results/test core/auth/build/test-results/testDebugUnitTest core/chat/build/test-results/test core/chat-cache/build/test-results/testDebugUnitTest core/markdown/build/test-results/testDebugUnitTest core/media/build/test-results/testDebugUnitTest core/network/build/test-results/test core/push/build/test-results/testDebugUnitTest core/realtime/build/test-results/testDebugUnitTest core/ui/build/test-results/testDebugUnitTest core/workspace-cache/build/test-results/testDebugUnitTest feature/artifacts/build/test-results/testDebugUnitTest feature/authenticated-web/build/test-results/testDebugUnitTest feature/browser/build/test-results/testDebugUnitTest feature/chat-list/build/test-results/testDebugUnitTest feature/composer/build/test-results/testDebugUnitTest feature/connectors/build/test-results/testDebugUnitTest feature/conversation/build/test-results/testDebugUnitTest feature/for-you/build/test-results/testDebugUnitTest feature/home-screen/build/test-results/testDebugUnitTest feature/mail/build/test-results/testDebugUnitTest feature/play-updates/build/test-results/testDebugUnitTest feature/remote-devices/build/test-results/testDebugUnitTest feature/settings/build/test-results/testDebugUnitTest feature/account/build/test-results/testDebugUnitTest feature/updates/build/test-results/testDebugUnitTest feature/workflows/build/test-results/testDebugUnitTest feature/workspace-selection/build/test-results/testDebugUnitTest app/build/test-results/testDebugUnitTest`.

### Release Smoke Tests

CI runs symmetric `release-smoke-apk` and `release-smoke-aab` jobs in parallel
whenever Android checks are needed (`bash android/scripts/test-release.sh --format apk --install-emulator`
and `bash android/scripts/test-release.sh --format aab --install-emulator`). Each
job installs the emulator and API 35 Google APIs image in a temporary SDK while
Gradle assembles the Release APK or Play AAB (`release-smoke-aab` also runs
`:app:testPlayUnitTest` and downloads the verified `bundletool` JAR). The build
and signing tools keep their original SDK. Both operations must succeed before
the signed payload checks and emulator startup.

Both shared builders (`build-okou-android-apk.sh` and `build-okou-android-aab.sh`)
run `android/scripts/check-release-dex.py` against the assembled DEX payload and
R8 mapping right after packaging. App-owned (`ai.okou.android.*`) methods that
reach ART's pathological compilation limit (`>= 16,383` code units, where ART
skips both AOT and JIT) fail the build; app-owned methods above ART's huge-method
threshold (`> 10,000` code units) or Dalvik's 8-bit register boundary (`> 255`
registers) emit retraced warnings. The checker scans all DEX methods first.
It indexes R8 method mappings only for classes with a threshold violation or
a reported maximum. It retains all class names to distinguish overloads by
their parameter types.

If `sdkmanager` reports `Error on ZipFile unknown archive` for the system
image, CI reports the size of any retained image ZIP and retries once with
a clean device SDK. Other setup errors and a failed retry stop the job.

The CI device setup can restore a clean Pixel 2 [Quick Boot snapshot](https://developer.android.com/studio/run/emulator-snapshots)
during assembly. A separate job on a successful main Release smoke run creates
the snapshot when missing, unusable or seven days old. This job never installs
Okou. It saves only the stopped AVD, excluding host ADB keys and signing files.
It publishes to the development bucket under
`android-gradle-dependencies/avd-v1/pixel2-api35-<script-hash>.tar.zst` (14-day
expiry) with `inputs` object metadata. This is separate from the Gradle archives.
The Android gate does not wait for snapshot maintenance.

Only eligible jobs get a short-lived URL for the snapshot archive. Fork and
Dependabot PRs cold boot. Restore verifies the `x-amz-meta-inputs` fingerprint
(covering SDK revisions, image, device profile and paths) and `Last-Modified` age
from the R2 response before extracting. Each job uses a disposable copy with
snapshot saving disabled. The harness checks that the boot ID survived resume,
the package service is ready and Okou is absent. A miss, a failed resume or
a failed first wakeup on a restored device starts one fresh AVD. The harness
releases the unusable device's disk space first and keeps logcat from both
boots in the smoke evidence. Network isolation runs before wakeup on each
device. Isolation, cold-boot wakeup, installation and launch failures still
fail smoke. Local runs always use a fresh AVD.

Compare the `Release AVD` transfer and restore time with the assembly finish,
then check the reported boot time, all three outcomes and the Android gate.
Revert the CI snapshot integration to restore cold-only operation. No object
cleanup is needed for rollback.

The CI `release-smoke-apk` and `release-smoke-aab` steps skip the automatic R8
Configuration Analyzer report. Local and publishing builds keep the AGP default.

The smoke test installs the R8-optimized APK or Play AAB signed with a
disposable key. The shared publishing builders supply the unsigned payload and
R8 mapping. After verifying the signed payload and mapping, the harness uses the
SDK's `apkanalyzer` to check the channel's Retrofit response signatures in the
signed APK or extracted AAB DEX (including verifying `BankingApi` is absent from
both channels). If R8 erases a response type used only through reflection, keep the
affected root in `app/src/main/keepRules/retrofit.keep`. The signature check
runs on the host and makes no API calls.

The harness then boots an isolated API 35 emulator and uses the launcher and
platform UI Automator from the host to check initial startup and relaunch after
stopping the process. For `release-smoke-aab`, `bundletool` builds device-specific
split APKs matching the emulator's `device-spec.json` and installs them via
`adb install-multiple`. CI uses the same public Sentry DSN as publishing for
both APK and Play AAB. The harness blocks outbound IPv4 and IPv6 in the
disposable guest before installing so emulator provisioning cannot restore
access to live services. Immediately after install, the harness deletes install-time dexopt artifacts
(`cmd package delete-dexopt ai.okou.android`) and forces full-package ART
bytecode verification across 100% of `.dex` classes (`cmd package compile -m verify -f ai.okou.android`
with `dalvik.vm.dex2oat-flags=--abort-on-hard-verifier-error`), checking `artd`
logcat proof that `dex2oat` verified `ai.okou.android` without `--input-vdex`
fast-verify so R8 bytecode verification bugs fail even on unexecuted screens.
If a read-only logcat dump exits with ADB status 255, the harness waits briefly
for the same emulator and Android boot, then repeats that dump once. It pins
subsequent commands to the verified transport. The repeated dump must contain
all required evidence on its own. A crash of the app, a verifier rejection or
VDEX reuse observed during the interrupted read still fails the check.
Recovery never repeats installation, compilation or launch commands. The
harness saves partial dumps in `release-smoke-logcat.log` so Retrace can
recover crash stacks even if the next read fails.

Both launches must reach the signed-out surface with the production Application.
A third launch restores a controlled, persisted minimum-version decision on the
same installed package (self-update preference for APK, `play-updates` DataStore
for Play AAB) and must show the mandatory-update screen.

Android can report `Status: timeout` from `am start -W` before the first frame
appears. With exit code zero, the harness warns and checks that same launch
using the usual 45-second UI Automator wait. It never retries the launch.
A nonzero exit, an unrecognized or missing status, or a 45-second host
command timeout fails immediately. All three UI checks and the crash-buffer
check must pass.

To run either smoke test locally on Linux x64, set up the SDK, install the
emulator packages and run the helper from `android/`:

```bash
"$ANDROID_HOME/cmdline-tools/17093898/bin/sdkmanager" --sdk_root="$ANDROID_HOME" \
  emulator 'system-images;android-35;google_apis;x86_64'
bash scripts/test-release.sh --format apk
bash scripts/test-release.sh --format aab
```

The emulator requires read/write access to `/dev/kvm` and port 5580. CI retains
the `android-release-smoke-apk-api35-<revision>` and
`android-release-smoke-aab-api35-<revision>` artifacts for one day, omitting the
duplicate unsigned package unconditionally and pruning `tested-app.apk` (or
`tested-app.aab`) when smoke passes (the unsigned package and R8 mapping remain
in `okou-android-release-<revision>` / `okou-android-play-<revision>`). On
failure, the smoke artifact retains `tested-app.apk` (or `tested-app.aab`) and
the matching `*-mapping.txt.gz` for `retrace-failure` and offline signature
checks (`python3 scripts/check-release-api.py tested-app.apk mapping.txt`, or
`--channel play` for AAB, from `android/`). The artifact also contains the
payload verification receipt, `art-verify.txt`, `installed-splits.json` (for AAB),
and any UI hierarchy and emulator diagnostics captured during the run.

## Components and Authority

- `:app` owns the Activity, navigation, workspace session and authorization.
  It connects feature models, provides authenticated services and manages
  the application’s chat cache and its active workspace lease.
- `:core:chat-cache` implements the `:core:chat` cache contracts. It coordinates
  confirmed writes, file snapshots, removal and recovery for the shared store.
  `:core:database` owns the Room schema, migrations and KSP processing.
- `:core:workspace-cache` reads and atomically replaces authorized file snapshots.
  The chat cache lease binds each directory to its own file, authorization scope
  and ownership check. All directory handles share the store's mutex across
  lease changes. Callers supply the serializer.
- `:core:chat` synchronizes and replays chat lists, projects and conversation
  history on the JVM. Cache hydration and live refresh share validated checkpoints.
  The list projection reconciles local edits, acknowledged writes and outgoing
  sends with replayed rows. The timeline derives chat origin and workflow IDs
  from confirmed events in server order before grouping events by run for display.
- `:feature:artifacts` restores, validates, refreshes and saves one directory
  for the library, chat resources and search. The app supplies the workspace
  lease's snapshot and the paired artifact and favorite sync decision, owns
  the observer lifetime and notifies those consumers.
- `:feature:authenticated-web` owns the [signed-in web surface](../docs/android/android-development.md#authenticated-in-app-webview).
  Run `:feature:authenticated-web:testDebugUnitTest` for policy and rendering.
  Activity, workspace authorization and routing tests run in `:app:testDebugUnitTest`.
- `:feature:composer` owns draft sync, uploads, message delivery and recovery.
  Its canonical service uses the workspace's authorized API and signed transfer
  clients. The app caches previews after upload and refreshes lists after the
  server accepts a message.
- `:feature:connectors` restores and refreshes built-in accounts and permissions
  through the workspace's bound snapshot. The entry model starts the directory
  once. Conversation authorization shares the service and its confirmed data.
- `:feature:conversation` renders the timeline, confirms displayed read boundaries
  and searches messages with the workspace API client. It supplies
  highlights in the readable excerpt and the original range for navigation.
  `:app` combines those hits with results from other features.
  Conversation shares approval reads, duration selections, decisions and receipts
  across cards for the same action and source chat in a workspace. Submitted
  decisions and their readbacks survive removal of the initiating card. The app
  supplies the workspace scope, transport and identity check, routes mail and
  connector reviews, and applies distribution policy.
- `:feature:chat-list` owns chat and project list requests and reconciles read
  receipts with unread indicators. The workspace supplies its API and signed transfer
  clients. History shares the list's read writer. Chat lists, projects, history
  and artifacts stream signed archives through `:core:network` and decode them
  in their own readers.
- `:feature:home-screen` owns `HomeScreenSync`, which ranks confirmed chats for
  dynamic shortcuts and the Status & Chats widget and orders publication after
  privacy clears. The feature serializes widget reads, publication, push updates
  and clears, with separate recovery for storage and launcher failures.
  `:app` binds confirmed chat snapshots and draft markers to one application-scoped
  coordinator. It owns the single no-backup snapshot store binding, shortcut
  intents, widget providers and RemoteViews.
- `:core:ui` defines the shared native theme, `OkouTheme`, and the frame layout
  used by Markdown and conversation cards.
- `:core:action-cards` tracks mounted cards and exclusive work per key, reconciles
  follow-up receipts and renders shared action cards and approval sheets. Features
  supply the actions and decide which work to cancel when the last card leaves.
- `:feature:settings` holds member preference state in `MemberPreferencesModel`.
- `:feature:remote-devices` shares one computer directory reader between the
  mention picker and the catalog. It restores saved titles and commits complete
  personal checkpoints through the workspace lease. Only the live response
  supplies connections, presence, access grants and shared computers.
- `:feature:workspace-selection` schedules membership and invitation reads for
  initial entry and the active chooser. It chooses the picker or a workspace to
  activate and handles automatic creation, slug conflicts and pending setup for
  one sign-in.
  It also handles manual workspace switches, invitation acceptance and workspace
  creation. Both the picker and toolbar keep confirmed changes if activation fails.
  It renders the entry page, chooser, shared sign-out confirmation and workspace
  logo. The logo and account avatar use the same upload loader in `:core:media`.
  The app owns the toolbar and Settings triggers, arbitrates external launches
  and performs activation through `:core:auth`.
- `:checks` enforces test source policies. The embedded Kotlin compiler stays on
  this module's test classpath.
- `scripts/` covers SDK setup, verification, shared-token sync and CI selection.

Add modules and shared helpers for actual application boundaries. Plain business
logic can stay free of Android UI types without needing a separate Gradle module.

[CCState principles on Android](../docs/android/android-ccstate.md) covers
single sources of truth, derivation, semantic actions and async ownership using
native Kotlin/Jetpack APIs. TS runtime/API parity is not required. The app uses
ordinary ViewModel actions and collectAsStateWithLifecycle rather than a custom
Store, dependency graph, command visitor or cancellation signal.
OkouAppTest and MainActivityTest
exercise real routes, chat filters, back/configuration retention,
appearance and adaptive navigation. Robolectric runs the native locale and script
matching test in `LocalizedResourcesTest` on APIs 28 and 35. These local tests
do not establish physical-device IME/rendering or startup budgets.
MemberPreferencesModelTest covers shared display mode, confirmed and pending
selections, failed saves, retry, readback and retired work. PaletteColorsTest resolves all sixteen
mode/palette combinations and checks the contrast of Okou and Material roles. MainActivityTest also
exercises pre-Android13 app-language changes through the real Activity.
SessionModelTest holds workspace responses to exercise preference restoration,
confirmed persistence and account and workspace isolation. PendingWorkspaceRootTest
holds access, workspace metadata and chat sync to verify the first display with
and without cached chats, along with late access removal.
Shared font bytes/licenses are sourced from `ios/Okou/Resources/Fonts` during
the build; the app does not keep a second font copy in source. Its launcher
vector retains the geometry from `ios/Assets/AppIcon.svg`. App controls and
launcher shortcuts use locally packaged
[Lucide icons](../docs/android/android-development.md#interface-icons), whose
ISC license ships under `assets/licenses`.

## CI and Distribution

`.github/workflows/android.yml` checks PRs, merge groups, main pushes and manual
runs. Release Please defers Android validation to the merge queue. When the
current release entry changes `android/version.txt`, the queue must pass all
Android checks, including device shards, Release APK smoke and Play AAB smoke.
This applies even if the PR lookup fails or `CI_BYPASS_ANDROID_TEST` is enabled.
Releases of other components and pushes of release commits skip Android validation.
The release workflow builds, signs and verifies its APK at the resolved release
target. It consumes only native artifacts from its own run.

Android CI, Android Capture, Release Please and manual APK builds use
[the Android Node workflow](../.github/workflows/android-node.yml) with the
same commit used for APK assembly. Its read-only matrix prepares `arm64-v8a`,
`armeabi-v7a` and `x86_64` in parallel. Each job uploads its library as
a three-day artifact for the current run. On trusted non-fork, non-Dependabot
Android CI runs where `android.yml` checks are needed, `detect` runs a
conditional non-cone checkout of the native inputs and invokes
`android/scripts/node-r2-cache.py probe` to verify all three ABI objects exist
in `node-jni-v1` within the 64 MiB archive limit. When all three ABIs hit,
`android.yml` skips the 3-job `node` workflow so `instrumentation`,
`release-smoke-apk` and `release-smoke-aab` start immediately after `detect`
and restore all three ABIs in parallel via `node-r2-cache.py restore` (verifying
ELF headers and failing closed on any missing or invalid archive). On any R2
miss, probe error, Rust/NDK change, or fork/Dependabot PR, `node` runs
`android-node.yml` and downstream jobs download its `node-jni-*` artifacts as
before. `ci-gate-android` accepts `node=skipped` strictly when `detect` proved
a 3-ABI R2 hit with a valid 64-hex digest and all downstream jobs succeeded
(or when checks are unneeded, bypassed, or reused). Device shards, Release smoke, Play,
captures and signed builds pass the merged directory to Gradle
via `okouNodeJniDir`. Gradle checks all three libraries during variant
configuration. Only `arm64-v8a` libraries go into the Release APK.

The four workflows cache each compressed library in the private R2 development
bucket at `android-gradle-dependencies/node-jni-v1/<abi>-<inputs>.so.zst` under
the 14-day lifecycle rule, keyed by ABI and build inputs (including
Cargo configuration files). Both `android.yml` and `android-node.yml` compute
the digest through `android/scripts/node-r2-cache.py digest` (which `android-node.yml`
fetches from the trusted driver revision when `source_sha != github.sha`),
traversing `crates/Cargo.lock` from
`okou-node-android` along non-dev workspace dependencies (normal, build and
target-scoped dependencies declared in workspace manifests, plus transitive
external lockfile dependencies), so version or dependency changes in unrelated
workspace crates (such as `runner-*`, `guest-*` or `api-contracts`) and
dev-only crates (`cli-test-support`, `raw-http-test-support`, etc.) preserve
the key while retaining versions and lock entries for `okou-node-android`,
`okou-node`, `ably-subscriber` and all reachable non-dev dependencies. This
normalization runs in memory only. Native builds use the original manifests and
lockfile with `--locked`. Writable callers publish with `If-None-Match: *`
for first-writer-wins immutability so PRs, merge groups, main pushes, captures
and releases share built libraries across refs. A missing or expired object,
failed download or invalid archive triggers a clean build with the pinned NDK.
Android Capture invokes `android-node.yml` with `read_only_cache: true` so
captures never publish back into `node-jni-v1`; when `source_sha` differs from
`github.sha`, the job enables R2 `sccache` only after verifying `source_sha` is
an ancestor of `main` or the head of a non-Dependabot branch in this repository
and refreshing `.github/actions/setup-r2-sccache/action.yml` from the trusted
driver revision. An upload failure leaves the fresh library available to this
run. Fork and Dependabot PRs, as well as reusable capture callers that omit R2
secrets, build from source without R2 credentials.

Ordinary change selection (`scripts/ci-changed.sh`) includes Android non-Markdown
inputs, the [wrapper validation action](../.github/actions/validate-android-wrapper/action.yml),
native JNI crate inputs,
`android.yml` / `android-node.yml` workflow and APK/launcher scripts, shared
Geist font assets, and Android version validator fixtures
(`turbo/packages/api-contracts/src/validators/fixtures/`). Mobile design
specification checks (`.github/scripts/checks/check-mobile-design-docs.py`) run
once per PR and merge group in `Security Scanning` (`Workflow Lint`) rather than
triggering Android builds.

After change selection, `detect` runs shell and selection checks alongside the
reuse tests when Android checks are needed. Both must pass before lookup.
For each full run, `detect` requires `android/gradle/wrapper/gradle-wrapper.jar`
and runs Gradle's official Wrapper validation once before the Gradle jobs start.
This includes fork and Dependabot PRs regardless of R2 access. The local action
loads the validator only when selected. Workers use Temurin 21 and the checked-in
wrapper with its pinned distribution checksum. The instrumentation AVD refresh
requires successful device tests, so it inherits the same validation.

Ten shards run the app's Debug JVM suite. Separate Linux/KVM jobs run the
three Debug device shards and the Release smoke tests. Device shard 2 retains
the Debug application APK as `okou-android-debug-<revision>` for one day,
including when device tests fail after packaging. The Release job
uploads the unsigned APK and compressed R8 map for one day.
The final `ci-gate-android` check always reports an aggregate result. It requires
successful change detection and every selected job to pass. Cancellation,
failure or an unexpected skip fails the gate.

### Verified `merge_group` Tree-Hash Reuse

On non-release `merge_group` runs targeting `refs/heads/main` (when Android checks are
needed and `CI_BYPASS_ANDROID_TEST` is inactive), `detect` runs
`android/scripts/ci-reuse.py resolve` to avoid repeating the full Android build and test
suite when the merge-group Android input tree is byte-identical to a recently verified
trusted run:

- **Input-tree fingerprint**: `ci-reuse.py` hashes Git tree object metadata (`path`,
  `mode`, blob OID from `git ls-tree -r -z`, without checking out blobs) across every
  path watched by `android/scripts/ci-changed.sh` plus the workflow, action, and Cargo
  inputs directly executed by `.github/workflows/android.yml` and
  `.github/workflows/android-node.yml` (`.github/actions/detect-release`,
  `.github/actions/setup-r2-sccache`, `.github/scripts/report-sccache-stats.sh`,
  `.cargo`, `crates/.cargo`). Case-insensitive Markdown files under `android/` and
  `ios/Okou/Resources/Fonts/` are excluded; symlinks and non-blob entries fail closed.
  Any 1-byte or file-mode change in a watched file changes the hash and runs full checks.
- **Receipt publication**: After a real full, non-bypassed, non-reused, trusted
  (`okou-ai/okou`, same-repo, non-Dependabot, `main`-targeted `pull_request` or
  `merge_group`) run passes `Validate CI results`,
  `Verify complete Debug JVM coverage`, and
  `Verify complete Debug device coverage`, `ci-gate-android` uploads a 7-day raw JSON
  receipt artifact (`android-ci-receipt-<inputTreeSha256>.json`, `archive: false`).
  Reused runs never emit receipts, preventing transitive reuse chains.
- **Strict verification & fail-closed boundary**: `detect` looks up matching non-expired
  receipt artifacts, verifies exact byte length and SHA-256 digest, independently queries
  the producing `.github/workflows/android.yml` run attempt and all jobs/steps via GitHub
  API, rejects forks, `dependabot[bot]` actors/branches/commits, bypassed or reused runs,
  and non-passing jobs/shards, requires a successful `Validate Gradle Wrapper`
  step in the producer's `detect` job, verifies commit provenance (exact `head_sha` for
  `merge_group`, or a 2-parent merge commit `[main_ancestor, run.head_sha]` for
  `pull_request`), recomputes the Git tree hash on the candidate commit via blobless
  fetch, and requires `Verify dependency discovery with shallow history` when
  `shallow-discovery` is active. Any API error, timeout, or mismatch falls back to
  running full Android CI. `pull_request`, release `merge_group`
  (`android-release == true`), `push: main`, and `workflow_dispatch` never skip checks
  via reuse, and `ci-gate-android` strictly rejects invalid reuse states or metadata.

Emulator functional evidence does not establish OEM
input-method behavior or physical-device startup budgets.

The shared security workflow retains Semgrep scanning. Its result handler
recognizes the intentionally public MAIN/LAUNCHER only after the strict source
manifest audit; this is a location/contract exception, not a rule-wide exclusion
or increased count baseline. See [public entry points](../docs/android/android-development.md#public-android-entry-points)
before adding exported components, deep links or external Intent handling.

The validation workflow builds and tests the application; it does not publish
releases or configure FCM credentials.

### Gradle dependency cache

In `android.yml`, workers can install the SDK during dependency restore when
the checked-out installer matches the Git blob in the trusted cache revision.
The SDK process runs without the cache credentials or GitHub token. Workers
wait for both commands and propagate failures. When restore is skipped, the
installer differs or its identity is unavailable, the separate SDK step runs.
`module-tests` keeps that step after shallow dependency discovery.

Android CI, capture runs and signed APK builds use the same private R2 bucket
as Rust sccache. Cache steps use the existing repository variables
`R2_ACCOUNT_ID`, `R2_USER_STORAGES_BUCKET_NAME` and secrets `R2_ACCESS_KEY_ID`,
`R2_SECRET_ACCESS_KEY`. Gradle dependency archives are stored at
`android-gradle-dependencies/dependencies-v2/<os>-<arch>/<wrapper-hash>.tar.zst`,
and the bucket expires objects under `android-gradle-dependencies/` after 14
days via an R2 Object Lifecycle Rule. Gradle resolves additional dependencies
online when build scripts change.

The archive includes the Wrapper, Maven files and metadata. To speed up Gradle
initialization it also includes the pinned Gradle version's Kotlin DSL scripts
and accessors, plus plugin classpath transforms marked with
`transformed/.gradle-instrumented-classpath.marker`. Check this internal layout
when upgrading Gradle. Gradle generates missing entries normally. Other
transforms, incremental state and local task outputs stay out of the archive.

Both APK workflows run `resolve-r2-cache-credentials` outside `production`
to read the repository settings before the environment overrides them.
The resolver passes the account, bucket and encrypted keys through job
outputs. Release Please shares this job with Runner image builds. The
Android restore step decrypts and masks both keys before starting the cache
client. Signing and update publication keep their own credentials.

Only instrumentation shard 0 on a successful main push refreshes the archive.
Publication reuses the restore-time `GRADLE_INPUTS`
fingerprint passed through `steps.gradle-r2.outputs.inputs`, so generated build
files (such as `android/.gradle/`) cannot trigger redundant refreshes. It
validates the archive with the same checks as readers before uploading it with
`inputs` object metadata via an atomic R2 `PutObject`.

To avoid repeated per-file unit-test and Robolectric SDK downloads without
bloating `dependencies-v2` for device or release jobs, `gradle-cache.py` also
manages two supplemental overlays under the same 14-day lifecycle prefix,
published on a successful main push (`publish-test`):

- `android-gradle-dependencies/unit-test-v1/<os>-<arch>/<wrapper-hash>.tar.zst`:
  `caches/modules-2/files-2.1` delta for JVM unit-test, `:checks`, Spotless, and
  lint dependencies, published solely by `module-tests` and restored in parallel
  on `app-jvm-tests`, `module-tests`, `feature-tests`, and `lint` via
  non-overwriting merge. On a main refresh `module-tests` skips unpacking the
  stale overlay so obsolete versions do not accumulate, and only publishes when
  `dependencies-v2` was restored and recorded its baseline file manifest.
- `android-gradle-dependencies/robolectric-v1/<os>-<arch>/<robolectric-version>.tar.zst`:
  preinstrumented Robolectric Android SDK JARs unpacked into `~/.m2/repository`
  (keyed by the `robolectric` version in `android/gradle/libs.versions.toml`),
  restored in parallel on `app-jvm-tests`, `module-tests`, and `feature-tests`.
  `module-tests` owns cold and aging (>= 7d) refreshes on main, and both
  `module-tests` and `feature-tests` republish on main when they resolve an
  additional SDK JAR (such as API 32 used by `:feature:artifacts` and `:app`).
  Any unseeded SDK or version bump falls back transparently through
  `robolectric.dependency.repo.url`.

Readers download the wrapper-scoped seed from R2 and validate every
tar entry and zstd frame before unpacking into `~/.gradle`. When a seed's
`inputs` metadata differs from the current `GRADLE_INPUTS`, restore still
unpacks the compatible warm seed and schedules a refresh on main. When a seed is
at least 7 days old (half of the 14-day lifecycle TTL) or its `LastModified`
timestamp is unavailable, restore unpacks the warm seed and schedules a refresh
so active seeds renew before expiration. On either refresh path the publishing
shard restores only the Wrapper and Maven dependencies. Its build regenerates
initialization outputs so obsolete plugin versions do not accumulate. Other
readers reuse the initialization outputs if the version directory is absent.

Restore and publish steps log numeric
per-phase timing diagnostics (`helper_ms` on CI and capture runs, `transfer_ms`,
`extract_ms`, `archive_ms`, `validate_ms`, `upload_ms`, `total_ms`, `bytes`, and
`files`) without exposing object URLs, keys or credentials. If no seed exists,
the archive fails validation or storage is unavailable, CI, capture runs and
signed builds use normal Gradle downloads.

Fork and Dependabot PRs skip credentialed reads. Cache commands require the
repository account and keys and reject any bucket without the `-dev` suffix
before contacting R2. A configuration error fails the step.

Compare exact and compatible restores, runner minutes and gate P50/P90
on comparable runs. Target a median restore within 10 seconds. To roll
back, revert the cache change without modifying the shared R2 settings.

### Gradle Build Cache

[Android](../.github/workflows/android.yml) and
[Android Capture](../.github/workflows/android-capture.yml) share per-entry Gradle
Build Cache artifacts across `module-tests`, `feature-tests`, `lint`, `app-jvm-tests`, `instrumentation`,
`release-smoke-apk`, `release-smoke-aab`, and `capture` in the development R2 bucket at
`android-gradle-dependencies/gradle-cache-v1/<gradle-key>` under the
14-day lifecycle prefix, fronted by a fail-open per-job-family `ZIP_STORED` L1
hot-entry seed at `android-gradle-dependencies/gradle-cache-seed-v1/<job-family>.zip`.

`start-gradle-proxy` returns immediately while the daemon downloads the job's
L1 seed archive (`module-tests`, `feature-tests-shard-<index>`, `lint`, `app-jvm-tests`, `instrumentation`,
`release-smoke-apk`, or `release-smoke-aab`; `capture` reads `instrumentation.zip`
read-only) in the background during SDK setup. After
validating `ZIP_STORED` Local File Header offsets and full-archive CRC32, `GET`
requests serve matching Gradle keys lock-free via `os.pread` with per-read
CRC32 verification ahead of R2 L2 lookups and even if the R2 circuit breaker is
open; misses, in-progress downloads, corrupt/oversized seeds, and seed R2
errors fall through transparently to per-entry R2 L2 without tripping the L2
circuit breaker. On successful `push` to `refs/heads/main` in `android.yml`
(`JOB_STATUS=success`, shard `0` for `app-jvm-tests`/`instrumentation` and every
valid shard for disjoint `feature-tests`), `stop-gradle-proxy`
republishes `<job-family>.zip` only when the seed is missing/corrupt/oversized,
at least 7 days old (or missing `Last-Modified`), or covers less than 80% of
the run's eligible (`<= 2 MiB`) observed keys, packing observed entries
smallest-first up to `128 MiB` and dropping unaccessed keys. PRs,
`merge_group`, non-zero shards of `app-jvm-tests`/`instrumentation`, failed/cancelled
runs, and `android-capture.yml`
are strictly read-only for seed archives. `stop-gradle-proxy` reports
`seed_hits`, `seed_state`, and `seed_refresh` alongside R2 L2 `hits`, `misses`,
and `puts`.

`android/scripts/r2-ci-cache.py` runs under the same runner trust boundary as
`setup-r2-sccache` (trusted same-repo non-Dependabot PRs, `merge_group`, and
`main`) and writes entries immutably with `If-None-Match: *`. The proxy caches
individual Gradle entries up to `192 MiB` in R2. It skips larger uploads and
treats oversized reads as cache misses. Up to four workers upload entries
asynchronously so Gradle `PUT` requests do not wait on R2. Queued and active
uploads share a `256 MiB` payload budget. Workers release their references to
each payload when its upload finishes. Same-session
`GET` and duplicate `PUT` requests observe in-flight entries immediately, and
`stop-gradle-proxy` drains pending uploads within a bounded shutdown timeout
before seed finalization and stats reporting. For Android Capture,
`GH_TOKEN` is unset before spawning the detached proxy daemon, `r2-ci-cache.py` and
`.github/scripts/r2_cache_core.py` are fetched from the trusted driver revision, and Gradle disables client-side remote
cache pushes (`OKOU_GRADLE_REMOTE_CACHE_PUSH=false`, appended after
`start-gradle-proxy`; the proxy itself stays unchanged). Both the proxy and
`gmd-avd-v1` snapshot authorization start only when `commit_sha` is verified as
an ancestor of `main` or the head of a non-Dependabot repository branch
(unverified/fork targets fall back to pre-target read-only `dependencies-v2` and
`node-jni-v1` restores that exit before target code executes, plus a cold managed
device).
`start-gradle-proxy` runs a localhost-only (`127.0.0.1`) HTTP/1.1 SigV4 proxy
in a dedicated step that holds the R2 credentials and exports
`OKOU_GRADLE_REMOTE_CACHE_URL`, `OKOU_GRADLE_REMOTE_CACHE_PUSH` (`true` for
single-instance jobs, every valid numeric `feature-tests` and `app-jvm-tests`
shard, and shard `0` of `instrumentation`; `false` for non-zero shards of
`instrumentation` so they read shared cache entries without racing on duplicate
`PutObject` writes), and
(except on `main` `instrumentation` shard 0, which publishes `dependencies-v2`
with canonical `mavenCentral()` metadata) `OKOU_MAVEN_CENTRAL_MIRROR_URL` to
subsequent steps so Gradle and test subprocesses never receive R2 credentials.
`android/settings.gradle.kts` enables Gradle's native `HttpBuildCache` when
`OKOU_GRADLE_REMOTE_CACHE_URL` is set, and replaces `mavenCentral()` in
`dependencyResolutionManagement` with the localhost mirror when
`OKOU_MAVEN_CENTRAL_MIRROR_URL` is set (`pluginManagement` stays on
`mavenCentral()` to preserve `dependencies-v2` initialization reuse).
`android/build.gradle.kts` also passes `robolectric.dependency.repo.url` to
`Test` tasks through an `@Internal` `CommandLineArgumentProvider` when
`OKOU_MAVEN_CENTRAL_MIRROR_URL` is set so Robolectric's preinstrumented SDK JAR
downloads use the same mirror without baking the ephemeral proxy port and token
into Gradle Build Cache keys.

For `/maven-central/` requests (`GET` and `HEAD` only; client `PUT`s are
rejected with `405`), `r2-ci-cache.py` resolves in three tiers:

1. Local `$GRADLE_USER_HOME/caches/modules-2/files-2.1/` serves restored
   `dependencies-v2` and `unit-test-v1` artifacts and computed checksums without
   R2 or upstream traffic. Gradle Module Metadata maps KMP `-android.aar` URLs
   to shorter local names. For Android JARs such as Guava, Gradle can store
   the file under the corresponding `-jre` version. The mirror uses that copy
   only when the JRE component's `.module` declares the exact relative URL and
   filename for the requested `-android` JAR.
2. For `GET`, immutable per-artifact R2 objects under
   `android-gradle-dependencies/maven-central-v1/<path>` (14-day lifecycle,
   streamed up to 512 MiB, written with `If-None-Match: *`). `HEAD` local
   misses bypass R2 directly to upstream since `HEAD` never populates R2.
3. Upstream `https://repo.maven.apache.org/maven2/`, following safe HTTPS
   redirects and falling back to
   `https://maven-central.storage-download.googleapis.com/maven2/` on HTTP 429,
   5xx, broken redirects, or transport errors (never on 404), with
   single-flight deduplication per artifact. Mutable `maven-metadata.xml` and
   `-SNAPSHOT` version paths bypass R2 caching, and an open R2 circuit breaker
   falls through directly to local and upstream resolution. `stop-gradle-proxy`
   logs both Gradle build cache and Maven Central mirror counters at job end.

With `OKOU_ANDROID_CI_BUILD_CACHE`, Gradle caches Kotlin and Java compilation,
KSP, per-module `lintAnalyze*` tasks, R8 minification (`minify*WithR8`), stable
Debug dex/desugar/synthetics intermediates (`mergeExtDexDebug*`,
`mergeLibDexDebug*`, `dexBuilderDebug*`, `desugar*FileDependencies`, and
`generate*GlobalSynthetics` for Debug and DebugAndroidTest),
non-app JVM unit tests (`:checks:test`, `:core:*:test`, `:core:*:testDebugUnitTest`,
and `:feature:*:testDebugUnitTest`), and cacheable artifact transforms. On
`push` to `refs/heads/main`, `module-tests` and `feature-tests` invoke
`check.sh --rerun-tests` to pass Gradle's per-task `--rerun` flag to those test
tasks so `main` runs uncached flake verification while still storing fresh cache
entries (and restoring JUnit XML reports on `FROM-CACHE` hits for
`check-jvm-test-counts.py` on PR and `merge_group` runs). Android CI validation
and AVD-setup jobs in `.github/workflows/android.yml` set
`OKOU_ANDROID_CI_VERSION_CODE=1` and replace `version.txt` with `0.0.1` in their
temporary shallow checkouts after validating the source version (while
`module-tests` clears `OKOU_ANDROID_CI_VERSION_CODE` and runs its shallow-history
dependency discovery probe on the untouched `version.txt` first). This avoids
redundant `--unshallow` fetches across CI jobs and keeps commit counts and
release bumps from invalidating `:app:lintAnalyzeDebug`, R8, and
version-dependent task entries when the other inputs are unchanged. Identify the
CI APK and mapping by the revision in the artifact name. Android Capture, local
builds, Release Please and manual APK/AAB builds keep complete Git history and
the original `version.txt`.

`lintReport*`, `:app` unit tests, device tests, capture scenarios, formatting checks, and packaging still
run on each runner. Signing and local builds do not set
`OKOU_GRADLE_REMOTE_CACHE_URL`, `OKOU_MAVEN_CENTRAL_MIRROR_URL`, or
`OKOU_ANDROID_CI_VERSION_CODE` and never read or write the shared R2 proxy
caches.

Run `python3 -I android/scripts/r2-ci-cache.test.py` from the repository root
for offline proxy and SigV4 tests.

To check reuse across version bumps, run the following twice from `android/`
in a clean checkout with complete Git history. Change only `version.txt` to
another valid version between runs and keep the same Gradle cache.

```bash
./gradlew :app:clean :app:compileDebugKotlin :app:compileReleaseKotlin \
  :app:processDebugMainManifest :app:processReleaseMainManifest --build-cache --console=plain
```

Both app Kotlin compile tasks should report `FROM-CACHE` on the second run.
Check the new `android:versionName` in both merged manifests under
`app/build/intermediates/merged_manifest/`, then restore `version.txt`.

## Distribution builds

Run either command from `android/` with complete Git history.

| Target | Command | Unsigned output |
| --- | --- | --- |
| Website APK | `./gradlew :app:assembleRelease` | `app/build/outputs/apk/release/app-release.apk` |
| Google Play bundle | `./gradlew :app:bundlePlay` | `app/build/outputs/bundle/play/app-play.aab` |

Play and Release share the application ID, version and R8 optimization.
The bundle includes `arm64-v8a`, `armeabi-v7a` and `x86_64`. Google Play
delivers the native libraries for the device's ABI. The Play mapping is
`app/build/outputs/mapping/play/mapping.txt`.

On Android 10+, an authorized ADB shell can use `simpleperf` to sample the
official APK distributed through the website, in-app updates and GitHub Releases.
Both manual formats also allow profiling, even after redistribution. Automatic
Google Play releases keep shell profiling disabled. All four builds keep release
optimizations enabled and debugging disabled.

Play installs include all 12 supported app locales so a workspace can switch
languages offline even when the device uses a different language. This adds
translations to the initial download. ABI and screen density splits stay
enabled. Running `:app:bundlePlay` also runs `:app:checkPlayBundleSplits`
against the finished bundle's `BundleConfig.pb`.

Android CI runs `release-smoke-aab` in parallel with `release-smoke-apk` after the native
libraries are ready whenever Android checks are needed. This job also runs `:app:testPlayUnitTest`
and verifies the signed Play bundle splits on the API 35 emulator.
The Play tests use `app/src/testPlay` independently of the APK application fixture.

Debug and release add `app/src/apk` for Kotlin sources and resources. They
include the native plan card. Play leaves plan links as ordinary URLs.
Both channels use the same approval links, URL safety checks, balance
and usage views. The Play build omits system purchase advice and the cloud
limit management action.

Play uses `:feature:play-updates` with Google's in-app update API for flexible
downloads and immediate required updates. The store listing remains available
when an in-app flow is unavailable. Debug and the website APK use
`:feature:updates` for discovery, verification, installation and both package
installation permissions. Both show the installed version, progress and recovery
actions in the [native update panel](../mobile/design/platform/android/app-updates.md).
The bundle check does not verify availability on a Play track. Confirm rollout
availability separately before raising the shared Android minimum version.

## GitHub Releases

Release Please manages the independent `android` component through
`version.txt` and `.release-please-manifest.json`. Gradle reads `version.txt` for
`versionName`. The APK's internal `versionCode` is the number of commits reachable
from its source (`git rev-list --count HEAD`), generated by
`scripts/version-code.sh`. Tasks that generate the application manifest or package
the APK require complete Git history (`git fetch --unshallow` for a shallow clone)
unless CI explicitly sets `OKOU_ANDROID_CI_VERSION_CODE` for Android validation
and AVD-setup jobs in `.github/workflows/android.yml` (never set in publishing,
capture, shallow-discovery, or local builds).
The APK also includes the build commit SHA as an asset for Developer options.
Generated `BuildConfig` contains variant configuration independent of the Git
revision and release version. The application reads the installed version name
and full version code together from `PackageManager` on first use. Workspace
and push requests, updates and Sentry share this snapshot.
Configuration and dependency-only queries do not resolve the Git build
metadata. CI checks dependency discovery on a shallow checkout when Gradle,
version inputs, or the selecting workflow and scripts change, and on manual runs.
Release sources advance along `main` without
rewriting history so subsequent APK codes increase; rebuilding the same commit
keeps the same code. Upgrade policy compares numeric components of `version`,
independently of this Android installation identifier.

The APK bundles `okou-node-android`. Release Please tracks this private JNI
crate so a release of `ably-subscriber` or `okou-node` propagates to it through
the Cargo workspace. A release of the JNI crate, including a bridge-only fix,
triggers at least an Android patch release through `release-dependencies`.
Direct Android changes can still request a larger bump in the same release.

Release APKs require an Android OS that supports `arm64-v8a`. A 32-bit OS
cannot install or upgrade to the APK, even on a 64-bit processor. Earlier
clients may still offer the update because discovery checks the app version
and minimum SDK.

Release Please, manual builds and the PR smoke test use the
[shared native build](#ci-and-distribution). Local builds without prepared
libraries run `:app:buildReleaseNode` as part of `:app:assembleRelease`.
Before signing, the shared APK builder runs `scripts/check-release-node.py`
on the aligned APK. It requires a single ARM64 Node transport, rejects
libraries for other ABIs and checks the JNI callbacks and platform
certificate verifier after R8.

Release enables AGP's `optimization` pipeline: R8 removes unused code, optimizes
and shortens identifiers, and shrinks resources using the default Android rules
and dependency-provided consumer rules. Direct-distribution Release APKs also
restrict native libraries to `arm64-v8a`, filter
`resources.arsc` with `androidResources.localeFilters` to the app's 12 supported
locales plus matching third-party library region configs (`pt-rBR`, `zh-rCN`,
`zh-rTW`, `zh-rHK`), and enable `useLegacyPackaging = true` for `dex` and
`jniLibs` via the Release variant API. Compression reduces the download size.
At install time Android extracts native libraries for the device ABI. To
estimate their storage, sum the uncompressed sizes under `lib/<abi>/` in
the APK. Debug builds keep all three ABIs uncompressed for
emulator and instrumentation tests. The build leaves
`useLegacyPackagingFromBundle` false for Google Play App Bundle builds.
Debug stays unoptimized. Run
`./gradlew :app:assembleRelease` to build the optimized APK. The matching
`app/build/outputs/mapping/release/mapping.txt` is required to retrace obfuscated
stack traces; the release job publishes a versioned `.txt.gz` copy alongside the
APK. Decompress that file with `gzip -d` before retracing a production stack trace.
Add narrowly scoped rules under `app/src/main/keepRules/*.keep` only when a
runtime boundary such as reflection or JNI requires them.

The Release smoke artifact keeps separate `cold-start/`, `relaunch/`, and
`required-update/` evidence. Each directory records the launcher response, latest
UI probe and last readable hierarchy from that launch. A recognized surface also
records the tested version, expected and observed surface, and any recovered
minimum version in `launch-outcome.json`. A mandatory-update screen during either
signed-out launch fails immediately. The fixture file records the controlled
decision used for the required-update launch. On failure CI also attempts to
capture foreground activity state and a screenshot before stopping the emulator.

CI retains the original Release smoke diagnostics before starting its separate
retrace job. On failure it extracts app Java crash stacks from logcat and runs the
matching R8 version from Google Maven with a 30-second command budget. It validates
the tested APK's R8 marker and the mapping's version, map ID and content hash.
When a crash stack is available, the separate restored-stack artifact includes
the extracted input, output and identity receipt. The Android gate uses the
original smoke result independently of retrace. A downloaded crash can be
retraced locally with the matching APK and map.

```bash
python3 scripts/retrace-release.py app.apk version-mapping.txt.gz crash.txt retraced
```

Use the APK and mapping from the same build. The command uses the R8 bundled
with this checkout's AGP, rejects mismatches and preserves the original input.

When the normal release PR is merged, `release-please.yml` creates the
`android-vX.Y.Z` release. After the native matrix and cache credential resolver
succeed, `publish-android` checks out the exact release target, builds an
unsigned APK, signs and verifies it, and archives the versioned gzip mapping
in the GitHub Release before publishing the update to R2.
The archive step verifies GitHub's SHA-256 asset digest, accepts an identical
existing map, and reads back uncertain uploads without repeating them. Missing
or conflicting mappings block update discovery. The job then uploads
`okou-android-X.Y.Z.apk` to that release. The compatibility gate recognizes
publication only after the APK upload completes. Store processing is not part
of this distribution path.

### Google Play internal testing

For each Android release, `publish-android-play` runs in parallel with
`publish-android`. Both jobs use the tagged commit, full Git history and the
same native libraries. The Play job builds and signs `:app:bundlePlay` and
uploads its own verified R8 mapping to Sentry. The website APK and rollback
dashboard can finish independently if the Play job fails.

Each job posts its own message to the Slack release channel and updates it
with the result and elapsed time. A successful AAB job confirms that Google
Play accepted the internal release. Processing can continue afterward.

Set `GOOGLE_PLAY_WORKLOAD_IDENTITY_PROVIDER` and `GOOGLE_PLAY_SERVICE_ACCOUNT_EMAIL`
in the GitHub `production` environment. Use Workload Identity Federation for
main pushes to Release Please and a service account with app read and test
track release access for `ai.okou.android`. Google Play requires an initial
manual upload before [API edits](https://developers.google.com/android-publisher/edits).

The job verifies the uploaded bundle's version code and SHA-256, then commits
a `completed` release directly to all eligible internal testers. No manual
rollout is needed. Tester membership and other tracks stay unchanged.
An existing draft, an unfinished rollout, an equal or newer version code
on the internal track, or an active review blocks publication.

In Play Console, open **Testing → Internal testing** and check the active
version against the release tag and job's version code. Verify the update
with an enrolled account once Google Play finishes processing the release.

If the job fails, check the internal track and App Bundle Explorer before
rerunning it. Play may have published the release even if the commit response
was lost. If the code already exists, inspect that bundle in the Console.
Otherwise resolve the conflict and rerun only the failed Play job. To fix
a build that testers already installed, ship a higher version code.

### Manual website APK or Play AAB

Open [Android Release APK or Play AAB](../.github/workflows/android-release-apk.yml)
in Actions, select **Run workflow** on `main` and choose one format.

| Format | Build | Signed artifact |
| --- | --- | --- |
| `apk` (default) | Official website `:app:assembleRelease`, ARM64 with the APK updater | `okou-android-X.Y.Z.apk` |
| `aab` | Google Play `:app:bundlePlay`, all three ABIs with Play updates | `okou-android-X.Y.Z.aab` |

For a Play build from the CLI, run
`gh workflow run android-release-apk.yml --ref main -f format=aab`.
Both options use the dispatched commit, its Git-history version code and the
existing `production` approval with read-only repository permissions. The job
uploads the matching R8 map to Sentry under the package's ProGuard UUID. Its
summary links to the signed package and separate gzip mapping for one day and
shows the package SHA-256. It does not publish to Play, R2 or GitHub Releases.

For the first Play Console upload, compare the logged upload certificate SHA-256
with the registered upload key and select the signed `.aab`. Rebuilding a commit
keeps its version code. Use a newer commit on `main` for a subsequent upload.
Manual APKs retain the website signing identity and use the same version rules
as automatic releases.

### Reply ratings

Android keeps only the current rating per reply in local DataStore, scoped to
the account, workspace and conversation. Ratings do not sync across devices.
Production APK and Play builds use the public PostHog project key from the
repository variable `POSTHOG_KEY`. Each successful change sends one best-effort
`chat_response_feedback_changed` event, including any submitted reasons and
comment. These details stay out of local storage. Debug builds, nonproduction
API origins and builds without a key skip reporting.

### Crash reporting

The Play and website builds strip the Sentry installation ID from both the
user and device fields of crash and ANR reports before sending them. Reports
retain the device model, OS, release, build and stack frames for diagnosis.
They can include the main or worker thread role and an HTTP status from an API
or signed transfer failure in the exception's cause chain. Exception messages,
raw thread names and request details are stripped.

Reports keep up to 12 recent app and Activity lifecycle transitions, low-memory
warnings and ANR warnings. Only fixed states and warning types accompany their
timestamps. Screen tracking, interaction breadcrumbs, automatic sessions and
performance tracing are disabled. Reports also strip screen names restored
from a previous launch, warning descriptions, IDs and arbitrary breadcrumb data.

Sentry retries cached reports without running the send hook again. Both builds
use a separate, stable cache directory so upgrades skip reports queued before
these filters were in place. New offline reports still retry on later launches.
The new cache starts without the old ANR marker, so the SDK may report the
most recent ANR from Android's exit history once more after the upgrade.

Provision the Android project `android` in the `okou` Sentry organization and
set the repository variable `SENTRY_DSN_ANDROID` to its public DSN. The production
`SENTRY_AUTH_TOKEN` must have mapping upload access to that project. The signed
APK carries the Sentry mapping UUID. The release job uploads the verified R8 map
under that UUID before publishing the R2 update.

Local Release builds can use the same public DSN through `SENTRY_DSN_ANDROID`.
An unset DSN disables reporting on local builds. Debug and instrumentation test
hosts skip initialization. For one-time acceptance, use a local minified Release
build and upload its matching map with `scripts/upload-sentry-mapping.py`. Trigger
a controlled uncaught exception in the local build, then verify its restored
frames and the version and build in Sentry.

### Release Signing

Configure exactly these three entries in **Settings → Environments → production**:

| Type     | Name                                | Content                                             |
| -------- | ----------------------------------- | --------------------------------------------------- |
| Secret   | `ANDROID_RELEASE_KEYSTORE_BASE64`   | Complete password-encrypted PKCS12 keystore, Base64 |
| Secret   | `ANDROID_RELEASE_KEYSTORE_PASSWORD` | Shared keystore/private-key password                |
| Variable | `ANDROID_RELEASE_KEY_ALIAS`         | The signing key's alias inside the keystore         |

An administrator provisions the values through the secure GitHub UI or stdin,
never command-line password arguments, chat or source. Base64 is an encoding;
retain the keystore's password encryption. Encoded content must fit GitHub's
48 KB Secret limit. Do not add duplicate repository/organization values or an
expected-certificate, owner or backup-date Variable.

Reuse the same durable key for future releases. New production keys should
have long-lived certificates (Android recommends at least 25 years). Keep a
secure recoverable original of the keystore and password outside the repository;
GitHub's Secret API cannot export them. A password/container change must preserve
the private key and certificate and update that recovery copy. Do not generate
a replacement key to fix a lost password or file. A genuine key change requires
an explicit migration decision.

Build, signing and upload use runner-local files in the same production job;
there is no Actions artifact transfer. The signing values are injected only
into the signing step. Gradle/plugins and any other process on that runner are
still trusted production code: step-scoped environment injection does not
isolate earlier build processes from signing. Existing production environment
reviewer/branch rules apply; there is no additional approval gate.

Each signing script decodes the key in a private temporary directory, supplies
the password through environment-based tool options and deletes private files
on exit or handled cancellation. Missing/malformed inputs, wrong password/alias,
APK package/version mismatch and invalid signatures fail before upload, without
temporary/debug fallback. The APK path uses `apksigner` and preserves 16 KiB
ZIP alignment. The Play path signs with `jarsigner` and uses strict verification
against the selected keystore alias. The logged SHA-256
is derived public certificate information; it cannot independently detect an
unintentionally replaced, otherwise valid keystore. Public certificates and
fingerprints can be inspected from the keystore or APK when needed.

Publication verifies the release tag's resolved commit against the exact
checkout. Upload never overwrites an existing asset. Historical releases signed
with disposable keys keep their warnings; new durable-signed releases do not
receive that warning. Users of an old disposable-key APK can need to uninstall
and reinstall once, losing local app data. Stable update identity begins with
the first APK signed by the durable key.

### Signing And Upgrade Verification

The direct-APK updater reads the public `GET /api/android/updates` contract
through `:core:api-updates`, independently of authentication and the retained
business-API 426 state. Gradle checks that the updater's production and test
classpaths exclude `:core:api` and that Play excludes both APK update modules.
The API combines the source-owned compatibility floor with the published Android
release; only its exact GET recovery path bypasses installed-client exclusion.
The release and `minimumSupportedVersion` use stable `x.y.z` versions, comparing
each numeric component. APK `versionCode` is internal build/installation metadata
and is absent from both the public response and the R2 manifest.
The App updates row in Settings shows the installed version and update status.
Required updates own the full-screen recovery flow. Automatic checks run on
foreground without holding the first native frame and reuse successful discovery
for 10 minutes, including across process restarts.
Recoverable checks and downloads get two automatic retries. Each uses the
delay supplied by `Retry-After`, or three seconds when no delay is supplied.
Reopening the panel shows the last result. Users can retry a failed check or
download in the panel or on the required update screen. Retrying during
backoff advances the scheduled attempt without starting a second job.

Startup retains and revalidates an eligible pending APK for the current
installed version. It removes other updater-owned APKs, including the package
left behind after an upgrade. The last successful discovery and its timestamp
are restored together from the version-scoped record under `noBackupFilesDir/updates`.
The updater migrates the legacy record before cleaning up the old update
directory. APKs and partial downloads live under `cacheDir/updates`.
If Android evicts the APK, the updater can download it again.
Each transfer and installer action stays bound to its presented package; a click
during preparation is not queued against a later version or recovery result.

Users initiate credential-free APK downloads inside Okou. The app streams into
private files and validates byte count, SHA-256, package/version and signer.
For an optional update, the user chooses when to continue installation. For a
required update, the app starts the handoff when the verified package is ready
and the activity is in the foreground. After installation-source authorization,
the app stages the verified APK in a
`PackageInstaller.Session`. A resumed Activity triggers the commit on the I/O
dispatcher. The app closes the session handle as soon as commit returns and
listens for the result across Activity lifetimes. Android 12
and later can grant [self-updates without another prompt](<https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction(int)>).
If Android requests confirmation, a resumed Activity opens the system prompt
once. If the prompt disappears without a final status, `Continue installation`
reopens the same request without staging or committing another package.
The app opens the verified APK before Android reserves session space. The open
stream stays readable if Android removes the cache entry during allocation.
After cancellation or failure, a retry revalidates the cached APK or offers
another download if needed.
Activity recreation retains work. OS process termination can interrupt it.
A later launch checks the installed version, discards partial files and offers
explicit retry or revalidates a completed APK. Before the first APK recovery
or download, the new process releases uncommitted self-update sessions so
their staged copies do not consume space needed for a replacement download.
Android retains control of submitted sessions.

After validating the release tag against the checked-out source,
`publish-android-update.py` publishes the verified APK bytes and a conditional,
monotonic manifest through the existing production static R2 configuration.
R2 publication precedes the GitHub APK copy, allowing a rerun to repair discovery
when that copy already exists. The manifest is at
`https://static.okou.io/android-updates/manifest.json`. APK writes are immutable;
same-version conflicts fail, and an older publication cannot replace a newer
manifest. Until the first successful publication, discovery reports unavailable.
Previously installed clients without this updater still need an initial manual
APK update. This feature does not raise the API floor or establish real
production-key/device upgrade acceptance.

Run the fixture suite with JDK 21 and the pinned SDK installed:

```bash
export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/share/android-sdk}"
python3 android/scripts/release-signing.test.py
```

The normal Android checks include this suite. It uses an ephemeral test-only
PKCS12 and real signing tools to verify different versions retain one signer,
invalid configuration/signature rejection, cleanup and refusal to overwrite.
Its manifest-only APK fixtures do not prove installation or production-key access.

For protected acceptance, use the configured durable key to sign two builds
of the real application from successive `main` commits with increasing
`versionCode`, without publishing test versions. Install the first, enter the
test workspace and save its display mode in Settings:

```bash
adb install first.apk
# Open the app and change its saved appearance in Settings.
adb install -r second.apk
adb shell am force-stop ai.okou.android
adb shell am start -n ai.okou.android/.MainActivity
```

Confirm the upgraded package version and the saved display mode after relaunch
in the same test workspace.
Inspect each APK with `apksigner verify --verbose --print-certs` and compare its
certificate with the previously distributed durable-signed APK when available.
The first durable release bootstraps that identity. Report fixture tests, real
production signing, device upgrade/data retention and Release publication as
separate evidence; a configured Secret name proves only its presence.

## Composer Draft Continuity

The native text composer reads and saves the same server draft as Web. Existing
conversations use their thread ID; My Okou and Project new-chat editors share the
workspace composer draft. Project selection only changes the new conversation context.
Draft GET does not delay the initial screen. Hydration and synchronization leave
the editor layout in place. The local journal coalesces ordinary typing for
250 ms. Structural changes, journal loads, Activity pause or stop and store
shutdown expedite pending writes. A hard process exit can lose edits still
awaiting persistence. Requests are serialized per target, and delayed reads or
saves cannot replace newer local input.

When the server supplies a signed `sync` snapshot, Android sends it with the
draft in a PUT, keeps the returned snapshot for the next edit and reads the
draft again when the receipt requests a refresh. Pending local edits keep
their original snapshot while sync remains enabled. Home and Project share
one signed draft during a first send. If creation fails, the restored message
and follow-up edits use the latest acknowledged snapshot. The server accounts for
different upload positions across clients and merges each quote's editable
note independently. A successful read without a snapshot selects PATCH with a
500 ms debounce for edits and immediate explicit clears. Before that first
read, a send cannot clear a server draft that Android has never loaded.

`:feature:for-you` owns card decoding, unread and read state, feedback, the deck
and page restoration. `:app` supplies the editor, navigation, workflow activation
and the workspace realtime feed. After access verification, the app connects
`WorkspaceForYouResponses` to the retained model. The composer reads the destination
through the same per-chat worker as a normal refresh. It reconciles outstanding
saves and clears before inserting the preset, then persists the resulting draft
and card choice together.

Format 3 stores canonical editable drafts, dirty intent and assistant recovery
records. Existing formats 1/2 retain independent draft text and recovery identity.
Compatible legacy text is adopted silently when its own editor and server draft
are empty. Failed server reads leave the draft untouched.

The ordinary composer syncs text, uploaded files, voice clips and editable quotes.
The message and quote notes support inline references to Projects, Chats without
an attached run, Computers, artifacts, workspace files and directories, skills
and templates. Before saving the complete draft to the server, Android checks
that every attachment has an upload reference and that the local journal has
persisted the current draft.
See [Draft persistence](../mobile/design/features/drafts-and-delivery.md#draft-persistence).

Android preserves unsynced local edits during reads. Sending frees the editor
without recording a deletion. Only acceptance queues a reset of the submitted
draft. A successful signed reset supplies the snapshot for any follow-up save.
A pending or failed attachment delays only the follow-up save.

For an existing chat with realtime drafts, the in-memory submission owns the
signed version. The blank editor starts without a merge base. An autosave
already in flight can advance the submitted version by one revision. A larger
jump triggers a reread, even if identical edits merged without requesting a
refresh. Only acceptance records the version to clear in the journal. The
private composer endpoint checks it at commit time with `sent: "ifUnchanged"`.

After rejection, Android reads the draft before saving independent input.
If the submitted version is unchanged, the journal marks the new input
for a conditional save. The private composer endpoint checks the signed
version again at commit with `sent: "replaceIfUnchanged"`. A match saves
the new input alone without advancing the delivery epoch.

If another device saved a draft before the read or the commit, Android
loads that draft, appends the new input after a blank line and saves both
against the new version. This preserves quotes, notes and For You context.
Retrying the rejected message cannot clear the newer draft. Edits to a
loaded draft keep their own merge base. Sending before a replacement
loads sends only the local input.

An unconfirmed save stays pending locally. After a lost response, the
next read may show the same input twice or restore text edited elsewhere.
Identical text alone cannot tell Android which device saved it.

After process death, an unconfirmed send is never replayed. If Android
exited before reading the submitted version after rejection, the first
signed read combines independent input with the saved draft, even if it
is still the original message. A later manual send includes the visible text.

Without a signed version, Android compares the message parts and uploaded files with
the last successful read or PATCH in memory. A changed document cancels
the old clear. A PATCH that saves a follow-up also replaces the previous
message's draft. Its receipt completes that earlier clear, even if the
follow-up is already being sent. Only a later acceptance can clear the
replacement. If a transient failure leaves the PATCH outcome uncertain,
Android reads the draft before retrying or clearing. A match with the
attempted document confirms the save. A match with the previous document
keeps the original work pending. Identical unversioned writes cannot be
distinguished.
If the server draft contains forwarded runs or other parts the
ordinary composer cannot edit, Android pauses sync for that draft to avoid
a partial overwrite.
The full server draft remains available on Web,
and local text stays on this device. Draft reads allow two retries for transient
failures. The composer retries a draft PATCH up to twice after a network
failure or an HTTP 408, 429 or 5xx response. It retries only while the draft
saved to disk is still current. A valid `Retry-After` overrides the default
three-second delay before each retry. A new edit stops further retries of
the old version without canceling a PATCH already in flight.
Opening a draft triggers a refresh. The workspace routes `draftChanged`
events to the composer. It refreshes the matching draft if it belongs to
New Chat, the active thread or a thread with a locally tracked draft.
Android processes queued refreshes before starting another write, including
retries and post-send clears. It still records the receipt of any save
already in flight.

A change to a reference can move the caret to its boundary
even when the visible label stays the same. Sending and clearing a saved draft
are separate operations. Uncertain submissions retain their original identities
in memory.

Chat options shows the same connector account access policies as the connector
directory. Each policy applies to the signed-in member across all chats and
drafts in the active workspace. The picker reuses its overview, accounts and
policies for ten minutes across composer visits. Sending a message uses
confirmed access and remains available while a policy is saving.

A sent text draft appears in the conversation immediately using its frozen input
ID. The first send opens the timeline with its allocated thread ID while creation
and list catch-up run. The same progress indicator stays visible during submit,
readback and retry. After an ambiguous write the composer checks the original
input, then only resends within the server's event retention window. Canonical
history replaces the local bubble by input ID and retains that identity when a
Run claims the prompt. A receipt removes progress. The transcript shows
`Waiting to start` while an accepted prompt awaits a Run and running activity
below a steer during an active Run. The independently scrolling Queue lists
unclaimed automation triggers by server sequence. Skip checks and feedback are
scoped to the affected trigger. Confirmed skip evidence removes the row even
while the conversation still shows an older history checkpoint.
Pending ordinary sends survive Activity recreation in memory. After process
restart the app reads confirmed messages and queue entries from canonical history.

Focused JVM/controlled HTTPS tests cover Web codec/204 responses, held hydration,
serialized edits/clears, offline store reopening and send/recovery preservation.
The API35 Release journey covers held draft loading, native editing, foreground
Web changes, recreation and clearing. These are controlled service fixtures,
not provider-live, production synchronization or distribution evidence.

## Foreground Chat Updates

Automatic delivery recovery for existing chats, first messages and For You
suggestions pauses in the background. Returning resumes ordinary backoff
immediately. A server `Retry-After` deadline counts time spent in device
sleep and still applies when a new connection resumes an in-memory send.
Requests already in flight can settle in the background. Before replay, the
composer checks access and the original request's replay window again.

Run-failure titles and descriptions use exhaustive switches over the generated
`KnownRunFailureReason` cases from the public contract. History keeps raw reason
tokens, including unknown future values; only presentation/recovery normalizes
them. After changing the public enum, run `generate:kotlin` and update both native
mappings. Generation drift and a missing `when` branch fail CI or compilation.

Assistant failure recovery follows the current canonical failure reason and the
thread's current model route. The card reads model catalog, personal account,
usage windows and reset credits independently of conversation history and draft
editing. Billing and settings failures expose their own guidance. Eligible
failures submit a literal `continue` through the ordinary existing-chat send path,
preserving the editable draft and selected-model/priority annotation. The pending
bubble owns progress through backoff and the retry action after a definitive rejection.

Codex framework usage limits can reset the current personal account with a reset
credit before continuing. Before spending a credit, the composer verifies the
saved intent for the exact account and idempotency key. An uncertain reset can
be checked from the failure card using that same key. After confirmation, fresh
history, control state and account checks determine whether to send. Restarting
discards the pending continuation and synchronizes accepted inputs from the server.

Before any input is dispatched, an explicit new choice can add a reset to an
unsent continue or start a new reset after a definitive no-credit result and a
fresh positive balance. Unknown resets always reuse their original key. A
confirmed reset on a replaced account cannot continue automatically; a fresh
displayed account and another explicit action start a separate intent.
The live transaction restores the preceding recovery intent if a newly prepared
reset is cancelled before its network call, including controller retirement.
Failure or cancellation during that call retains the original account and key
as an unknown operation; restoration never assumes an old intent was unsent.

The composer reads formats 1–4, including outstanding reset keys. Format 5
stores the original reset account, key and any known outcome. An unconfirmed
continuation stays in memory even while the reset outcome is unknown on disk.
Earlier Android versions cannot open a journal using this format.
`AssistantRecoveryModelTest` covers real HTTPS requests,
uncertain resets, stale account/source checks, draft retention and disk failures;
the Release native journey exercises the recovery action and preserved draft.

The authorized workspace owns an Ably device connection while the Activity is
STARTED, including navigation to Settings. STOP and workspace retirement cancel
token renewal and close subscriptions; foreground restoration connects again and
catches up through the existing canonical HTTP list, indicators and selected
history owners. Those reads remain independent of token/attachment readiness and
of one another. Notifications contain no authoritative rows. List changes wake
chat/project navigation; message changes wake the matching selected history;
detail changes refresh only that conversation's detail.

`chatIndicatorsChanged` and `chatThreadReadCursorUpdated` both request an
indicator refresh and schedule debounced
[notification reconciliation](#notification-reconciliation). Neither event
alone reloads the chat list or the selected conversation's history.
An indicator change can also refresh Okou Cloud Computers usage when the
workspace is authorized and the Computers catalog is open in the foreground.
A read-cursor change requests immediate cursor verification. If a mark-read
or mark-unread operation still needs confirmation, Android may fetch thread
detail to check the server's read cursor. After a lost mark-read response,
this can confirm the write without sending it again.

Pending SDK notifications merge resource flags and thread IDs until the
observer drains them, so a conflated wake-up cannot discard a different topic.
After the immediate foreground read, the first connection requests one full
catch-up when all three workspace channels attach. Topic changes from attached
channels still reach their readers while others are connecting. If a channel
fails or times out on a live connection, catch-up proceeds without waiting for
that channel. Reconnects and later losses of continuity still request full
catch-up.
Each confirmed resource coalesces its own notifications and retains a trailing
read, so held history cannot delay subsequent list or indicator updates. Run-state
indicator refreshes start at least one second apart; read-cursor and local
mark-read changes wake delayed demand immediately. Manual refresh is unthrottled.
Queued history and detail invalidations retain the selected conversation's
generation. Their requests and failure states are independent: a held or failed
detail read cannot delay history or erase its confirmation. Manual refresh and
full resynchronization request both resources.
Drafts retain their durable journal ownership. Pending ordinary sends belong to
the in-process composer.

Each foreground entry starts one independent history warm-up. Realtime messages
and reconnects keep using the selected conversation's own reader. The batch
combines the 100 most recent non-hidden conversations with indicator thread IDs,
excluding the selected conversation. It reads lightweight Room cursors and uses
the canonical batch catch-up endpoint. Missing cursors rebuild in at most two
concurrent jobs. Each job holds its slot until cache persistence or recovery
cleanup completes, so the bound also covers decoded checkpoints waiting to be
written. The selected conversation reads independently of those slots. A
recoverable snapshot failure preserves successful siblings. Authorization and
update failures cancel the batch.
Warming never marks content read or drives list loading. Warming writes skip
the selected conversation. A current warming 403/404 clears the cached
conversation even if the user selected it while the request was in flight.
A newer foreground confirmation invalidates that request. Accepted cleanup
survives STOP. Opening the conversation during cleanup starts a fresh read
immediately. Only its commit waits for cleanup. Other conversations still
use the cache. Every conversation remains fully readable on demand regardless
of warming eligibility.

`HistoryWarmingTest` exercises actual batch HTTPS/tuple codecs, cursor reuse,
large Unicode rows and disk reopen, bounded snapshot recovery and missing threads,
held-background independence, stale foreground/background publication and
stop/restart/retirement. STOP or retirement cancels active and queued recovery
requests. `HistoryAccessTest` covers opening a denied chat during cleanup,
offline retries, stopping prefetch, deletion rollback and renewed access.

Keep confirmed history visible and background refresh failures silent.
Pending messages can appear before history arrives, so keep first-load
recovery available until the conversation has a confirmed transcript.
The workspace observes realtime transport independently of that UI.
The generated `GET /api/realtime/token`
consumer uses the existing authenticated API transport and required-update
handling. SDK callbacks obtain fresh locally signed Ably JWTs for initial
connect and renewal; no API credentials are sent to Ably.
A failed canonical token request closes that observation. The foreground owner
reopens it after backoff for a retryable failure. Authentication and required
updates follow the session flow. A connected SDK requests canonical catch-up.

For the app's minimum API level, build JDK and JVM target, see
[Prerequisites and Setup](#prerequisites-and-setup). `:core:realtime` excludes
the pinned `io.ably.pubsub:device` artifact's transitive `firebase-messaging`
dependency so Ably handles only foreground realtime.
Background run completion/failure notifications use
`:core:push`'s direct `com.google.firebase:firebase-messaging` dependency with
`FirebaseInitProvider` removed, lazy off-Main `FirebaseApp` initialization on
Play Services devices, session-bound `/api/android-push-registrations`
synchronization, and a private `OkouFirebaseMessagingService`. Manifest auditing
still applies to the packaged dependency graph. Build/controlled-SDK emulator
evidence is separate from actual provider delivery.

## Canonical API Bindings And Transport

Selected TypeScript/Zod contracts in
`turbo/packages/api-contracts/src/kotlin-bindings/bindings.ts` generate the
Kotlin serialization models, Retrofit suspend declarations and client constants
across `core/api-artifacts`, `core/api-browser`, `core/api-common`, `core/api-composer`, `core/api-connectors`, `core/api-mail`, `core/api-push`,
`core/api-remote-devices`, `core/api-settings`, `core/api-updates`, `core/api-workflows`, and `core/api` (`src/main/kotlin/ai/okou/android/api/generated/...`). The same route references
register Android's installed-reader inventory, including error responses.
Add only contracts a native consumer actually needs. Unsupported schema shapes
fail generation; do not replace them with untyped JSON or parallel handwritten DTOs.

The selected emitter supports string-keyed records, root array/map aliases and
typed object unions with disjoint string tags, including required nested
configuration tags, unique required wire keys, required null/non-null
selectors, compound tags or forbidden/required key pairs. Disjoint string,
safe-integer and boolean scalar alternatives also retain their wire types.
Nested object unions are flattened only when no extra schema constraint is lost;
joint selectors require every variant pair to be provably disjoint.
Union selection rejects unknown or ambiguous variants and preserves the original
wire object without inserting a discriminator wrapper. Nullable/optional fields,
combined string-enum vocabularies, explicit nulls and empty tuples retain their
wire representation. Fixed-length tuples retain typed positions and serialize as
exact-length JSON arrays, including the installed `historyCatchUp` request.
Unsupported mixed/ambiguous unions, variable-length tuples and
unrepresented values still fail generation. Canonical safe-integer literals have
an exact singleton wire representation, including history's literal zero and
structured messages' version one. Optional nullable outbound request fields preserve omitted,
explicit-null and concrete values through typed `CanonicalOptional` values.
Request ownership comes from the selected route, so archive input decoding keeps
its existing normalized representation.
Optional never fields are omitted and rejected
when present. Only deliberately unconstrained canonical JSON leaves become
`JsonElement`; optional leaves preserve absence separately from explicit JSON null.
This is a typed reader boundary,
not a second implementation of Zod's complete validation/transform runtime.

Retrofit query support is limited to canonical scalar fields; omitted optional
values stay absent from the URL. Server-defaulted scalars use explicit arguments.
Required string path parameters retain Retrofit's normal segment escaping.
Supported scalar object-union queries generate typed alternatives and an extension
method that validates the canonical branch constraints before invoking the wire
method. Unsupported or ambiguous compositions still fail generation. A route must
have exactly one supported body-bearing 2xx success schema, bound to its exact DTO;
Retrofit retains the actual HTTP status separately from the decoded body.

Regenerate from the repository root with the Turbo workspace dependencies installed:

```bash
cd turbo
pnpm -F @okouai/api-contracts generate:kotlin
cd ../android
bash scripts/gradle.sh spotlessApply
```

The generated source is committed, so ordinary Android builds need no Node/pnpm.
To verify it against the current canonical contracts, from `turbo/`:

```bash
pnpm -F @okouai/api-contracts check:kotlin
pnpm -F @okouai/api-contracts lint-android-api-consumption
```

Generation/checking also owns generated JSON wire fixtures under
`core/api/src/test/resources/api-bindings` (plus `chat-history-semantics.json`
in `feature/conversation/src/test/resources/api-bindings` for
`:feature:conversation`'s `HistoryProjectionContractTest`) and the typed
raw-row proof under
`core/api/src/test/kotlin/ai/okou/android/api/historyfixtures/ApiModels.kt`.
`ChatReadBindingsTest`, `ChatHistoryBindingsTest`, and `ChatCommandBindingsTest`
exercise the production `ai.okou.android.api.generated` DTOs and Retrofit
interfaces directly against those canonical wire fixtures using
kotlinx.serialization and Retrofit/MockWebServer, including branch rejection,
nullable/empty values, optional and validated query construction, escaped paths,
no-body mark-read POSTs, 201 command receipts, and compound source tags. The
archive fixture uses the validator's input representation for documented
historical/default values; semantic normalization remains the consuming domain's
responsibility.

Production `historySnapshot`, `historyRows`, `threadDetail`, and `markRead`
bindings are installed consumers used by the native reader. Selected raw-row
envelopes use an explicit JSON-object binding representation in production so
transport and cache retain unknown members unchanged, while the test-only
`historyfixtures` `RawHistoryRow` model retains the typed `chatEventRowSchema`
codec proof (opaque structured payloads, optional JSON nulls, and forbidden
fields). The native history reader decodes its consumed event facts and payloads
separately; opaque transport data is not a validated business model.

`HistoryProjectionContractTest` also consumes generated semantic histories.
Their expected visibility, ordering, queue flags and run state are computed by
the canonical functions Web actually uses, including its shared run-state helper.
Every history prefix is checked by the native projector; `check:kotlin` detects
changes to those expected outcomes, and adding an event type requires a scenario.
Native opaque usage references and preserved cancellation details remain explicit
presentation differences. These cases establish executable conformance coverage,
not an exhaustive proof over every possible history.

The native client uses the production bindings and route inventory selected in
`bindings.ts`. `check:kotlin` and the focused generator tests detect generated
binding and fixture drift; consumption lint checks the production
generated-client boundary. Run the pure-JVM contract reader proof from
`android/`:

```bash
bash scripts/gradle.sh :core:api:test --tests ai.okou.android.api.ChatReadBindingsTest
```

Drift comparison ignores comments, whitespace and optional trailing commas;
Android Spotless owns formatting. Type/method/path changes still fail. Production
Retrofit declarations belong in the generated boundary; the consumption check
rejects manual `retrofit2.http` declarations/imports and raw API path literals
elsewhere, including aliased/qualified declarations. First-party calls use this
service; direct arbitrary HTTP in features is outside the transport contract.

`ApiClient` binds an HTTPS origin, the installed version name, session
identity and a suspending `WorkspaceTokenProvider` resolved for each request.
The provider may reuse an unexpired token and refresh it when needed. Its ordinary methods
cover workspace/member preferences, native chat-list/history reads, visible read
confirmation, text creation/sending and original-input status observations.
Body-bearing success codes are checked against the consumed canonical contract
(201 for create/send, 200 for reads). The authentication
owner captures the right origin/user/workspace, cancels retired consumers and
closes their client; token renewal itself does not replace durable identity.
Construction starts no token resolution or network work. The authenticated root
owns workspace bootstrap, and the retained chat-list owner starts its independent
reads after authorization. Native UI renders while responses remain pending;
protected data/actions stay behind their actual prerequisites.

The client returns typed HTTP/network/incompatible-response failures, propagates
coroutine cancellation, streams successful JSON responses without an application
size cutoff, limits error envelopes to 64 KiB after gzip decompression, and closes
responses. Error status remains
available when its envelope is malformed/oversized. Unknown fields permit additive
responses; required nullable fields and enum values retain the generated reader's contract.
JSON field types follow Kotlin serialization semantics rather than recreating
Zod's complete validation runtime. Decode failures expose a typed incompatible
response error without serializer messages/input snippets that could disclose
response data through exception reporting.

Both clients accept a finite `callTimeout`, with a 30-second default for ordinary
control/mutation calls and explicitly bounded byte transfers. Canonical API reads
(including batch history catch-up) and streamed signed archives have no overall
call deadline, so a progressing read can complete as it does on Web. These read
clients share the owner's dispatcher/pool and retain connect/read-idle timeouts
and coroutine cancellation. Every error body retains both the 64 KiB limit and
the ordinary time budget. A deadline while consuming an incomplete error body
preserves the already received HTTP status, including the blocking 426 state;
the absent envelope metadata remains unknown.

`ApiTransport` inherits the HTTP client's socket read timeout unless `readTimeout`
is set for canonical reads. `:core:chat`'s `HistoryTransportTest` uses a short idle
timeout for stalled responses and separately verifies that progressing history
and archive reads can outlive the control budget. `:core:api`'s `ApiClientTest`
covers incomplete and progressing error bodies. `:core:network`'s `HttpTransportTest`
covers cancellation during streaming.

For requests with `X-Client-Type: Android`, the API returns HTTP 426 when a
parseable `X-Client-Version` falls below the `minimumSupportedVersion` set in
[`android-client-compatibility.json`](../turbo/apps/api/src/lib/android-client-compatibility.json).
The public `GET /api/android/updates` endpoint bypasses this check so older
clients can still discover updates. See the
[Android Contract Gate](../docs/deployment-compatibility.md#android-contract-gate).

After a 426, `ApiClient` retains a read-only `updateRequired` state and blocks
further calls even if the response body is malformed and the minimum version
is unknown. The authenticated root observes this state and shows the blocking
update screen. That client instance cannot clear the state or retry the request.

R2 is the release-information authority for the compatibility gate. CI reads
`release.version` through the same public `/api/android/updates` endpoint used
by the installed updater; the API validates the published R2 manifest before
returning it. A GitHub APK copy, a local build or an Actions artifact alone does
not establish that availability. The publisher owns APK signing, the packaged
version and installability. The [release pipeline](#github-releases) owns packaging,
R2 publication and the GitHub copy; a floor raise remains a reviewed source-policy
change after the compatible build is available through discovery. Ordinary
business API requests compare the source floor without querying release storage.

The canonical API client disables OkHttp redirects and automatic retries for
connection failures and HTTP errors, including HTTP 503 with `Retry-After: 0`.

On HTTP 401, `ApiTransport` can request
[credential renewal](AUTHENTICATION.md#ownership-and-canonical-bootstrap).
It replays the request at most once, and only if the workspace token provider
returns a nonblank token different from the rejected token. Authenticated reads
enable renewal by default. Ordinary writes skip it. Push registration opts in
by passing `renewOnUnauthorized = true` to `sendWrite`.

If a write response is lost, the server may already have applied the change.
The operation owner decides whether to read back the result or retry.

`SignedTransferClient` owns a separate
HTTP client without the token provider, cookies or API/client headers, with
explicit transfer timeouts (`20 s` connect, `60 s` read/write), a `60 s` idle
connection pool, and connection-failure recovery that never replays HTTP
rejections or one-shot bodies. It accepts signed HTTPS download/upload URLs,
rejects credential-header injection and redirects, and supports both
explicit-limit byte downloads and stream consumers.
The chat/Project archive readers use streaming JSON. File/resume owners should add
their own file APIs with the actual feature.

Release network policy requires HTTPS. Debug permits cleartext only for
`localhost`, `127.0.0.1` and `::1`, for local transport fixtures/development.
This does not enable cleartext production endpoints or trust arbitrary certificates.
