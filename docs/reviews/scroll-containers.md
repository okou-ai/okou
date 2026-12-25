---
title: Hand-written scroll containers
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
  - ":(exclude)*/__tests__/*"
keywords:
  - \boverflow(-[xy])?-(auto|scroll)\b
---

The shared scroll components own the scrollbar, keyboard focus and safe areas. A
hand-written container has to repeat all of them, and its scrollbar takes layout
space on systems that always show scrollbars.

For each match, check:

1. Is there a shared component for this place? Use `PageScrollArea` for the
   content below a page header, `DialogBody` in a dialog, and `ScrollArea` for a
   panel or a list. This is the expected fix.
2. Does an ancestor already scroll in the same direction, such as the inner
   container of `DialogContent`? Remove the second one.
3. Can the content overflow at all? If the layout can wrap or grow, it does not
   need a scroll container.

Accept a small native scroller that none of these components fits, such as a
single row of actions that hides its scrollbar.

Guides: [Chat scrollbars](../app/styles.md#chat-scrollbars),
[Icon controls and dialog bodies](../app/styles.md#icon-controls-and-dialog-bodies),
[Page layouts](../app/styles.md#page-layouts).
