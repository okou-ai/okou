import { Collapsible } from "@base-ui/react/collapsible";
import { Button } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { ChevronRight, History } from "lucide-react";
import { useTranslation } from "react-i18next";
import { formatCompactChatTimestamp } from "../../i18n/format.ts";
import { chatListBindings$ } from "../../signals/chat-page/chat-list-bindings.ts";
import { loadLeftThread$ } from "../../signals/chat-page/chat-thread-pane-navigation.ts";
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
import {
  monthDayFormat$,
  monthDayYearFormat$,
  timeFormat$,
} from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ChatProjectLabel } from "../projects/project-icon.tsx";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { Link } from "../router/link.tsx";
import { ResizeSeam } from "./resize-seam.tsx";

function RecentsDivider({ count, limit }: { count: number; limit: number }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const resizing = useGet(recentsResizing$);
  const resize = useSet(resizeRecents$);
  const reset = useSet(resetRecents$);
  return (
    <ResizeSeam
      orientation="horizontal"
      label={t(($) => {
        return $.appShell.sidebar.resizeRecents;
      })}
      valueMin={0}
      valueMax={limit}
      valueNow={count}
      resizing={resizing}
      className="z-10 border-t border-border"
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
    />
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
  const openThread = useSet(loadLeftThread$);
  const time = useGet(timeFormat$);
  const monthDay = useGet(monthDayFormat$);
  const monthDayYear = useGet(monthDayYearFormat$);
  const label = t(($) => {
    return $.appShell.sidebar.recents;
  });
  return (
    <section
      ref={panelRef}
      aria-label={label}
      className="relative shrink-0 px-3 pb-2"
    >
      <RecentsDivider count={count} limit={limit} />
      <span
        aria-hidden
        className="pointer-events-none absolute top-0 left-1/2 h-1 w-9 -translate-x-1/2 -translate-y-1/2 rounded-full bg-muted-foreground/50"
      />
      <Collapsible.Root
        open={count > 0}
        onOpenChange={expand}
        className="pt-1.5"
      >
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
          {threads.slice(0, count).map(({ id, title, project, openedAt }) => {
            return (
              <Link
                key={id}
                ref={layoutRef}
                pathname="/chats/:threadId"
                options={{ pathParams: { threadId: id } }}
                onClick={(event) => {
                  if (shouldHandleLinkClick(event)) {
                    event.preventDefault();
                    openThread(id);
                  }
                }}
                className="flex h-8 items-center gap-2 rounded-lg px-2 text-sm text-sidebar-foreground hover:bg-state-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
              >
                <span className="min-w-0 flex-1 truncate">
                  {title ??
                    t(($) => {
                      return $.chat.newChat;
                    })}
                </span>
                {project && <ChatProjectLabel project={project} />}
                <time
                  dateTime={openedAt}
                  className="shrink-0 text-xs tabular-nums text-muted-foreground"
                >
                  {formatCompactChatTimestamp(openedAt, {
                    time,
                    monthDay,
                    monthDayYear,
                  })}
                </time>
              </Link>
            );
          })}
        </Collapsible.Panel>
      </Collapsible.Root>
    </section>
  );
}
