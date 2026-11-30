import { ScrollArea } from "@base-ui/react/scroll-area";
import { cn, ScrollBar } from "@okouai/ui";
import type { ReactNode, Ref, UIEventHandler } from "react";
import { SCROLL_FADE_Y_START_WHEN_OVERFLOWING } from "../okou-page/scroll-fade.ts";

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
 * `tabIndex` is forwarded only when a page supplies one: an explicit
 * `undefined` would override the viewport's own focusability, which Base UI
 * keeps reachable from the keyboard while the region scrolls. The content's
 * `minWidth` is reset because Base UI sizes it to `fit-content` for horizontal
 * scrolling; this region only scrolls vertically, and a fit-content minimum
 * lets a `truncate` row widen the page past the viewport instead of
 * truncating.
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
  return (
    <ScrollArea.Root className="min-h-0 flex-1">
      <ScrollArea.Viewport
        ref={viewportRef}
        data-slot="scroll-area-viewport"
        data-testid={testId}
        {...(tabIndex === undefined ? {} : { tabIndex })}
        onScroll={onScroll}
        aria-busy={busy}
        className={cn(
          "absolute inset-0 focus:outline-none",
          SCROLL_FADE_Y_START_WHEN_OVERFLOWING,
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
