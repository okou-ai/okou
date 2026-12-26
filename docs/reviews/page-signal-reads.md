---
title: Page and root signals read inside signals
paths:
  - turbo/apps/platform/src/signals
keywords:
  - \bget\((inner)?([Pp]age|[Rr]oot)Signal\$\)
---

A command that reads `pageSignal$` or `rootSignal$` chooses its own lifetime. Its
caller can no longer cancel it, and a test has to set up a page to end it.

`ccstate/no-get-signal` checks local declarations and direct imports, including
renamed imports and namespace members. Check the caller's ownership and any
indirection through helpers or re-exports during review.

For each match, check:

1. Can the command take the signal as its final argument instead? The view or page
   setup that starts the work passes the signal it already has. This is the
   expected fix.
2. Is the read inside a `computed`? A `computed` must never read a signal.
3. Does a follow-up need to outlive a removed element? The element's signal
   has already aborted. Verify that the longer-lived owner passes its signal
   explicitly to the ref factory. Reading it with `get` is still a violation.

An existing read elsewhere in the file does not justify a new one.

Guides: [Asynchronous ownership](../app/platform-ccstate.md#asynchronous-ownership),
[Use the owner that outlives the change](../app/resize-observer.md#use-the-owner-that-outlives-the-change).
