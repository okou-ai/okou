# Deployment Compatibility

This guide defines reusable compatibility rules for independently deployed
components and persisted state. Feature-specific rollout plans and production
receipts belong in their owning issue or PR, not in this guide. Removing a
historical note does not retire a compatibility obligation or authorize a
production operation. Existing executable rollback floors remain authoritative.

## Deployment Model

### Frontend

A frontend deployment publishes new browser assets. An already-open page keeps
its loaded JavaScript until navigation or refresh; publishing assets does not
upgrade that page.

The force-upgrade mechanism is API-driven. Standard App API clients advertise
`X-Client-Type: App` and a build-time `X-Client-Version`. The API rejects a
parseable version below the floor in
[`web-client-compatibility.json`](../turbo/apps/api/src/lib/web-client-compatibility.json)
with `426 Upgrade Required` and `Cache-Control: no-store`. The general floor does
not reject a missing or unparseable version. Shared clients abort the running
lifecycle and reload automatically, falling back to a static refresh prompt if
the same unsupported build reloads within 30 seconds. An idle page does not
discover the requirement until its next handled API request.

Service-worker code is another browser-resident deployment surface;
`skipWaiting()` alone does not refresh already-controlled clients.

Raise the client floor only after the replacement App is live. Production
promotes API before App, so raising the floor in the release that first publishes
that App can make users reload into the same unsupported build. First deploy
compatible API and App changes, then raise the floor and remove the old contract
in a later cleanup release.

Native iOS uses its marketing version in `X-Client-Version`, exact
`X-Client-Type: iOS`, and `X-Client-Distribution: app-store|testflight|unknown`.
The API enforces the corresponding floor in
[`ios-client-compatibility.json`](../turbo/apps/api/src/lib/ios-client-compatibility.json).
Below it, the API returns `426 Upgrade Required`, `Cache-Control: no-store`, and
`{ "error": { "code": "IOS_UPDATE_REQUIRED", "message": "..." }, "minimumSupportedVersion": "x.y.z" }`.
Unknown distributors follow the App Store floor. Before the first public
release that floor is null, and older clients without a distribution header
retain the pre-migration cutoff of 0.51.12. Missing or unparsable versions
keep their prior behavior. Request logs record the distribution, selected floor,
client version and HTTP status.

### Backend

The API is the compatibility boundary for frontend and Runner traffic. App
promotion follows the API production lifecycle, including migration and traffic
promotion. Runner promotion waits for API promotion when the same release also
changes the API. Old browser pages and draining Runners can continue to use the
new API; promotion is not an atomic transition for every caller.

Production migrations run before promotion of the exact new API artifact. Old
API instances can therefore issue SQL against the migrated schema. A failed
migration stops promotion. Staged builds, host provisioning, and other
non-serving preparation may finish before migrations; they do not establish
that traffic has moved.

Migrations marked `-- okou:non-transactional` execute one statement at a time.
Earlier successful statements survive a later failure, and a retry starts the
migration again. Every statement must be idempotent under a full retry.

Evaluate all reachable combinations:

- old App -> new API;
- new App -> old API when traffic propagation or rollback can expose it;
- old Runner -> new API;
- new Runner -> old API when deployment order can expose it.

#### API Request Drain

