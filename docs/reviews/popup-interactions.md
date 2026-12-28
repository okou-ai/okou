---
title: Popup focus and pointer targets
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
  - ":(exclude)*/__tests__/*"
keywords:
  - \.(?:focus|blur)\s*(?:\?\.)?\(
  - \b(?:initialFocus|finalFocus|onOpenAutoFocus|onCloseAutoFocus)\s*=
  - \b(?:FocusTrap|FocusScope|FloatingFocusManager)\b
  - \blocalPortal\b|\bportalContainer\s*=|\b\w*Portal\b.*\bcontainer\s*=
  - \bref=\{(?:host|\w*Host)(?:Ref)?\}
---

1. Does the change take over focus or dismissal from a shared trigger and
   popup? Keep those behaviors with Base UI. For an intentional handoff, check
   where focus lands and whether a delayed callback could steal it back.
   Verify keyboard opening, Escape and focus return to a surviving control.
2. Can mounting a local portal move the trigger? Check the wrapper in the
   surrounding flex or grid layout. Press and release without moving the mouse
   in a real browser. If the popup closes, inspect the release target and Base
   UI's close reason before changing focus behavior.

Accept explicit focus for a user entering an editor or terminal and local
portals needed for native fullscreen when they preserve these interactions.

See [UI interaction contracts](../app/styles.md#ui-interaction-contracts) and
[portal ownership](../app/styles.md#floating-layers-and-portal-ownership).
