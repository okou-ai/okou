import type { ReactNode, UIEvent } from "react";
import { cn, ScrollArea, ScrollBar } from "@okouai/ui";
import { useSet } from "ccstate-react";
import type { SidebarChatThreadScrollSignals } from "../../signals/chat-page/sidebar-chat-thread-scroll.ts";

interface OverlayScrollAreaProps {
  readonly "aria-label": string;
  readonly viewportClassName?: string;
  readonly contentClassName?: string;
  readonly children: ReactNode;
  readonly scrollSignals: SidebarChatThreadScrollSignals;
  readonly "data-testid"?: string;
}

/** Sidebar scroll state with shadcn's Base UI scrollbar styling. */
export function OverlayScrollArea({
  "aria-label": ariaLabel,
  viewportClassName,
  contentClassName,
  children,
  scrollSignals,
  "data-testid": dataTestId,
}: OverlayScrollAreaProps) {
  const setScrollMetrics = useSet(scrollSignals.setScrollMetrics$);
  const setViewportRef = useSet(scrollSignals.setScrollViewport$);

  const handleScroll = (event: UIEvent<HTMLDivElement>) => {
    const element = event.currentTarget;
    setScrollMetrics({
      scrollTop: element.scrollTop,
      clientHeight: element.clientHeight,
    });
  };

  return (
    <ScrollArea.Root className="min-h-0 flex-1">
      <ScrollArea.Viewport
        ref={setViewportRef}
        className={cn("h-full", viewportClassName)}
        onScroll={handleScroll}
        // Every row is a link or button, so keyboard users move and scroll
        // through the rows; the list itself never takes focus.
        focusable={false}
        role="region"
        aria-label={ariaLabel}
        data-testid={dataTestId}
      >
        <ScrollArea.Content className={contentClassName}>
          {children}
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar data-testid="sidebar-scrollbar" />
    </ScrollArea.Root>
  );
}
