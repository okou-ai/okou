# Authentication Setup and Workspace Sessions

Android uses the official Clerk Android API (`com.clerk.api`) for authentication
and session state, paired with Okou's first-party Compose sign-in flow in
`:feature:account` (`SignInScreen` in `SignInScreen.kt`, backed privately by
`NativeAuthModel` and `ClerkNativeAuthService`), aligned with the
[Workspace sign-in specification](../mobile/design/features/workspace.md#sign-in).
A signed-out launch opens `SignInScreen`, presenting enabled Clerk social
providers (ordered Apple, Google, Microsoft, and Slack; `Continue with Google`
tries native Google One Tap via Android Credential Manager when configured and
falls back automatically to transferable browser OAuth on local unavailability
while staying quietly on sign-in when the user cancels, and the other social
providers use transferable OAuth in the SDK's system-browser session), a unified
email entry that handles both sign-in
and sign-up, a 6-digit email verification code step (with a 30-second resend
cooldown and optional password switch), password sign-in, and missing-field sign-up
profile/legal completion (`first_name`, `last_name`, `username`, `password`, and
`legal_accepted`). First-party credentials are entered in Okou's native Compose
controls.

`:feature:account` keeps Clerk's prebuilt Compose UI (`com.clerk.ui`) private.
The app hosts three flows through the feature's entry points.

- **Sign-in fallback.** `SignInScreen` opens `AuthView` for password help and
  uncovered steps (`AdditionalVerification`, including 2FA, passkeys, other
  verification factors and unmapped sign-up fields). It prefills the email,
  sets `persistIdentifiers = false` and keeps Clerk's native Google One Tap preference.
- **Account and security.** Settings opens `UserProfileView` via `NativeAccountProfile`
  and owns dismissal (see [Ownership and canonical bootstrap](#ownership-and-canonical-bootstrap)).
- **Sensitive-action reverification.** The app injects `presentClerkReverification`
  into `ClerkAuthentication` for actions gated by `/api/org/reverification`.
  The presenter requests strict verification and returns `:core:auth`'s
  `ReverificationOutcome`.

The platform launch window briefly covers SDK initialization. The first native
frame shows the shared brand if restoration is still pending. Initialization
and pre-workspace unavailability errors expose a localized retry (`Try again`,
advancing active foreground backoff waits during initial workspace discovery).
An authenticated user without an active workspace
reads memberships, pending Clerk organization invitations, and organization-creation
eligibility. When pending invitations exist, the native entry screen presents them
for single-tap acceptance alongside any existing workspaces and workspace creation
when permitted. On initial sign-in with no invitations, a single membership is
activated automatically; with no memberships and creation enabled, Android
automatically creates and activates the localized default workspace (`My Workspace`)
using a deterministic slug matching iOS, converging with any racing device on slug
conflict. When automatic creation is unavailable or fails, native `Create workspace`,
`Check workspaces`, and `Sign out` recovery remain in-app. Once inside a workspace,
the shared `WorkspaceChooser` (opened from the toolbar avatar or Settings) also
refreshes and exposes pending invitations and one-tap workspace creation.

## Public configuration and provider setup

The default API/web origins and public Clerk publishable key match
`ios/Config/Shared.xcconfig`. Staging builds may override them with Gradle properties:

```bash
./gradlew :app:assembleDebug \
  -Pokou.apiOrigin=https://your-staging-api.example.com \
  -Pokou.webOrigin=https://your-staging-app.example.com \
  -Pokou.clerkPublishableKey=pk_test_YOUR_PUBLIC_KEY
```

These values are public APK configuration. Never supply a Clerk secret key.
API configuration must be an HTTPS origin. Debug logging, SDK telemetry and
cross-app session sharing are disabled. App backup remains disabled.

Before accepting a build against an instance, verify Native API enablement and
Android native registration in Clerk. The namespace is `ai.okou.android`; release
application ID is `ai.okou.android`, debug is `ai.okou.android.debug`. Review the
SDK routes for each package:

- `clerk://<applicationId>.oauth`
- `clerk://<applicationId>.callback`

Passkeys and web-to-Android credential autofill require bidirectional Digital Asset
Links associations for the actual package and signing certificate. `okou.ai` serves
Clerk's `/.well-known/assetlinks.json` (proxied from `clerk.okou.ai`), and
`app.okou.ai/.well-known/assetlinks.json` declares
`delegate_permission/common.handle_all_urls` and
`delegate_permission/common.get_login_creds` for `ai.okou.android`. Android restricts
HTTPS App Link matching in `AndroidManifest.xml` strictly to the exact path
`/native/connector-authorization` on `app.okou.ai` (`ConnectorAuthorizationCallbackActivity`),
keeping all other `app.okou.ai` browser OAuth callbacks and web links in the browser.
For Android-initiated Web-origin connector callbacks (`state` prefixed with
`android-https-v1:`), `app-worker` returns a stateless HTTP `307` redirect to
the matching API callback endpoint so the API completes the grant and redirects
straight to `/native/connector-authorization` without booting the web SPA.
`AndroidManifest.xml` also declares the matching `asset_statements` metadata
(`@string/asset_statements`) for `https://okou.ai` and `https://app.okou.ai`. A debug
certificate, a production certificate and successful iOS authentication are different
evidence. Verify both `/.well-known/assetlinks.json` endpoints and an actual signed-device
passkey, autofill, and connector OAuth return flow. Production signing material remains in
the existing GitHub `production` environment; this feature introduces no signing secrets or
certificate files in source control.

Native Google connector OAuth on Android uses Google Play Services
`Identity.getAuthorizationClient` (offline server auth code flow) for built-in Google
`auth-code` connectors, sending only the public `GOOGLE_OAUTH_CLIENT_ID` Web client ID to Android
while keeping `GOOGLE_OAUTH_CLIENT_SECRET` and token exchange strictly on the API
(`GET /api/connectors/:connectorSlug/callback?responseMode=json` with empty `redirect_uri`).
For native Google Play Services authorization to succeed on signed devices, register an **Android
OAuth Client ID** in the same Google Cloud Console project as `GOOGLE_OAUTH_CLIENT_ID` with
package name `ai.okou.android` and the production release signing certificate SHA-1 (plus an
optional debug Android OAuth Client ID for `ai.okou.android.debug` and the debug SHA-1 when
testing debug builds). No changes to the Web OAuth Client ID or redirect URIs are required. Android
checks Google Play Services availability locally before requesting native authorization; if Play
Services is unavailable, Android starts Chrome Custom Tabs directly, and if the Android OAuth
Client ID/SHA-1 is not registered for the installed build, Android falls back automatically to a
browser authorization attempt and App Link return flow. Native Google sign-in (`Google One Tap`
via Clerk's `signInWithGoogleOneTap`) shares that same Google Cloud Console project and production
`ai.okou.android` Android OAuth Client ID (paired with Clerk's configured Google One Tap Web client
ID) and falls back automatically to browser OAuth when the native ceremony cannot be presented
locally (including non-GMS devices, devices without a Google account, or unregistered debug builds).

Native Strava connector OAuth on Android uses Strava's public mobile authorization endpoint
(`https://www.strava.com/oauth/mobile/authorize`) when `com.strava` is installed (declared via
`<queries>` in `:feature:connectors`). Android launches `com.strava` with `ACTION_VIEW` and
`FLAG_ACTIVITY_REQUIRE_NON_BROWSER` (API 30+), keeping the registered HTTPS callback
(`https://app.okou.ai/connectors/strava/callback`), confidential client secret, state, and full
granted-scope verification strictly on the API and returning through the existing verified App Link
(`/native/connector-authorization`). When `com.strava` is unavailable or fails to launch, Android
starts or falls back automatically to browser OAuth in Chrome Custom Tabs.

Privileged workspace actions gated by `/api/org/reverification` use Clerk's prebuilt
`Clerk.reverify(ReverificationConfig.Strict)` UI (`ReverificationActivity`,
`exported="false"`), supporting passkeys, biometrics, and other Clerk-configured
verification factors without custom verification dialogs. `:core:auth` shares one
active challenge per workspace owner. Each caller can stop waiting independently.
The last waiter to leave cancels any unfinished challenge.

The app does not receive tokens or credentials from Intent extras or deep-link URIs,
and Intent data never authorizes an account or workspace. `ConnectorAuthorizationCallbackActivity`
(`exported="true"`, `excludeFromRecents="true"`, `noHistory="true"`) accepts only
`https://app.okou.ai/native/connector-authorization` (verified App Link) and
`ai.okou.android://connector-authorization/<attemptId>` (custom-scheme recovery), validates
strictly the opaque `attemptId` UUID (ignoring history launches and malformed or extra
parameters), brings `MainActivity` to front with `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`
to dismiss Chrome Custom Tabs, and wakes receipt verification (`GET /api/connector-accounts/oauth-completions/:attemptId`)
only for a matching active attempt. Notification tap extras delivered to `MainActivity`
are treated strictly as untrusted navigation hints: they are ignored on Recents relaunches
(`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`) and malformed inputs, matched against the active
Clerk session's `userId`, gated on verified Clerk workspace membership before any workspace
switch, and resolved through the authorized workspace's chat list before opening a conversation.
The pinned SDK owns callback state, pending OAuth and authoritative Clerk receipts.
If process death interrupts authentication, retain only SDK-restored session state
and restart login when needed; an incoming URL or notification Intent alone never
authorizes a workspace. There are no general application links or durable cross-restart
notification destinations.

The existing source-manifest and JSON/SARIF guard exempts only the reviewed
`MainActivity` (`MAIN`/`LAUNCHER`), `ConnectorAuthorizationCallbackActivity`
(`https://app.okou.ai/native/connector-authorization` and `ai.okou.android://connector-authorization`),
and `ShareEntryActivity` (`SEND`/`SEND_MULTIPLE`)
entries. `check<Variant>AuthenticationManifest` also checks the actual merged
dependency manifest for debug, release APK and Play AAB builds: exact package-specific Clerk
callback filters, exact connector callback filters, permission-protected Google revocation, profile installer and
FCM (`com.google.android.c2dm.permission.SEND`) entries, debug-only Compose test
activity, no unknown public components, removal of `FirebaseInitProvider`,
`SentryInitProvider` and `SentryPerformanceProvider`, a private
`OkouFirebaseMessagingService`, a private disabled shared-session provider and
no app backup. The `:core:auth` manifest overrides the Clerk API provider's
export setting. Clerk initialization addresses that provider by component name,
so it must remain registered even when sharing is disabled. No Semgrep baseline
is widened.

## Ownership and canonical bootstrap

`ClerkAuthentication` is the application-lifetime SDK adapter. `SessionModel` owns
authorization, the current API resource and its workspace presentation store.
Identity includes API origin, user, Clerk session and workspace. An additional
in-memory generation fences replaced work; it is not persisted as identity.

`:feature:workspace-selection` resolves initial entry after `SessionModel` has
handled any pending chat launch. It keeps a confirmed creation in memory for
the same user and sign-in until a workspace is ready, so retrying activation
can reuse the result while memberships catch up. Rechecking access clears a
creation denial. Resetting the sign-in clears both. The app retains workspace
activation, cache access and retirement.

`SessionRoot` selects the root and passes `SessionEntryState` to the entry page.
The toolbar and Settings open the same chooser with `EntryWorkspaces` and
`WorkspaceSwitch`. The feature scopes row focus to the entry page generation
and switch errors to the target attempted during that menu opening. Entry
and Settings share one sign-out confirmation. The app executes sign-out and
handles feedback for external workspace switches.

A locally restored active SDK session with known permissions for its selected
workspace can display its matching Room chat checkpoint before Clerk refresh
completes. The cache is scoped to the API origin, user, workspace, role and
permissions. Local filtering is available during verification. Workspace API
calls and remote chat actions wait for the server to confirm workspace access.
Recoverable failures keep the workspace in `LoadingWorkspace` (with cached chats
visible when available, or the existing workspace shell loading state when
uncached) and retry in the foreground across Clerk refresh, memberships,
organization verification, and metadata reads. Non-retryable startup failures
return uncached sessions to the entry recovery screen (`Try again` / `Sign out`),
while cached startups keep cached chats and histories readable and fail pending
workspace verification reads so each uncached surface settles into its own quiet
read-error state. Explicit denial (a structured
Clerk `401`/`403` error envelope or a confirmed Okou API `403`/`404` error
envelope) or a changed scope retires the workspace presentation; bare Clerk
proxy/WAF `401`/`403` responses and captive-portal/decode failures are
classified as retryable network failures, and bare Okou API `403`/`404`
responses without an error code do not retire the workspace. When local evidence
is incomplete, startup still checks Clerk before displaying workspace content.

A 409 or incomplete timezone, locale or member memory invokes the existing
idempotent preferences initialization endpoint. Complete preferences enable the
workspace's protected actions, settings and realtime attachment. Ordinary preference
failures leave the authorized list visible and retry initialization in the same
workspace. A change of identity, access loss or required update retires the owner.

The profile and sign-in fallback share `accountClerkTheme`. The profile uses
the Settings background for muted areas and the on-surface color for row
dividers. The fallback keeps the surface variant for muted areas and matches
borders to the page background. Clerk 1.5.3 puts all spare height between
profile action groups and its root cannot scroll.
`NativeAccountProfile` measures localized labels and account text to
keep the overview compact. While Clerk handles Back inside the profile,
give its screens at least the available height. Keep the measured height
as a minimum for non-scrolling forms in short windows. Recheck the layout
metrics and Back handling on SDK upgrades. Remove host sizing when Clerk
supports a scrollable root with fixed section spacing.

The profile's built-in sign-out goes directly to Clerk. The app observes
session loss or replacement through the same authentication state as other
provider changes. This retires the workspace and clears isolated Web data.
Push and notification owners reconcile local bindings and tray entries with
the current session. Only Okou's own sign-out action can attempt authenticated
push unregistration before Clerk revokes the session.

Okou's confirmation targets the current user and Clerk session. After push cleanup,
check that this session is still selected and signed in before passing its ID to
Clerk. An omitted ID signs out every account. Clerk also signs out the entire client
when only one signed-in session remains, even if the supplied ID is stale. If
initialization failed without a session, retry initialization instead.

The waiting screen hides workspace content during the Clerk request. Startup work
continues under its existing owner. A rejected request with the same authorization restores
the originating page and shows localized feedback. Losing access retires the
workspace immediately while the sign-out continues for the same Clerk session.
When Clerk clears or replaces that session, the app ends the wait and retires
any former workspace.

There is no backend schema or migration. Existing server initialization can fill
missing preference/default-executor metadata and create missing member memory and
its existing proactive workflows. It does not replace existing memory content.
Clerk alone persists encrypted authentication/device credentials through its
Android Keystore owner. Credentials never enter appearance DataStore or content
caches. The [composer journal](README.md#composer-draft-continuity) retains drafts
in private app storage under their API origin, account and workspace.

`MemberPreferencesModel` belongs to that presentation store and owns canonical
preferences, pending selections and save/refresh/error state. Palette and locale
updates send only selected fields through the existing preferences API. Local
appearance stays in DataStore. A missing palette displays Default without a
write; a saved locale outside `supportedLocales` displays English as on Web.
Native app-locales APIs project the current workspace's language and return to
system language without a workspace. AppCompat manages the app's locales on
APIs 28–32 and delegates to the platform on API 33+. Locale recreation retains
the session, editing and navigation owners. Server bootstrap restores canonical
preferences on a new owner. No separate member-preference cache or durable
draft store is introduced.

Preferences refresh on foreground without replacing those owners. Automatic
refresh preserves unconfirmed selections after failed saves, including a resume
caused by locale recreation; explicit refresh reads back the canonical result.
A business read rejected with HTTP 401 can renew its credential and retry once
within the same workspace; a write rejected with HTTP 401 and
`X-Okou-Session-Token-Expired: 1` (proving the API rejected the expired bearer
before running the route handler) likewise renews its credential and retries
once, while write 401s without that header are never replayed. If a request
still fails with HTTP 401 after transport handling, the active workspace stays
open while `SessionModel` runs a single-flight authoritative check against Clerk
and `/api/org`, retiring only when session loss, membership removal, or a
confirmed API `403`/`404` error envelope is observed. Resource-level `403`/`404`
responses on business surfaces stay local to their owning feature. Explicit
access loss and required updates retain their own screens.
Member preference and default-model reads keep the last confirmed values and
retry twice at three-second intervals on recoverable failures.

Signing out or changing account/workspace closes API resources, cancels pending
work and clears the old presentation store before another owner can be published.
`SessionModel` creates one `WorkspaceCredentials` provider in `:core:auth` per
workspace owner. It supplies the expected session, the cached-access gate and a
check of the captured generation and authorization snapshot. The provider checks
that authorization across token reads, renewal and reverification so late results
cannot authorize a replacement. Healthy requests use the SDK's cache and refresh
policy. Concurrent rejections serialize renewal and reuse a credential already
replaced by Clerk. Push registration uses separate session credentials that
survive workspace switches.

## Verification

Run `bash android/scripts/check.sh`, instrumentation assembly and release assembly.
Host tests in `:feature:account` cover sign-in and registration (`NativeAuthenticationTest`,
`NativeAuthModelTest`, `ClerkNativeAuthServiceTest`), profile layout and nested Back
(`NativeAccountProfileTest`) and result mapping (`SessionReverificationTest`).
The app's APK unit tests depend directly on Clerk UI to verify packaged locales
in `LocalizedResourcesTest`. App tests also cover Settings entry and dismissal,
sign-in to workspace transitions, recreation,
list first display and cached rows with held startup responses,
canonical initialization/write conditions,
membership/access changes, replacement, failed/retried bootstrap, late token/API
completion, native first display and Activity recreation. Test authentication and
the test Application/runner live only in test source sets; production has no bypass.
The existing native device suite exercises the real Activity with an explicitly
injected test workspace.

CI emulator tests exercise native controls, configuration/app-language changes,
system bars and retained editing with test-only authentication/API fixtures.
Keep that evidence distinct from live provider registration, OAuth/passkeys and
process-death acceptance. A successful build or fixture-backed test does not
establish that an external instance is configured. Provider setup above describes
those deployment requirements, rather than an additional physical-device CI gate.
