---
title: onRef
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
keywords:
  - \bonRef\s*(?:<[^()]*>)?\s*\(
---

Most `onRef` uses are a bad smell: a render effect doing what a command should
do. The work runs whenever React mounts the element, and the operation that
caused the mount cannot await, cancel or report it. Tests have to render the
element and wait for the effect, and users pay CPU on every remount.

For each match, find what caused the element to mount, then check:

1. Does the command use its element parameter? If it is unused, the DOM is only
   a lifecycle trigger. The work belongs in the causing command or in page setup.
2. Could the click, submit, selection or navigation that caused the mount do this
   work after its state write? If so, it belongs in that command.
3. Does it put the element or a measurement into state that a component
   subscribes to? An event handler's command reads the element with `get`, and an
   unchanged measurement must not write state.
4. Does the provided `AbortSignal` release everything it acquires?

Accept `onRef` when the work needs this mounted element: its own initial focus,
selection or scroll position, a DOM listener that a React prop cannot express,
registering the element for a command, or an editor, iframe or browser resource
with the same lifetime. Otherwise report a finding that names the command that
should own the work.

Guides: [DOM lifecycle](../react.md#dom-lifecycle-use-onref),
[Continue Orchestration in the Command](../app/resize-observer.md#continue-orchestration-in-the-command).