Record the outgoing and replacement Worker versions, the verified cutover time,
and evidence that the relevant work has drained in the owning issue or PR.
Verify that the replacement serves 100% of traffic and that `api.okou.ai`
reports the expected commit. Requests admitted on the outgoing version can
still be running. [Worker HTTP duration](https://developers.cloudflare.com/workers/platform/limits/#duration)
depends on the client connection. A fixed wait alone cannot establish completion.

For a breaking change, verify completion of affected requests and any
`waitUntil` work using the outgoing version's logs or an enforced upper bound
on that work. Keep compatibility in place if completion is uncertain. Scheduled
jobs and queued work follow their own lifetimes.

When a protocol change requires preparation before activation, deploy the
preparation, complete this drain, then activate the change. Waiting after a
combined release does not establish that the preparation and drain preceded
activation.

### Browser Extension, API, and Frontend

The browser extension participates in the same release-please production
workflow as the API and App. The production dependency chain in
[release-please.yml](../.github/workflows/release-please.yml) is:

1. `publish-browser-extension` builds the immutable `release_target`, verifies
   the version/source/checksum and uploads the extension to Browser Use.
2. `promote-api-production` depends on extension publication and consumes that
   job's confirmed upload ID as `OKOU_BROWSER_USE_EXTENSION_ID`. An extension
   release also requests API deployment, even without a separate API version.
3. `promote-app-worker-production`, which serves the frontend, depends on
   successful API production promotion. Its new assets therefore follow the
   extension/API release lifecycle.

When there is no new extension release, its publication job is skipped and
the API environment resolver selects the unique highest numeric `X.Y.Z`
version uploaded as `Okou Browser`. Missing or ambiguous results fail deployment.
Upload UUID, installed Chrome runtime ID, and extension version are different
identities; consumers use the API's actual installed metadata.

Validate extension APIs against the provider's upload policy before relying on
them. [Browser Use extension limits](https://docs.browser-use.com/cloud/browser/extensions#limits)
prohibit the `debugger` manifest permission, including extensions that only
intend to call `chrome.debugger.getTargets()` without attaching a debugger.
Successful local Chromium execution does not establish cloud deployability.

Extension upload makes an artifact available for newly created Browsers; it
does not hot-replace the extension in an already running Browser. Required
capability changes must account for that installed artifact's lifetime separately
from deployment ordering.

### Runner, Guest, and CLI Artifacts

Runner embeds its Guest binaries and the Okou CLI package in one deployment
artifact. Rootfs builds install that CLI into the Guest. Each sandbox belongs
exclusively to the Runner that created it; another Runner does not adopt it, and
stopping its owner destroys it. Files private to that sandbox lifetime need no
cross-version reader solely because they cross the Runner/Guest boundary.
The embedded MITM addon and recreated Runner-private registry share that same
artifact boundary. This exemption does not cover independently persisted or
externally consumed data.

Pi executes the installed CLI for the whole session. API and Runner releases can
differ, so launch payloads and model configurations must remain compatible with
supported Runner builds. Deploy a new CLI reader in the Runner before activating
an API writer that requires it.

Current Run contexts use the installed CLI and do not capture a package URL.
Historical contexts can still reference packages used by earlier Guests or
explicit tool invocations. Keep those immutable objects available through their
queueing, execution and finalization; removing the URL producer does not authorize
deleting historical bytes. Before removing a startup download path, verify that
old Runner instances have exited and exclude incompatible Runner artifacts from
the supported rollback workflow. A paired API rollback alone is insufficient
when that workflow starts Runner before changing the serving API.

Never replace a captured package's bytes or redirect its historical URL to a
newer package.

A Runner drain acknowledgement means it stopped admitting new work; claimed
work and finalization can still be running. A healthy replacement or promotion
warning does not prove that every old process exited.

Ordered whole-state inventory heartbeats must carry explicit empty inventory so
an accepted snapshot can clear a previous observation. Shared generation/sequence
is sufficient only when every accepted writer replaces the complete inventory.
Before retiring independent provenance, exclude partial writers and their
rollback artifacts, then refresh observations under whole-state writers.
Disposable SQL tests do not establish that deployment or consumer exit.

One-time monitoring cleanup has a separate host gate from application protocol
retirement. Verify that replacement collectors publish fresh metrics and that
the old units are stopped, disabled and removed with their installed scripts and
textfiles on every relevant host. Supported provisioning/rollback artifacts must
not reinstall them. Verify that gate before releasing provisioning without
cleanup; monitoring retirement never authorizes deleting cache data.

Home-cache images, metadata, and generation-bound history evidence can outlive their producer
and be consumed by another Runner release. Keep old formats readable or
explicitly invalidate and purge incompatible disposable entries before the new
reader depends on the change. For `storageFingerprints` evolution, metadata-only
transitions, and incompatible Home ext4 layout bumps (`formatVersion`), follow
the [Home cache format version upgrade SOP](runner/home-cache-format-version-upgrade.md).
Host-local status files and independently deployed
monitoring collectors also require old/new writer and reader analysis. A
directory-allocation collector can remain independent of Runner releases when
it measures physical blocks without interpreting cache metadata or claiming
reuse eligibility. Changes to directory layouts or metric namespaces still
require consumer updates. Report unavailable or partial observations explicitly
rather than translate old layouts or publish false-zero/stale-success
measurements. Optional diagnostic samples can be
omitted on measurement failure without implying an empty filesystem; retain
legacy fields while tolerant older telemetry readers remain reachable.

## What Requires Compatibility

Compatibility applies to:

- frontend/API requests and responses;
- API-to-Runner dispatch and Runner/API heartbeat, completion, artifact, and
  resume protocols;
- data written by one API version and read by another;
- schema migrations overlapping outgoing API instances;
- queue and persisted job/Run/session payloads;
- cross-Runner caches, metadata, and independently consumed host files;
- browser-resident Workers and clients that can outlive a deployment;
- captured Run contexts and their referenced CLI packages that can outlive an
  API deployment.

Compatibility is not required between package internals in one frontend build,
API build, or Runner artifact, or for state private to one Runner-owned sandbox
lifetime. Determine the owner and lifetime before adding version negotiation.

These requirements protect GA behavior. For a non-GA feature's own cutover, follow
[Fallbacks](fallback.md#2-features-behind-a-feature-switch-need-no-fallback).
A staff-only surface does not make a shared GA billing or credential writer
non-GA.

## Feature Switches

Gate new user-facing behavior, including UI entry points, public API endpoints,
integrations, and agent capabilities. A bug fix or internal refactor alone
does not need a switch. A switch controls rollout. Enforce permissions
independently because users can override rollout defaults in Lab, including
defaults enabled only for staff. Never add a staff check to enforce a
rollout default.

1. Add a stable [key](../turbo/packages/core/src/feature-switch-key.ts) using
   ASCII letters, digits, and underscores. Register its maintainer, description,
   and default in the [registry](../turbo/packages/core/src/feature-switch.ts).
   Start disabled for a staged rollout. Set `enabled: true` for GA.
2. Evaluate the switch with the active user, organization, and persisted
   overrides. Use the [API context](../turbo/apps/api/src/signals/services/feature-switches.service.ts)
   and follow the [scope rules](../turbo/apps/api/src/signals/services/feature-switch-scope.ts)
   for shared organization settings. Passing only IDs to `isFeatureEnabled`
   skips overrides. In Platform, read the server result from
   [`featureSwitches$`](../turbo/apps/platform/src/signals/external/feature-switch.ts).
3. Gate the operation as well as its entry points. Include affected
   [token capabilities](../turbo/apps/api/src/signals/auth/tokens.ts).
   Deploy [connector method associations](../turbo/apps/api/src/signals/services/connector-auth-method-feature-switches.ts)
   before publishing gated methods. Remove associations when the switch graduates.
4. Verify the enabled and disabled behavior through the affected public
   boundaries. Follow the [switch retirement rules](fallback.md#2-features-behind-a-feature-switch-need-no-fallback)
   when rollout ends.

## Required Change Patterns

Use focused PRs and multiple deployments to minimize backward-compatibility
logic and technical debt. Merge and deploy each stage, then verify its serving
artifacts and applicable [drain and rollback gates](#drain-and-rollback-gates)
before merging the next stage. Prefer controlling deployment order over adding
compatibility branches. Do not add version negotiation or multi-version parsing
when deployment ordering can make the transition safe.

For Runner changes, deploy the required API or Runner preparation before
activating its dependent behavior in a later PR and deployment. Before removing
the old path, verify that old Runner owners have finished claimed work and
finalization and exited, and exclude incompatible rollback artifacts. Retained
data and historical package references still require their own compatibility
or migration gates.

When reachable consumers require overlapping contracts, prefer additive changes:

- add optional request fields before requiring them;
- add response fields without requiring old clients to read them;
- accept old enum values while reachable clients can send them;
- retain an endpoint or migrate clients to a new/versioned endpoint first;
- make readers tolerate missing newly added persisted fields;
- keep migrations compatible with supported outgoing API statements;
- emit only data that every reachable reader can ignore or process safely.

An optional field is not automatically compatible with a strict reader. Deploy
tolerant readers while writers omit the field, then activate writers after old
strict readers and rollback targets have drained or an enforced floor excludes
them.

For an incompatible change, separate the phases:

1. **Prepare:** deploy the prerequisites for the replacement while preserving the
   current contract. Accept both shapes only when reachable consumers or retained
   data require it.
2. **Migrate:** clients and writers start using the replacement.
3. **Clean up:** remove the old path or temporary bridge only after all affected
   old consumers are no longer reachable and retained data and rollback targets
   satisfy their gates.

Separate PRs included in one unreleased deployment do not establish reader-first
ordering. Verify the actual deployed artifact and consumer population.
Every rollout compatibility branch is temporary technical debt and must name
its surface, removal condition, and owning follow-up; see
[fallback declarations](fallback.md#9-declare-new-fallbacks-in-the-pr-summary-and-the-review).
Completing the rollout includes removing all of its backward-compatibility
branches, superseded contracts, and their tests after every applicable gate
passes. The final implementation supports only the replacement contract.
Do not add broad defaults to hide corrupt data or incompatible protocols.

An explicitly accepted breaking cutover must record the affected consumers,
accepted interruption, migration order, and rollback boundary in its owning
issue or PR. Removing historical notes does not establish that acceptance.

### Desktop Response Transforms

Installed Desktop builds decode bound responses strictly and change only after
a Desktop release reaches them, while the API deploys shortly after merge. A
shape-only breaking change to a Desktop-consumed `2xx` response can keep serving
the previous shape to those builds through a response transform registered in
[`client-transforms/desktop.ts`](../turbo/packages/api-contracts/src/client-transforms/desktop.ts).

- **Selection.** The API applies transforms only to `2xx` bodies of requests
  that send `X-Client-Type: Desktop` (exact) and a stable `x.y.z`
  `X-Client-Version`. An entry matches the contract method, path template, and
  status; a version `v` receives it when `maxVersion` is `null` or
  `v <= maxVersion`. Matching entries run in registry order. Other clients and
  missing, prerelease, or unparseable versions receive the current body.
- **Response-only.** Transforms never rewrite requests, non-`2xx` bodies, or
  another client's responses. A change to request shapes, error contracts, or
  semantics uses the prepare, migrate, and clean-up phases above instead.
- **Validation order.** The handler's body is validated against the current
  contract first. The transform receives that validated body, and its output is
  not validated again because it is the old contract by design. Both
  serialization paths, including observed response sizes, use the transformed
  body.
- **Writing a transform.** Make it a pure function of the current body: parse
  it with the current response schema and build the old shape from the result.
  Do not read request state, storage, or time. A transform that throws fails
  the request with a server error; never fall back to the current shape.

Test each transform by copying
[the transform template](../turbo/packages/api-contracts/src/client-transforms/__tests__/transform-template.test.ts).
Assert its output against an explicit JSON Schema of the old shape, taken from
the route's `responses["<status>"].schema` in the production runtime API schema
snapshot (`current.json` in the `runtime-api-schema-prod` release), and assert
that the current body no longer satisfies it. These pure transform tests
establish shape compatibility; they do not prove runtime version selection or
response serialization. Tests must not register synthetic API routes or edit
the real transform registry.

### Desktop Contract Gate

Installed Desktop builds decode every route in
[`swift-bindings/routes.ts`](../turbo/packages/api-contracts/src/swift-bindings/routes.ts)
strictly, and the API deploys long before a Desktop release reaches users. The
required `lint-runtime-api-compat` job binds those routes into the runtime API
schema with owner `desktop` and compares the candidate with the production
snapshot that each API production promotion republishes. Desktop and iOS routes compare
every declared response status, because Desktop also decodes error bodies such
as the `426` upgrade floor; service owners compare `2xx` bodies only.
Adding a response status to an already registered native route is also a finding,
even when all previous responses remain unchanged: the existing baseline does
not establish that installed clients support the new response branch. The same
native compatibility proofs apply to these additions; a `2xx` transform must
match the new status, and non-`2xx` additions cannot use a response transform.
A breaking Desktop finding fails the job unless the same PR carries one of two proofs:

- **(A) Floor raise.** Raise `minimumSupportedVersion` in
  [`desktop-compatibility.json`](../turbo/apps/api/src/lib/desktop-compatibility.json)
  to a stable `x.y.z` that is not lower than the base branch floor and not above
  the published Desktop version. A raise covers every Desktop finding in the PR;
  review confirms that the new floor tolerates the new shape. Semantic changes
  expand additively, ship Desktop, then contract together with the raise.
- **(B) Response transform.** Register a transform for the same method, path,
  and `2xx` status in
  [`client-transforms/desktop.ts`](../turbo/packages/api-contracts/src/client-transforms/desktop.ts)
  with `maxVersion` `null` or at least the published Desktop version.
  Transforms cannot prove request findings, non-`2xx` findings, or route
  removal, method, or path changes. [Desktop Response Transforms](#desktop-response-transforms)
  defines how the API applies them.

The gate sees only what the contract declares. When Desktop branches on an
error code, declare that response's `error.code` as an enum of every code the
handler returns, as the command-completion `409` does, so that a renamed or
added code becomes a finding.

Open command envelopes can retain opaque helper fields while declaring the
fields Desktop reads or writes. Mark those objects with
`x-desktop-stable-fields: true`: removing even an optional declared field then
becomes a finding, because an installed client still uses its name when that
operation is present. Keep those fields in the actual queue contracts and
generate their Swift readers and writers from the same schemas.

The published Desktop version is the release tag version in the redirect from
`GET https://api.okou.ai/api/desktop/updates/stable/darwin/arm64/release`.
This native release selector reads the published update manifest and excludes
blocked releases and releases without a matching platform asset. The frozen
Electron migration feed is not an oracle for current Native releases. When
it cannot be read, a PR that raises the floor or relies on a non-null
`maxVersion` fails and names the oracle; other PRs are unaffected. A lowered,
removed, or non-stable floor fails even without findings.

The base floor and base schema come from the main commit that the candidate
merges onto, not from the branch's fork point. A finding the base already has
against production was proven by the PR that introduced it; it warns until that
PR reaches production instead of blocking later PRs. Routes absent from the
production snapshot produce no finding until the next API release publishes
them. Runner, Guest Agent, and MITM findings only warn.

Transform lifecycle: a shape-only break registers its transform with
`maxVersion: null`, the Desktop PR that adopts the new shape sets `maxVersion`
as defined in
[`client-transforms/types.ts`](../turbo/packages/api-contracts/src/client-transforms/types.ts),
and once a floor raise passes `maxVersion` the gate rejects the unreachable
transform. Remove its entry, runtime wiring, and retired tests together with the
floor raise, verifying that the owning admission boundary rejects unsupported
clients before producing the changed response.

### iOS Contract Gate

The required `lint-runtime-api-compat` job also blocks breaking changes on
`ios`-owned routes in
[`ios-routes.ts`](../turbo/packages/api-contracts/src/runtime-api-schema/ios-routes.ts).
This explicit consumption inventory covers the App and ChatData API calls,
including dynamic chat actions and connector authentication paths. Add the
owning contract reference when adding a native API call. DTO generation can
progress independently; installed iOS clients retain their compiled Codable
readers. iOS and Desktop registrations of a shared route are separate consumers,
so a proof for one never proves compatibility for the other.

The required job runs `lint-ios-api-consumption` for API changes and pure
iOS PRs, including their merge groups. It checks Swift `APIClient.request`,
`data` and `streamNDJSON` calls against the iOS inventory by HTTP method and path.
Write the API path and HTTP method explicitly at the call site. Use Swift
interpolation for each complete path parameter and only for those parameters.
Literal paths such as `/api/chat-threads/snapshot` need their own registration
even when `/api/chat-threads/:id` is registered. Where a parameter can shadow
a literal, use a direct ID or slug reference such as `\(threadID)` or
`\(item.slug)`. Enumerate endpoint or method choices in branches.
Computed paths, unknown methods, ambiguous and unregistered calls fail with their source
location. First-party API requests belong in this shared transport; direct
storage downloads and browser navigation remain separate operations.

The iOS gate compares request schemas, route identities, and every declared
response status. Requests use Zod input schemas and responses use output schemas,
so adding a request default does not force an update on clients that omit it.
Union alternatives, intersection constraints, and dictionary value types remain
part of the compatibility comparison. The global `426` envelope is defined in
[`ios-client-compatibility.ts`](../turbo/packages/api-contracts/src/contracts/ios-client-compatibility.ts)
and included for every iOS route. Error responses cannot be proven by a success
body transform. The same two-proof policy applies independently to iOS:

- **(A) App Store floor raise.** Raise `appStoreMinimumSupportedVersion`
  in the source-controlled iOS policy. Verify the exact new minimum was
  publicly released and every supported storefront offers that version
  or the same newer public replacement. Review must verify that the client
  at the new floor tolerates the changed contract.
  Enabling the first App Store floor is a separate change from breaking APIs.
- **(B) Response transform.** Register the same method, path and `2xx` status in
  [`client-transforms/ios.ts`](../turbo/packages/api-contracts/src/client-transforms/ios.ts).
  Use `maxVersion: null` or cover the verified public App Store version. Mount
  the transform on its owning route.
  Request or route changes require proof A or preservation of the old API.

TestFlight may have a higher minimum. Both floors only move up, with separate
[protected availability checks](../ios/TESTFLIGHT.md#verify-a-build-for-a-compatibility-policy-change).
To raise the TestFlight minimum, one build at or above that version must be
available to both internal and external testers. PRs and merge groups require
a fresh receipt covering the full supported set of TestFlight groups.
If the online iOS inventory is unavailable, the check uses the base branch
contract when available. A TestFlight check or floor increase never proves an API contraction. Without
public evidence, an unbounded response transform can still preserve compatibility.

[Submit the tested build manually in App Store Connect](../ios/TESTFLIGHT.md#submit-an-existing-build-for-app-review).
Pin that build in [the submitted iOS build manifest](../turbo/packages/api-contracts/ios-submission/build.json).
CI compares candidate APIs directly with its frozen iOS contracts even after
the production schema advances. A success-body transform must cover the pinned
version and status. The App Store minimum must still admit this build.

A new submission starts with its full snapshot. The gate checks every route,
including registrations without a direct Swift reference. If the frozen
route declares a `2xx` response, the candidate must retain a success response.
A response transform cannot restore a route that only returns errors.
The independent production check continues to protect other installed clients.

The build 435 usage audit permits removal of only the method and path pairs
reviewed in [the iOS policy](../turbo/packages/api-contracts/src/runtime-api-schema/ios-policy.ts).
Each must also be unreferenced in the frozen build. Check all supported
TestFlight clients for callers and their handling of the default route response.
The production proof requires that exact submission, the already deployed
0.153.0 TestFlight minimum on both branches, both App Store minimums unset
and no public release receipt. A floor change cannot activate this proof.
Other route removals, changes to a retained route and other client inventories
still require their own proof.

Retire any build-specific exclusions and their selection logic when replacing
the pin. Before retiring a route introduced after the pinned submission,
check the frozen snapshot and supported callers separately. Deploy the
TestFlight floor first and confirm that old clients have stopped using it.

After App Store Connect accepts the upload, `report-ios-api-usage` checks
out the exact release commit and freezes its iOS contracts. The release summary
compares Swift references with the submission pinned at that commit. Download
`ios-api-usage-<version>-<build>` from that workflow run within 90 days.
Match the version, build and commit to the publisher's verified upload before
copying `build.json` and `<commit>.json.gz` into `ios-submission/`. Raising a
minimum still requires a separate availability check.

The artifact also contains `usage.json` with source locations per method and
path and `summary.md` with new, restored and missing references. When the pin
changes, PR CI repeats the comparison against the base branch's pin. Each scan
uses that build's Git tree and snapshot. Refresh the
[pinned scanner baseline](../turbo/packages/api-contracts/src/runtime-api-schema/ios-build-435-usage.json)
from the verified release report's method and path pairs with no locations.
Match it by version, build number and commit. Missing inputs, unresolved
calls, empty scans or discrepancies with that baseline fail the report.
Re-run a failed release report separately from the TestFlight publisher.

Static references do not establish runtime reachability. Check dynamic
selectors and transport changes during review. A missing reference alone
never authorizes an exclusion. The compatibility gate does not consume these
reports. Any narrower protection requires a reviewed, build-specific change.

For older builds, use the verified release commit's `runtime-api-schema.json`
artifact to save the iOS routes alongside the manifest.

```sh
jq -c '.routes |= map(select(.owner == "ios"))' runtime-api-schema.json |
  gzip -n -9 > "$commit.json.gz"
```

On public release,
verify availability in every configured storefront before enabling or raising
the App Store minimum in a separate policy PR. API deployment activates
changes to the minimum versions.

Lowered or removed floors and unreachable transforms fail even without schema
findings. The base branch's already-proven findings remain inherited warnings,
as with Desktop. A new client inventory starts comparing against production
after an API promotion publishes its first snapshot; until then CI explicitly
warns that its baseline is absent. Register a new inventory without changing
its existing API shapes, then publish that baseline before contracting them.

### Android Contract Gate

Android is an independent installed client, with exact `X-Client-Type: Android`,
its stable build version, and session/request identifiers. The canonical API
enforces its source-controlled
[`android-client-compatibility.json`](../turbo/apps/api/src/lib/android-client-compatibility.json)
floor independently of Web, Desktop and iOS. A parseable older version receives
HTTP 426, `Cache-Control: no-store`, and
`{ "error": { "code": "ANDROID_UPDATE_REQUIRED", "message": "..." }, "minimumSupportedVersion": "x.y.z" }`.
Missing/unparseable versions are not excluded by this mechanism. The native
transport retains an update-required state; the authenticated root must render
the blocking native destination. This state never establishes data readiness.

Selected canonical contracts in
[`kotlin-bindings/bindings.ts`](../turbo/packages/api-contracts/src/kotlin-bindings/bindings.ts)
generate Kotlin wire DTOs/Retrofit methods and derive
[`android-routes.ts`](../turbo/packages/api-contracts/src/runtime-api-schema/android-routes.ts).
The existing runtime compatibility job verifies generated consumption even on
native-only PRs and compares Android request input, route identity and every
declared response status, including the global 426 envelope. Generated drift
or unregistered Retrofit declarations fail before a new call can silently
escape the installed-reader inventory. Android builds also run for canonical
contract/validator/binding changes. Regeneration and native ownership commands
belong in the [Android README](../android/README.md#canonical-api-bindings-and-transport).

**Pre-launch policy:** Android is not publicly released on an app store yet, so
do not add Android backward-compatibility logic, response transforms, or retired
route bindings. Keep
[`client-transforms/android.ts`](../turbo/packages/api-contracts/src/client-transforms/android.ts)
empty and keep
[`android-routes.ts`](../turbo/packages/api-contracts/src/runtime-api-schema/android-routes.ts)
limited to current `kotlinRouteBindings`. When an API change breaks older
Android builds, raise `minimumSupportedVersion` directly in
[`android-client-compatibility.json`](../turbo/apps/api/src/lib/android-client-compatibility.json)
instead of maintaining compatibility shims. Revisit this policy only after
public store launch.

The runtime compatibility gate still enforces the Android floor policy: a
verified floor raise proves breaking changes (up to the published version
reported by the oracle below), and lowered or removed floors and unreachable
transforms fail as for Desktop/iOS. A proof for another client never covers
Android.

The Android publication oracle reads `release.version` from the same public
`GET https://api.okou.ai/api/android/updates` discovery used by the installed
client. The API validates the R2 manifest and release identity before returning
success; its publisher verifies APK bytes before advancing that manifest. An APK
uploaded to GitHub ahead of R2 publication does not establish this availability.
Missing discovery, an unavailable release, an invalid response or a network
failure leaves publication unproven. No credentials or app-store processing are
required. APK version, signing and installability remain the publisher's
responsibility.

The Android floor starts `null`. Once an APK has been published, a reviewed floor
raise cannot exceed the published version; review must confirm that build supports
the changed contract. Missing or unreadable publication evidence blocks a floor
raise or a bounded transform proof, while unrelated changes remain unaffected.
A base commit from before Android registration has no Android floor; its initial
policy is null. Existing policy files are read and validated, including failures.

The new inventory first becomes a production comparison baseline when the
existing API promotion republishes the runtime schema snapshot. CI warns while
that Android baseline is absent. Publish it before contracting Android-consumed
APIs; this registration alone does not certify production baseline publication,
available builds, provider integration or device acceptance.

### Coupled Guest Disk and Retained-Image Contracts

A Guest disk cutover couples the Runner/Guest build, device and mount identity,
image layout and exact shape, current-input reconciliation, native session
selection, and generation-owned publication. Update the actual producers and
consumers together; a renamed binary, changed path, or transport capability alone
does not establish support for the new layout. Reject incompatible images rather
than interpreting a previous disk format as a new one.

Reconcile current authentication, permissions, configuration and storage
inputs before using a retained image. Enforce the owning thread's reuse key
and the image generation independently of native session selection. A Home
hit alone cannot prove that the CLI resumed a session. See
[Home reuse and native session continuity](runner/home-history-restore-telemetry.md).

For any path promising verified session restoration, verify the source and
live bytes at consumption. Missing or invalid evidence requires the supported
remote restore. Preserve those checks for older readers through rollback.
Never reuse such a format under a reader that omits those checks.

Before durable publication, exclude other writers, finish protected readers,
scrub the managed private namespace and authentication state, freeze the disk,
and confirm termination. Publish only the owned immutable generation with its
matching metadata and any evidence required by that format. Namespace cleanup
does not guarantee forensic erasure of deleted filesystem blocks. Define that
acceptance boundary explicitly in the owning issue or PR.

## Database/API Transitions

Check two independent directions:

- **Old code after migration:** every outgoing statement remains legal,
  including columns an ORM generates in `SELECT`, `RETURNING`, and
  `INSERT ... ON CONFLICT`, even if application logic does not read them.
- **New code before migration:** new readers and writers cannot require a
  column, enum value, relation, constraint, or function before it exists.

A successful normal migration-before-promotion release closes the second gate
for its exact release artifact. It does not close the first gate or establish
that outgoing or rollback targets have drained. Production rollback promotes
artifacts; it does not restore the old database schema.

Persisted functions, triggers, defaults, views, and other database objects are
consumers too. Query catalog dependencies before contraction; a source search is
not a complete dependency census. Preserve shipped migration history.

### Add, Backfill, Then Require

Introduce a nullable transition column, populate existing rows, migrate writers,
and add the constraint only after every supported writer supplies it. New
readers must not run ahead of the additive migration.

```sql
-- Expand before readers require the field.
ALTER TABLE messages ADD COLUMN event_type text;

-- Backfill while the field remains nullable.
UPDATE messages SET event_type = 'message' WHERE event_type IS NULL;

-- Contract only after supported writers supply the field.
ALTER TABLE messages ALTER COLUMN event_type SET NOT NULL;
```

### Drop in a Later Release

First remove the column from the ORM declaration and all explicit readers and
writers while keeping the physical column. After the preceding API has drained
and rollback compatibility is enforced, drop the column in a later release.
Removing only handwritten reads is insufficient if the ORM still names it.

### Explicit post-promotion DDL

Production runs `db:migrate --before-api-promotion`. The runner records the
migration in the journal and skips statements marked with
`-- okou:after-api-promotion`. A second migration run will skip that journal
entry. Fresh databases and migration smoke tests execute the full file.

The release owner must replay only the marked statements after the new API
serves all traffic, outgoing work has drained, rollback excludes older APIs
and catalog dependencies have been checked. Use the migration runner's lock
and statement timeouts. Record the replay command, evidence and final schema
in the owning PR. If any check is inconclusive, leave the old schema in place.

### Rename with a Narrow Compatibility View

An in-place rename and an auto-updatable single-table view can preserve outgoing
statement shapes. Aliases expose old column names. Test the exact generated
statements, including writes, and remove the view after its consumers drain.
The view does not make the new name available before migration.

Temporary compatibility objects require the exact outgoing SQL contract,
protected release, and removal gate. They are not permission to introduce
business triggers; follow the [trigger policy](api/database.md#database-triggers).

## Drain and Rollback Gates

- **Old App -> API:** the replacement App is live and an enforced client floor
  excludes the old build.
- **New App -> old API:** the old API is neither serving nor a supported rollback
  target.
- **Runner or sandbox:** old owners finish draining, including bounded
  finalization, not merely agent execution. Account for captured CLI packages
  still used by draining owners and explicit tool consumers.
- **Database/API:** the migration succeeded, outgoing consumers drained, and
  retained rollback targets work with the contracted schema.
- **Persisted formats and durable references:** account for retained data and
  references separately; a client upgrade does not erase old rows or copied
  links.

Every applicable gate must pass. A verified traffic cutover and the enforced
outgoing-request deadline can establish [API request drain](#api-request-drain).
A merge, nominal deployment duration, or an arbitrary elapsed interval alone
cannot. Keep enforced rollback floors in
[the main-owned records](../.github/rollback-floors) and their release tooling;
this document does not reset or replace them. Contracted-schema recovery must
restore compatibility first or roll forward, not promote an incompatible API.

## Testing Expectations

Select cross-version coverage for the changed boundary:

- current and reachable previous request shapes;
- missing new response fields or previous responses when clients can receive them;
- outgoing Runner requests against new handlers and new Runner behavior against
  old/missing responses when that pairing is reachable;
- rows and payloads written by the preceding release;
- previous API statement shapes against the migrated schema, including actual
  ORM-generated column lists and writes through compatibility views;
- new writes against every reachable previous reader.

Name the environment, actual artifact identities, exposure window, and remaining
acceptance gaps in the owning PR or issue. CI and preview success do not prove
production deployment, data convergence, or drain. Follow [Testing](testing.md)
for caller boundaries and meaningful behavior assertions.

## Historical Evidence

The former feature-by-feature rollout journal is available at
[the pre-cleanup revision](https://github.com/okou-ai/okou/blob/9813db4b51faa42c982dcfec1720caf5bd5b1b82/docs/deployment-compatibility.md).
It is dated evidence, not proof of current deployment state. Revalidate the
owning source, issue/PR, serving artifact, and executable rollback floor before
acting on a historical receipt.
