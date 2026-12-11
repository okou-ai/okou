import type { ReactNode } from "react";
import { cn, ScrollArea, ScrollBar } from "@okouai/ui";

/**
 * The tray's choices, in one window that keeps the same height for every
 * capability and type, so switching between them changes what is in the tray
 * and never moves the greeting above it. 240px above the tray's foot is what
 * Find people's two rows of cards take; a catalog taller than that scrolls
 * down inside the window instead of running sideways. Each type opens at its
 * top, so the window is keyed by the type it shows. A tray without a header
 * row gives the window that row's height through `--capability-tray-body`.
 *
 * The window runs down through the tray's bottom padding to the tray's foot,
 * which tucks under the composer: a row that does not fit slides under the
 * composer's edge, the way the page's own scroller does, rather than being cut
 * or faded short of it. The same padding sits inside the window instead, so a
 * window that fits, and one scrolled to its end, still stops its last row where
 * the tray's padding would. `ScrollArea.Root` stops at the top of that bottom
 * padding, while the viewport extends 40px past it, so the overlay scrollbar
 * track stays above the composer.
 *
 * The window also bleeds through the tray's side padding and puts it back
 * inside, so the overlay scrollbar sits in the tray's gutter rather than over
 * the covers. It does the same with the 16px above it, the tray's top padding
 * or the gap under a header line: a cover scrolled up runs to the tray's top
 * edge, or to the foot of the line over it, instead of vanishing in a strip of
 * empty tint short of that edge. At rest the covers keep their place, and the
 * same 16px holds the focus ring of a card in the first row. The window keeps
 * its scroll to itself at either end.
 */
export function CapabilityTrayBody({
  children,
  className,
}: {
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <ScrollArea.Root
      className={cn(
        "relative -mx-4 -mt-4 h-[calc(var(--capability-tray-body,15.25rem)+0.75rem)] sm:-mx-5",
        className,
      )}
    >
      <ScrollArea.Viewport
        focusable={false}
        className="h-[calc(100%+2.5rem)] overscroll-contain px-4 pt-4 pb-10 sm:px-5"
      >
        <ScrollArea.Content>{children}</ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar />
    </ScrollArea.Root>
  );
}
