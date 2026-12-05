import { cn, ScrollArea, ScrollBar } from "@okouai/ui";
import type { ReactNode, Ref, UIEventHandler } from "react";
import {
  SCROLL_FADE_Y_START_PERSISTENT,
  SCROLL_FADE_Y_START_WHEN_OVERFLOWING,
} from "../okou-page/scroll-fade.ts";

/**
 * The scroll region of a workspace page whose header stays in place.
 *
 * The header is laid out above this region rather than pinned inside it, so no
 * content ever passes beneath the header and the header never has to occlude
 * anything. It stays transparent and the workspace canvas shows through it in
 * every theme -- including the gradient palettes, whose canvas is a fill plus
 * an ambient light sized to the whole pane that no strip inside the pane can
 * repaint. Content leaving the top edge fades through the viewport's own mask
 * instead, and only once something has actually scrolled past that edge, so
 * the first row at rest is not faded.
 *
 * The region is a flex item that fills the rest of its column; the page keeps
 * its own `main`, so the landmark still covers whatever toolbar it covered
 * before -- Base UI's root and viewport carry `role="presentation"` and cannot
 * be the landmark themselves. `className` styles the viewport, the element
 * that scrolls, so a page keeps its padding, ref, focus target, busy state and
 * scroll handler on the element whose content they describe. The shared
 * `ScrollBar` replaces the native one, as it does for the chat transcript and
 * the chat list.
 *
 * Workspace pages rendered inside `PageScrollArea` hold interactive controls
 * (cards, links, buttons, switches), so their scroll region satisfies
 * `scrollable-region-focusable` through its descendants and defaults to
 * `tabIndex={-1}`: it remains programmatically focusable (for example, to
 * restore focus after deleting an item) without becoming an extra full-page
 * tab stop or flashing a viewport-wide outline on click + shortcut. Callers
 * with purely non-interactive overflowing content may opt back in with
 * `tabIndex={0}`. The content's `minWidth` is reset because Base UI sizes it
 * to `fit-content` for horizontal scrolling; this region only scrolls
 * vertically, and a fit-content minimum lets a `truncate` row widen the page
 * past the viewport instead of truncating.
 */
export function PageScrollArea({
  children,
  className,
  viewportRef,
  onScroll,
  tabIndex,
  busy,
  testId,
}: {
  readonly children: ReactNode;
  readonly className?: string;
  readonly viewportRef?: Ref<HTMLDivElement>;
  readonly onScroll?: UIEventHandler<HTMLDivElement>;
  readonly tabIndex?: number;
  readonly busy?: boolean;
  readonly testId?: string;
}) {
  const resolvedTabIndex = tabIndex ?? -1;
  return (
    <ScrollArea.Root className="min-h-0 flex-1">
      <ScrollArea.Viewport
        ref={viewportRef}
        data-testid={testId}
        tabIndex={resolvedTabIndex}
        onScroll={onScroll}
        aria-busy={busy}
        className={cn(
          "absolute inset-0",
          resolvedTabIndex >= 0
            ? SCROLL_FADE_Y_START_WHEN_OVERFLOWING
            : SCROLL_FADE_Y_START_PERSISTENT,
          className,
        )}
      >
        <ScrollArea.Content style={{ minWidth: 0 }}>
          {children}
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar />
    </ScrollArea.Root>
  );
}
