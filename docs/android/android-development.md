# Android Development

Build native features around explicit domain contracts, identity, and lifecycle
owners. Setup, dependency pins, commands and distribution instructions belong
in the component [README](../../android/README.md).

## Ownership

| Owner                             | Responsibility                                                                                         |
| --------------------------------- | ------------------------------------------------------------------------------------------------------ |
| Kotlin state holders              | Immutable feature state, pure derivation and semantic actions                                          |
| ViewModels and Flow               | Screen state retention, observable data and explicitly scoped work                                     |
| App workspace/draft/screen owners | Identity, semantic actions, retained work and native lifetime composition                              |
| Data services                     | Canonical API transport, confirmed synchronization, durable cache, uploads and authorization protocols |
| Domain values/projections         | Structured message meaning, event replay and pure business decisions                                   |
| Compose/native controls           | Rendering, keyboard/IME, selection, focus, scrolling, accessibility and presentation                   |

Keep Android UI types out of pure Kotlin state/domain owners. A ViewModel is appropriate when its
navigation lifetime matches the work; it is not automatically an authenticated
workspace owner. Replace identity-scoped owners on account/workspace changes
and reject late publication from retired scopes. Token renewal alone does not
change durable identity. Temporary UI detachment, configuration changes and
process death are distinct events. Persist meaningful drafts/cursors through
the owning data contract; in-memory UI state is not durable storage.

Observe authorization changes as well as identity. SDK client snapshots can
change memberships, roles or permissions without changing user/session/workspace
IDs. Revalidate those changes and fence pending token/API work against the
captured authorization snapshot. Exclude incidental token timestamps from the
snapshot key so routine renewal does not discard an authorized presentation.

### Module Layering

Android Gradle subprojects follow a strict directed layering contract enforced by
[`check-module-layers.py`](../../android/scripts/check-module-layers.py) (invoked
in `android/scripts/check.sh` and CI):

| Layer     | Modules           | Allowed `project(...)` targets                                                                                                                                                                                       |
| --------- | ----------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `app`     | `:app`            | `:core:*`, `:feature:*`                                                                                                                                                                                              |
| `feature` | `:feature:<name>` | `:core:*` only (no feature-to-feature edges)                                                                                                                                                                         |
| `core`    | `:core:<name>`    | `:core:*` only (within `:core:api*`, `:core:api-common` declares none, `:core:api-<domain>` may depend only on `:core:api-common`, and `:core:api` must not depend directly or transitively on `:core:api-<domain>`) |
| `checks`  | `:checks`         | None (isolated build/test check module)                                                                                                                                                                              |

All declared `project(...)` dependencies—across main, test, androidTest, and KSP
configurations—must remain acyclic, preventing cross-configuration cycles that
Gradle's task graph alone would permit (such as `A implementation B` paired with
`B testImplementation A`). Keep shared abstractions needed by multiple features in
the appropriate `:core:*` module instead of adding `:feature:*` to `:feature:*`
dependencies.

Use `:core:action-cards` for shared card UI, visibility tracking and follow-up
receipts. It uses the design system and frame measurement from `:core:ui`, so
Markdown can share the same layout without depending on cards. Keep request
parsing and business operations with their owners in the app and features.
The app supplies the authorized continuation that sends follow-ups. The card
library stays independent of feature modules and the chat API.

## State and Async Work

Follow [CCState principles on Android](android-ccstate.md) for single-source,
derivation, action and ownership rules. Keep mutable state private and expose
read-only StateFlow/Flow or Compose State with ordinary semantic methods.
Use native primitives before introducing a custom framework. Pure helpers and
API/storage services remain ordinary typed interfaces.

Each async operation has a trigger, owner, completion/error path and teardown.
Use structured coroutine scopes and cooperative Job cancellation. StateFlow is
thread-safe, but complete domain transitions still need a coherent immutable
snapshot or explicit serialization. Keep UI-only APIs on their required thread;
make blocking data operations main-safe with injected dispatchers. Collect
screen flows using collectAsStateWithLifecycle and choose upstream sharing by
the work's actual lifetime.

