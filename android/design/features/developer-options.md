# Developer options

Internal diagnostic and flag-management tools gated by workspace debug access.

## Visibility and diagnostics page

Show `Developer options` (`20dp` `code` icon) under `On this device` in
[Settings](settings.md#settings-layout) only when debug access is enabled for
the active workspace. Restore cached workspace-scoped visibility on Settings or
foreground conversation open to avoid layout jumps, refreshing once per
foreground visit (never reading debug flags during cold start or direct
recovery entries like Model accounts). If a refresh or workspace switch
confirms debug access is disabled while inside Developer options or Feature
switches, exit cleanly to Settings Overview and drop pending row focus.

The `Developer options` child page displays three sections in order with no
explanatory footer:

1. **Build & Feature switches group:**
   - `Build commit` row (no leading icon or reserved icon slot, trailing
     `arrow-up-right`, 40-character lowercase monospace commit SHA wrapping without
     truncation at `320dp` / `200%`), opening the GitHub commit via
     [External links](../shared/layout-and-navigation.md#external-links).
   - `Feature switches` navigation row (no leading icon, standard chevron)
     opening the child [Feature switches](#feature-switches) page.
2. **`Push diagnostics` group:** Uses the
   [shared read-only detail card](../shared/components.md#read-only-detail-cards)
   for Google Play services, app notification permission, and the chat-run
   notification channel (keeping labels visible while checking; refreshing
   local checks on entry and foreground return without triggering registration
   or sending pushes).
3. **`Recent push records` group:** Shows `Registration result` and `Push
handling` separated by a divider (`bodyLarge` title, `bodyMedium` localized
   time at the trailing edge in `trailingValue`, a step lighter than the title
   as iOS draws a row's value, and the outcome below, stacking under the shared
   rule; `No record` with no
   fabricated time when absent; preserving foreground skips and historical
   failures in `OnSurfaceVariant`; process-local and cleared on session change).

## Feature switches

Child page under Developer options (`720dp` cap, shared search bar matching
keys, descriptions, and maintainers locally after IME commit, plus a
single-select `FilterChip` opening the maintainer choice panel).

- **Catalog & caching:** Backed by the
  [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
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
  invent per-item reset or scope badges), with a destructive confirm button,
  as iOS confirms an action that cannot be undone.
  Before turning off debug access, explain that Developer options will disappear
  from Settings and cannot be turned back on in the app. Ask for confirmation
  and return to Settings Overview once access is disabled.

## Verification

- Verify debug-gated visibility, immediate exit to Settings Overview when debug
  access is turned off or revoked, and Build commit link handoff.
- Verify Push diagnostics local refresh, Recent push records empty/populated
  stacking, and Feature switches search, maintainer filter, serialized toggle
  locking, failed-write recovery, and `Reset all` confirmation at `320dp` /
  `200%` font scale in light and dark themes.
