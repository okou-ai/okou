---
title: Inline callback ref
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
keywords:
  - \bref=\{\s*(\(|\w+\s*=>)
---

An inline callback ref has a new identity on every render, so React detaches and
attaches it each time. Its body runs again on every render, which slows tests and
wastes user CPU, and a wrapper can drop the cleanup that `onRef` returns.

For each match, check:

1. Can the element take the stable result of `useSet(ref$)` directly? This is the
   expected fix when the work needs the element at all.
2. Does the body write state, navigate, or acquire a listener, timer or
   subscription? Then it is a defect, not only a cost.
3. Does it only set a property or an attribute? Use the matching React prop.

Guide: [DOM lifecycle](../react.md#dom-lifecycle-use-onref).
