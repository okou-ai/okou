# Android screenshots and screen recordings

Follow the [feature screenshot principles](../../docs/android/android-testing.md#feature-screenshots).
Prefer local ADB capture when the required build and test environment are
available. Use this guide for managed captures.

Run [Android Screenshots](https://github.com/okou-ai/okou/actions/workflows/android-screenshots.yml) manually with a full `commit_sha` and a repository-relative
`script_path`, for example `android/screenshots/pr-123-feature/run.sh`. Both the app and
recipe come from that commit. The workflow must first be registered on the default branch;
it is also callable by another workflow with the same two inputs.
Reusable callers can pass the repository secrets `R2_ACCESS_KEY_ID` and
`R2_SECRET_ACCESS_KEY` to share the verified development cache. Without
that grant, the capture skips R2 and Gradle can download dependencies online.

Each PR uses its own directory, with no shared scenario registry:

```text
android/screenshots/pr-123-feature/
  run.sh
  src/.../ScreenshotScenario.kt
  ... fixture data as needed ...
```

The recipe defines the feature-specific data, native actions, ready-state assertions and
required files. Reuse the existing test-only `TestOkouApplication`, HTTP fixtures and
Activity/UI Automator APIs. Use controlled data throughout the recording, including any
system UI that may appear. Real OAuth, production services and physical devices need
separate acceptance.

## Recipe contract

The `.sh` entry runs from the repository root. Declare each required filename once.
Use PNGs, MP4s or both in the order they should appear in the review page.

```bash
#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" list.png open.mp4 history.png
```

Its `src/` tree supplies the test class
`ai.okou.android.screenshots.ScreenshotScenario`. Only the selected directory is added to
`androidTest`, through the manual-only `okou.screenshotScenarioDir` Gradle property. The
adapter builds the Debug app (`ai.okou.android.debug`) and runs that class on the existing
AGP-managed API 35 phone. Use the instrumentation target context's package name for UI
selectors. Shared `androidTest` support is available to the recipe.

Call `ScreenshotCapture.capture` for a still. Wrap the interaction and its final visible
assertion in `ScreenshotCapture.record` for a silent MP4. For example, given the scenario's
navigation helper and selectors, capture the transition into a chat with the following calls.

```kotlin
nav.await(chatRow)
ScreenshotCapture.capture("list.png")
ScreenshotCapture.record("open.mp4") {
    nav.await(chatRow).click()
    nav.await(historyContent)
}
ScreenshotCapture.capture("history.png")
```

For video alone, declare just `open.mp4` and omit both `capture` calls. Declaring an MP4
keeps animations enabled for the entire scenario, including any stills. PNG-only recipes
keep their existing animation settings. Record one clip at a time on the test thread.
The helper uses Android's `screenrecord` with the device's default dimensions, a target
bit rate of 6 Mbps and a 180-second limit. Override these per clip with
`record("open.mp4", bitRate = 4_000_000, timeLimitSeconds = 30) { … }`.
The block ends the recording. Exceeding the limit fails the capture, so split long flows
into shorter clips. Wait for visible outcomes with bounded assertions.

The helper finalizes the clip even if an action throws and preserves the action failure.
It checks the recording on the device and writes media and metadata into Test Storage
before teardown. The adapter rejects stale, missing, ambiguous or damaged outputs.
Restore fixture state and Activity resources on both success and failure.

Use `ScreenshotNavigation.reveal` with the owning scroll container selector to find a
visible target. Pass `requireFullAction = true` for a clickable row. Use
`ScreenshotNavigation.await` with a destination-specific selector or predicate, then wait
separately for loaded content. A matching
overview row does not establish navigation. Before tapping, reveal an enabled clickable
row with a full touch target inside its owning scroll container. Use native container
`scroll` operations rather than whole-display swipes that can leave a fling in progress;
refresh accessibility queries after each scroll and require nonempty visible bounds.
On API 35, `UiObject2.scroll` can return false after moving when Compose emits no
scroll event. Determine the boundary from the refreshed native forward-scroll action,
not that return value alone.
Inject each tap once, then assert its outcome. On failure, retain the screenshot and
hierarchy before closing the Activity, preserving the original exception.

From a clean committed checkout on a Linux/KVM host configured per the Android README:

```bash
python3 android/scripts/screenshots.py run \
  --commit "$(git rev-parse HEAD)" --driver "$(git rev-parse HEAD)" \
  --script android/screenshots/pr-123-feature/run.sh
```

The command replaces only its generated `android/build/screenshots/` output. A failed
recipe or incomplete bundle returns nonzero. Logs and available native diagnostics
remain uploadable. Download and unzip the artifact, then open `index.html` locally to
review stills from `images/` and play clips from `videos/`. The `screenshots.json`
manifest includes device details, checksums and, for videos, dimensions, duration and
frame count. See `run.json` for the target SHA, driver SHA and recipe identity.
The workflow keeps artifacts for one day. Links require GitHub access and expire with
retention or deletion.

## Before merging

Record the capture run/artifact link and **its source commit SHA** in the PR. Remove this
PR's temporary script, scenario sources and scenario-only data in the same PR before merge.
Keep the shared workflow/runner/support and this convention. The final removal-only commit
is a different revision from the screenshot source; if product behavior changes after the
capture, repeat acceptance before removing the recipe again. Do not leave temporary native
scenarios in the ordinary regression suite or add a production authentication/feature switch.
