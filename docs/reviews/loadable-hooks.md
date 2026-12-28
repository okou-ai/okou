---
title: Loadable hooks
paths:
  - turbo/apps/platform/src/views
keywords:
  - \buse(?:Last)?Loadable\s*(?:<[^()]*>)?\s*\(
  - ^use(?:Get|(?:Last)?Resolved|LoadableState)\s*(?:<[^()]*>)?\s*\(.*\);$
---

A read hook subscribes even when its result is discarded. An async read can
start a request on mount.

For each match, check:

1. Is the result discarded just to keep data warm? Name the interaction that
   would break without this subscription. Remove unused reads and let a
   control consume data it needs before a gesture, such as text to copy.
2. Which fields does the component read? If it reads only `.state`, use
   `useLoadableState`, so that new data with the same phase does not render it.
   Replace `useLastLoadable` only if a refetch should show as loading; otherwise
   settled content flashes on every refresh.
3. Does the component mount before the user opens the content that needs the data?
   Every visit and every test then pays for a request that most users never need.
   Move the hook into the component that mounts on open.
4. What should a refetch show? `useLoadable` returns to `loading`. When existing
   content should stay visible, use `useLastLoadable` instead of keeping a
   previous value in state.

Guides:
[Load and Mount on Demand](../react.md#load-and-mount-on-demand),
[Subscribe Only to Loadable State](../react.md#2-subscribe-only-to-loadable-state-when-data-is-not-used),
[Separate Presence from Payload](../react.md#4-separate-presence-from-payload).
