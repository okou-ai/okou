import { Collapsible } from "@base-ui/react/collapsible";
import { Separator } from "@base-ui/react/separator";
import { Button } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { ChevronRight, History } from "lucide-react";
import { useTranslation } from "react-i18next";
import { chatListBindings$ } from "../../signals/chat-page/chat-list-bindings.ts";
import {
  expandRecents$,
  recentThreads$,
  recentsCount$,
  recentsLimit$,
  recentsPanelRef$,
  recentsResizing$,
  resetRecents$,
  resizeRecents$,
} from "../../signals/chat-page/thread-recents.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { RecentChatThreadRows } from "./sidebar-threads.tsx";

// Use the horizontal base-vega handle. The panel sizes in whole chat rows,
// so the existing drag command owns the split instead of a percentage layout.
function RecentsDivider({ count, limit }: { count: number; limit: number }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const resizing = useGet(recentsResizing$);
  const resize = useSet(resizeRecents$);
  const reset = useSet(resetRecents$);
  return (
    <Separator
      data-slot="resizable-handle"
      orientation="horizontal"
      tabIndex={0}
      aria-label={t(($) => {
        return $.appShell.sidebar.resizeRecents;
      })}
      aria-valuemin={0}
      aria-valuemax={limit}
      aria-valuenow={count}
      data-resizing={resizing ? "" : undefined}
      className="group/resize relative z-10 my-1.5 flex h-px w-full cursor-row-resize touch-none items-center justify-center bg-divider after:absolute after:inset-x-0 after:top-1/2 after:h-3 after:-translate-y-1/2 focus-visible:ring-1 focus-visible:ring-ring focus-visible:outline-hidden mac-window:after:[app-region:no-drag]"
      onDoubleClick={reset}
      onPointerDown={(event) => {
        if (event.button === 0) {
          event.preventDefault();
          resize(
            event.currentTarget,
            {
              pointerId: event.pointerId,
              startY: event.clientY,
              initial: count,
              limit,
            },
            signal,
          );
        }
      }}
    >
      <span className="h-1 w-6 shrink-0 rounded-lg bg-border transition-colors group-hover/resize:bg-muted-foreground/50 group-data-[resizing]/resize:bg-muted-foreground" />
    </Separator>
  );
}

export function ThreadRecents() {
  const { t } = useTranslation();
  const threads = useLastResolved(recentThreads$) ?? [];
  const limit = Math.min(useGet(recentsLimit$), Math.max(1, threads.length));
  const count = Math.min(useGet(recentsCount$), limit);
  const expand = useSet(expandRecents$);
  const panelRef = useSet(recentsPanelRef$);
  const layoutRef = useSet(useGet(chatListBindings$).layoutRef$);
  const label = t(($) => {
    return $.appShell.sidebar.recents;
  });
  return (
    <section ref={panelRef} aria-label={label} className="shrink-0 px-3 pb-2">
      <RecentsDivider count={count} limit={limit} />
      <Collapsible.Root open={count > 0} onOpenChange={expand}>
        <Collapsible.Trigger
          render={
            <Button
              variant="quiet"
              size="sm"
              className="group/recents h-8 w-full justify-start gap-2 px-2 font-semibold"
            />
          }
        >
          <History aria-hidden className="size-3.5 text-muted-foreground" />
          {label}
          <ChevronRight
            aria-hidden
            className="size-3 text-muted-foreground group-aria-expanded/recents:rotate-90"
          />
        </Collapsible.Trigger>
        <Collapsible.Panel className="overflow-clip">
          {threads.length === 0 && (
            <p
              ref={layoutRef}
              className="h-8 truncate px-2 text-xs leading-8 text-muted-foreground"
            >
              {t(($) => {
                return $.appShell.sidebar.recentsEmpty;
              })}
            </p>
          )}
          <RecentChatThreadRows items={threads.slice(0, count)} />
        </Collapsible.Panel>
      </Collapsible.Root>
    </section>
  );
}
