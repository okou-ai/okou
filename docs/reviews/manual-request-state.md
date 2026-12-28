---
title: Manual loading and error state
paths:
  - turbo/apps/platform/src
keywords:
  - \bstate\s*(?:<\s*(?:[\w.]+\s*\|\s*)*Promise\s*<|\(\s*Promise\.)
  - \w*([Ll]oading|[Bb]usy|[Ss]aving|[Ss]ubmitting|[Dd]eleting|[Uu]ploading|[Pp]ending|[Ee]rror|[Ff]ailed)\w*\$\s*[=:]\s*state\b
---

A loadable already reports whether an operation is running and how it failed. A
hand-written flag has to be set and cleared on every path, and it stays wrong
after a cancelled or missed one.

For each match, find every write to the state, then check:

1. Is it written around an `await`, for example set before a request and cleared
   after it? Then it duplicates the request lifecycle. Read the phase from
   `useLoadable` or `useLoadableSet` where the operation is used.
2. Does it hold an error only so that the view can render it? Read the loadable's
   error instead.
3. Does a state hold an in-flight promise or a function bound to a lifetime?
   Trace its writes and follow the reader through type aliases and helpers.
   For a pure query, store the selection and reload version, read the ordinary
   client in an async computed, and let a loadable report progress. Keep
   cancellation for writes, subscriptions and resource cleanup in commands.
   For a write receipt or ordered stream, explain why it needs to be shared.

Accept a domain phase that the product itself defines, such as `authorized` or
`expired`, data that waits to be sent, and progress that a loadable cannot
express, such as uploaded bytes.

Guide:
[Separate loading state from business state](../react.md#separate-loading-state-from-business-state).
