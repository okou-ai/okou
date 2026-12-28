---
title: Reload scope
paths:
  - turbo/apps/platform/src/signals
  - ":(exclude)*/__tests__/*"
keywords:
  - ^get\(\s*(?:[\w$]+\.)*\w*(?:[rR]eload|[rR]efresh|[rR]evision|[vV]ersion)\$\s*\)
  - \bset\(\s*(?:[\w$]+\.)*\w*(?:[rR]eload|[rR]efresh)\$\s*[,)]
  - \b(?:invalidations|onSubscribed)\s*:
---

Trace the event through the invalidation to the queries it runs.

1. Does the first read already load the data? Check page setup and subscription
   attachment for a second request. Which missed change would it recover?
2. If a read depends on several counters, what can each one change in its result?
3. When item A changes, can the event identify it? Check that a list update
   leaves unrelated details, previews and cards alone. Check a matching event
   that arrives while the first read is pending too.

Accept wider invalidation when the whole result can change or a necessary
update lacks a narrower identifier. Report the concrete extra or missed read.

Guide: [Reload scope](../app/platform-ccstate.md#reload-scope).
