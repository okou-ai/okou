# Developer options

Show `Developer options` (`code`) in
[Settings](settings.md#settings-layout) when the active
workspace grants debug access, including on release builds. Retain known
visibility while checking. If access ends on this page or in Feature switches,
return to Settings and focus `Account`.

## Diagnostics page

Use these groups in order (five on Android), without a footer. The first two
have no leading icon slot.

1. `Build commit` shows the full 40-character lowercase commit in monospace.
   Wrap it and use `arrow-up-right` to
   [open the commit on GitHub](../shared/layout-and-navigation.md#external-links).
2. `Feature switches` opens the [switch list](#feature-switches) with a
   disclosure chevron.
3. [Run debug logs](#run-debug-logs) applies to the current member in this
   workspace.
4. `Push diagnostics` (Android) uses a
   [read-only detail card](../shared/components.md#read-only-detail-cards)
   for Google Play services, notification permission, and the chat-run channel.
   Keep labels visible while checking on entry and return. Diagnostics never
   register or send a push.
5. `Recent push records` (Android) separates `Registration result` and `Push
   handling` with a divider. Pair each title with a localized trailing time and
   muted outcome below, including foreground skips and failures. Stack when
   narrow. Show `No record` without a timestamp if absent. Records last only for
   this app session and clear on account change.

## Run debug logs

Place the privacy warning first in the `Run debug logs` group.

> For Okou engineers only. Enabling logs waives Zero Data Retention (ZDR).
> Every run you start in this workspace before the cutoff is logged in full
> across devices. Turning off Developer options won’t stop logging.

Show `Each tap resets the cutoff.` and wrapping tonal buttons for `1min`,
`5min`, `1h`, `24h`, and `7d`. Tapping even the same duration starts a new
window from that tap. Refresh the cutoff on entry and foreground return without
disturbing other settings or appearance choices. Show the confirmed `Cutoff
time` with date, seconds, and zone in the member’s time zone, even after expiry,
or `No cutoff set` when unrecorded.

Keep the last confirmed value visible and disable the actions while workspace
state or a change is pending, showing progress in the tapped button. If the
change is unconfirmed, show `Couldn’t confirm the run debug log cutoff.` and
recheck the cutoff without repeating the action. Refresh failures stay on this
page without disturbing other preferences.

## Feature switches

When restoring this page without a known debug access decision, keep it open.
Use one [first-read loading state](../shared/state-and-feedback.md#content-reads)
across the access check and catalog load. Load the catalog only after access
is confirmed. If access is denied, return to Settings with keyboard focus on
`Account`.

Use [catalog defaults](../shared/state-and-feedback.md#catalog-memory-cache)
on entry. Search keys, descriptions and maintainers after typing commits. Offer
one maintainer filter. Group nonempty sections in `Released`, `Beta`, `Alpha`
and `Internal` order. Each row shows the exact key, description and a row-owned
switch.

Only confirmed values take effect. Mark the chosen action pending and disable
all switches and `Reset all` while saving. Keep search, scrolling and Back
available. Keep the query, maintainer selection and visible switch in place
when a save finishes or a refresh inserts rows above it. Keep confirmed
values and allow another attempt after
`Couldn’t confirm the feature switch changes.` For a failed refresh with prior
results, show
`Couldn’t refresh feature switches. Showing the last loaded feature switches.`

Put destructive `Reset all` in the top bar overflow. Name the workspace and
explain that confirmation clears all member and shared overrides, even those
outside the filter. Defaults may include enabled switches. Before disabling
debug access, confirm that the page will disappear and cannot be re-enabled in
the app.

## Verification

- Check workspace visibility, revocation and return focus from both pages.
- Check build link, push status and empty records at large type and narrow
  widths.
- Confirm that the privacy warning precedes all five durations and repeated
  choices replace the cutoff.
- Check the displayed zone, expired cutoff and recovery from an unconfirmed
  change.
- Search and scroll during a save. Check the visible switch after a refresh,
  confirmed values after failure and the full scope of `Reset all`.
