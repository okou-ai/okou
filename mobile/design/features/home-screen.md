# Home screen and system quick entries

Shortcuts, system controls and widgets open existing chat and capture flows.
Honor light and dark appearance. Protect conversation titles when locked,
signed out or switching workspaces.

## Shared entry routing

Handle each launch once, even across rotation, app switching or return from
Recents. Close transient overlays before navigating. Preserve unsent drafts and
leave sending to the member.

- `New chat` opens a focused composer and keyboard. `Voice input` starts
  tap-to-record through the normal permission flow. Wait for an active
  workspace and a ready composer through sign-in, selection, recovery and
  [required updates](workspace.md#required-updates).
- Android drops held actions on session end or access loss. `Take photo`
  attaches a system camera capture. If unavailable, stay on New Chat with
  `Couldn’t open a camera app.` `Photos` opens the photo/video picker, `Files`
  the document picker and `Search` focused
  [Workspace search](workspace-search.md).
- iOS cancels pending voice capture if backgrounded before readiness.
- Open a specific chat only with verified access. Android silently ignores
  another user’s link and follows
  [notification routing](notifications.md#tap-routing-and-tray-sync) for
  workspace switches. iOS requires the active workspace to match.

## App Shortcuts

Long press the app icon for `New chat` (`square-pen`) and voice (`mic`).

- Android adds `Take photo` (`camera`) with adaptive icons. Show up to two
  confirmed workspace chats in
  [widget priority order](#status-and-chats-widget) within the launcher’s slot
  limit. Use `message-square` and `New chat` for untitled chats. Clear chat
  shortcuts on account, workspace or access changes. Leave pinning to the
  launcher.
- iOS offers `New chat` and `Voice Input` as Home Screen Quick Actions and
  through Spotlight, Siri and Shortcuts (`New <App> chat` and
  `Start voice input in <App>`).

## System quick controls

These are one-shot actions. Neither represents an on/off state.

- **Android Quick Settings tiles** show `Okou Chat` (Okou mark, `New chat`
  subtitle) and `Okou Voice` (`mic`, `Voice input` subtitle) as inactive.
  Unlock when needed and collapse the shade on entry.
- **iOS Control Center, Lock Screen and Action Button** offer `New chat` and
  `Voice`. These controls and system App Shortcuts use the required SF Symbols
  `square.and.pencil` and `mic`.

## Home screen widgets

Android supports Dynamic Color (keeping brand `#FFA500` for the Quick Capture
widget mark even with Dynamic Color). iOS uses Geist and Geist Mono with
desaturated accents on tinted and clear Home Screens.

### Quick Capture Bar widget

The resizable Android bar contains no account or conversation data, so it can
appear on the home or lock screen. The prompt `What can I help with?` opens New
Chat.

| Size | Minimum footprint | Controls |
| --- | --- | --- |
| `2×1` | `110 × 40` | Compact New chat pill and Voice input |
| `4×1` (default) | `250 × 40` | Okou mark, prompt, Voice input and Take photo |
| `5×1` | `320 × 40` | Full pill plus Photos and Files |
| `2×2` | `110 × 110` | New chat above icons labeled `Start voice input` and `Take a photo for Okou` |
| `4×2` | `250 × 110` | Prompt above Voice, Camera, Photos and Search tiles |

### Status and Chats widget

Use up to 12 confirmed chats from the active workspace. Exclude archived and
hidden chats. Prioritize unread, running, pinned and then recent chats, newest
first within each group. Update with confirmed activity. Clear private titles
immediately on sign-out, account or workspace change and access loss.

When signed out use `Sign in to Okou`, `Your chats will show up here`, neutral
placeholder rows and `Open Okou`. Daytime quiet copy is `Nothing running`.

#### Android home screen

Keep this widget off the lock screen and out of cloud backup. Exclude muted
chats. Keep chats outside Projects visible even when Project data is
unavailable. Include a grouped chat only when its Project is available and
active. Update widget rows, status counts and chat shortcuts together as
Project data changes. Refresh on matching completion or failure notifications.

On the next confirmed refresh after midnight or a change to
the device time zone or 12/24-hour setting, update the time labels even when
the chats are unchanged. Keep the time of the last content update.

- **Small (`2×2`)** shows the Okou avatar, `N unread · M working` (omit absent
  counts), up to three lines of the lead unread or running title and
  `Updated HH:mm`. When quiet, show the prompt and quiet state.
- **Wide (`4×2` or larger, at least `220` wide)** uses a single-line header
  with a `22` avatar, `14sp` Bold busy summary and `12sp` muted clock (or the
  prompt without time), and a `44 × 30` visible `New chat` pill (`48 × 36dp`
  compact header touch target). Use a `36dp` minimum height (growing with font
  scale) on full-width list rows so 3–4 rows remain scannable in `4×2` widgets.
  Show `Start a chat to see updates here` when empty.
- Separate scrollable rows with `1` inset-free dividers between items and leave
  `12` bottom clearance. Use Bold unread titles, `pencil` only for drafts, and
  `Primary` solid and hollow `8` dots for unread and running states
  respectively. Idle rows show a compact time or date.

#### iOS Home and Lock Screens

Change greetings at 05:00, 11:00, 17:00 and 22:00. Pair time and activity with
the textured mascot (30% continuous corners) or a monochrome Lock Screen bust.
Use `All quiet tonight` at night.

- **Small** shows the lead active chat with `Finished` or `Working`, up to four
  title lines and relative time or a live timer. Otherwise show the mascot,
  greeting and quiet note.
- **Medium and large** show two and six rows (`36–52pt` full-width chat rows)
  respectively. Use a `44` or `48` mascot, greeting or busy summary with
  `Updated <time>`, and a top-trailing `36pt` circular `New chat` (`square-pen`,
  ink circle with page-colored glyph). Quiet large lists add `Pinned`, `Recent`,
  or `Pinned and recent` with the update time.
- Use inset hairlines, a status emoji or `message-circle`, a single-line title
  (SemiBold when unread in compact rows), and trailing state. Pair a `9pt`
  `Running` finished dot with unread text, or a `9pt` `Running` working dot
  with a `15pt` translucent ring and a monospaced timer. Drafts use `pencil` and
  idle chats show relative time.
- **Lock Screen** redacts titles when locked and shows `Open Okou to sign in`
  when signed out. Rectangular shows `Finished`, `Working` or `Okou` with lead
  title and counts or greeting. Circular opens New Chat from the mascot. Inline
  shows `Okou: N unread`, `Okou: N working` or the greeting.

## Verification

- Confirm launches preserve drafts, respect access and run once through cold
  and warm entry.
- Check unlock, denied microphone access, unavailable camera and canceled voice
  capture.
- Check shortcut ranking, title clearing and cross-workspace chat links.
- Check the five capture layouts and home-only private widget on Android.
- Check iOS family sizes, lock redaction, quiet greetings and live timers.
- Check large type and compact controls in light, dark, dynamic and tinted
  appearances.
