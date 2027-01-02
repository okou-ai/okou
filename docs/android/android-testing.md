# Android Testing

Apply [shared testing](../testing.md). Commands/toolchain setup live in the
[Android README](../../android/README.md).

## Select The Production Boundary

- **Pure Kotlin state/domain owners:** invoke public actions, read the exposed
  immutable state and assert business outcomes, coherent snapshots and owner
  isolation. Use the actual implementation rather than mocking internal state.
- **Streams and suspend operations:** use the real state holder/repository path,
  with external services adapted at their transport/SDK boundary. Assert errors,
  recovery, cancellation and sharing only for behavior the application implements.
- **Compose and lifecycle:** render real native consumers, interact through
  semantics and verify content/enabled behavior. Exercise lifecycle stop/resume,
  owner replacement and teardown when those contracts change.
- **Persistence and services:** test actual decoding, storage and reconciliation
  through public operations when those features exist.

Tests protect the application contract. CCState's source/tests can inspire
scenarios, but TS object identity, exact callback counts, Promise scheduling,
private graph maps and JS garbage collection are not native acceptance criteria.
Remove superseded mechanism tests with that mechanism; retain equivalent
coverage for meaningful current behavior.

## Coroutine And Flow Tests

Use runTest, injected test dispatchers, controlled Deferred gates and explicit
causal completion instead of sleeps, timeout inflation or wall-clock assertions.
Test both current and obsolete work when latest-wins behavior is implemented.
Owned children/resources must be completed, cancelled/joined or released by the
fixture. Propagate CancellationException rather than reporting cancellation as
an ordinary request failure.

StateFlow is conflated. Normally assert its current value after the relevant
action/completion, without requiring every intermediate emission. If observation
order is itself the feature contract, use a controlled collector and explicit
synchronization. stateIn with Lazily/WhileSubscribed needs an active test collector
before upstream-derived values can change.

Native atomicity comes from the owning state transition. Test coupled business
fields together; combine does not promise a multi-flow transaction. Do not
duplicate primitive/framework test suites when a feature outcome is sufficient.

## Test Ownership

Keep state-holder and Compose tests in the owning feature/module's local test
source set. Pure Kotlin logic does not need a separate build module solely to
test it. The standard app Gradle test task requires SDK configuration but runs
without a device; pure Kotlin tests themselves can run in a separate JVM-only
entry without moving the production source into a new module. Add such an entry
only when its value justifies maintaining another build path.
Robolectric tests use API 35, the real Compose route/theme/resources and native
lifecycle collection. They establish host-side behavior, not physical-device
rendering, keyboard accuracy or runtime performance.

Keep formatter/lint evidence separate from behavior checks. Do not weaken a
valid assertion, hide diagnostics or manufacture new production abstractions
just to preserve tests for an obsolete API.

## Test Runtime And CI Sharding

Keep new or substantially changed JVM cases within **5 seconds** each and
Debug device cases within **20 seconds** each on their regular CI runners. Use
the JUnit `testcase` duration for this budget. `check-native-results.py` warns
on any Debug device case over **20 seconds** and fails `ci-gate-android` above
**30 seconds** so monolithic device tests cannot regress the suite. For a
repeatable overrun, reduce fixture cost, use controlled completion or virtual
time where the test owns the clock, or move independent assertions to the
smallest production boundary that covers them. When a required end-to-end
behavior needs more time, document the measured duration and the reason in the
PR. Keep waits bounded and preserve fixture cleanup on failure.

JVM CI shards `:app` unit tests at the `*Test.kt` file boundary using
deterministic longest-processing-time (LPT) scheduling backed by
`android/app/unit-test-shard-weights.properties` (1.5 s default for unweighted
files; stale entries for deleted, renamed, or moved tests are ignored until the
next weight refresh). When `okou.debugUnitTestShardIndex` and
`okou.debugUnitTestShardCount` are set, `:app:compileDebugUnitTestKotlin`
compiles shared non-`*Test.kt` support files plus only the active shard's
`*Test.kt` files, and `testDebugUnitTest` runs every compiled class in that
shard with three parallel test JVMs. Unsharded local runs compile and execute
the full suite.

Keep every `*Test.kt` file under `android/app/src/test/kotlin/` an independent
leaf compilation unit: put shared test fixtures, `Application` subclasses,
Robolectric shadows, and helper functions in non-`*Test.kt` support files (with
no `@Test` methods and no concrete `@RunWith` classes). `android/scripts/check.sh`
runs `android/scripts/check-app-test-sharding.py` to enforce file isolation,
weight-table hygiene, and complete LPT partitions, and `ci-gate-android` runs
`check-app-test-sharding.py --verify-junit` across all ten shard reports to
confirm 100% class coverage with zero omissions, duplicates, failures, or skips.

