---
title: Signal creation during a read
paths:
  - turbo/apps/platform/src/signals
  - ":(exclude)*/__tests__/*"
keywords:
  - ^(?!.*\bfunction\s+create).*\bcreate\w+(?:Signals|Session)\s*(?:<[^()]*>)?\s*\(
  - \bcomputed\(.*\b(?:computed|command|state)\(
  - \b(?:map|flatMap)\(\s*create\w+(?:Signals|Session)\b
  - \b(?:map|flatMap)\(.*\b(?:computed|command|state)\(
---

Trace each call back to its owner, including any surrounding list projection.
For a factory reached from a computed read, answer these questions.

1. What survives a refetch with the same IDs? Look for replaced drafts,
   subscriptions or requests, especially a new set per row.
2. Can the read select an existing instance or take an ID as an input?
3. Does the factory start a write, create a remote session or acquire a
   resource? Identify the command or setup that should own that action.

Accept construction once per real owner and cheap, read-only projections
with no independent state or effects. Follow helpers that can hide a
`state()` call from lint.

Guide: [Signals and commands](../app/platform-ccstate.md#signals-and-commands).
