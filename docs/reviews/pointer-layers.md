---
title: Pointer targets and stacking order
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
  - ":(exclude)*/__tests__/*"
  - ":(exclude)*/css/vendor/*"
keywords:
  - \bpointer-events-auto\b
  - (?:^|[\s"'`!])pointer-events-none\b
  - (?:^|[\s"'`:!])z-(?:\d+\b|\[|\()
  - \b(?:pointerEvents|zIndex|pointer-events|z-index)\s*(?::|=(?!=))
---

1. Which element receives the press and release? Check whether an extra
   wrapper, backdrop or misplaced portal intercepts input. Can fixing that
   layer remove the need to re-enable clicks on its children?
2. Which elements actually overlap? Check clipping, stacking contexts and the
   shared primitive's portal order before raising a control. Verify keyboard
   access too. Disabling pointer events leaves focusable elements in the tab
   order.

Accept decoration that lets input through and intentional local overlap that
keeps the surrounding controls and modal boundary intact.

See [UI layering](../app/layering.md) and
[stacking ownership](../app/styles.md#stacking-ownership).
