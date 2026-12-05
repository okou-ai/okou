/**
 * The bottom edge of a vertical scroller: content cut flat on the viewport's
 * edge reads as a rendering fault
 * rather than as "there is more below". Unconditional, because both consumers
 * scroll from the top and only ever have content under their bottom edge.
 *
 * A mask rather than a gradient overlay. The transcript ends where the composer
 * begins, and the softening belongs to the transcript rather than the surface
 * below it: a solid gradient painted over the pane can only fade toward one
 * flat colour, and the workspace canvas is not one under a gradient palette —
 * a `--background` gradient over a `--card` canvas ended in a visible band
 * across the pane's full width. Fading the content itself leaves whatever the
 * canvas paints untouched, so every theme keeps its own backdrop.
 *
 * The transcript, the shared thread and the Get started connector picker all
 * take it from here, so the distance cannot drift between them. The prefixed
 * property is spelled beside the standard one for the same reason
 * `composer-rail.tsx` spells it.
 */
export const SCROLL_FADE_Y_END = [
  "[-webkit-mask-image:linear-gradient(to_bottom,#000_calc(100%_-_20px),transparent_100%)]",
  "[mask-image:linear-gradient(to_bottom,#000_calc(100%_-_20px),transparent_100%)]",
].join(" ");

/**
 * The same fade at the *top* edge, drawn only while the scroller really does
 * have something above.
 *
 * The bottom edge of a list has a second way to say "there is more": whatever
 * the list sits above -- a rule, a footer -- already draws the boundary, so the
 * mask there is a choice, and the Get started connector list makes the other
 * one. The top edge has none: a row sliced flat against nothing is the
 * rendering fault, and it is the only thing between
 * the list and the words that introduce it.
 *
 * Conditional rather than unconditional like `SCROLL_FADE_Y_END`, whose
 * consumers always overflow: at rest the first row starts exactly at the edge,
 * and fading it there would state a hidden row that does not exist. Base UI's
 * `ScrollArea.Viewport` already publishes the answer as its own
 * `data-overflow-y-start`, so this reads it off the element it masks instead
 * of measuring the box a second time. It needs no `group` on the root: a
 * page-wide scroller holds content that uses the unnamed `group-hover`, and an
 * unnamed `group` around all of it would light up every such child whenever
 * the pointer is anywhere on the page.
 *
 * `PageScrollArea` takes it for every workspace page whose header stays in
 * place, so content fades as it passes under the header instead of the header
 * painting a backdrop over the canvas.
 *
 * The 20px matches the end fade, and is spelled literally because Tailwind
 * scans for class names rather than resolving constants. The two are one
 * decision; change them together.
 */
export const SCROLL_FADE_Y_START_WHEN_OVERFLOWING = [
  "not-focus-visible:data-[overflow-y-start]:[-webkit-mask-image:linear-gradient(to_bottom,transparent_0,#000_20px)]",
  "not-focus-visible:data-[overflow-y-start]:[mask-image:linear-gradient(to_bottom,transparent_0,#000_20px)]",
].join(" ");

/**
 * Top-edge fade for non-tabbable page scroll regions (`tabIndex={-1}`), which
 * do not paint a viewport focus outline and therefore keep their fade intact
 * when a keyboard shortcut fires after a pointer click inside the pane.
 */
export const SCROLL_FADE_Y_START_PERSISTENT = [
  "data-[overflow-y-start]:[-webkit-mask-image:linear-gradient(to_bottom,transparent_0,#000_20px)]",
  "data-[overflow-y-start]:[mask-image:linear-gradient(to_bottom,transparent_0,#000_20px)]",
].join(" ");

/**
 * For a Base UI `ScrollArea`, each horizontal edge fades only
 * while the scroller has content past it, read off the `ScrollArea.Root`'s
 * `data-overflow-x-start` / `data-overflow-x-end` — the root carries `group`,
 * as `SCROLL_FADE_Y_WHEN_OVERFLOWING` does. The presentation template detail
 * filmstrip takes it, so a thumbnail at the dialog's edge reads as "more this
 * way" rather than as a tile cut flat.
 *
 */
export const SCROLL_FADE_X_WHEN_OVERFLOWING = [
  "not-focus-visible:group-data-[overflow-x-start]:[-webkit-mask-image:linear-gradient(to_right,transparent_0,#000_24px)]",
  "not-focus-visible:group-data-[overflow-x-start]:[mask-image:linear-gradient(to_right,transparent_0,#000_24px)]",
  "not-focus-visible:group-data-[overflow-x-end]:[-webkit-mask-image:linear-gradient(to_right,#000_calc(100%_-_24px),transparent_100%)]",
  "not-focus-visible:group-data-[overflow-x-end]:[mask-image:linear-gradient(to_right,#000_calc(100%_-_24px),transparent_100%)]",
  "not-focus-visible:group-data-[overflow-x-start]:group-data-[overflow-x-end]:[-webkit-mask-image:linear-gradient(to_right,transparent_0,#000_24px,#000_calc(100%_-_24px),transparent_100%)]",
  "not-focus-visible:group-data-[overflow-x-start]:group-data-[overflow-x-end]:[mask-image:linear-gradient(to_right,transparent_0,#000_24px,#000_calc(100%_-_24px),transparent_100%)]",
].join(" ");

/**
 * Both vertical edges, each drawn only while the scroller has content past it:
 * for a short list in a popover that can sit at rest, mid-scroll, or at the
 * end. Reads Base UI's `data-overflow-y-start` / `data-overflow-y-end` off the
 * `ScrollArea.Root`, which has to carry `group`. The stacked variant is more
 * specific than either single one, so it wins while both edges overflow.
 *
 * The 20px matches the other vertical fades; change them together.
 */
export const SCROLL_FADE_Y_WHEN_OVERFLOWING = [
  "not-focus-visible:group-data-[overflow-y-start]:[-webkit-mask-image:linear-gradient(to_bottom,transparent_0,#000_20px)]",
  "not-focus-visible:group-data-[overflow-y-start]:[mask-image:linear-gradient(to_bottom,transparent_0,#000_20px)]",
  "not-focus-visible:group-data-[overflow-y-end]:[-webkit-mask-image:linear-gradient(to_bottom,#000_calc(100%_-_20px),transparent_100%)]",
  "not-focus-visible:group-data-[overflow-y-end]:[mask-image:linear-gradient(to_bottom,#000_calc(100%_-_20px),transparent_100%)]",
  "not-focus-visible:group-data-[overflow-y-start]:group-data-[overflow-y-end]:[-webkit-mask-image:linear-gradient(to_bottom,transparent_0,#000_20px,#000_calc(100%_-_20px),transparent_100%)]",
  "not-focus-visible:group-data-[overflow-y-start]:group-data-[overflow-y-end]:[mask-image:linear-gradient(to_bottom,transparent_0,#000_20px,#000_calc(100%_-_20px),transparent_100%)]",
].join(" ");
