# Android Capture

Use Android Capture for screenshots and screen recordings on a managed emulator.
Follow the [feature capture principles](../../docs/android/android-testing.md#feature-captures).
Prefer local ADB capture when the required build and test environment are available.

Run [Android Capture](https://github.com/okou-ai/okou/actions/workflows/android-capture.yml) manually with a full `commit_sha` and a repository-relative
`script_path`, for example `android/capture/pr-123-feature/run.sh`. Both the app and
recipe come from that commit. The workflow must first be registered on the default branch;
it is also callable by another workflow with the same two inputs.

When capturing a PR, keep the recipe commit at the branch tip until the
`capture` job finishes **Verify trusted capture target for shared R2 caches**.
You can then push the cleanup commit. The running attempt uses that decision
for both the Gradle proxy and the emulator snapshot. Pushing earlier can force
a cold boot. Each rerun checks eligibility again.

Reusable callers can pass the repository secrets `R2_ACCESS_KEY_ID` and
`R2_SECRET_ACCESS_KEY` to read the development caches: pre-target
read-only native JNI libraries (`node-jni-v1` via `android-node.yml`) and Gradle
dependencies and initialization outputs (`dependencies-v2`), plus—when
`commit_sha` is verified on `main` or
the head of a non-Dependabot branch in this repository—the clean Pixel 2 API 35
Quick Boot snapshot (`gmd-avd-v1`), Gradle Build Cache reads (`gradle-cache-v1`,
with client-side Gradle pushes disabled via `OKOU_GRADLE_REMOTE_CACHE_PUSH=false`),
and `r2-sccache` on native misses. Captures run `android-node.yml` with
`read_only_cache: true` so they never publish into `node-jni-v1`. Without an R2
secret grant, the capture skips R2, builds the native
libraries in parallel for `arm64-v8a`, `armeabi-v7a` and `x86_64`, downloads Gradle
dependencies online, and uses a cold managed device.

Each PR uses its own directory, with no shared scenario registry:

```text
android/capture/pr-123-feature/
  run.sh
  src/.../CaptureScenario.kt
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
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" list.png open.mp4 history.png
```

Its `src/` tree supplies the test class
`ai.okou.android.capture.CaptureScenario`. The adapter uses `okou.captureScenarioDir` to
add only the selected directory to `androidTest` and sets `okou.captureScenarioAnimationsEnabled`
to `true` when the recipe declares an MP4. It builds the Debug app
(`ai.okou.android.debug`) and runs that class on the existing
AGP-managed API 35 phone. Use the instrumentation target context's package name for UI
selectors. Shared `androidTest` support is available to the recipe.

Call `ScreenCapture.takeScreenshot` for a still. Wrap the interaction and its final visible
assertion in `ScreenCapture.recordVideo` for a silent MP4. For example, given the scenario's
navigation helper and selectors, capture the transition into a chat with the following calls.

```kotlin
nav.await(chatRow)
ScreenCapture.takeScreenshot("list.png")
ScreenCapture.recordVideo("open.mp4") {
    nav.await(chatRow).click()
    nav.await(historyContent)
}
ScreenCapture.takeScreenshot("history.png")
```

For video alone, declare just `open.mp4` and omit both `takeScreenshot` calls.
Animations stay enabled for the entire video scenario, including any stills.
PNG-only scenarios and ordinary tests disable animations.
Record one clip at a time on the test thread.
The helper uses Android's `screenrecord` with the device's default dimensions, a target
bit rate of 6 Mbps and a 180-second limit. Override these per clip with
`ScreenCapture.recordVideo("open.mp4", bitRate = 4_000_000, timeLimitSeconds = 30) { … }`.
Use bounded assertions to wait for the destination. Accessibility can report a match
before the destination is drawn. When the block exits, the recorder allows the screen
to settle for up to one second by default, even if the action failed. This counts toward
the clip limit. Exceeding the limit fails the capture, so split long flows into shorter clips.

The helper finalizes the clip even if an action throws and preserves the action failure.
It checks the recording on the device and writes media and metadata into Test Storage
before teardown. The adapter rejects stale, missing, ambiguous or damaged outputs.
Restore fixture state and Activity resources on both success and failure.

### Reviewing a short animation

If the emulator skips most of a transition, slow down the animator for that clip.
Declare only `open.mp4` in the recipe. The helper produces both versions automatically.

```kotlin
ScreenCapture.recordVideo("open.mp4", animationDurationScale = 10f) {
    nav.await(chatRow).click()
    nav.await(historyContent)
}
```

Omitting `animationDurationScale` leaves the device setting alone. Values from `1f` to
`20f` temporarily set Android's animator duration scale. The helper waits for WindowManager
to apply the scale, even before the first Activity opens. Once recording stops, it restores
the setting and active scale before checking or exporting either video. This also works
when the setting was absent or the action failed. The settling timeout scales with the
requested value. The recording limit and your action timeouts still measure real time.

Above `1f`, the review page pairs the original (`videos/open.mp4`) with a separate
MP4 (`playback/open-10x.mp4` in this example). The second file copies the encoded video
frames and divides their timestamps by the requested scale. It speeds up the whole
clip, including pauses, gestures and timers. Use the original to inspect interaction
timing. Frame intervals can still vary, and playback FPS does not measure app performance.

### Driving the UI

Use `runNativeCase` for each recipe. At capture startup it selects **Wait** once
if the managed emulator shows the Android “System UI isn't responding” dialog.
It waits for dismissal before running the scenario. Other dialogs remain
untouched. Always check that the expected app controls are ready.

Use `CaptureNavigation.reveal` with the owning scroll container selector to find a
visible target. Pass `requireFullAction = true` for a clickable row. Use
`CaptureNavigation.await` with a destination-specific selector or predicate, then wait
separately for loaded content. A matching
overview row does not establish navigation. Before tapping, reveal an enabled clickable
row with a full touch target inside its owning scroll container. Use native container
`scroll` operations rather than whole-display swipes that can leave a fling in progress;
refresh accessibility queries after each scroll and require nonempty visible bounds.
On API 35, `UiObject2.scroll` can return false after moving when Compose emits no
scroll event. Determine the boundary from the refreshed native forward-scroll action,
not that return value alone.
Inject each tap once, then assert its outcome. For system Back, check
`device.pressKeyCode(KeyEvent.KEYCODE_BACK)` and wait for the destination to appear.
Navigation can succeed without the accessibility event that `pressBack()` waits for.
On failure, retain the screenshot and hierarchy before closing the Activity, preserving
the original exception.

From a clean committed checkout on a Linux/KVM host configured per the Android README:

```bash
python3 android/scripts/capture.py run \
  --commit "$(git rev-parse HEAD)" --driver "$(git rev-parse HEAD)" \
  --script android/capture/pr-123-feature/run.sh
```

The command replaces only its generated `android/build/capture/` output. A failed
recipe or incomplete bundle returns nonzero. The artifact includes `recipe.log` and
available emulator logs under `logcat/`, including on failure.
Download and unzip the artifact, then open `index.html` locally to
review stills from `images/` and play clips from `videos/`. The `captures.json`
manifest lists `images` and `videos`. Each entry has a relative file path and
device metadata including dimensions and the SHA-256 checksum of the exported bytes.
Videos also include duration and frame count. A scaled video's `playback` entry has its
own file path, playback speed, device measurements and checksum. See `run.json` for the
target SHA, driver SHA and recipe identity.
The workflow keeps artifacts for one day. Links require GitHub access and expire with
retention or deletion.

## Before merging

Record the capture run/artifact link and **its source commit SHA** in the PR. Remove this
PR's temporary script, scenario sources and scenario-only data in the same PR before merge.
Keep the shared workflow/runner/support and this convention. The final removal-only commit
is a different revision from the capture source; if product behavior changes after the
capture, repeat acceptance before removing the recipe again. Do not leave temporary native
scenarios in the ordinary regression suite or add a production authentication/feature switch.
