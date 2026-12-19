# Authentication Setup and Workspace Sessions

Android uses the official Clerk Android API and UI. A signed-out launch opens
the native Compose `AuthView`, following the iOS root presentation contract.
Clerk renders enabled methods for email, codes, passwords, signup, legal steps,
extra verification and passkeys. Provider OAuth, including Google, uses the SDK's
system-browser session. First-party credentials are entered in native controls.

The platform launch window briefly covers SDK initialization. The first native
frame shows the shared brand if restoration is still pending. Initialization
errors expose a localized retry. An authenticated user without an active workspace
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
browser authorization attempt and App Link return flow.

Native provider-app connector OAuth on Android also supports **Strava** (`com.strava`) and
**Dropbox** (`com.dropbox.android`) without bundling third-party OAuth SDKs, embedding provider
`client_secret`s, or adding new exported Activities (package visibility is declared via `<queries>`
in `feature/connectors/src/main/AndroidManifest.xml`):

- **Strava**: When `com.strava` resolves `https://www.strava.com/oauth/mobile/authorize`, Android
  negotiates `nativeAppAuthorization: "android"`, launches the Strava app via an explicit
  `com.strava` Intent (`FLAG_ACTIVITY_REQUIRE_NON_BROWSER` on API 30+), enforces full granted
  scopes on the API callback, and returns through the existing verified App Link
  (`/native/connector-authorization?attemptId=...&platform=android`). No additional Strava console
  setup is required.
- **Dropbox**: Set the public build property `-Pokou.dropboxAppKey=<key>` (or environment variable
  `OKOU_DROPBOX_APP_KEY`) to the target API environment's public Dropbox OAuth client ID (matching
  iOS `OKOU_DROPBOX_APP_KEY`; never embed the client secret). When configured, `app/build.gradle.kts`
  adds a single `db-<key>` `<intent-filter>` (`ACTION_VIEW` + `DEFAULT` + `BROWSABLE`) onto the
  existing `ConnectorAuthorizationCallbackActivity` so Android 13+ (`targetSdk = 37`) allows
  Dropbox's explicit return Intent, and `check<Variant>AuthenticationManifest` audits that exact
  scheme fail-closed. When the configured scheme is registered and `com.dropbox.android` uniquely
  resolves `com.dropbox.android.AUTHENTICATE_V2` with Dropbox's production signing certificate
  SHA-256 (excluding `"Android Debug"` and multi-signer APKs), Android sends `nativeAppClientId`
  alongside `nativeAppAuthorization: "android"`, negotiates server-owned PKCE (`S256`) only when
  `nativeAppClientId` matches the API's Dropbox client ID, and launches `AUTHENTICATE_V2` with
  `AUTH_STATE=oauth2code:<code_challenge>:S256:offline[:<scope>]` targeting
  `ConnectorAuthorizationCallbackActivity`. On return, `ConnectorAuthorizationCallbackActivity`
  validates the `db-<key>` scheme and PKCE `oauth2code:` code marker (rejecting history launches
  and legacy implicit `oauth2:` access tokens), strips Dropbox extras immediately, hands the code
  to the process-local `DropboxAuthorizationReturnInbox`, and brings `MainActivity` to the front
  (`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`). `MainActivity`
  drains the inbox synchronously in `onNewIntent` and before `super.onResume()` (ahead of
  `ON_RESUME` observers and `foregroundChanged(true)`), verifies the active attempt's
  `AUTH_STATE` in constant time, and exchanges the code on the API
  (`GET /api/connectors/dropbox/callback?responseMode=json`, omitting `redirect_uri` on
  `POST https://api.dropboxapi.com/oauth2/token`) before confirming via the authenticated receipt.
  Backing out of Dropbox returns cleanly to the retryable panel without auto-opening a browser. An
  absent or mismatched `OKOU_DROPBOX_APP_KEY` keeps the standard Chrome Custom Tab HTTPS browser
  flow without registering any `db-*` scheme.
- When Strava or Dropbox is absent, unconfigured, unverified, or fails to launch at runtime,
  Android starts a standard Chrome Custom Tab OAuth attempt. Live installed-app round-trips on a
  signed release APK remain a physical-device acceptance check separate from fixture-backed CI.

Privileged workspace actions gated by `/api/org/reverification` use Clerk's prebuilt
`Clerk.reverify(ReverificationConfig.Strict)` UI (`ReverificationActivity`,
`exported="false"`), supporting passkeys, biometrics, and other Clerk-configured
verification factors without custom verification dialogs. Concurrent callers in the
same workspace share one active reverification challenge via `SessionReverification`.