Await finite work. A row disappearing closes its UI subscription, not another
consumer's shared request. Retain business operations at their actual owner;
view scopes do not grant ownership of Send or authorization. Cancellation is
not remote rollback, and transport failure is not proof that a write failed.
Use stable operation/event identity and authoritative readback where required.

## First Display And API Loading

API requests must not block the first native screen from opening. Render the
native root/navigation and an appropriate destination while responses are still
pending. Do not await bootstrap, session, configuration or catalog requests before
setting root content, or keep the splash screen visible until they complete.

Start requests under their actual asynchronous owners independently of rendering;
they may run concurrently with the first frame. Keep request preparation and
decoding main-safe. Moving a request off-main is insufficient if the UI still
waits for its result before rendering. Do not introduce an artificial delay before
starting requests to satisfy this rule.

Show truthful destination-local loading, error and retry states, or a native
identity-checking screen when the destination is not yet known. Initial display
does not establish usable data, freshness or authorized access. Protected content
and actions still require their actual identity, permission and initialization
prerequisites; cached content and late results remain scoped to the correct owner.

Apply [first-display verification](android-testing.md#first-display-with-pending-api-requests)
when introducing the corresponding API consumers. A standalone benchmark target
or numerical startup budget is not a prerequisite for applying this contract.

## Cache-First Presentation and Optimistic Actions

Check the active identity and access scope before restoring last-confirmed data.
The chat list can present its exact-scope cache after a locally restored session
identifies the active account and workspace with known permissions. Verify that
scope online in the background and retire the cached presentation on denial or
an identity or scope change.
Enable each action when its own prerequisites are satisfied. Give each cached
resource a freshness policy and a canonical refresh path. Keep usable content
visible during refresh and preserve the distinction between unknown and
confirmed empty. A display snapshot cannot supply freshness or authorization
evidence for an action that needs a current server observation.

Derive presentation from a confirmed baseline and local intents in the owning
state. Show a predictable local change immediately. When the result depends on
the server, show progress until the owner can confirm the outcome. Keep
optimistic display out of the [confirmed cache](#local-storage). User-authored
drafts and commands that must survive process recreation use their own
durable storage contract.

Choose the confirmation evidence for each operation before sending it. Match
[event-backed changes](../chat.md#event-sourcing-and-optimistic-events) by
their original IDs. A complete authoritative response can confirm its own
resource. A readback must have started late enough to observe the write and
must preserve newer local intents. Independently committed steps each require
their own evidence. Derive bulk success from the confirmed subset.

Recover from a definitive rejection according to the affected operation's
contract. After an uncertain transport outcome, reconcile through the
authoritative resource and retain recoverable input. Where the API supports
idempotent retries, reuse the original request and identity. When an owner
retires, end its presentation and reject publications from its old work.

Coalesce invalidations within a resource so requests for unrelated resources
can progress independently. Preserve demand received during an in-flight
read and catch up on reconnect. Verify the visible result while the transport
is held, then verify convergence under the applicable failure and ownership
scenarios. Measure time to usable content, time to visible action feedback,
and time to canonical confirmation separately when quantifying a latency
change. See [Android testing](android-testing.md#first-display-with-pending-api-requests).

## Heap and Interactive Performance

For reads with variable payload sizes, account for what stays live across
download, decode, persistence, and presentation. Streaming the transport
reduces input buffering. Collecting all decoded rows, building serialized write
records, or projecting a second full model can still make heap usage grow with
the dataset. Measure a large individual record and a large collection
independently. Use bounded batches and windowed reads when the measured
working set requires them, while preserving complete data and atomic publication.

Limit concurrent background work that retains large payloads. Acquire a slot
before loading a payload and hold it through persistence or cleanup. Keep
selected-screen reads and usable cached content independent of background
slots. Preserve efficient incremental reads and immediate cache hits.
A concurrency limit controls overlapping work. Measure the largest single
operation separately when checking that it fits the heap budget.

Measure on a device with a representative app heap limit. On the same build
configuration and fixtures, compare Java heap peak and GC time alongside
time to cached or first usable content and total synchronization time. Exercise
cold reads, cache reopen, and foreground work during prefetch. Keep process
memory metrics distinct from Java heap measurements.

## Native Presentation

Before adding or changing product UI, update the relevant section of the
[Mobile design specification](../../mobile/design/README.md#maintaining-the-specification).
Verify behavior and presentation against its acceptance scenarios.

The [Android Design System](android-design-system.md) maps shared mobile visual tokens
onto Android and Material 3: color roles, metrics, Lucide icons, composable index,
platform-native boundaries, and the debug catalog.

Use Kotlin and Compose for application UI and native APIs for OS interactions.
Use the [external link rule](../../mobile/design/shared/layout-and-navigation.md#external-links)
for third-party browser launches and external OAuth, keeping provider
credentials in the browser's session and verifying outcomes by server receipt.

When a composable emits several Settings sections or a workspace note and
groups as siblings, declare it on `ColumnScope` and carry that receiver through
content slots. A component that owns its vertical layout can instead place its
children in a single column. A `Box` places siblings on top of each other, even
when its content calls just one function.

The Kotlin PSI check in `:checks:test` looks for top-level composables where
a direct `SettingsSection` or `SettingsDetailStatus` precedes another recognized
settings block, including inside an `if`, `when` or `for`. It matches names in
source and stops at calls, so it cannot infer layout through arbitrary helpers
or nested layouts. Exercise the actual page host when testing geometry.

### Authenticated In-App WebView

`:feature:authenticated-web` owns capability checks, navigation policy, the
isolated profile, session transfer and the screen. `:app` owns the private
activity, validates launch intents, supplies configured origins and keeps one
profile store for the application lifetime. Both the workspace session and the
store use `:core:auth` to select the active membership. The app passes the
organization's admin classification and the chooser's exact role separately.
Other features open approved destinations through `:core:ui`'s
`AuthenticatedWebOpener`.

First-party `WEB_ORIGIN` destinations that require the signed-in Okou web
session (such as Cloud Browser sessions, billing pages, computer management
pages, and shared conversation pages) open in a transient, non-exported
`AuthenticatedWebActivity` when AndroidX WebKit `MULTI_PROFILE` is supported and
the system WebView runs Chromium `>= 138`; older WebViews fall back directly to
Custom Tabs.

- Bind the WebView to a dedicated AndroidX WebKit profile (`okou-auth-web`)
  isolated from hosted website and presentation previews, clearing cookies and
  web storage before each fresh `Clerk.auth.loadInWebView` SSO handoff and on
  sign-out, account reset, active membership changes or loss of workspace
  access. Revoke the shared launch token before asynchronous cleanup so
  pending launches and transfers cannot reuse the old authorization. The
  profile store reconciles the selected Clerk membership with role changes
  from the organization and workspace chooser. If Clerk is behind, confirm
  the role using the existing membership refresh before handing off to SSO.
  A matching SDK update keeps the reopened page alive. A separate permission
  change revokes it again.
- Restrict top-level in-WebView navigation to `WEB_ORIGIN` (blocking `/sign-in*`
  and `/sign-up*` routes) and the configured Clerk Frontend API host during SSO
  handoff; route external links and popups to Custom Tabs and `mailto:` to email
  apps. Never load generated `*.okou.app` sites or presentations inside
  `AuthenticatedWebActivity`, and never log or persist transfer URLs.
- Keep `AuthenticatedWebActivity` transient across process death (returning to
  the underlying native screen), apply `safeDrawing` / `adjustResize` IME
  handling, and close immediately on sign-out, workspace switch, a change to
  the selected membership, access removal or a required update.

All eight workspace palettes use the same mapping from Web colors to Okou and
Material 3 roles. Run `python3 android/scripts/sync-design-tokens.py` from the
repository root after changing Web's shared colors or its theme overrides.
Palette identifiers follow the shared workspace preferences. Dynamic color is
off: the app never takes its scheme from the wallpaper. Shared brand assets and
the licensed Geist fonts retain their source artwork and licenses; Android
controls own dp/sp, touch targets, scaling, back navigation and focus. Keep platform-only
capabilities on their owning platform (do not replicate iOS Liquid Glass or copy Apple
materials or SwiftUI APIs into Compose). Material components read the themed scheme;
verify contrast against the actual adjacent surface for product-specific color treatments.

Use string resources for product copy and preserve user text verbatim. Keep
IME composition, selection, undo and cursor state with the editing owner.
The feature owner receives semantic text/document edits; rendering must not create
new business owners or imperatively start duplicate requests. Maintain accessibility
names, font scaling, contrast and system inset/keyboard handling.

Use `SettingsModal` for adaptive settings panels. Its centered dialog measures
the panel within stable platform window bounds, even as a scroll body or size
animation changes the panel height. Keep those content changes inside the panel
and let the shared host own window sizing and outside dismissal.

Retain editable text together with its native selection/composition value at
the presentation owner. A business preview or submission is a separate immutable
snapshot; do not synchronize two continuously editable strings with an effect.
Navigation/configuration retention does not establish durable process restoration.

Keep device-local preferences with one process-owned store and explicit
presentation read/write/retry states. Observe disk asynchronously without making
unrelated content wait for it. A completed write and the UI's observation of
that value can arrive separately; preserve pending intent until confirmation
instead of accepting a newer action against an obsolete value. IO failure must
not masquerade as a saved preference, and cancellation retains its native meaning.

Resolve a saved display mode from the active workspace member preferences.
`System` derives from the device configuration and supplies the first
display until an identified member's appearance is available. A confirmed,
identity-scoped cache can color the workspace loading state while requests run.
The current server response owns the workspace values. Apply the matching
generated day or night resources and use the resolved appearance for system
bars. Keep the Activity context and its owners intact during resource lookup.

### Fonts

The app bundles the faces iOS ships, copied from `ios/Okou/Resources/Fonts` at
build time by `:core:ui`'s `generateBrandFonts` task (`Geist.ttf` →
`geist.ttf`, `GeistMono.ttf` → `geist_mono.ttf` in generated resources); do not
commit copies. **Geist** (`GeistFontFamily`) is the app face behind
`okouTypography`. **Geist Mono** (`OkouMonoFontFamily`) is for code: code
blocks and inline code (`OkouTextStyles.code`) and monospaced text
(`OkouTextStyles.bodyMono`, `captionMono`). Use these rather than
`FontFamily.Monospace`, which `core/markdown` still names in places. Both are
variable fonts on their
`wght` axis, registered at each Compose weight from Thin to Black; product UI
uses only the four standard weights. From API 29 each weighted
face attaches the untouched `sans-serif` system fallback chain, so CJK and
missing glyphs keep native weight matching; API 28 loads weighted typefaces.
Both are OFL-1.1; `scripts/generate-open-source-licenses.py` lists them with
the Geist license text.

### Interface Icons

Product interface icons are [Lucide](https://lucide.dev), the set Web and iOS
use. `android/scripts/sync-design-assets.py` generates them from
`core/ui/src/main/kotlin/ai/okou/android/designsystem/foundations/icons.json`,
which maps each module's drawable names to Lucide names and pins the library,
version, integrity, stroke width and intrinsic size to the iOS manifest. To add
or change an icon, edit the manifest and run the script (`--check` reports
drift); never hand-edit the generated XML or draw substitute paths. Each glyph
is a VectorDrawable with a 24-unit viewport, a `20dp` intrinsic size and a
2-unit round stroke, untinted so the Compose control supplies the tint;
directional glyphs such as Back and end chevrons keep `android:autoMirrored`.
Keep one `res/drawable/ic_<name>.xml` per glyph (`okou_ic_<name>.xml` in shared
library modules such as `:core:ui` and `:core:media` so flat Android resource
merging cannot collide with third-party AAR drawables). Names from the
Material-era drawables stay, so a resource name need not match its glyph:
`okou_ic_more_vert` draws `ellipsis-vertical`, the app-wide overflow `⋮` that
replaces iOS's `•••`. The script copies Lucide's ISC license to
`app/src/main/assets/licenses`; the license generator lists it. The animated
Project folder (`okou_avd_project_folder`) adapts the Lucide `folder` and
`folder-open` paths. Launcher shortcuts are also generated from the `shortcuts`
section of `icons.json` as `108dp` adaptive foreground VectorDrawables (centered
`44dp` Lucide glyphs in `#653E00`).

Render vectors with `Icon(painterResource(...))` at the role sizes in the
[Android Design System](android-design-system.md#iconography) (`20dp` in bars,
floating controls and rows), inside a native `IconButton` or another control
with at least a 48 × 48dp touch target for a standalone action. Give that icon
a localized action label. Use `contentDescription = null` when visible text or
the parent control already describes it. Workspace logos, brand marks, partner
logos and system controls keep their own assets.

### Saved Instance State

`rememberSaveable`, `rememberSerializable`, `SavedStateHandle` and registered
saved-state providers share the Activity's Bundle. Supported types do not imply
bounded size. Keep only restoration metadata, such as IDs, flags, selection and
scroll positions, there. Documents and pending business operations retain their
own private persistent owner; a Bundle budget must not become a document limit.

First-party saveable APIs belong in reviewed per-module `ai.okou.android.state`
boundary files listed in `BOUNDARIES` in
[`check-saved-state.py`](../../android/scripts/check-saved-state.py):
[`SavedUiState.kt`](../../android/app/src/main/kotlin/ai/okou/android/state/SavedUiState.kt)
in `:app`,
[`MediaSavedState.kt`](../../android/core/media/src/main/kotlin/ai/okou/android/state/MediaSavedState.kt)
in `:core:media`,
[`CoreUiSavedState.kt`](../../android/core/ui/src/main/kotlin/ai/okou/android/state/CoreUiSavedState.kt)
in `:core:ui`,
[`ArtifactsSavedState.kt`](../../android/feature/artifacts/src/main/kotlin/ai/okou/android/state/ArtifactsSavedState.kt)
in `:feature:artifacts`,
[`ComposerSavedState.kt`](../../android/feature/composer/src/main/kotlin/ai/okou/android/state/ComposerSavedState.kt)
in `:feature:composer`,
[`ConnectorsSavedState.kt`](../../android/feature/connectors/src/main/kotlin/ai/okou/android/state/ConnectorsSavedState.kt)
in `:feature:connectors`,
[`ConversationSavedState.kt`](../../android/feature/conversation/src/main/kotlin/ai/okou/android/state/ConversationSavedState.kt)
in `:feature:conversation`,
[`RemoteDevicesSavedState.kt`](../../android/feature/remote-devices/src/main/kotlin/ai/okou/android/state/RemoteDevicesSavedState.kt)
in `:feature:remote-devices`,
[`SettingsSavedState.kt`](../../android/feature/settings/src/main/kotlin/ai/okou/android/state/SettingsSavedState.kt)
in `:feature:settings`, and
[`WorkflowsSavedState.kt`](../../android/feature/workflows/src/main/kotlin/ai/okou/android/state/WorkflowsSavedState.kt)
in `:feature:workflows` (plus debug-only
[`CatalogSavedState.kt`](../../android/app/src/debug/kotlin/ai/okou/android/state/CatalogSavedState.kt)
in `:app`; future `:feature:*` modules that need custom `Saver`s add a single reviewed
`<Feature>SavedState.kt` path to `BOUNDARIES`).
For bounded scalar, enum, or capped-key UI flags (`Boolean`, `Int`, `Long`, `Float`, `Enum`,
capped `String?` keys), reuse the shared primitives in `CoreUiSavedState.kt`
(`rememberSavedBoolean`, `rememberSavedNullableBoolean`, `rememberSavedInt`, `rememberSavedLong`,
`rememberSavedFloat`, `rememberSavedEnum`, `rememberSavedNullableEnum`, `rememberSavedKey`,
`rememberPageStateHolder`, and `rememberRecentPageState`) with Compose `key(...)` when scoping by ID, rather than adding new
forwarding wrappers.
Use those native metadata/editor adapters and explicit collection retention policy.
The source audit rejects direct saved-state API imports (`androidx.compose.runtime.saveable`,
`androidx.savedstate.compose`, `androidx.savedstate.serialization`, `SavedStateHandle`,
`rememberSerializable`, `LocalSavedStateRegistryOwner`, `encodeToSavedState`/`decodeFromSavedState`),
handle creation factories,
aliases, wildcard imports, qualified references and provider registration outside
that allowlisted boundary. This is an architectural source boundary, not a general
Kotlin data-flow or third-party SDK audit.
Framework controls such as lazy lists can also contribute saved state indirectly.

Journal-backed editors save native selection only and wait for the body to load
before consuming that selection. Keep text, IME and selection with the native
editing value while the data owner receives semantic text edits. Bound both the
size of a saved value and the number of retained presentation targets.

Measure the complete app-owned Activity state after the superclass save returns;
ComponentActivity writes Jetpack providers after the ordinary lifecycle callback.
The platform post-save callback requires API 29, while this app supports API 28.
The shared budget is checked on every Debug save, including CI. An excess fails
with byte counts only; it must never clear the Bundle, truncate input or spill
arbitrary Parcel bytes to disk. Release does not add a second serialization pass.

The Binder buffer is shared with other process transactions, so an Activity
budget is headroom and a regression check, not a guarantee for every IPC. Follow
the [official Bundle guidance](https://developer.android.com/guide/components/activities/parcelables-and-bundles)
and verify the actual save boundary through the
[Android testing guide](android-testing.md).

## Service and Release Boundaries

### Local Storage

Choose storage by authority and lifetime. Follow the storage, identity, and
recovery rules in [Android local storage](android-local-storage.md).

### Public Android Entry Points

An exported component can be launched by another application. The desktop
launcher must be public, so export alone is an audit signal, not proof of an
authorization defect. Keep private activities, aliases, services, receivers and
providers explicitly unexported. Review external Intent values, URI grants,
deep links and sensitive actions at their actual authorization boundary.

Route quick actions from app shortcuts, Quick Settings tiles and widgets through
the unexported `AppEntryActivity`. Keep its task affinity empty because static
shortcuts clear their target task. Pass validated requests through the process
inbox and launch `MainActivity` without the action or its extras. Bind any mutable
widget row template to the specific action it may invoke.

The source-manifest audit in `.github/scripts/checks/android_launcher.py`
recognizes only the app's reviewed `.MainActivity` (single MAIN/LAUNCHER
filter), `.ConnectorAuthorizationCallbackActivity` (strictly
`https://app.okou.ai/native/connector-authorization` with `autoVerify="true"` and
`ai.okou.android://connector-authorization`), and `.ShareEntryActivity`
(`ACTION_SEND` and `ACTION_SEND_MULTIPLE` with `CATEGORY_DEFAULT` and
`mimeType="*/*"`), plus reviewed Quick Settings tiles and AppWidget providers.
It rejects additional public components, extra data filters, and extra routes in
Android source manifests.
Semgrep still scans the source; result handling exempts only its
`exported_activity` audit finding inside those validated components, in both
JSON gating and SARIF publication. Other rules, files, locations and malformed
findings remain subject to the existing checks.

Adding a public entry or new Intent handling needs security review, including
input validation and authorization of the reachable operation. The manifest
guard cannot establish runtime authorization or audit third-party AAR manifests;
review dependency/merged-manifest changes and the packaged release separately.
Do not broaden count baselines or suppress unrelated findings to add an entry.

### Service and Distribution Contracts

Application endpoints belong in the existing canonical API service, not an
Android-specific proxy. Before adding real requests, implement the owning
transport, credentials/client identity, error/426 handling and native API
consumption compatibility inventory. Because Android is pre-launch (not
publicly released on an app store), do not add Android backward-compatibility
shims, response transforms, or retired route bindings; raise
`minimumSupportedVersion` directly in
`turbo/apps/api/src/lib/android-client-compatibility.json` when breaking older
Android builds. Follow
[deployment compatibility](../deployment-compatibility.md#android-contract-gate).
Public assets and signed storage transfers must not inherit API credentials.

Treat push registration/delivery, app links, signing and store availability as
their own verified platform contracts. Neither an APK nor a CI configuration
proves external configuration or delivery. Follow [Android testing](android-testing.md)
for verification and separate build, tests, device acceptance and publication.
