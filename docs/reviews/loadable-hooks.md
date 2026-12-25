---
title: Loadable hooks
paths:
  - turbo/apps/platform/src/views
keywords:
  - \buse(Last)?Loadable\(
---

These hooks start the request when the component mounts, and render the component
again on every phase and data change.

For each match, check:

1. Which fields does the component read? If it reads only `.state`, use
   `useLoadableState`, so that new data with the same phase does not render it.
   Replace `useLastLoadable` only if a refetch should show as loading; otherwise
   settled content flashes on every refresh.
2. Does the component mount before the user opens the content that needs the data?
   Every visit and every test then pays for a request that most users never need.
   Move the hook into the component that mounts on open.
3. What should a refetch show? `useLoadable` returns to `loading`. When existing
   content should stay visible, use `useLastLoadable` instead of keeping a
   previous value in state.

Guides:
[Subscribe Only to Loadable State](../react.md#2-subscribe-only-to-loadable-state-when-data-is-not-used),
[Separate Presence from Payload](../react.md#4-separate-presence-from-payload).
