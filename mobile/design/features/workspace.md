# Workspace entry and access

Use the [full-screen entry layout](../shared/layout-and-navigation.md#full-screen-entry-screens)
for workspace preparation, selection, access recovery and sign-out.

## Sign-in

Start sign-in and account creation on the same screen. Place the `76`-unit
OKOU wordmark at the top leading edge. Center the `64`-unit amber logomark
above `Welcome to Okou` and `Log in or create your account.`

- Stack enabled provider buttons in order, with centered labels and marks.
  Use neutral tonal buttons on Android and hairline outlines on iOS.
  Use `Continue with Apple`, `Continue with Google`, `Continue with Microsoft`
  and `Continue with Slack`. Separate them from `Email address` with an `or`
  hairline only when providers are available.
- `Continue` takes the email to sign-in or sign-up as appropriate. Show
  `Please wait…` with a spinner while working. Put inline failures below
  the actions with `circle-alert` in `Error` and Footnote copy, falling back
  to `Sign-in didn’t finish. Try again.`
- When secure legal links are available, center `By continuing, you agree to
  Okou’s` above underlined `Terms of Service` and `Privacy Policy`. On Android
  show `Couldn’t open a browser.` beneath them on failure and clear it when
  a link opens.

Center the `60`-unit wordmark above leading-aligned follow-up steps. Disable
the leading Back action while working.

| Step | Content and actions |
| --- | --- |
| `Check your email` | `Enter the verification code we sent to <email>.` Show `Change email`, a numeric `Verification code` field (`6-digit code`), `Verify and continue` and `Use password instead` when available. Show `Resend code in Ns` for 30 seconds before `Resend code`. |
| `Enter your password` | Show the email, secure `Password` field and `Log in`. `Forgot password or use another method?` opens full account recovery. |
| `A little about you` | `Complete your account details to continue.` Ask only for required fields from `First name`, `Last name`, `Username`, `Create a password` and `I agree to the Terms of Service and Privacy Policy` with legal links. End with `Continue`. |
| `One more step` | `Your account needs an additional verification step. Continue to finish securely.` Use `Continue securely` to open the full sign-in flow with the email filled in. |

**Android** uses native Google sign-in when available and a browser otherwise
or for other providers. Cancellation quietly returns to sign-in. Present
additional authentication full screen with the `76`-unit wordmark. Preserve
the step and focus across keyboard changes. Back closes the keyboard first.

**iOS** uses native Sign in with Apple and system browser sessions for other
providers. Present additional authentication in a dismissible sheet with
the `76`-unit wordmark.

## Restore or select a workspace

On launch restore the session immediately. Android shows the centered
`56dp` textured mark without a wordmark and announces `Restoring your session…`.
During restoration, iOS centers the wordmark, spinner and the same message
horizontally in the window, with the wordmark at the top. If authentication
is required, open sign-in. On initialization failure offer `Try again`. On iOS
show `Unable to sign in`, the error or `Sign-in could not be loaded. Please
try again.`, and `Open Okou on the web`.

1. With a restored workspace, resume its [last destination](#cold-start-entry-and-readiness).
2. Otherwise show `Preparing workspace…` on Android or `Loading workspaces…`
   on iOS. Pending invitations always bring up the picker. Without invitations,
   open the sole membership or show the picker for multiple memberships.
3. For a first workspace, create and activate the localized `My Workspace`
   when permitted. Reuse an existing workspace if one has just been created.
   When no membership is available, show [access recovery](#access-recovery).

### Workspace picker

Show `Choose a workspace` over `Continue with one of your workspaces.`
Stack neutral provider-style buttons, tonal on Android and outlined on iOS,
`12` apart without group headings.

- List `Join <name>` invitations first without a chevron. Android includes
  a logo. Joining opens the workspace.
- Follow with accessible workspaces. Use a `32`-unit logo, `12` gap, wrapping
  Body Medium name and trailing `chevron-right`. Selecting a row opens it.
- Offer `Create workspace` on Android when permitted, then `Sign out`.
  Prevent duplicate submissions. On failure stay in the picker with the error
  below the actions and return focus to the attempted row.

### Access recovery

Keep `Sign out` reachable. Follow [read recovery](../shared/state-and-feedback.md#automatic-retries).
Clear affected content on confirmed access loss. Other authorized workspaces
remain available.

| State | Android | iOS |
| --- | --- | --- |
| No membership | `No workspace access yet` with primary `Create workspace` when allowed and `Check workspaces` | `You need a workspace invitation to continue.` and `Refresh workspaces` |
| Unable to read memberships | `Couldn’t load your session or workspace` after three recoverable failures or immediately on a terminal one, with primary `Try again` above `Sign out`. While retrying add `Trying again automatically. Check your connection.` | Inline load error with retry above `Sign out` |

On Android, `Workspace access lost` offers `Check access` and `Sign in again`.
After access loss, a failed creation or a manual check, let the user decide
whether to create a workspace. Announce `Checking workspaces…` and inline
errors politely below the actions without moving them.

## Cold-start entry and readiness

Once the account and workspace are known, apply their appearance and open
navigation with [available content](../shared/state-and-feedback.md#content-reads).
Keep the last route, reading position, draft, cursor, focus and keyboard
when access is confirmed. Restore the iOS sidebar with its chats, Projects
and disclosure state together.

- Open [Search](workspace-search.md), Settings, the switcher and the
  [Project form](projects.md#project-form) during preparation. Show local
  matches and allow typing. Keep creation, connection, authorization,
  export, account changes and other remote actions disabled until ready.
- Open new and existing chats with an editable [composer](composer.md#input-layout).
  Enable `+` as soon as any `Add to chat` option is available. Keep unavailable
  options and `Send` disabled in place. Sending always requires user action.
- **Android chat entry** from a notification, widget or shortcut takes
  priority over automatic selection. Open the latest requested chat once
  access is confirmed, without flashing the picker. If access or activation
  fails, show the error once and wait for an explicit workspace choice, even
  after dismissal. Signing out or a new system share cancels the pending chat.
- **Android system shares** wait for an active workspace in this session.
  Show shared text and attachments in the composer immediately on entry.
  Upload only after access is confirmed. Discard a pending share on sign-out,
  access loss or leaving the session.

## Workspace identity and switching

Use one logo across the [Inbox header](inbox.md#home-toolbar), picker, menu
and Settings. Personal spaces follow the same rules. Use a rounded square
with a quarter-width radius. The `28`-unit menu logo becomes circular in
the header.

Center-crop artwork. Show a neutral `state-hover` tile until the workspace or
upload is known, then let transparency show the page. For a missing or failed
upload, use the workspace’s stable choice of eight brand textures across
themes. Android adds a monogram (`SemiBold` `600`, `0` tracking, sized at `44%`
of diameter for wide glyphs and `50%` otherwise)
from the first written character or digit, skipping leading symbols and emoji.
Use texture alone for generated or unusable names and on iOS.

Switching updates the logo, list, search and appearance together. Returning
restores that workspace’s view and draft. A failed switch keeps the original
workspace.

- **Android** combines the logo and name into one pill (`Switch workspace,
  <name>`). Refresh the anchored menu on open. List workspaces with a check
  on the active one, then invitations with `Join`, then `Create workspace`
  (`plus`) when allowed. Separate groups with dividers. Keep names neutral
  and maintain `4.5:1` contrast for the accented `Join` through a press.
  Keep the menu open with a trailing spinner on the chosen row. Return focus
  to the switcher on success. On failure keep the menu and show `Couldn’t
  switch to this workspace.`, `Couldn’t join this workspace.` or `Couldn’t
  create a workspace.` below the rows.
- **iOS** labels the Liquid Glass logo `Workspace: <name>` and fades the
  adjacent name as rows scroll under the header. The native picker lists
  confirmed memberships with a check on the active one. Report failure in
  the `Unable to update account` alert.

## Sensitive actions

When a Team workspace requires fresh verification, challenge after ten minutes
before granting sensitive access or connecting an account. Use the native
verification flow with configured factors, passkeys or biometrics. Show one
challenge per workspace at a time. Cancellation, backgrounding, switching or
failure leaves access unchanged and controls usable. Keep revocation available.

## Sign out and reauthenticate

From Settings or workspace entry, confirm `Sign out of Okou?` with destructive
`Sign out` and `Cancel` in the [shared dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).
Sign out only the current account on this device. Show progress and prevent
duplicate actions or automatic workspace entry until the outcome is known.

- **Android** shows `Only the current account will be signed out on this
  device. Drafts stay with this account.` Open the remaining account’s
  workspace flow if selected, otherwise sign-in. A failure leaves the
  initiating screen usable with an inline error and workspace choices at
  entry. The [native profile](settings.md#account-and-security) handles its
  own account prompts. Close the previous profile and workspace on a change.
- **iOS** shows `You’ll need to sign in again to see your chats on this
  device.` Clear cached workspace content and return to sign-in.
  A failure dismisses Settings and shows `Unable to update account`, or
  stays inline when initiated from the picker.

## Required updates

When the installed build is no longer supported, replace the workspace with a
non-dismissible update screen. Keep it in place after cancellation, a return
from the store, or a restart until a supported build can open. If the
distribution or an eligible release is unknown, keep a way to check again.

- **Android** uses the entry shell with wordmark, `Update Okou to continue`,
  and `This version is no longer supported. Update to keep working.` Keep the
  installed version, reason, and
  [channel actions](../platform/android/app-updates.md) available. Suspend push
  registration and notification sync while blocked.
- **iOS** uses a centered empty state without the wordmark. Show `download` in
  the `52` circle, `Update required`, and `This build no longer supports the
  current API. Install the latest Okou build to continue.` Show progress while
  identifying the distribution, then a compact primary `Open App Store`,
  `Open TestFlight`, or `Try again` action as appropriate.

## Verification

- Check enabled providers, email verification and resend, sign-up, recovery
  and cancellation. Keep legal links and errors reachable at large text.
- Check restoration alignment in portrait and landscape, then compare
  invitation-first selection, first workspace creation, failed reads and lost access.
- Open a chat and edit during startup. Confirming access never sends a draft.
- Check Android shortcut and share entry, including a failed workspace switch.
- Switch workspaces in light and dark themes. Verify identity, focus and
  isolation of search, content and drafts.
- Cancel verification and sign-out, then sign out. Check the selected
  account, recovery actions and retained drafts.
