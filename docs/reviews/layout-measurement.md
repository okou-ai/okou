---
title: Layout measured in TypeScript
paths:
  - turbo/apps/platform/src
  - turbo/packages/ui/src
  - ":(exclude)*/__tests__/*"
keywords:
  - \bgetBoundingClientRect\(
  - \boffset(Width|Height)\b
  - \b(requestAnimationFrame|animationFrame)\(
---

Reading a size in TypeScript makes the browser calculate the layout immediately,
which wastes user CPU. The number is also outdated as soon as the content or the
window changes.

For each match, check whether CSS can produce the same result:

1. Does the size choose a layout, a width or a scale? Use container queries and
   units, flex wrapping, grid, `min()` or `clamp()`.
2. Does it truncate or fit content? Use `truncate`, `line-clamp-*`,
   `aspect-ratio` or `object-fit`.
3. Does it keep an element in place while the content scrolls? Use `sticky`.
4. Does a frame callback move or fade an element? Use a CSS transition or
   animation.

Accept a measurement that CSS cannot replace, such as keeping the reading position
when content is added above it.

Guide: [Use CSS for layout](../app/resize-observer.md#use-css-for-layout).
