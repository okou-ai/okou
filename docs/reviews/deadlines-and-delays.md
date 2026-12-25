---
title: Deadlines and delays
paths:
  - turbo/apps/platform/src
  - ":(exclude)*/__tests__/*"
  - ":(exclude)*/mocks/*"
keywords:
  - \bPromise\.race\(
  - \bdelay\(
  - \bAbortSignal\.(any|timeout)\(
---

A chosen duration is a guess. It is too short on a slow connection and a wasted
wait on a fast one, for users and for tests.

For each match, check:

1. Does `Promise.race` or a timeout stand in for cancellation? The losing work
   continues in the background. Pass the owner's signal to the operation.
2. Does `delay` wait for something that reports its own completion, such as a
   request, an event or a transition? Await that instead.
3. Is it part of a retry or a polling loop? The transport or the SDK owns
   retries, and periodic work uses `setLoop` or `waitLoopUntil`.
4. Does `AbortSignal.any` combine several owners? Take one owner's signal, and
   use `resetSignal()` for work that a newer request replaces.

Accept a protocol timeout in the transport that owns it, and a duration that the
product defines, such as how long a confirmation stays on screen.

Guide: [Asynchronous ownership](../app/platform-ccstate.md#asynchronous-ownership).
