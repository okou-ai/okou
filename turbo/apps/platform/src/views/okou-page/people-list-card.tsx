import { Badge, cn } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { ChevronRight, Users } from "lucide-react";
import { useTranslation } from "react-i18next";

import type { PeopleListSignals } from "../../signals/chat-page/people-list-block.ts";
import {
  activeSidebarPeopleListId$,
  openThreadPeopleList$,
} from "../../signals/chat-page/thread-sidebar-coordinator.ts";

const SKELETON_BAR_CLASS =
  "block rounded-lg bg-skeleton motion-safe:animate-skeleton-pulse";

export function PeopleListCard({
  signals,
}: {
  readonly signals: PeopleListSignals;
}) {
  const { t } = useTranslation();
  const listLoadable = useLastLoadable(signals.list$);
  const activeListId = useGet(activeSidebarPeopleListId$);
  const openList = useSet(openThreadPeopleList$);

  const list = listLoadable.state === "hasData" ? listLoadable.data : undefined;
  const active = activeListId === signals.listId;

  return (
    <div
      data-testid="people-list-card-shell"
      className="flex h-[76px] w-full max-w-xl items-center"
    >
      <button
        type="button"
        data-testid="people-list-card"
        disabled={list === null}
        onClick={() => {
          openList(signals);
        }}
        className={cn(
          "group flex h-full w-full items-center gap-3 rounded-[var(--okou-chat-card-radius)] border px-3.5 text-left transition-colors",
          active
            ? "border-primary/60 bg-primary/5"
            : "border-border/70 bg-card hover:border-border hover:bg-muted/30",
          list === null && "cursor-default opacity-70",
        )}
      >
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-foreground">
          <Users size={18} />
        </div>

        <div className="min-w-0 flex-1">
          {listLoadable.state === "loading" && list === undefined ? (
            <div className="space-y-1.5">
              <span className={cn(SKELETON_BAR_CLASS, "h-4 w-44")} />
              <span className={cn(SKELETON_BAR_CLASS, "h-3.5 w-60")} />
            </div>
          ) : list === null ? (
            <div className="truncate text-sm text-muted-foreground">
              {t(($) => {
                return $.people.list.unavailable;
              })}
            </div>
          ) : list ? (
            <>
              <div className="flex items-center gap-2">
                <span className="truncate text-[0.9375rem] font-medium text-foreground">
                  {list.title}
                </span>
                {list.skillSlug && (
                  <Badge className="shrink-0 text-[11px]">
                    {list.skillSlug}
                  </Badge>
                )}
              </div>
              <div className="mt-0.5 flex items-center gap-2 truncate text-xs text-muted-foreground tabular-nums">
                <span>
                  {t(
                    ($) => {
                      return $.people.list.counts;
                    },
                    {
                      total: list.totalCount,
                      liked: list.likedCount,
                      selected: list.selectedCount,
                    },
                  )}
                </span>
                {list.verifiedEmailCount > 0 && (
                  <>
                    <span>·</span>
                    <span className="text-emerald-700 dark:text-emerald-400">
                      {t(
                        ($) => {
                          return $.people.list.verifiedCount;
                        },
                        { count: list.verifiedEmailCount },
                      )}
                    </span>
                  </>
                )}
              </div>
            </>
          ) : null}
        </div>

        <ChevronRight
          size={16}
          className="shrink-0 text-muted-foreground transition-transform group-hover:translate-x-0.5"
        />
      </button>
    </div>
  );
}
