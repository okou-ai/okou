---
title: Failures accepted as results
paths:
  - turbo/apps/platform/src
  - ":(exclude)*/__tests__/*"
  - ":(exclude)*/mocks/*"
keywords:
  - \bPromise\.allSettled\(\[[^,]*(\]|$)
  - \baccept\(.*\[[^\]]*\b[45]\d\d\b
  - ^\[(\d{3},\s*)*[45]\d\d(,\s*\d{3})*,?\],?$
---

These calls turn a failure into an ordinary value. The shared error handling no
longer sees it, so the user can get an empty or outdated view without an error.

For `accept` with an error status, check:

1. Does the contract give this status a meaning in the product, such as 404 for a
   deleted item? If not, remove the status and let `accept` report the failure.
2. Does the code below handle the status separately? Returning the same empty
   value as a successful response hides the failure.

For `Promise.allSettled`, check:

1. Does it wait for a single operation? Then it is `settle`, which lint forbids,
   under another name. Await the operation and let the failure propagate.
2. With several operations, is every rejected result read? An ignored one is a
   swallowed failure.

Guides: [Handling API responses](../app/platform-ccstate.md#handling-api-responses),
[settle and bestEffort](../app/signals/settle.md).
