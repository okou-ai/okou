---
title: Keyboard and pointer event handling
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
  - ":(exclude)*/__tests__/*"
keywords:
  - \.(?:preventDefault|stopPropagation|stopImmediatePropagation|preventBaseUIHandler)\s*(?:\?\.)?\(
  - \bon(?:KeyDown|KeyUp|PointerDown|MouseDown)(?:Capture)?\s*[=:]
  - \bon(?:Click|Focus|Blur)Capture\s*[=:]
  - \.addEventListener\s*\(\s*["'](?:keydown|keyup|pointerdown|mousedown|focusin|focusout)["']
---

1. What would the native control or Base UI do without this handler? Trace
   capture, activation and bubbling through the trigger and its wrappers.
   Can composing the trigger on one interactive element remove the conflict?
2. Which event must the handler consume? Check that each supported activation
   (Enter, Space or pointer) fires once. Preserve keyboard navigation, editor
   input, Escape and modifier-clicks where applicable.

Accept cancellation scoped to the action the handler owns, such as a form
submission or an editor shortcut. Check that unrelated keys still reach
their owner.

See [UI interaction contracts](../app/styles.md#ui-interaction-contracts).
