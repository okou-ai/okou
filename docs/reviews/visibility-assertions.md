---
title: Visibility assertions
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
keywords:
  - \.toBeVisible\(
---

`toBeVisible()` computes the style of the element and of every ancestor, which
slows the test. It also fails while an enter animation keeps the container at
`opacity: 0`, so the test starts to depend on animation timing.

For each match, check:

1. Is showing or hiding this element the behavior under test, for example content
   that stays in the DOM while it is hidden? Only then keep the assertion.
2. Does the test only need to know that the content rendered? Use
   `toBeInTheDocument()`. This is the expected fix.
3. Did a `findBy*` or `getBy*` query already find the same element? Do not check
   its visibility again.

Guide: [Assertions](../app/app-testing.md#assertions).
