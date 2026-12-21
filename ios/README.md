# Okou for iOS

Start with [iOS development](../docs/ios/ios-development.md) for architecture,
state ownership, and verification, and [iOS ccstate](../docs/ios/ios-ccstate.md)
for native graphs and SwiftUI bindings.
For native UI work, follow the [Mobile Design System](../docs/ios/mobile-design-system.md).
Shared tokens and reusable UI live in `Okou/DesignSystem/`.

Native SwiftUI MVP for iPhone in portrait orientation, targeting iOS 26 or later.
This folder is a standalone Xcode project inside the Okou monorepo. It does not
require XcodeGen, CocoaPods, or a pnpm workspace wrapper.

## MVP behavior

The app uses existing production APIs for native authentication, workspace
selection, chat lists, conversation history, creating chats, sending text,
retrying uncertain sends, and stopping work. The composer supports system image
paste in new and existing chats alongside native photo, video and file selection, with
local previews, upload progress, removal and retry. Uploads use the existing
direct-to-storage API with a 512 MB chat attachment limit; files of 5 MB or more
use multipart uploads. A message can contain files with or without text. Selected files and
uploads belong to their workspace and draft. Draft text, canonical message context
and completed-upload metadata persist per API origin, user and workspace. New-chat
drafts synchronize through the member’s workspace composer. Replies synchronize
through the conversation’s draft endpoint. Local file copies are removed
when removed from a draft or sent; closing retains recovery metadata. File bytes
remain temporary: interrupted uploads require explicit retry through the existing
uploader, and purged copies require reselection. Restored uploads are checked
against the file authority before sending. Its home screen follows the mobile
web home screen with Okou’s avatar, greeting, and composer. Focusing
the compact composer animates it into a multiline field. The full-screen
sidebar (Grok-style: the chat slides away and blurs) contains recent chats,
filtered like the web (Inbox, Unread, Archived, Muted). Workspace switching and "back to chat" sit at the top; the
bottom bar has the account photo for Settings, search, and new chat. Native list actions support pinning,
archiving, and renaming chats. The chat header has no title; its native More menu
also supports muting. Opening a new chat is local and immediate;
the thread is created when the first message is sent. New chats use the saved
model preference. A native model sheet supports
chat-specific choices and personal subscription account management.
Eligible new accounts get a workspace on iOS and can start chatting. Web onboarding remains available to the workspace creator. Settings shows the profile, workspace,
notifications, appearance, language, support and version, and offers sign-out.
The Account footer links to the web security page where users can confirm account deletion.

Conversation history renders durable user messages and assistant results using
Textual 0.5.0 from the `okou-ai/textual` fork, which adds `PlainInlineText` for
lightweight table cells, copies a selection inside one paragraph, list item,
quote or table cell without the surrounding list marker, indentation or table, and
lets controls in custom styles, such as the code block copy button, receive taps
while text selection is enabled. The renderer supports Markdown headings, lists,
quotes, tables, links, images, and code blocks, with text selection, code copying, and
horizontal overflow for wide tables and code. Ably notifications trigger fresh API reads.
While a visible chat runs, its `run-output` channel streams text (Pi runs emit it) until
the durable event with the same id replaces it. The composer offers recoverable voice
input (a glass bar above the composer with a live waveform; a recording is kept with its
draft until it is used or discarded) through the web's voice-io APIs, and camera and
document-scan attachments where the device supports them. The native composer Connector
sheet supports service access, conversation account choices, permission grants, a
Manus-style catalog (category chips, cards that connect with "+", connector detail
pages), connection, and Cloud Browser. Open Computers (or Remote devices when
the `computers` switch is off) from Settings → Connections. Separate
setup/settings destinations open in Safari and refresh on return. An answer can be
copied, shared as text, or shared as a workspace or public link to that exchange;
artifact publishing remains on the web. Mail drafts and Desktop Shell authorizations
render as native cards that send, discard, allow, deny or revoke after confirmation.
Generated results retain inline link labels and show native cards for Markdown image
embeds. Images support enlarged system viewing and navigation within their transcript
group. Video/audio use system playback; PDF and supported Office files use Quick Look.
Markdown, text, JSON and CSV have in-app readers, while generated HTML runs its actual
content in an isolated WebKit session. Authorized downloads can be shared or saved to
Files through the native share sheet, including formats without a system preview.
Resource identities remain stable; access URLs are resolved for the current scope and
never persisted in the chat cache. Closing the detail cancels result work and releases
its temporary files.

