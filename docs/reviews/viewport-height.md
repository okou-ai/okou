---
title: Hard-coded viewport height
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
keywords:
  - \b100[dls]?vh\b
  - \bh-(screen|[dls]vh)\b
---

The app decides its viewport height once, in `--okou-viewport-height`. The value
differs between a browser tab and an installed app, so a hard-coded unit leaves a
gap or hides content in one of them.

For each match, check:

1. Is the element meant to fill the screen? Use `h-viewport`, `min-h-viewport` or
   `max-h-viewport`.
2. Is it a calculation such as `calc(100vh - 10rem)`? It repeats the size of its
   surroundings and breaks when they change. Let a flex or grid parent give the
   element its remaining space.
3. Is it inside a dialog or drawer? The shared component owns the viewport limits.

Accept the definition of the variable itself, its fallback inside `var()`, and
documents that render outside the app.

Guides: [Page layouts](../app/styles.md#page-layouts),
[Dialog viewport ownership](../app/styles.md#dialog-viewport-ownership).
