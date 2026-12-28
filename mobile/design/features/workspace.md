# Workspace entry and access

Use the [full-screen entry
layout](../shared/layout-and-navigation.md#full-screen-entry-screens) for
branded sign-in, workspace preparation/selection, empty-access, access recovery,
and sign-out screens: one layout, with the wordmark at the top leading edge and
the content leading-aligned at the readable width. The Inbox header, with its
workspace switcher, is defined in [Inbox](inbox.md#home-toolbar).

## Sign-in

Both Android and iOS use the first-party native one-way-in sign-in flow so
signing in and creating an account start from one screen, falling back to the
sign-in SDK's prebuilt view only for flows the native steps do not cover:

- **Entry screen:** Top bar holds the `76`-unit OKOU wordmark at the leading
  edge. Below it, center the `64`-unit amber Okou logomark over
  `Welcome to Okou` (`Title` SemiBold) and `Log in or create your account.`
  (`Subheadline` muted).
- **Methods:** Stack full-width neutral provider buttons (tonal on Android,
  hairline card outline on iOS: `Continue with Apple`, `Continue with Google`,
  `Continue with Microsoft`, `Continue with Slack`, showing only providers
  enabled by the auth environment
  with centered titles and provider marks), an `or` hairline separator when
  providers are present, a single `Email address` field, and the amber primary
  `Continue` button (`Please wait…` with spinner while working). Email
  submission transfers seamlessly between existing-account sign-in and new
  sign-up.
- **Feedback and legal:** Show inline failures below actions with a `16`-unit
  `circle-alert` in `Error` and `Footnote` copy (`Sign-in didn’t finish. Try
  again.` fallback). Below actions, show centered `By continuing, you agree to
  Okou’s` over underlined `Terms of Service` and `Privacy Policy` links whenever
  HTTPS URLs are configured. On Android, show `Couldn’t open a browser.` below
  the links if launch fails. Clear that message when a link opens.
- **Follow-up steps:** Each follow-up step renders leading-aligned under a
  centered `60`-unit wordmark with a leading back button (disabled while
  working):
  - `Check your email`: `"Enter the verification code we sent to <email>."`,
    `Change email`, `Verification code` (`6-digit code` numeric one-time code),
    `Verify and continue`, optional `Use password instead` when supported, and
    `Resend code` / `Resend code in Ns` (`30s` cooldown).
  - `Enter your password`: email subtitle, `Password` secure field, `Log in`,
    and `Forgot password or use another method?` opening the SDK fallback flow.
  - `A little about you`: `"Complete your account details to continue."` showing
    only the fields required to complete sign-up (`First name`, `Last name`,
    `Username`, `Create a password`, and `I agree to the Terms of Service and
    Privacy Policy` switch with legal links) and `Continue`.
  - `One more step`: `"Your account needs an additional verification step.
    Continue to finish securely."` with primary `Continue securely` opening the
    sign-in SDK's combined authentication screen (`76`-unit wordmark, prefilled
    email, themed with Okou tokens).

### Platform differences (Sign-in)

- **Android:**
  - `Continue with Google` uses native Google One Tap (Credential Manager) when
    configured, falling back automatically to browser / Custom Tabs OAuth if the
    native ceremony cannot be presented locally (while returning quietly to
    sign-in when the user cancels); Apple, Microsoft, and Slack authenticate
    through browser / Custom Tabs OAuth. Follow-up steps use `arrow-left` back
    aligned to the page edge.
  - The SDK fallback opens full-screen inside the bounded safe window (`440dp`
    readable column plus entry insets, accounting for the SDK's `18dp` side
    padding), mapping `FieldFill`, `OnSurface`, `PrimaryAction` /
    `OnPrimaryAction`, and `Error`, keeping native Google One Tap enabled by
    default on the fallback view, preserving step and focus
    across IME changes, and letting Back dismiss the keyboard before stepping
    back.
- **iOS:**
  - `Continue with Apple` uses native Sign in with Apple; Google, Microsoft, and
    Slack use a system browser authentication session. Follow-up steps use
    `chevron-left` back.
  - The SDK fallback presents as a dismissible modal sheet themed with Okou
    tokens and the `76pt` wordmark.
  - If sign-in initialization fails without a session, shows the `Unable to sign
    in` full-screen entry error (`52pt` `user-round-x` mark, `"Sign-in could not
    be loaded. Please try again."` or error message, primary `Try again`, and
    secondary `Open Okou on the web`).

## Restore or select a workspace

Both platforms restore the signed-in session during launch (Android renders the
centered `56dp` textured loading mark on `Background` with TalkBack `Restoring
your session…` and no wordmark or delay; iOS renders the wordmark entry layout
with `Restoring your session…` immediately) and auto-resolve an active workspace
whenever unambiguous: show the picker whenever pending invitations exist;
otherwise auto-select a sole membership, or auto-create and activate the
localized default workspace (`My Workspace`) when creation is permitted
(converging cleanly if another device creates it concurrently).

On Android, a chat opened from a notification, shortcut or widget takes
precedence over automatic entry. Keep the latest chat while Android retries
the initial membership or invitation read. Once access is confirmed, start
switching without waiting for invitations. Keep the picker hidden during the switch.
If the user picks another chat in that workspace, finish the switch once and
open only the latest chat. If the first membership list excludes the target,
access is lost during the switch, or activation fails, report the failure once
and show the picker when the entry reads finish. Even after the user dismisses
the error, wait for an explicit choice before selecting or creating a workspace.
A new system share cancels the pending chat and resumes normal workspace entry.

If a chat targets a workspace Android is already selecting on startup or
through the picker or switcher, keep that selection in progress. Open the latest
chat on success. On failure, keep the existing inline error and wait for a new
user action before trying again.

| Condition                          | Screen and behavior (Android full lifecycle; see iOS notes below)                                                                                                                                                                                                                                                                                                                                                                  |
| ---------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| App launch                         | Use platform splash/launch screen for brief startup. Restore the signed-in account and renew the session in the background. If initialization fails without a session, show primary `Try again`. Route to sign-in when authentication is required. While restoring, Android renders the centered `56dp` textured loading mark (TalkBack `Restoring your session…`), while iOS renders the wordmark entry screen with `Restoring your session…`. |
| Active workspace restored          | Apply local appearance and resume the last destination with scoped persisted data while verifying access and syncing in the background.                                                                                                                                                                                                                                                                                            |
| Signed in, no active workspace     | Show `Preparing workspace…` (Android) or `Loading workspaces…` (iOS) and read memberships, pending invitations, and workspace creation eligibility. Always show the picker if pending invitations exist; otherwise auto-select a sole membership, or auto-create and activate the localized default workspace (`My Workspace`) when creation is permitted (converging cleanly if another device creates it concurrently). Otherwise show the picker or empty-access screen. |
| Pick, join, or create              | Show pending invitations (`Join <name>`) above accessible workspaces, with `Create workspace` (Android, when permitted) and `Sign out` below. Tapping an invitation joins and activates it; tapping a workspace opens it; tapping `Create workspace` creates and activates one. Block duplicate submission while the session settles; on failure return to the picker, place the error below actions, and restore focus to the attempted row. |
| Confirmed empty membership         | On Android, when initial creation is unavailable, fails, or follows access removal / manual check, show `No workspace access yet` with filled `Create workspace` (when permitted), tonal `Check workspaces`, and `Sign out`. On iOS, show `You need a workspace invitation to continue.` with `Refresh workspaces` and `Sign out`.                                                                                                   |
| Membership read failure            | On Android, while no workspace is active, use [shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries); show `Couldn’t load your session or workspace` (plus `Trying again automatically. Check your connection.` while the read retries) and `Sign out` on the third consecutive recoverable failure (continuing retries) or immediately on terminal failure. On iOS, show an inline load-error row with retry above `Sign out`. |
| Confirmed loss of workspace access | Clear affected content and caches on confirmation. On Android, show `Workspace access lost` with `Check access` and `Sign in again`, keeping other authorized workspaces accessible when selected.                                                                                                                                                                                                                                  |

In the full-screen workspace picker, each invitation and workspace is its own
neutral button in the sign-in provider style (`TonalFill` on Android, hairline
card outline on iOS; `14`-unit corners, `>= 52` high, `16 × 12` padding, `12`
apart). Workspace rows show the `32`-unit rounded-square workspace logo, `12`
gap, wrapping `Body` medium name, and a trailing `16` `chevron-right` in
`OnSurfaceVariant`. Invitation rows read `Join <name>` with no trailing chevron
(showing the `32dp` logo on Android, and text-only on iOS; amber marks only a
primary commit). Under the title, `Continue with one of your workspaces.` says
what the list is for. Invitations and workspaces are one stack with no group
titles: `Join` already tells them apart.

### Platform differences (Restore or select a workspace)

- **Android:**
  - Entry actions stack full width, `12dp` apart, below the rows: the filled
    amber button only for the page's primary commit (`Create workspace` on the
    empty-access screen, initialization-failure `Try again`, or the required
    update's commit) and neutral tonal buttons for the rest
    (`Check workspaces`, `Check access`, `Create workspace` beside existing
    workspaces, `Sign out`, `Sign in again`).
  - Under the actions, both progress (`Checking workspaces…`) and workspace-entry
    failures read in `bodyMedium` `OnSurfaceVariant` with no icon. Both are
    polite live regions, and neither moves the buttons above them. The error page
    carries a round `user-round-x` mark and, while the read is retried, `Trying
    again automatically. Check your connection.`
- **iOS:**
  - Uses heading `Choose a workspace` over `Continue with one of your
    workspaces.`, `Loading workspaces…` while memberships load, `You need a
    workspace invitation to continue.` with `Refresh workspaces` when confirmed
    empty (no in-app `Create workspace` button), an inline load-error row with
    retry on failure, and secondary `Sign out` at the bottom.

## Cold-start entry and readiness

Once local recovery identifies the account and active workspace, show workspace
navigation immediately while access verification and initialization complete in
the background. Render matching cached content right away (or use the
[platform-delayed skeleton](../shared/state-and-feedback.md#skeleton-and-progress-geometry)—`250ms`
on Android, `100ms` for iOS chat first loads—when uncached), and wait for
confirmed emptiness before showing
empty states. Keep `Sign out` reachable if startup hits an interrupted session
or terminal preparation failure.

On Android, every workspace surface participates in cold-start readiness:

| Entry                           | Behavior during workspace preparation (Android)                                                                                                                                                                                        |
| ------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Workspace search hub & catalogs | Open immediately from the Home search pill (`All` shows local matches; `Artifacts`, `Workflows`, `Connectors`, `Computers` show cache or skeleton). Keep `New`, connect, authorize, and export controls disabled in place until ready. |
| Settings & subpages             | Open immediately; remote writes and account switching wait for readiness.                                                                                                                                                              |
| Switch workspace & New project  | Open their menu or dialog and allow typing; submission waits for readiness.                                                                                                                                                            |
| New chat & system share         | Open immediately with an editable composer. System shares during startup populate shared text and locally staged attachments right away and start remote uploads once access confirms.                                                 |
| Existing chat                   | Cached rows open immediately with local history (or skeleton) and an editable composer on the first frame.                                                                                                                             |
| For You                         | Leads the list from the first frame and loads its feed independently.                                                                                                                                                                  |

On Android, in New and existing chats, keep `Send` disabled in place during
preparation; enable `+` as soon as at least one `Add to chat` entry meets its
prerequisites (disabling unready items in place, or keeping `+` disabled when
none are ready). Preserve route, scroll, draft, focus, cursor, and keyboard when
readiness settles, and send only on explicit user action. System shares received
while signed out or picking a workspace stay pending in memory until entering an
active workspace in the same session, and discard on sign-out, access loss, or
process exit.

On iOS, the workspace root mounts the restored sidebar once local identity and
the sidebar's cached chats, Projects, and disclosure baseline are restored,
while refreshing memberships, chat list, unread status, and workspace resources
asynchronously in the background.

## Workspace identity and switching

Reuse one workspace logo identity across the Inbox header switcher, the switcher
menu, the post-sign-in picker, and Settings (personal space is a workspace):

- Draw the workspace logo as a rounded square whose corners are a quarter of its
  size (people stay round). Center-crop uploaded artwork to that frame, showing
  the neutral `state-hover` tile while it loads or until the workspace itself is
  known (never the default mark first). A loaded upload has
  no tile behind it, so transparent artwork sits on the surface. An upload that
  fails to load falls back to the workspace's own default mark.
- Without uploaded artwork, deterministically pick one of the 8 brand textures
  by hashing the workspace ID with FNV-1a (constant across light and dark).
- Clip the `28`-unit logo to a circle inside the Inbox header switcher control,
  and show it as a `28`-unit rounded square inside the switcher menu.

### Platform differences (Workspace identity and switching)

- **Android:**
  - **Monogram overlay:** Overlays the first letter, digit, or written character
    on default textures (skipping leading emoji/symbols; texture alone for
    generated/unusable names), sized per
    [typography exceptions](../shared/foundations.md#registered-typography-exceptions)
    (`44%` diameter for wide glyphs, `50%` otherwise, SemiBold `0sp` tracking).
  - **Inbox header switcher:** Concentric `28dp` circular logo in a `48dp` flat
    [floating circle](../shared/components.md#floating-controls) beside the
    `titleMedium` workspace name as one pill control (`2dp` focus outline offset
    `2dp` outward, ripple clipped to the pill, accessible name
    `Switch workspace, <name>`).
  - **Switcher menu:** Anchored menu with `48dp` rows (`28dp` logo, name `12dp`
    after it, check on the current workspace) that refreshes memberships,
    pending invitations, and creation eligibility on open. Order: workspaces,
    separator, pending invitations (`Join`), separator, `Create workspace`
    (`plus` on the logos' axis, when permitted). Keep workspace names neutral.
    Use a workspace accent for the enabled `Join` label that maintains at least
    `4.5:1` contrast under the whole row's ripple. A spinner takes the trailing
    slot of the row being opened, and the menu stays open until it settles.
  - **Outcomes:** Confirming a switch, join, or creation updates avatar, list,
    search, and appearance together and moves focus to the header switcher.
    Failure keeps the original workspace and the menu open with the message
    under its rows (`Couldn’t switch to this workspace.`, `Couldn’t join this
    workspace.`, or `Couldn’t create a workspace.`). Switching back restores
    that workspace's scoped view and draft.
- **iOS:**
  - **Default mark:** Currently draws the FNV-1a workspace texture alone without
    a monogram initial.
  - **Sidebar header switcher:** Circular `44pt` Liquid Glass control holding
    the circular `28pt` logo (`Workspace: <name>` accessible label), with the
    workspace name beside it fading out as rows scroll under the `.soft` top
    blur.
  - **Switcher menu:** Native inline-picker menu listing confirmed workspace
    memberships with their `28pt` rounded-square logos and a system checkmark on
    the active workspace (no inline pending invitations or `Create workspace` in
    the header menu). Switch failures surface in the root `"Unable to update
    account"` alert.

## Sensitive actions

Before granting sensitive access or connecting an account, check whether the
workspace requires session reverification (Team workspaces with the policy
enabled require a challenge after ten minutes). Present the sign-in SDK's
prebuilt native reverification flow (supporting passkeys, biometrics, and
configured factors) rather than a custom code dialog. Share one active challenge
across concurrent requests in the same workspace and refresh the session
credential on completion. Cancelling, backgrounding, switching workspaces, or
failing verification leaves access unchanged and returns initiating controls to
idle without stalling. Revocation stays available.

## Sign out and reauthenticate

Confirm `Sign out` from the Settings overview or workspace entry using the
[shared confirmation
dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
(`"Sign out of Okou?"` with destructive `Sign out` and `Cancel`). Cancel
restores focus to the trigger. Confirming signs out only the current account on
this device.

- **Android:**
  - Confirmation body copy: `"Only the current account will be signed out on
    this device. Drafts stay with this account."`
  - Show progress in the entry layout and block duplicates. Keep drafts scoped
    to their original account. Open the remaining account's workspace flow if
    the provider selects one, otherwise return to sign-in. If sign-out fails and
    the session remains active, return to the initiating page with inline error
    feedback. Keep any pending workspace access check running so Settings
    becomes usable when verification completes.
  - Signing out during initial entry cancels the pending chat. While sign-out
    is pending, skip automatic workspace selection and creation. If sign-out
    fails, show the workspace choices and the error once the entry read finishes.
  - Inside the [native account profile](settings.md#account-and-security), the
    sign-in SDK handles its own sign-out, account switching, and deletion
    prompts. When the
    active session ends or changes, close the previous profile and workspace and
    show sign-in or the new account's workspace flow.
- **iOS:**
  - Confirmation body copy: `"You’ll need to sign in again to see your chats on
    this device."`
  - Single active account on device; confirming clears workspace caches and
    returns to sign-in. Sign-out failure from Settings dismisses Settings and
    surfaces in the root `"Unable to update account"` alert; failure from the
    workspace picker displays inline on the picker.

## Verification

- Verify the first-party native one-way-in sign-in flow on both Android and iOS:
  `76`-unit wordmark, `64`-unit amber mark, `Welcome to Okou` / `Log in or
  create your account.`, enabled social provider buttons, `or` hairline, email
  submission transferring cleanly between sign-in and sign-up, `Check your
  email` 6-digit code + `30s` resend timer, `Enter your password`, `A little
  about you`, `One more step` -> `Continue securely` SDK fallback, inline
  `circle-alert` errors, and `Terms of Service` / `Privacy Policy` links.
  On Android, try each link with no browser and again with a browser. Check
  that the inline feedback clears and the email stays in place.
- Verify the workspace picker's provider-style rows, first sign-in auto-creation
  (including concurrent race convergence), invitation-first picker routing,
  workspace logo rounded-square `1/4` radius and neutral loading placeholder,
  and Team sensitive-action reverification in light/dark themes and large text.
- On Android, open two different chats in the same workspace during startup.
  Verify the latest chat opens without flashing the picker. Check failure
  recovery and sharing while the switch is pending.
- On Android: verify native Google One Tap sign-in (with automatic browser OAuth
  fallback on local unavailability and quiet cancellation) and browser OAuth for
  other providers, multi-account sign-out retention and account switching in
  the sign-in SDK's native profile, cold-start responsiveness across Workspace
  Search,
  Settings, New Chat, cached existing chats, and incoming system shares before
  readiness settles, header switcher inline pending invitations / `Create
  workspace` / inline errors, `Workspace access lost` cache clearing, and
  ongoing backoff on membership failures at compact height and `200%` font
  scale.
- On iOS: verify native Sign in with Apple and browser OAuth for other
  providers, dismissible SDK fallback sheet, `Unable to sign in` error screen
  (`Try again` / `Open Okou on the web`), `Choose a workspace` empty/retry
  states, Sidebar header workspace name fade on scroll, confirmed-membership
  menu switching, and root `"Unable to update account"` failure alert.