The app does not receive OAuth tokens or credentials from Intent extras or deep-link URIs,
and Intent data alone never authorizes an account or workspace. `ConnectorAuthorizationCallbackActivity`
(`exported="true"`, `excludeFromRecents="true"`, `noHistory="true"`) accepts only
`https://app.okou.ai/native/connector-authorization` (verified App Link),
`ai.okou.android://connector-authorization/<attemptId>` (custom-scheme recovery), and (only when
`OKOU_DROPBOX_APP_KEY` is configured at build time) `db-<key>` Dropbox PKCE returns. For browser
and Strava returns, it validates strictly the opaque `attemptId` UUID (ignoring history launches
and malformed or extra parameters), brings `MainActivity` to front with
`FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP` to dismiss Chrome Custom Tabs, and wakes
receipt verification (`GET /api/connector-accounts/oauth-completions/:attemptId`) only for a
matching active attempt. For configured Dropbox native PKCE returns, it accepts only the
single-use `oauth2code:` authorization code matching the configured `db-<key>` scheme (rejecting
history launches, wrong schemes, and legacy implicit `oauth2:` tokens), strips the extras
immediately, places the return in the process-local inbox, and brings `MainActivity` to front for
constant-time `AUTH_STATE` verification, server-side token exchange, and authenticated receipt
confirmation. Notification tap extras delivered to `MainActivity`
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
dependency manifest during debug/release assembly: exact package-specific Clerk
callback filters, exact connector callback filters, permission-protected Google revocation, profile installer and
FCM (`com.google.android.c2dm.permission.SEND`) entries, debug-only Compose test
activity, no unknown public components, removal of `FirebaseInitProvider`,
`SentryInitProvider` and `SentryPerformanceProvider`, a private
`OkouFirebaseMessagingService`, a private disabled shared-session provider and
no app backup. Clerk initialization addresses that provider by component name,
so it must remain registered even when sharing is disabled. No Semgrep baseline
is widened.

## Ownership and canonical bootstrap

`ClerkAuthentication` is the application-lifetime SDK adapter. `SessionModel` owns
authorization, the current API resource and its workspace presentation store.
Identity includes API origin, user, Clerk session and workspace. An additional
in-memory generation fences replaced work; it is not persisted as identity.

A locally restored active SDK session with known permissions for its selected
workspace can display its matching Room chat checkpoint before Clerk refresh
completes. The cache is scoped to the API origin, user, workspace, role and
permissions. Local filtering is available during verification. Workspace API
calls and remote chat actions wait for the server to confirm workspace access.
Recoverable failures keep the cached list visible and retry while the app is
active. Explicit denial or a changed scope retires the cached presentation.
When local evidence is incomplete, startup still checks Clerk before displaying
workspace content.

A 409 or incomplete timezone, locale or member memory invokes the existing
idempotent preferences initialization endpoint. Complete preferences enable the
workspace's protected actions, settings and realtime attachment. Ordinary preference
failures leave the authorized list visible and retry initialization in the same
workspace. A change of identity, access loss or required update retires the owner.

After the user confirms sign-out, the waiting screen hides workspace content
during the Clerk request. A rejected request with the same authorization restores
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
system language without a workspace. AppCompat supports Android 24–32 and the
platform handles Android 33+. Locale recreation retains the session, editing and
navigation owners. Server bootstrap restores canonical preferences on a new owner;
no separate member-preference cache or durable draft store is introduced.

Preferences refresh on foreground without replacing those owners. Automatic
refresh preserves unconfirmed selections after failed saves, including a resume
caused by locale recreation; explicit refresh reads back the canonical result.
A business read rejected with HTTP 401 can renew its credential and retry once
within the same workspace. If the API still rejects it, the app shows workspace
recovery. Explicit access loss and required updates retain their own screens.
Member preference and default-model reads keep the last confirmed values and
retry twice at three-second intervals on recoverable failures.

Signing out or changing account/workspace closes API resources, cancels pending
work and clears the old presentation store before another owner can be published.
Both before and after token acquisition, the captured identity and generation must
still match. Non-cooperative late completion cannot publish into a replacement.
Healthy requests use the SDK's cache and refresh policy. Concurrent read
rejections serialize credential renewal and reuse the replacement from Clerk.

## Verification

Run `bash android/scripts/check.sh`, instrumentation assembly and release assembly.
Host tests cover list first display and cached rows with held startup responses,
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
