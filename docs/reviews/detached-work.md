---
title: Detached work inside signals
paths:
  - turbo/apps/platform/src/signals
  - ":(exclude)*/__tests__/*"
keywords:
  - \bdetach\(
---

`detach` separates work from the command that starts it. The command finishes
first, so its caller cannot wait for the work, show its progress or report its
failure, and a test cannot await it.

For each match, check:

1. Does the work end on its own, such as a request or a save? Await or return it.
   This is the expected fix.
2. Is it a starter such as `setLoop` or `setAbly*Loop$`? It already detaches its
   own work. Await the starter.
3. Does the work receive the signal of the owner that must end it?

Accept work that is meant to run in the background for as long as its owner
lives, and a native event listener that cannot await.

Guides: [Asynchronous ownership](../app/platform-ccstate.md#asynchronous-ownership),
[Compose commands through commands](../react.md#compose-commands-through-commands).