Trusted connector and permission action links in assistant messages render as native cards,
including exact-account reconnect, conversation account confirmation, and permission decisions.
Permission details and confirmation use a native sheet. Credential forms remain
native; external authorization uses system Safari and verifies owned server receipts
before continuing the conversation. The composer uses a combined send/stop
control: a nonempty draft can be sent while work is active, and the empty-draft
control can stop active work.

Sending preserves the conversation's confirmed connector account choices and
Cloud Browser / Computer Use selection. The same conversation shares these
settings with the PWA. Each account inherits its saved default enablement or has
an explicit conversation override, and
the conversation selects one enabled current account. Connector permissions belong
to the current user and connector across conversations and accounts. Supported
connectors expose permissions even when all saved accounts are disabled. Remote
host overrides belong to the conversation.
New-chat account and host choices remain with the workspace composer until the
first message creates a conversation. Account overrides and current
choices are saved before the first message; a failed initialization retains the
draft for ordinary retry. An uncertain settings write requires fresh
readback before another message can be sent.

## Local setup

Use Xcode 27.1 (build `27A9275`, iOS 27.1 SDK) on macOS 26.6 or later, with an
installed iOS 27 simulator runtime. Open `ios/Okou.xcodeproj` and select the shared `Okou`
scheme and an iPhone simulator. Xcode resolves the pinned Clerk, Ably, Textual, and Sentry
Swift packages on first use. Keep
`Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved` with the
project when dependency versions change.

The app's minimum deployment target remains iOS 26.0. Validate UI changes on
both iOS 26 and iOS 27: the build SDK and device runtime independently affect
native presentation, including scroll-edge effects. An iOS 26 simulator preview
does not establish iOS 27 device behavior.

The checked-in configuration uses the production services:

- API: `https://api.okou.ai`
- Web: `https://app.okou.ai`
- Clerk: the production publishable key in `Config/Shared.xcconfig`

A Clerk publishable key is public client configuration; no Clerk secret key or
Apple credential belongs in this project. Optional local build overrides belong
in ignored `Config/Local.xcconfig`. The Info.plist keys consumed by the app are
`APIBaseURL`, `WebBaseURL`, `ClerkPublishableKey`, and `SentryDSN`.

From the repository root, list the available simulators, then use a device ID:

```sh
xcrun simctl list devices available
xcodebuild -list -project ios/Okou.xcodeproj
xcodebuild -project ios/Okou.xcodeproj -scheme Okou \
  -configuration Debug -destination 'platform=iOS Simulator,id=<DEVICE_ID>' \
  -derivedDataPath /tmp/okou-ios-derived build \
  CODE_SIGN_IDENTITY=- CODE_SIGNING_ALLOWED=YES
xcrun simctl install <DEVICE_ID> /tmp/okou-ios-derived/Build/Products/Debug-iphonesimulator/Okou.app
xcrun simctl launch <DEVICE_ID> ai.okou.ios
```

Keep simulator code signing enabled. An unsigned simulator build compiled but
crashed at launch when Clerk accessed Keychain, reporting OSStatus `-34018`.
The ad-hoc signature selected by `CODE_SIGN_IDENTITY=-` allowed the app to launch.
This does not require a distribution certificate or device provisioning profile.
Normal simulator signing through Xcode is also appropriate; do not use
`CODE_SIGNING_ALLOWED=NO` for a runnable build.

The local [ChatDomain package](Packages/ChatDomain/Package.swift) contains pure
chat models, event projection, and thread replay. It depends only on Foundation;
the App explicitly imports its public API. Run its tests without launching an
app or simulator:

```sh
swift test --package-path ios/Packages/ChatDomain
```

Domain tests construct domain values directly. The local
[ChatData package](Packages/ChatData/Package.swift) owns API requests and DTOs,
synchronization, commands, model selection, and SQLite storage. It depends on
ChatDomain and Apple system frameworks; authentication/realtime SDK adapters,
feature stores, Markdown rendering, and native UI remain in the App.

