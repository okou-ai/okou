# Developer options

Internal diagnostic and flag-management tools gated by workspace debug access.

## Visibility and diagnostics page

Show `Developer options` (`20dp` `code` icon) under `On this device` in
[Settings](../../../mobile/design/features/settings.md#settings-layout) only when debug access is enabled for
the active workspace. Restore cached workspace-scoped visibility on Settings or
foreground conversation open to avoid layout jumps, refreshing once per
foreground visit (never reading debug flags during cold start or direct
recovery entries like Model accounts). If a refresh or workspace switch
confirms debug access is disabled while inside Developer options or Feature
switches, exit cleanly to Settings Overview and drop pending row focus.

The `Developer options` child page displays four sections in order with no
explanatory footer:

1. **Build & Feature switches group:**
   - `Build commit` row (no leading icon or reserved icon slot, trailing
     `arrow-up-right`, 40-character lowercase monospace commit SHA wrapping without
     truncation at `320dp` / `200%`), opening the GitHub commit via
     [External links](../../../mobile/design/shared/layout-and-navigation.md#external-links).
   - `Feature switches` navigation row (no leading icon, standard chevron)
     opening the child [Feature switches](#feature-switches) page.
2. **[Run debug logs](#run-debug-logs)** for the current workspace member.
3. **`Push diagnostics` group:** Uses the
   [shared read-only detail card](../../../mobile/design/shared/components.md#read-only-detail-cards)
   for Google Play services, app notification permission, and the chat-run
   notification channel (keeping labels visible while checking; refreshing
   local checks on entry and foreground return without triggering registration
   or sending pushes).
4. **`Recent push records` group:** Shows `Registration result` and `Push
handling` separated by a divider (`bodyLarge` title, `bodyMedium` localized
   time at the trailing edge in `trailingValue`, a step lighter than the title,
   and the outcome below, stacking under the shared rule; `No record` with no
   fabricated time when absent; preserving foreground skips and historical
   failures in `OnSurfaceVariant`; process-local and cleared on session change).

## Run debug logs

Place the privacy warning first in the `Run debug logs` group.

> For Okou engineers only. Enabling logs waives Zero Data Retention (ZDR).
> Every run you start in this workspace before the cutoff is logged in full
> across devices. Turning off Developer options won’t stop logging.

Show `Each tap resets the cutoff.` and wrapping outlined buttons for `1min`,
`5min`, `1h`, `24h` and `7d`. Tapping even the same duration starts a new
window from that tap. Refresh only the cutoff on entry and foreground return
so other settings and device-local appearance choices stay undisturbed. Show the
confirmed `Cutoff time` with date, seconds and zone in the member’s time
zone, even after expiry. Use `No cutoff set` when none has been recorded.

Keep the last confirmed value visible and disable the actions while waiting
for workspace readiness or a preference request. Show progress in the tapped
button. If the change is unconfirmed, show `Couldn’t confirm the run debug
log cutoff.` and read back the cutoff without repeating the action.

Show automatic refresh failures only on Developer options, keeping the last
confirmed cutoff visible. Leaving the page clears that feedback and cancels
pending automatic reads. Keep the tapped button pending through confirmation.
The tap and its readback belong to the workspace and can finish after
navigation or an Activity pause.

Preserve pending preference edits and time zone schedule repairs during a
logging request. Run due preference retries before a queued cutoff refresh.

## Feature switches

Child page under Developer options (`720dp` cap, shared search bar matching
keys, descriptions, and maintainers locally after IME commit, plus a
single-select `FilterChip` opening the maintainer choice panel).

- **Catalog & caching:** Backed by the
  [ten-minute catalog memory cache](../../../mobile/design/shared/state-and-feedback.md#catalog-memory-cache)
  (never loaded during app startup). Group switches in `Released`, `Beta`,
  `Alpha`, and `Internal` order (omitting empty groups). Each row displays the
  exact technical key (`bodyLarge`), server description (`bodyMedium`), and
  row-owned Material 3 `Switch` with no repeated icons.
- **Serialized writes (exception to optimistic Settings):** Because switches
  alter live runtime behavior across the workspace, each toggle submits only
  its target key/value, shows pending feedback, and disables all management
  switches and `Reset all` until settled (keeping search, scroll, and Back
  usable; server-confirmed effective state owns behavior). On bounded failure
  or uncertain outcome, keep confirmed values, re-enable controls, and show
  `Couldn’t confirm the feature switch changes.` (refresh failure with cache
  shows `Couldn’t refresh feature switches. Showing the last loaded feature
switches.`).
- **`Reset all` & disabling debug access:** Place `Reset all` in the top bar
  overflow menu as a destructive item (`Error` label); confirm with the
  workspace name explaining it clears member and shared workspace overrides
  regardless of active search/filter (without turning every switch off; do not
  invent per-item reset or scope badges), with a destructive confirm button.
  Before turning off debug access, explain that Developer options will disappear
  from Settings and cannot be turned back on in the app. Ask for confirmation
  and return to Settings Overview once access is disabled.

## Verification

- Verify debug-gated visibility, immediate exit to Settings Overview when debug
  access is turned off or revoked, and Build commit link handoff.
- Verify that the warning precedes all five actions, repeated taps after a
  completed save replace the cutoff, and a pending or uncertain save cannot
  start a second window. Returning during a save must still pick up a later
  cutoff set on another device. Check wrapping and access at large font sizes.
- While a logging request is pending, retry a failed time zone schedule update
  and change the theme. Both edits must complete if the zone is still current.
- Verify Push diagnostics local refresh, Recent push records empty/populated
  stacking, and Feature switches search, maintainer filter, serialized toggle
  locking, failed-write recovery, and `Reset all` confirmation at `320dp` /
  `200%` font scale in light and dark themes.
