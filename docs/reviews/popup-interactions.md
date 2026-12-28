---
title: Focus, dismissal and popup placement
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
  - ":(exclude)*/__tests__/*"
keywords:
  - \.(?:focus|blur)\s*(?:\?\.)?\(
  - \b(?:initialFocus|finalFocus|onOpenAutoFocus|onCloseAutoFocus|tabIndex)\s*=(?!=)
  - (?:^|\s)(?:autoFocus|disablePointerDismissal)(?=[\s=/>]|$)
  - \b(?:onFocus|onBlur|modal|focusable)\s*=\s*[{"']
  - \b(?:details|eventDetails)\.cancel\s*\(
  - \b(?:FocusTrap|FocusScope|FloatingFocusManager)\b
  - \blocalPortal\b|\bportalContainer\s*=|\b\w*Portal\b.*\bcontainer\s*=
  - \bref=\{(?:host|\w*Host)(?:Ref)?\}
---

1. Who should receive focus on entry, Tab and dismissal? Check the native tab
   order, trigger ref and shared component defaults first. Can removing an
   override restore them? For an intentional handoff, check `initialFocus` or
   `finalFocus` and whether a delayed callback could steal focus back.
2. Which close reason or background interaction requires changing Base UI's
   defaults? Verify keyboard opening, Escape, outside press and focus return
   to a surviving control. Check that a modal keeps its background inert.
3. Can mounting a local portal move the trigger? Check the wrapper in the
   surrounding flex or grid layout. Press and release without moving the mouse
   in a real browser. If the popup closes, inspect the release target and Base
   UI's close reason before changing focus behavior.

Accept handlers that only observe focus, explicit focus for a user entering
an editor or terminal, and local portals needed for native fullscreen when
they preserve these interactions.

See [UI interaction contracts](../app/styles.md#ui-interaction-contracts) and
[portal ownership](../app/styles.md#floating-layers-and-portal-ownership).
