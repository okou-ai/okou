# This phone

In [Computers](../../features/computers.md#catalog), show `This phone` above
`My computers` in the unfiltered `All` and `My computers` lists. Keep the local
card in place from first use through linking, pauses and unlinking, even before
the directory loads. Show the device model until linked, then its assigned name
and any active [agent access](../../features/computers.md#agent-access-policy).

Only this installation gets local controls. Omit its duplicate in
`My computers` and keep other phones there. Search places a matching local
phone in `My computers` with `· This phone`. Hide it in `Shared with me`.

## Linking and availability

Confirm the first slot use in a sheet. Offer 30 minutes, one hour (default) and
four hours. Only a registered phone counts against the limit. Add
`used / limit · includes this phone` to finite quotas while linked.

- Use the grouped header with phone illustration, name and local status. Allow
  cancellation during startup and stopping during reconnect. Show online only
  when ready. Pair filled `Go offline` and outlined `Pause`, stacking when
  narrow. Pausing keeps the original deadline.
- Show the local cutoff and live connection count. A new duration starts from
  now. Going online grants no access. Keep revocation available throughout, and
  offer grants once the link is healthy. Explain that local network access is
  unavailable. Omit the local Android version. Keep `File access` visible with
  its folder count or `None added` even offline.
- Going offline is immediate and keeps the slot. The offline slot note and
  overflow `Unlink` actions open the same destructive confirmation. Keep failed
  removal retryable. After confirmed removal here or elsewhere, stop the
  session or pending start, clear unlink actions and the slot note, and ask
  again before using another slot. Stay on the same phone. If only local
  cleanup failed, offer to finish it. A failed refresh keeps the last confirmed
  link.
- Switching workspaces, signing out and expiry end the session. Opening this
  page never restarts it.

## Background sessions

Ask for notification permission on activation. The private notification shows
status, cutoff and `Go offline` (`Cancel` during startup). Explain that
dismissing it cancels startup or takes the phone offline. Dismissal where
supported and blocking Okou or `This phone` notifications end the session.

If the notification cannot appear, offer an explicit in-app session. Explain in
the slot confirmation that locking the screen or leaving the last visible app
window takes the phone offline.

Show `Background activity restricted` below the controls only while online with
a background session and a confirmed system restriction. Explain possible
disconnects. `Open settings` opens app info. `Not now` folds the warning into
`Background activity · Restricted` in `Connection` for this session, including
pauses and reconnects.

That row opens guidance recommending `Optimized` first. Mention `Unrestricted`
and its battery cost only for recurring disconnects. Leave Battery Saver alone.
On return, preserve the warning or row if still restricted and remove both
otherwise. A settings visit leaves the session deadline and access untouched.

## File access on this phone

- While reading folders, show the grouped folder layout and reserve the
  bottom action area. Keep the chevron slot at the end of each row and
  move the access value below the folder source on narrow cards or at
  large text sizes, just as in the loaded list.
- Open **File access** from the local phone detail. Use the grouped settings
  page and standard Back action. For an empty list, show the Okou carrying a
  folder illustration, a brief explanation and **Add folder**. With folders,
  show each name, storage provider and access level, keep **Add folder** below
  the list and omit the illustration. Use text with icons for unavailable
  locations. Allow long labels and large text to wrap. While offline or
  paused, explain that access has stopped and link back to **This phone**.
  When online, link to **Agent access** for a confirmed ask or block policy.
- If the folder list fails to load, show `Couldn’t load folders` above one
  `Try again` button. Keep individual folder errors with the affected action.
- If a shared folder keeps its system permission after a rename, show its
  new name on refresh. Keep the same access settings and ongoing transfers.
- **Add folder** opens the Android folder picker. Confirm the folder and its
  subtree in an Okou sheet before sharing. Cancelling either step leaves
  existing access intact. Reject duplicates and parent/child overlaps. An
  authorized agent can only use these folders when the phone is online.
  Selecting a folder grants no chat access by itself.
- Offer **Read only** at confirmation and in folder details. Default to read
  and write when the system grants it and files can be replaced atomically.
  Explain that agents can read, edit and replace files, create and rename
  files and folders, move them between writable selections on the same
  storage, and permanently delete folders with their contents. This uses
  the existing read and write choice. When storage cannot support
  atomic writes, show a locked read-only row with the reason. Enabling read-only
  stops pending changes and leaves reads available. Show ongoing reads and
  writes on the folder and in its sheet.
- Keep an inaccessible folder in the list. For lost permission, **Select
  again** requires the original folder and retains the read-only choice.
  For temporary storage failures, offer **Retry**. **Remove folder** works
  offline and with lost permission. Confirm that transfers stop and files
  stay on the phone. Leave other workspaces' selections intact.
- Pausing, going offline, expiry and leaving the workspace stop transfers.
  The selection persists on this installation for this workspace until
  removal or unlinking. The chat file picker remains separate.

## Verification

- Check the local card, search, namesake phones and quota before and after
  linking.
- Check confirmation, pause, duration changes, expiry and unlinking on another
  device.
- Confirm notification dismissal, foreground-only use and background
  restriction guidance.
- Check folder access, overlaps, read-only states, revoked permissions and
  offline removal.
- Confirm transfers stop on loss of access and selections remain
  workspace-specific.
- Check stacked controls, folder rows and keyboard navigation with large text
  in short and narrow windows.