Each top-level test class group can have at most **20 JUnit cases**, counting each parameterized
invocation. Split larger groups along behavior or fixture boundaries. Put
independent expensive journeys in separate top-level classes, and keep cheap
state and error matrices at the state-owner boundary. Add the JUnit `testsuite`
durations for the top-level class and its nested classes. Review groups over
**30 seconds** for a split even when they meet the case limit.

Each JVM shard checks case counts in its JUnit XML and fails if any group exceeds
the limit.

Debug device CI assigns individual cases through `DeviceShardFilter`. It uses
AndroidJUnitRunner's description hash by default and can move an expensive case
in the three-shard layout. Use the filter alone in CI. Passing the runner's
`numShards` and `shardIndex` as well would filter out moved cases. Local runs
use the standard runner without this filter.

Give each device case its own setup and cleanup, and keep all steps needed to
prove one end-to-end outcome together.
Split independent outcomes that can run without sharing test order or state.

For a timing change, compare JUnit reports on equivalent CI runs. Check the
slowest case or class, confirm the same coverage, and compare the slowest shard's
job time with build and device setup time in view. See the
[Android CI report locations](../../android/README.md#debug-device-integration-tests).

### Configure MainActivity Before Launch

The Compose rule starts the Activity before the test runs. In app JVM tests
using `MainActivityFixture`, `ActivityComposeFixture` or their subclasses,
add `@KeyboardInput` alongside `@Test` to start in keyboard mode. Unannotated
methods start in touch mode. JUnit applies the launch rule after constructing
the fixture, so access `compose` from setup or the test, or use a lazy property.
A custom Compose rule can set `ComposeUiTestConfig(inputMode = InputMode.Keyboard)`
directly.

For a fixed font size, put `fontScale = 2f` (or the size under test) on the
method's Robolectric `@Config` alongside its qualifiers. Exercise a mode change
or recreation after establishing the state whose behavior or restoration is
under test. The [startup check](../../android/README.md#test-wait-check)
covers test methods and shared setup helpers.

### Choosing a Test Wait

- **Compose lifecycle.** `runOnIdle`, `waitForIdle` and `awaitIdle` expect a
  registered Compose root. Before content is mounted or while the Activity is
  paused, use `runOnUiThread` for synchronous fixture updates and state reads.
  It does not wait for asynchronous work. Deliver any required frame explicitly
  and check the UI after resume. Keep idle synchronization for mounted UI.
  A `waitUntil` condition runs immediately, so an idle wait inside it still
  needs a root. For a paused Robolectric Activity, drain the main looper in
  the condition if it must deliver the result.
- **Retries.** If a test needs the result after retries, a fixture can return
  `Retry-After: 0` when the client supports it. Keep the failure, attempt limit
  and write-count checks. To exercise backoff itself, advance the clock that
  schedules the retry. In Robolectric, `waitThroughRetries` advances the main
  looper in steps while polling a bounded condition. Observe intermediate
  states before advancing past them. Keep real socket deadlines and intentional
  throttling when they define the behavior under test.
- **External work.** Use a completion signal or a bounded wait for an observable
  result. The Compose frame clock cannot complete a network request. Avoid
  blocking sleeps in local, shared and device tests.
- **UI Automator.** Find controls with `By` selectors and click the resulting
  `UiObject2`. The legacy `UiSelector` overload returns a `UiObject` whose
  `click()` can wait several seconds for an accessibility event even after the
  screen has changed. Check the expected outcome with a bounded wait. For
  example, after dismissing a dialog, assert that `device.waitGone(dialog)`
  succeeds before interacting with the screen underneath.
- **MockWebServer.** Use `server.requireRequest()` in app and core API JVM tests
  to consume an expected request. It fails after five seconds if the request
  never arrives. For a different deadline or an expected absence, use
  `takeRequest(timeout, unit)` and check the nullable result explicitly.

The [test wait lint check](../../android/README.md#test-wait-check) catches
direct blocking sleeps, legacy UI Automator references, zero-argument
`takeRequest()` calls and idle waits before an explicit mount or during a known
pause. `NativeTestChecksTest` in `:checks:test` additionally rejects
`waitForIdle()`, `waitForWindowUpdate()`, and non-capture
`waitForStableInActiveWindow()` in `androidTest`, forbids persisting screenshots
via `writeToTestStorage()` or `ScreenCapture` outside failure diagnostics and
manual capture recipes, rejects raw `wm size`/`wm density`/`font_scale` shell
commands outside `NativeCaseScope.withDisplayOverrides`, and limits each device
test function or helper to at most one `withDisplayOverrides` block (multi-size and large-text
matrices belong in Robolectric `@Config(qualifiers = ...)`). Review helper
calls, lifecycle transitions and clock ownership in context.

### Local Sandbox Verification

If no Android SDK is installed locally (neither an existing `ANDROID_HOME` or
default `${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk` directory nor a
configured `android/local.properties` `sdk.dir`), do not bootstrap the SDK or
run Android SDK-dependent verification locally—including
`android/scripts/check.sh`, Android Gradle verification tasks through
`android/scripts/gradle.sh`, `android/scripts/release-signing.test.py`, and
ADB, emulator, or `apkanalyzer` helpers. Run applicable SDK-free local checks
instead (such as non-SDK Python policy or script tests in `android/scripts/`,
`.github/scripts/checks/android_launcher.py`, or theme verification when
relevant), let CI (`ci-gate-android`) run the Android SDK and Gradle checks,
and report clearly which checks ran locally and which were deferred to CI.

When a local Android SDK is installed in a memory-constrained sandbox
(~4 GiB RAM, no swap), scope iterative verification to the affected surface:
formatting (`spotlessCheck` / `spotlessApply`), relevant script or policy
tests, targeted JVM tests (`:core:action-cards:testDebugUnitTest --tests ...`, `:core:api:test --tests ...`, `:core:api-artifacts:test --tests ...`, `:core:api-browser:test --tests ...`, `:core:api-common:test --tests ...`, `:core:api-composer:test --tests ...`, `:core:api-connectors:test --tests ...`, `:core:api-mail:test --tests ...`, `:core:api-push:test --tests ...`, `:core:api-remote-devices:test --tests ...`, `:core:api-settings:test --tests ...`, `:core:api-updates:test --tests ...`, `:core:api-workflows:test --tests ...`, `:core:auth:testDebugUnitTest --tests ...`, `:core:chat:test --tests ...`, `:core:chat-cache:testDebugUnitTest --tests ...`, `:core:markdown:testDebugUnitTest --tests ...`, `:core:media:testDebugUnitTest --tests ...`, `:core:network:test --tests ...`, `:core:push:testDebugUnitTest --tests ...`, `:core:realtime:testDebugUnitTest --tests ...`, `:core:ui:testDebugUnitTest --tests ...`, `:core:workspace-cache:testDebugUnitTest --tests ...`, `:feature:artifacts:testDebugUnitTest --tests ...`, `:feature:authenticated-web:testDebugUnitTest --tests ...`, `:feature:browser:testDebugUnitTest --tests ...`, `:feature:chat-list:testDebugUnitTest --tests ...`, `:feature:composer:testDebugUnitTest --tests ...`, `:feature:connectors:testDebugUnitTest --tests ...`, `:feature:conversation:testDebugUnitTest --tests ...`, `:feature:for-you:testDebugUnitTest --tests ...`, `:feature:home-screen:testDebugUnitTest --tests ...`, `:feature:mail:testDebugUnitTest --tests ...`, `:feature:play-updates:testDebugUnitTest --tests ...`, `:feature:remote-devices:testDebugUnitTest --tests ...`, `:feature:settings:testDebugUnitTest --tests ...`, `:feature:account:testDebugUnitTest --tests ...`, `:feature:updates:testDebugUnitTest --tests ...`, `:feature:workflows:testDebugUnitTest --tests ...`, or `:app:testDebugUnitTest --tests ...`), or
`:app:lintDebug`. Invoke Gradle through `bash android/scripts/gradle.sh` so the
daemon heap adapts to available host/cgroup memory and warm runs reuse the local
Gradle daemon instead of paying a cold JVM/classpath startup on every command.

A `--tests` filter runs only after Gradle compiles the targeted module's
complete main and unit-test source sets (`:core:action-cards` for `:core:action-cards:testDebugUnitTest`,
`:core:api` for `:core:api:test`,
`:core:api-artifacts` for `:core:api-artifacts:test`,
`:core:api-browser` for `:core:api-browser:test`,
`:core:api-common` for `:core:api-common:test`, `:core:api-composer` for `:core:api-composer:test`,
`:core:api-connectors` for `:core:api-connectors:test`,
`:core:api-mail` for `:core:api-mail:test`,
`:core:api-push` for `:core:api-push:test`, `:core:api-remote-devices` for `:core:api-remote-devices:test`,
`:core:api-settings` for `:core:api-settings:test`, `:core:api-updates` for `:core:api-updates:test`,
`:core:api-workflows` for `:core:api-workflows:test`,
`:core:auth` for `:core:auth:testDebugUnitTest`, `:core:chat` for `:core:chat:test`,
`:core:chat-cache` for `:core:chat-cache:testDebugUnitTest`,
`:core:markdown` for
`:core:markdown:testDebugUnitTest`, `:core:media` for `:core:media:testDebugUnitTest`,
`:core:network` for `:core:network:test`, `:core:push` for `:core:push:testDebugUnitTest`, `:core:realtime` for `:core:realtime:testDebugUnitTest`, `:core:ui`
for `:core:ui:testDebugUnitTest`, `:core:workspace-cache` for
`:core:workspace-cache:testDebugUnitTest`, `:feature:artifacts` for
`:feature:artifacts:testDebugUnitTest`, `:feature:authenticated-web` for
`:feature:authenticated-web:testDebugUnitTest`, `:feature:browser` for
`:feature:browser:testDebugUnitTest`, `:feature:chat-list` for
`:feature:chat-list:testDebugUnitTest`, `:feature:composer` for
`:feature:composer:testDebugUnitTest`, `:feature:connectors` for
`:feature:connectors:testDebugUnitTest`, `:feature:conversation` for
`:feature:conversation:testDebugUnitTest`, `:feature:for-you` for
`:feature:for-you:testDebugUnitTest`, `:feature:home-screen` for
`:feature:home-screen:testDebugUnitTest`, `:feature:mail` for
`:feature:mail:testDebugUnitTest`, `:feature:play-updates` for
`:feature:play-updates:testDebugUnitTest`, `:feature:remote-devices` for
`:feature:remote-devices:testDebugUnitTest`, `:feature:settings` for
`:feature:settings:testDebugUnitTest`, `:feature:account` for
`:feature:account:testDebugUnitTest`, `:feature:updates` for
`:feature:updates:testDebugUnitTest`, `:feature:workflows` for
`:feature:workflows:testDebugUnitTest`, or `:app`'s Debug main and unit-test source sets
for `:app:testDebugUnitTest`). It
shortens test execution, not Kotlin compilation memory or cold build time within
that module. Stop the idle Gradle daemon
(`bash android/scripts/gradle.sh --stop`) before switching to unrelated
memory-heavy toolchains (such as Rust or TypeScript checks) in the same sandbox.
A narrower local check—or skipping local SDK-dependent checks when no SDK is
installed—does not replace full verification or required CI
(`ci-gate-android`); report only the checks actually run.

## Saved-State Boundaries

Exercise the actual Activity save path. Debug saves use the shared
`SavedStatePolicy` budget after Jetpack provider collection across `:app`, `:core:media`,
`:core:ui`, and `:feature:*` modules, so long-editor and navigation/recreation tests exercise the same
check. Keep raw saveable APIs inside the explicit per-module boundary files listed in
`android/scripts/check-saved-state.py` (`SavedUiState.kt` in `:app`, `MediaSavedState.kt` in
`:core:media`, `CoreUiSavedState.kt` in `:core:ui`, `ArtifactsSavedState.kt` in
`:feature:artifacts`, `ComposerSavedState.kt` in
`:feature:composer`, `ConnectorsSavedState.kt` in
`:feature:connectors`, `ConversationSavedState.kt` in
`:feature:conversation`, `RemoteDevicesSavedState.kt` in `:feature:remote-devices`, `SettingsSavedState.kt` in `:feature:settings`, `WorkflowsSavedState.kt` in `:feature:workflows`, and debug-only `CatalogSavedState.kt` in `:app`). Use the shared bounded primitives in `CoreUiSavedState.kt` for scalar, enum, and capped-key UI metadata instead of adding forwarding wrappers. Do not add independent per-feature byte thresholds or treat a supported Saver type
as proof of size.

Use a real registered saved-state provider to establish that oversized nested
Jetpack payloads reach the checker, and verify a small provider restores normally.
Cover the minimum supported API as well as the standard API 35 host cohort when
changing callback ordering; a post-save callback available only on API 29 cannot
establish behavior on API 28. Keep host and device evidence distinct.

Exercise bounded presentation retention through observable scroll/expansion
state and restore recent entries. `StateRestorationTester` is appropriate for
the native UI adapter; it does not establish disk durability or OS process death.
Journal hydration must not consume restored selection against an empty body.
Keep diagnostics to sizes and approved structural metadata, never saved content.

## Multi-Module Localized Resources

Keep each translatable string present across all 12 supported `values*` locale directories in
its owning module (`:core:action-cards` for conversation actions and approvals,
`:core:ui` for shared UI chrome, `:core:markdown` for shared code/Mermaid
viewer copy, `:core:media` for shared media viewer/export copy, `:core:push` for push notification
copy, `:app` or the owning `:feature:*` module for feature copy) with zero duplicate keys across
modules. Run `:core:action-cards:lintDebug` / `:core:markdown:lintDebug` / `:core:media:lintDebug` / `:core:ui:lintDebug` /
`:core:push:lintDebug` / `:feature:artifacts:lintDebug` / `:feature:authenticated-web:lintDebug` / `:feature:browser:lintDebug` / `:feature:chat-list:lintDebug` / `:feature:composer:lintDebug` / `:feature:connectors:lintDebug` / `:feature:conversation:lintDebug` / `:feature:for-you:lintDebug` /
`:feature:home-screen:lintDebug` / `:feature:mail:lintDebug` / `:feature:play-updates:lintDebug` / `:feature:remote-devices:lintDebug` / `:feature:settings:lintDebug` / `:feature:account:lintDebug` / `:feature:updates:lintDebug` / `:feature:workflows:lintDebug` / `:feature:workspace-selection:lintDebug` / `:app:lintDebug` (`warningsAsErrors = true`) and `:app`'s
`LocalizedResourcesTest` to verify merged 12-locale resolution.

## First Display With Pending API Requests

For new startup API consumers, verify the
[first-display contract](android-development.md#first-display-and-api-loading)
through the real native route and its owners. Hold the external transport/SDK
response incomplete while asserting that the initial native UI is visible with
the appropriate loading or identity-checking state. Release or fail that response
only after the UI assertion, then verify the resulting content or recovery state.
This proves the rendering dependency without arbitrary sleeps or timing thresholds.

Include slow/failing responses and owner replacement where relevant. A visible
first screen must not expose another account's cached content or enable protected
actions before their actual prerequisites are satisfied. Verify that late results
from retired owners cannot replace the current screen's state.

Add this coverage with the real API integration, rather than inventing a network
path for an offline scaffold. Keep first-display independence distinct from data
readiness and any separately justified physical-device latency measurement.

### Attributing Process Startup

Use a profileable release build (`-PokouProfileable=true`) on a test device.
Record whether crash reporting is configured. Debug and a release without a
DSN both skip Sentry initialization. Start Perfetto before launch, tracing
the app package, ART, scheduling, Activity Manager and FrameTimeline. Compare
process starts with returns to the same process under the same compilation,
account, cache and network conditions.

On the main thread, `Okou.startCrashReporting` includes first-use work outside
the SDK's own `SentryAndroid.init` section. `Okou.createAuthentication` includes
first access to Clerk flows. `Okou.initializeAuthentication` measures the
synchronous call and `Okou.startPushRegistration` starts registration and
reconciliation. These sections end when the calls return. Trace later callbacks
separately and distinguish CPU time, runnable delays and blocking within each
section. Class loading can overlap those intervals.

Match the first draw of useful content to its presented display frame. Check
the first accepted interaction, subsequent frames and the point when protected
actions become available. Keep account data and input out of trace labels.

## Native Acceptance

Use a small instrumented suite for boundaries that need the Android framework,
such as native Activity ownership, window/IME insets, system Back and platform
configuration/system bars. Drive real application consumers through platform
interaction APIs; do not replace their owners or input services to claim native
coverage. Keep cheap state/error matrices on the JVM instead of replaying every
case on a device. A supported emulator cohort establishes functional behavior for
that configuration; OEM input methods and physical-device latency need their own
evidence.

Prefer build-managed device provisioning/execution/teardown over a second custom
emulator lifecycle. Isolate any fixture identity and stores a case uses. Before
changing device settings, save their original values, including whether an
override was present. On success and failure, release held fixture responses,
close Activity owners, restore settings and stores, and release adopted
permissions. Run cleanup steps independently so one failure cannot skip the rest.

### Drive And Verify User Actions

Establish the action's prerequisites, perform it once, then wait for its observable
outcome with a bounded framework API. Successful injection confirms acceptance
by the input system. Navigation, focus, layout and asynchronous work need their own
completion conditions. Use Compose's test clock for frame-dependent assertions
and an explicit condition for work outside that clock. Avoid sleeps, longer
timeouts or repeated input as substitutes for synchronization.

- **Tap, long press, and navigation.** Resolve a unique target within the intended
  screen or window and wait for it to be actionable. Then check the destination,
  open menu, selected item or other visible result. Re-query the target after a
  window change, recreation or scroll. Scroll within the owning container until
  the target is visible or the container reaches its boundary.
- **Keyboard, IME, and Back.** Check the editor's focus and IME visibility when
  relevant. After input or Back, verify the expected text, focus, insets, or
  dismissal of the intended keyboard, popup or destination.
- **Gestures and animations.** Use controlled Compose input for exact distances,
  thresholds and animation frames. For an in-app gesture on a device, calculate
  points from the current visible bounds and stay clear of system gesture areas.
  Verify outcomes such as a row returning, being archived or being restored by
  Undo. Android can
  resample touch events before app delivery. A device assertion about geometry
  needs a defined coordinate space and tolerance that accounts for sampling and
  rounding.
- **Configuration and recreation.** Wait for the active Activity or window to
  expose the expected configuration and for the UI to reflect it. For example,
  verify the new inset or pane arrangement and any retained selection. Obtain new
  bounds before operating on the resulting UI.
- **Asynchronous actions.** Control external responses at the fixture boundary.
  When the in-flight state matters, observe that the request entered the fixture,
  assert the interim UI, then release the response and verify the settled UI or
  authoritative readback.

### Diagnose And Verify Failures

Capture failure diagnostics before device/Activity cleanup and preserve the
original error if capture or restoration also fails. Use Test Storage for
additional files retrieved by the managed runner; an `adb pull` after emulator
teardown cannot recover them. Retain native reports/logcat and useful revision,
device/API and failure-image context without turning diagnostics into golden
tests. Selected device-test failures, cancellations and unexpected skips must
reach the existing CI gate. Setup, commands and output paths live in the
[Android README](../../android/README.md#debug-device-integration-tests).

Name the failed wait and record the expected and last observed values. For an
input failure, retain relevant bounds and injected coordinates, and capture the
screen before canceling the gesture or restoring the window. Use controlled
fixture data and omit credentials and user content from diagnostics.

Distinguish a failed app assertion, an invalid test assumption, an infrastructure
failure and a canceled run. Retain the first failure when a rerun passes. For a
device-test fix, use the same device configuration for reproduction and
verification, then verify the complete managed suite on a checkout that contains
the submitted revision. Record the checkout, Android configuration, attempt and
result alongside the failure evidence.

### Verification Boundaries

Release smoke tests install the verified publishing payload and drive its public
launcher and UI from outside the app process. Keep in-process fixtures and
app-owned state assertions in Debug device tests or the JVM layer.

For appearance or OS interaction, record source revision, device/emulator,
Android version/API, density/font scale, theme, locale and actual evidence.
Exercise relevant IME composition/selection, system back, focus, insets,
accessibility, process recreation, background/foreground and permission flows.
Actual OAuth, push, file/media and account switching need their integrated
environment and acceptance.

Separate local/JVM tests, host Compose tests, APK assembly, device installation,
native acceptance, CI completion and store publication. A sandbox without KVM
does not provide accelerated emulator acceptance. ViewModel retention does not
prove process-death restoration; persistent drafts need their actual data owner.

### Feature Captures

Prefer capturing screenshots and recordings with ADB on an authorized development
host when a suitable device or emulator and a build from the revision under
review are available. Reuse the verified Debug APK when possible. Check its
application ID before installation and use an ID that can coexist with the
installed release.

Drive the actual app to the state being reviewed and confirm the visible
outcome before capturing. Use isolated fixture data when a test account is
unavailable or the review concerns presentation and interaction. Record the
build revision and relevant display conditions with the captures. Evidence from
fixtures covers the exercised UI, while backend integration and release
acceptance have their own checks.

Use the [managed capture workflow](../../android/capture/README.md)
when local access, a suitable configuration or a trustworthy build is
unavailable, or when the review requires reproducible CI evidence. Required
Android tests and CI gates still apply to either capture path.

When motion matters, record the interaction from a verified starting state
through the visible outcome. Use controlled data for the whole clip. Recipes
that declare a video keep animations enabled, so check the settled UI before
taking any accompanying screenshots.
