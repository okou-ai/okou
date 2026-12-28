# Developer options

Show `Developer options` (`code`) in
[Settings](../../features/settings.md#settings-layout) when the active
workspace grants debug access, including on release builds. Retain known
visibility while checking. If access ends on this page or in Feature switches,
return to Settings and focus `Account`.

## Diagnostics page

Use five groups in order, without a footer. The first two have no leading icon
slot.

1. `Build commit` shows the full 40-character lowercase commit in monospace.
   Wrap it and use `arrow-up-right` to
   [open the commit on GitHub](../../shared/layout-and-navigation.md#external-links).
2. `Feature switches` opens the [switch list](#feature-switches) with a
   disclosure chevron.
3. [Run debug logs](#run-debug-logs) applies to the current member in this
   workspace.
4. `Push diagnostics` uses a
   [read-only detail card](../../shared/components.md#read-only-detail-cards)
   for Google Play services, notification permission and the chat-run channel.
   Keep labels visible while checking on entry and return. Diagnostics never
   register or send a push.
5. `Recent push records` separates `Registration result` and `Push handling`
   with a divider. Pair each title with a localized trailing time and muted
   outcome below, including foreground skips and failures. Stack when narrow.
   Show `No record` without a timestamp if absent. Records last only for this
   app session and clear on account change.

## Run debug logs

Place the privacy warning first in the `Run debug logs` group.

> For Okou engineers only. Enabling logs waives Zero Data Retention (ZDR).
> Every run you start in this workspace before the cutoff is logged in full
> across devices. Turning off Developer options won’t stop logging.

Show `Each tap resets the cutoff.` and wrapping tonal buttons for `1min`,
`5min`, `1h`, `24h`, and `7d`. Tapping even the same duration starts a new
window from that tap. Refresh only the cutoff on entry and foreground return so
other settings and device-local appearance choices stay undisturbed. Show the
confirmed `Cutoff time` with date, seconds, and zone in the member’s time zone,
even after expiry. Use `No cutoff set` when none has been recorded.

Keep the last confirmed value visible and disable the actions while waiting for
workspace readiness or a preference request. Show progress in the tapped button.
If the change is unconfirmed, show
`Couldn’t confirm the run debug log cutoff.` and read back the cutoff without
repeating the action.

Keep the action pending through confirmation, even across navigation. Refresh
failures stay on this page and leave other preferences undisturbed.

## Feature switches

Use [catalog defaults](../../shared/state-and-feedback.md#catalog-memory-cache)
on entry. Search keys, descriptions and maintainers after typing commits. Offer
one maintainer filter. Group nonempty sections in `Released`, `Beta`, `Alpha`
and `Internal` order. Each row shows the exact key, description and a row-owned
switch.

Only confirmed values take effect. Mark the chosen action pending and disable
all switches and `Reset all` while saving. Keep search, scrolling and Back
available. Keep confirmed values and allow another attempt after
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
- Verify switch filtering, confirmed values after failure and the full scope of
  `Reset all`.