Run the data tests independently:

```sh
swift test --package-path ios/Packages/ChatData
```

They retain real HTTP decoding, loopback snapshot transfers, and temporary SQLite
files. ChatDataTestSupport shares strict external HTTP fixtures across the
package and App targets. Required CI runs both package suites and the in-process
`OkouTests` target. It prioritizes business and protocol contracts, minimizes UI
coverage, and reports complete-workflow duration on standard runners. Visual and system
interaction changes receive explicit on-demand native acceptance.

Read the [iOS testing standard](../docs/ios/ios-testing.md) before adding or
reviewing tests. It defines real entry points, observable assertions, native
layout synchronization, fixture isolation, cleanup, and acceptance limits. Use
the [CI test command](#ci) for the App suite: it supplies isolated service
configuration instead of the normal production app configuration. Test totals
come from the selected revision and runner output, not a fixed count in this guide.

The project uses synchronized folders: adding Swift files beneath `Okou/` or
`OkouTests/` adds them to the corresponding target. `Resources/Info.plist` is
excluded from resource copying and used as the app's build-time Info.plist.

## Authentication and distribution

The app registers `ai.okou.ios` and forwards incoming callback URLs to Clerk.
Native API and OAuth callback configuration are external Clerk prerequisites;
verify them in the intended environment when diagnosing login. Keep tests on
fixture-owned identity and HTTP boundaries instead of real account sessions.

Internal TestFlight publication is integrated with release-please and the
production approval environment. See [TestFlight releases](TESTFLIGHT.md) for
App Store Connect, signing, credential setup, and publication verification.
Workflow configuration alone does not establish availability or installation of
a particular release; verify its exact version/build and device behavior.

Every `/api/` request identifies the app with `X-Client-Type: iOS`, an
`X-Client-Version` equal to the marketing version (`CFBundleShortVersionString`,
from `MARKETING_VERSION`), an `X-Client-Session-Id` generated once per API
client, and a per-request `X-Client-Request-Id`. A bundle without a stable
`x.y.z` marketing version fails configuration at launch. Signed snapshot
downloads carry none of these headers. The API can use these values to identify
the client. Builds that predate these headers cannot be identified through them.
The API owns a source-controlled
[iOS compatibility policy](../turbo/apps/api/src/lib/ios-client-compatibility.json)
for the marketing version. The main app and notification extension send
`X-Client-Distribution` on first-party requests. App Store and TestFlight each
have a minimum. A null App Store minimum is valid before the first public
release. HTTP 426 responses open the blocking update screen for the installation
channel. Preserve this response handling when changing
authentication, workspace startup, or data loading.

The iOS icon retains the Desktop flower geometry from
`desktop/Resources/symbol.svg`. Its source is `Assets/AppIcon.svg`, with a
full opaque background because iOS supplies the outer icon mask. The 1024-pixel
PNG is RGB without alpha; it removes the transparent Desktop padding that
appeared as a black border on the simulator. The SVG was exported using
`@resvg/resvg-js` 2.6.2 and encoded as RGB PNG using `pngjs` 7.0.0.

## Native UI verification

Record Xcode/SDK, simulator runtime, device, appearance, and Dynamic Type when
reporting native rendering or interaction results. If title Emoji display
incorrectly while accessibility preserves the original text, compare an isolated
simulator on another supported runtime before changing application text. Keep
the user's existing simulator and login state intact.

Use the [iOS testing standard](../docs/ios/ios-testing.md#native-acceptance-and-ci)
for runtime coverage, native input, accessibility, visual evidence, and measured
device-performance requirements. Record results in the owning PR or issue;
historical test totals and profiling samples do not establish current acceptance.

For structured clipboard changes, explicitly verify the system clipboard on an
isolated test simulator or device: compose surrounding Unicode text and two
distinct chat references, then use the native Select All, Copy, Cut, and Paste
actions. Check the restored text, reference titles/order, and undo/redo. Paste
a copy into a plain-text destination and check that both references export as
chat links. The focused CI case checks the real copy/cut payload and drives the
native paste bridge with an in-process item provider; it does not establish the
system clipboard's custom-type round trip or its latency. Record that acceptance
separately, without treating a late correct result as meeting a missed deadline.

For mixed-image clipboard changes, also verify a system paste containing text
and two PNG images over selected draft text. Check one text replacement, both
attachments, retained focus, and the sent message. CI supplies data-only PNG/text
item providers to the real native paste and image-import/upload paths; it does
not establish the system pasteboard's image delivery. Keep data representations
in this CI case so that a file-only fixture cannot hide an importer compatibility
failure.

Run-failure copy uses the complete generated `KnownRunFailureReason.Values` table;
recovery switches exhaustively over the enum. Both are generated into ChatDomain with
`cd turbo && pnpm -F @okouai/api-contracts generate:swift`. Update the native
title, description and recovery mappings when adding a known case. Copy lives in
`RunFailures.xcstrings`. Shared generator tests reject stale cases; Swift compilation
rejects missing table arguments or switch branches.
Transport/cache values remain raw strings so future server reasons still display
generic guidance without breaking historical decoding or inventing retry actions.

The transcript uses a native `UICollectionView` cell for each message, with
SwiftUI message content and measured row heights. A bounded batch of temporary
hosts settles Markdown layout before a snapshot is applied. Cell reuse keeps
these heights, and pending content changes wait until scrolling ends. A per-detail
ConversationScrollCoordinator owns latest/history intent and bottom-button policy;
the native collection owns motion and the anchor owns offset correction. Reading
positions update when late message markers become ready, even without a change
to the list's size or offset. Initial
positioning targets the latest prepared messages; starting a manual scroll stops
automatic following. Incoming messages preserve the reading position, while a
local send or the bottom button requests bottom positioning. Keep these behaviors
in local acceptance when changing the container. See
[Chat UI architecture](CHAT_UI_ARCHITECTURE.md) for the Telegram reference and
the presentation pipeline.

Also verify uncertain-send recovery and that signing out or switching workspaces
clears the previous workspace's chats and drafts. Record observed outcomes
separately from compilation, automated tests, and release publication.

## SwiftLint

SwiftLint 0.65.1 includes the repository's [native rules](../docs/ios/ios-lint.md)
through its SwiftLintExtraRules extension. It enables 99 upstream default checks,
including `file_length` at 800 warning / 1,000 error lines. Strict lint makes 800
total lines, including comments and blank lines, the enforced limit for production
and tests. `function_body_length` enforces 100 lines for functions and initializers,
excluding blank and comment-only lines, with both warning and error set to 100.
`type_body_length` enforces 500 lines for class, struct, enum and actor bodies,
excluding blank and comment-only lines, with both warning and error set to 500.
The upstream rule does not count extensions or protocols.
`cyclomatic_complexity` enforces a score of 20 for functions and initializers,
including `switch` cases, with both warning and error set to 20.
`function_parameter_count` uses the upstream warning threshold of 5 and error
threshold of 8. Strict lint rejects functions with more than 5 parameters after
excluding those with default values. Initializers and overrides are outside the rule.
`large_tuple` uses the upstream warning threshold of 2 and error threshold of 3.
Strict lint permits up to two members in an explicit tuple type.
`nesting` permits two nested type levels below the top-level declaration and
keeps the upstream function nesting limit of two.
`line_length` and `identifier_name` remain disabled.
The existing opt-in and native rules remain enabled. `swift-format` owns
formatting; multiline braces remain compatible with its layout, and
`ios/.swift-format` aligns collection commas with SwiftLint's default rule.
Build the pinned source and run the shared entry point from the repository root:

```sh
bash ios/scripts/install-swiftlint.sh
bash ios/scripts/lint.sh
python3 ios/Tools/SwiftLint/Tests/rules.test.py
```

A first installation requires Python 3.9+, Git, and a compatible Swift toolchain
(Xcode 27.1 on macOS or Swift 6.4.2 on Ubuntu 24.04). It fetches the exact
commit in `.swiftlint-version`, uses upstream's locked SwiftPM dependencies,
and overlays only the native rule module. No App build is required. The default
`statement_position` check uses SourceKit from that same installed toolchain;
keep Swift available on `PATH` (or set `LINUX_SOURCEKIT_LIB_PATH` to its library
directory for a nonstandard Linux installation).
`SWIFTLINT_BUILD_JOBS` controls compiler parallelism (default 2). The native
SwiftPM engine and per-file compilation bound cold-build compiler memory.
Toolchain upgrades must revalidate that build mode.

The installer publishes a binary, license and receipt under ignored
`ios/.tools/swiftlint/`. Stdout is only the verified binary path. `--path-only`
verifies an existing binary without a compiler, network or build. Source/rule
fingerprints and the binary SHA-256 are checked before execution. `lint.sh` uses
an explicitly supplied `SWIFTLINT_BIN`, otherwise the verified local installation;
an ordinary official binary cannot replace the custom build. The lint entry
point never downloads, builds or fixes code.

The default, opt-in and `okou_*` rules in `.swiftlint.yml` cover
App, Push, packages, tests and rule implementations. Generated Swift and build
output are excluded. Test/test-support
overrides relax only force casts and force tries; do not add baselines,
suppressions or broader exclusions to hide findings.

Run the wrapper rather than passing `--config`: explicit config paths disable
directory-specific overrides. Strict mode and configuration-warning checks
reject unknown rules. CI emits GitHub annotations; local output uses Xcode
diagnostics.

Both CI paths verify the pinned tool, check rule formatting, run the CLI rule
fixtures, test lint scope and failure handling, and scan the owned Swift sources.
The Linux job uses one digest-pinned container. Only `main` and pull requests
save the Actions tool cache because queue refs are single-use. The full Mac
worker keeps a separate [local tool cache](../ops/ios-simulator-runner/README.md#full-native-mode).
Update the source revision, version and relevant toolchain pins together.
Validate with the commands above, `bash ios/scripts/test-lint.sh`, and
`python3 ios/scripts/install-swiftlint.test.py`.

## Connector app authorization configuration

Supported connectors use app authorization when the iOS client declares the
native capability. Strava retains its existing mobile authorization. Verify the
provider registration and signed iOS build for each deployment environment.

| Provider         | Registration and build configuration                                                                                                                                                                                                                                                          |
| ---------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| TikTok Login Kit | Enable the iOS platform for `ai.okou.ios` on the API's existing client key. Register the environment's `https://<ConnectorCallbackHost>/connectors/tiktok/callback` Universal Link. Deploy the App worker's association file before native acceptance. TikTok Ads is a different integration. |
| Dropbox          | Set the public `OKOU_DROPBOX_APP_KEY` build setting to the API environment's Dropbox OAuth client ID; the build registers `db-<key>`. Register `db-<key>://2/token` with Dropbox. An absent or mismatched build key keeps the normal HTTPS browser flow. Never embed the client secret.       |

These changes need a new iOS build as well as the API and App worker deployment.
An OS launch failure for TikTok/Dropbox/Strava uses the same attempt in the default
browser; denial and cancellation allow a retry instead of starting a second
authorization. Verify installed/missing provider apps, denial, cancellation,
Add account and reconnect on a signed device when changing this integration.

## CI

`.github/workflows/ios.yml` runs on pull requests, merge groups, pushes to main,
and manual dispatch. Lightweight Linux jobs detect changes and test CI contracts
on every run. Native jobs start after change detection while script checks run
in parallel; archive publication and the required gate both require those checks.
Linux runs SwiftLint for selected iOS changes on PRs, main pushes, manual
dispatch and merge groups without a full native worker. On the native path, `ci-gate-ios`
and archive publication require successful lint, including when only test
evidence is reused. A release merge group skips lint when `resolve-release`
verifies both the published archive and matching test evidence.
On pull requests, merge groups, and manual dispatch, changes selected by
`ios/scripts/ci-changed.sh` trigger Swift formatting, property-list validation,
an app build, standalone ChatDomain/ChatData tests, and simulator tests with
Xcode 27.1 and iOS 27.0 on iPhone 18 Pro. GitHub's `xcode-27` is the default.
A main merge group can use the
[optional simulator runner](../ops/ios-simulator-runner/README.md) for App
tests when the target author and all queue actors are listed team members.
No approving review is required. Forks and outstanding change requests stay hosted.
GitHub runs the tests if the registered worker does not accept within
20 seconds or reports a verified infrastructure failure. Build and test
failures block the gate without an automatic retry.
Main pushes consume verified archive evidence without repeating native jobs.
The workflow owns the pinned toolchain and simulator configuration.
Device archive builds, the optional archive proof, and TestFlight signing/export
select the same Xcode version. Toolchain changes invalidate prior archive and
test fingerprints, so the merge group must produce fresh matching evidence.
The App build uses the system Git provider for locked package resolution and
reports build timings. Formatting includes both package manifests, sources,
and tests. Swift packages must match `Package.resolved`. CI verifies that it
remains unchanged. On an exact SwiftPM cache hit, the parallel producer checks
every restored revision and tracked worktree before resolving the graph once
in `build-for-testing`. Incomplete or mismatched checkouts require a separate
locked resolution before compilation.

With `IOS_MINI_NATIVE=true` the same trusted worker runs SwiftLint alongside
the App build and simulator tests, package tests and unsigned Release archive.
Linux and the Mac independently verify the full Git tree
for the PR and up to two preceding PRs outside `ios/`. Earlier authors must
be team members, with one exception for verified release-please metadata.
Unrelated CI files can accompany the change.
The [queue policy](../ops/ios-simulator-runner/README.md#queue-verification)
keeps iOS build controls and runner changes on GitHub for every entry.
GitHub verifies the results before publication. The default uses the worker
for simulator tests only and requires a single PR directly on main.

For hosted builds on an initial or full run with source changes, the
package runner compiles the App for testing while the simulator
runner boots the iPhone. The package runner transfers the test specification
and linked products, then runs the standalone ChatDomain and ChatData suites.
Top-level object files and Swift modules stay on the build runner. The transfer
preserves complete bundles, frameworks and debug symbols. The simulator runner
verifies the artifact digest, run, checkout, package lock and toolchain, then
uses the transferred `.xctestrun` to execute the full App suite. Both test
results are required. The hosted simulator runner downloads during boot and waits
for readiness before unpacking the products to avoid competing with startup
for disk and memory. Both steps must succeed. A failed-job rerun can
rebuild the App on the simulator runner without waiting for the package job.

On PRs, native jobs and source preparation check out `ios/`, `.github/` and
root files. Keep this selection in sync with native inputs. Merge groups retain
the full checkout for historical evidence lookup.

Manual runs and release-only groups that require fresh tests compile on the
simulator runner before booting, with package tests on their own runner.
The hosted `build-test` job has a 30-minute limit. The
[simulator worker](../.github/workflows/ios-simulator.yml) has a 25-minute
limit, including setup and cleanup. Hosted package tests and device archiving each
have a 15-minute limit.

To see where a merge group ran, open `select-native` or `select-simulator` in the
[iOS workflow](../.github/workflows/ios.yml) and follow the worker link
if present. Check the runner name and test step in that run. The parent
`build-native-mini` and `build-test-mini` jobs import verified results on Linux. A hosted
fallback runs in the parent's `build-test` job. Measure elapsed time from
the first required job through `ci-gate-ios`.
Compilation and simulator startup may overlap, and a build-cache hit still runs
the tests.
Release-only merge groups can reuse App test evidence only when exact input fingerprints match
the verified prior result; missing evidence and mixed groups run the tests.
See [archive promotion](ARCHIVE_PROMOTION.md).

### Investigate a hosted simulator timeout

Set `JOB_ID` to the original `build-test` ID from `/actions/runs/<run>/job/<id>`.
A rerun gets a new job ID and a partial rerun can compile on the simulator
runner. Run locally with Bash, `jq` and `gh` authenticated for Actions and
Checks read access.

```bash
job="repos/okou-ai/okou/actions/jobs/${JOB_ID:?Set JOB_ID}"
evidence=$(mktemp -d)
printf 'Private evidence directory: %s\n' "$evidence"
gh api "$job" > "${evidence:?}/job.json"
check=$(jq -er '.check_run_url' "$evidence/job.json")
gh api --paginate --slurp "$check/annotations" > "$evidence/annotations.json"
jq -c '.steps[] | {number, name, started_at, completed_at, status, conclusion}' "$evidence/job.json"
```

Check `annotations.json` for an execution limit or a superseding run.
Even when the job log returns 404 and the run archive omits the job,
GitHub may retain [individual step logs](https://docs.github.com/en/rest/actions/workflow-jobs#download-step-logs-for-a-workflow-run-job).
Set `STEP` to the reported `number` for each step of interest. Numbers can
have gaps. Start with setup, the simulator step and the last started step.
Keep raw logs private and open them as untrusted text.

```bash
log="${evidence:?}/step-${STEP:?Set STEP}.txt"
gh api --allow-escape-sequences "$job/steps/$STEP/logs" > "$log.part" && mv "$log.part" "$log"
```

Compare the image in **Set up job** and the UTC times of simulator preparation,
`iOS starting test-without-building`, Xcode's `Command line invocation` and
the first test suite. After tests pass, compare the post-checkout and
**Complete job** timestamps with the job end time. A step can still show
`in_progress` after cancellation. A 404 leaves that log unavailable.
For GitHub Support, record the last confirmed milestone, job URL, attempt,
head SHA, runner name and UTC window. A cancelled job still fails `ci-gate-ios`.

### PR staging device builds

Selected iOS PRs and manual `ios.yml` runs also build an optimized, unsigned
device IPA in parallel with simulator validation. The required iOS gate checks
this job. Download `ios-staging-<checkout-sha>-<attempt>` from the run's artifacts
or its summary; it contains `Okou-Staging.ipa`, the device archive, and a manifest
with both the PR head and actual checkout SHA, environment, version, and SHA-256
checksums. Artifacts expire after seven days. These QA archives are separate from
the canonical merge-group archives consumed by production publication.

Staging takes the same pinned Git revisions as the simulator from this run.
A partial rerun fetches its own locked revisions. Staging restores only native
compiler entries in its own namespace. It always builds, validates and uploads
a fresh IPA. An initial miss can seed subsequent builds of the same PR. See
[Native build cache](ARCHIVE_PROMOTION.md#native-build-cache).

The project's `Staging` configuration uses `Config/Staging.xcconfig` for the shared staging API, the deployed Web Worker
preview, and the same Clerk TEST instance as Web. CI supplies the public
`CLERK_PUBLISHABLE_KEY_PREVIEW` repository variable. No signing, App Store Connect,
BrowserStack, or Preview Protection credentials are embedded in these artifacts;
production Sentry reporting is disabled. BrowserStack re-signs the IPA for its
devices; installation on a personal iPhone requires separate development or
Ad Hoc signing. Provider re-signing does not validate production shared Keychain,
App Groups, or APNs behavior.

For an authorized native staging session, supply `OKOU_PREVIEW_API_BYPASS` in
the app process environment at launch. Debug/staging builds install a one-hour
secure cookie restricted to the staging or PR API host and `/api/` paths. It is
not sent to Clerk or attachment hosts. Production Release builds exclude this
bootstrap. Obtain the runtime credential through the authorized staging QA path;
do not store it in CI variables, launch receipts shared with others, or the IPA.

For a slow compile-phase Xcode launch, manually dispatch `ios.yml` with
`sample_xcode_startup=true`. The opt-in observer records UTC and monotonic
timing, first output and command-banner milestones, process-name/CPU/memory
snapshots, disk activity, and up to three bounded compiler stack samples.
It observes at most the first four minutes and stops at the command banner;
normal builds do not enable it. Reports omit process arguments and environment
variables and retain the original compiler exit status. Unavailable diagnostic
tools are recorded as unavailable. Download the seven-day
`ios-xcode-startup-<run-id>-<attempt>` artifact; `summary.json` and `events.jsonl`
relate each report to the run, PID and startup window. The first `iostat` row is
since boot; its second row covers one second. Each report is capped at 256 KiB.
Sampling adds observation overhead and does not establish an optimization result.
Stack attempts start after 15 seconds, then in rounds after 60 and 120 seconds.
Each stack attempt allows 45 seconds for tool startup, sampling and symbolization;
the actual sampling interval is one second at 20 ms. Process enumeration allows
20 seconds. Slow tools delay later rounds; rounds never catch up in a burst.
Sampled compile-script entry, observer launch/readiness and compiler creation
are separate milestones, so shell/Python startup is visible as well.

`ios-build-cache.yml` refreshes shared SwiftPM and Xcode caches in R2 after
iOS changes reach main. GitHub Actions Cache holds only their verification
receipts. PRs and merge groups can restore these caches but never publish them.
Same-repository runs that start `build-test` or `build-test-mini` refresh the
simulator and Staging caches, including failed or cancelled builds. Only a merge group that
reports missing locked sources or no compatible compiler cache requests a
Release refill on completion. A Linux check reads job metadata. Shared writers
always check out the trusted main revision and consume no PR code or artifacts.
Each writer finishes before the latest pending request rechecks exact hits.
Manual dispatch on main can select either writer or both.

The background Release writer saves and verifies locked sources before compiling.
A failed cache write or lookup fails the refill but does not prevent publishing
independently validated compilations. Both background writers have a 30-minute
cold-start budget. Required device archives retain their 15-minute limit.

The `ci-gate-ios` check succeeds only after the required build/tests pass, or
after change detection confirms they are unnecessary. Detection failures,
cancelled jobs, and unexpectedly skipped jobs fail the gate. Preserve this
required check and its change-detection contract.

Pure `ios/` pull requests and merge groups skip Turbo TypeScript lint, types,
formatting, Knip, App/API/CLI and other JavaScript tests, benchmarks, and App/CLI
preview artifacts, along with the runtime API schema report. Existing
crates-only TypeScript exemptions remain in place.
Mixed changes, root files, and workflow changes do not receive this exemption;
main still builds release artifacts and runs the normal checks. E2E selection
continues to use Turbo package hashes and CI input detection.

The repository Security workflow also skips its JavaScript/TypeScript CodeQL
scan and pnpm audit for pure iOS changes. Semgrep, secret scanning, workflow
validation, and PR-title checks remain enabled. GitHub-managed Code Quality is
configured separately and is not controlled by these workflow conditions.
Detection must succeed before skipped jobs can pass a required gate; failed or
cancelled jobs remain failures. Desktop and Rust retain their own input filters.

Tests use HTTP-boundary fixtures and a loopback server. The CI build also clears
the Clerk key and overrides service origins with reserved `.invalid` domains.
Authentication tests use the real SDK with a fixture-owned identity service.
API fixtures provide isolated sessions and origins; unconfigured requests fail
with their method and URL. Fixture sessions reject
unknown HTTP origins locally instead of falling through to DNS, while preserving
the loopback HTTP servers used by attachment integration tests.
Production services, PR preview provisioning, and deployed end-to-end tests are
outside this scope. Passing suites do not establish live-server contracts or
physical-device visual acceptance. When building and testing on the same Mac,
CI resolves locked dependencies before starting the configured simulator,
then waits for system boot readiness before asset and App compilation. This
keeps cold system-service startup out of asset-tool discovery.
When App test execution is required, `build-for-testing` produces the test
specification and `test-without-building` runs the complete in-process App suite.
Package suites execute separately. Test results and attachments remain in
`Tests.xcresult`; automatic simulator sysdiagnose collection is disabled so it
cannot delay the failure verdict. Native prerequisite waits throw after
recording a failed assertion, stopping dependent actions. Failed or cancelled
preparation still blocks the required gate. The standalone command
builds and runs every suite sequentially with an explicit local simulator:

```sh
RUNNER_TEMP="$(mktemp -d)" \
  IOS_TEST_DESTINATION='platform=iOS Simulator,id=<DEVICE_ID>' \
  bash ios/scripts/ci-test.sh
```

iOS is registered as a release-please component. Its release job in
`.github/workflows/release-please.yml` consumes the verified unsigned archive,
signs and exports it, uploads to App Store Connect, and verifies availability in
the configured internal testing group. It does not rebuild the release source.
Follow [TestFlight releases](TESTFLIGHT.md) and
[archive promotion](ARCHIVE_PROMOTION.md) for signing, exact-input evidence,
and failure recovery; a successful merge is separate from distribution.
