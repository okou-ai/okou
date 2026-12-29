# Conversation tools

Open these tools from the [conversation app bar](conversation.md#transcript-and-app-bar).
Follow the [Find and Resources width caps](../shared/layout-and-navigation.md#window-and-pane-rules).
Use [detail navigation](../shared/motion.md#page-transitions-and-predictive-back)
for Find and Resources. Keep the chat and its draft in place on return. Android
limits transitions to the detail pane on wide screens and gives open Workspace
Search priority on Back.

## Find messages

Place the integrated [Find field](../shared/components.md#search-bars-and-filters)
(on Android: minimum height `56dp` or scaled `bodyLarge` line height + `16dp`,
`16dp` outer horizontal margin, `4dp` leading padding around the `48 × 48dp`
Back `IconButton` with `4dp` gap to text, and `4dp` trailing padding with Clear
visible or `16dp` without)
above [segmented rows](../shared/components.md#list-rows-and-segmented-lists)
inset `16`. Reserve the first date heading while history loads.

- With an empty field, browse sent requests. Label file-only and reference-only
  prompts by type. Search loaded history without regard to case after text
  composition finishes. Include user and Okou text, displayed quotes, suggestion
  summaries, notes, reference titles, earlier replies, alt text and filenames.
- Group by local day, newest first. Use `Today`, `Yesterday`, localized month
  and day with year if different, then `Date unavailable`. Show local time in
  `bodySmall` and bold matching text (`labelLarge` Bold `700` on Android).
  Distinguish `No messages to search` from
  `No matching messages`.
- Open the [highlighted target](conversation.md#reading-and-live-history) over
  results, expanding its turn if necessary. Back restores query, scroll and
  focus, then returns to chat. A missing hit leaves results in place with
  `This message is unavailable.`

## Conversation resources

Open `Chat resources` as [segmented groups](../shared/components.md#list-rows-and-segmented-lists)
with [directory tiles and chevrons](../shared/components.md#tool-directories-and-actions). Show saved resources on entry and refresh in place.

| Section | Contents in display order |
| --- | --- |
| `Artifacts` | Newest first, loading more at the end. Follow [live updates](artifacts.md#artifact-catalog) and [artifact actions](artifacts.md#favorites-and-deletion). |
| `Origin` | External sources of this chat. |
| `Previously triggered workflows` | Workflows that triggered this chat, even after automation removal. Creating a workflow here refreshes those references alone. |
| `Related chats` | Visible chats created from or exchanging messages with this one. Show an accessible forwarding or fork source first with `Origin`. List each chat once, using its latest creation or exchange for title and newest-first order. |

Return from preview to the opening artifact. Restore keyboard focus to it or,
if gone, the nearest surviving row or Back. Show `No artifacts yet` when only
Artifacts is empty. Wait until all sections are known empty before replacing
the page with an empty state.

Keep accessible rows and report temporary failures in the Resources Snackbar.
For related chats, combine updated rows with still-visible saved ones. Omit a
chat if either source marks it unavailable. After unsuccessful recovery show
`Couldn’t load related chats` once. On confirmed [loss of access](../shared/state-and-feedback.md#data-patterns)
to either list, replace all related rows with `Related chats are no longer
available` and keep them cleared on reopening.

## Automation Queue

Show `Queue` only while automation triggers await delivery. Place a `20`-unit
`clock` in a [floating circle](../shared/components.md#floating-controls) `4`
before `⋮`. Cap the upper-end badge (`OnSurface` container with `Surface`
numeral so it stays neutral across workspace palettes) at `99+` and announce
the exact count.

Open an [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
of stable height with one grouped card and inset dividers. Each row has a
`clock`, up to two summary lines and a trailing `x` labelled `Skip this
automation`. Disable Skip for a trigger that replaces an earlier one.

Hide the row as soon as the user taps Skip. Show `No queued items` when empty.
If the chat confirms the same trigger is still waiting, restore its row with
Skip enabled and show `Couldn’t skip the automation.`
[Manage automations](workflows.md#chat-automations) separately.

Keep the draft and remaining Snackbar time across opening and dismissal.
Present conversation feedback inside the panel and suspend Send and Retry.
On keyboard dismissal return focus to Queue or, if empty, the timeline.
A touch return leaves both unfocused.

## Verification

- Search with large text and a keyboard. Open a collapsed hit and return to
  the same results and focus.
- Compare an empty chat, no matches and an unavailable result.
- Return from a preview after its row disappears and check keyboard focus.
- Check related chats for repeated sources, temporary failures and lost access.
- Check the queue count by ear. Skip the last item and verify it returns on
  failure. Check focus, draft and feedback after touch and keyboard dismissal.
