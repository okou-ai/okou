import { useSet, useLastLoadable, useLastResolved } from "ccstate-react";
import type { ComponentType, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { ArrowUpRight, Clock3 } from "lucide-react";
import { Button, Skeleton, cn, listRowDividerClassName } from "@okouai/ui";
import type { QueueResponse } from "@okouai/api-contracts/contracts/runs";
import { user$ } from "../../signals/auth.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { closeSettingsModal$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { closeQueuePanel$ } from "../../signals/queue-page/queue-panel-state.ts";
import {
  activeComputerThreads$,
  queueData$,
  reloadQueueData$,
} from "../../signals/queue-page/queue-signals.ts";

import { SettingsGroup } from "./components/settings/settings-list.tsx";
import { ChatThreadStateIndicator } from "./sidebar-shared.tsx";
import { Link } from "../router/link.tsx";

type Usage = QueueResponse["concurrency"];
type Surface = "settings" | "panel";

function personalUsage(usage: Usage | undefined, userId: string | undefined) {
  return (
    usage?.memberUsage.find((member) => {
      return member.userId === userId;
    })?.active ?? 0
  );
}

function ActivityBar({
  usage,
  mine,
}: {
  readonly usage: Usage;
  readonly mine: number;
}) {
  const { active, limit, available } = usage;
  if (!limit) {
    return null;
  }
  // A single scale for both small and large workspaces. Empty segments have
  // no gaps. Keep a small personal share visible even on a large plan.
  return (
    <div
      aria-hidden
      className="flex h-1.5 overflow-hidden rounded-full bg-muted"
    >
      <span
        className={cn(
          "bg-primary motion-safe:transition-[flex-grow] motion-safe:duration-300 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]",
          mine > 0 && "min-w-1",
        )}
        style={{ flex: Math.min(mine, active) }}
      />
      <span
        className={cn(
          "motion-safe:transition-[flex-grow] motion-safe:duration-300 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]",
          available === 0 ? "bg-foreground/75" : "bg-muted-foreground/60",
        )}
        style={{ flex: Math.max(0, active - mine) }}
      />
      <span
        className="motion-safe:transition-[flex-grow] motion-safe:duration-300 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]"
        style={{ flex: Math.max(0, available) }}
      />
    </div>
  );
}

function WaitHint() {
  const { t } = useTranslation();
  return (
    <p
      role="status"
      className="flex items-start gap-2 rounded-surface-compact bg-brand-subtle p-3 text-[13px]"
    >
      <Clock3 aria-hidden className="mt-0.5 size-4 shrink-0" />
      {t(($) => {
        return $.computers.waitHint;
      })}
    </p>
  );
}

// A chat can disappear before its slot is released. Never infer capacity,
// task completion, or device assignment from this list.
function ActiveChats({
  usage,
  surface,
}: {
  readonly usage: Usage | undefined;
  readonly surface: Surface;
}) {
  const closeSettings = useSet(closeSettingsModal$);
  const closePanel = useSet(closeQueuePanel$);
  const { t } = useTranslation();
  const threads = useLastLoadable(activeComputerThreads$);
  const user = useLastResolved(user$);
  const untitled = t(($) => {
    return $.projects.untitledThread;
  });
  const chats = threads.state === "hasData" ? threads.data : undefined;
  const mine = personalUsage(usage, user?.id);
  return (
    <SettingsGroup
      surfaceClassName="overflow-hidden"
      title={
        <>
          {t(($) => {
            return $.computers.active;
          })}{" "}
          <span className="ml-1 font-normal text-muted-foreground tabular-nums">
            {chats?.length}
          </span>
        </>
      }
      footer={
        user && usage && chats?.length && mine !== chats.length
          ? t(($) => {
              return $.computers.scopeHint;
            })
          : undefined
      }
    >
      {threads.state === "hasError" ? (
        <p role="alert" className="py-4 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.relations.loadFailed;
          })}
        </p>
      ) : !chats ? (
        <div className="flex h-12 items-center gap-3" aria-busy="true">
          <Skeleton className="size-4 shrink-0 rounded-full" />
          <Skeleton className="h-3.5 w-1/2" />
        </div>
      ) : chats.length === 0 ? (
        <p className="py-4 text-sm text-muted-foreground">
          {t(($) => {
            return mine ? $.computers.scopeHint : $.computers.empty;
          })}
        </p>
      ) : (
        chats.map((item, index) => {
          return (
            <div key={item.id} className={listRowDividerClassName}>
              <Link
                pathname="/chats/:threadId"
                beforeNavigate={
                  surface === "settings" ? closeSettings : closePanel
                }
                options={{ pathParams: { threadId: item.id } }}
                className="group -mx-5 flex min-h-12 min-w-0 items-center gap-3 px-5 py-2 outline-none transition-colors hover:bg-state-hover focus-visible:bg-state-hover focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
              >
                {/* The same breathing glyph the chat list shows for this chat. */}
                <span className="flex size-5 shrink-0 items-center justify-center">
                  <ChatThreadStateIndicator state="running" rowIndex={index} />
                </span>
                <span className="min-w-0 flex-1 truncate text-sm font-medium">
                  {item.title || untitled}
                </span>
                <ArrowUpRight
                  aria-hidden
                  className="size-4 shrink-0 text-muted-foreground transition-colors group-hover:text-foreground"
                />
              </Link>
            </div>
          );
        })
      )}
    </SettingsGroup>
  );
}

function WorkspaceUsage({
  usage,
  action,
}: {
  readonly usage: Usage;
  readonly action: ReactNode;
}) {
  const { t } = useTranslation();
  const user = useLastResolved(user$);
  const mine = personalUsage(usage, user?.id);
  const { active, limit, available } = usage;
  const full = available === 0;
  return (
    <SettingsGroup
      footer={t(($) => {
        return $.computers.sharedPrivacy;
      })}
    >
      <div className="grid min-w-0 gap-4 py-4">
        <div className="flex min-h-8 flex-wrap items-center justify-between gap-x-6 gap-y-3">
          <h3 className="text-base font-semibold text-foreground tabular-nums">
            {limit
              ? t(
                  ($) => {
                    return $.computers.inUse;
                  },
                  { active, limit },
                )
              : t(
                  ($) => {
                    return $.computers.unlimited;
                  },
                  { active },
                )}
          </h3>
          {action}
        </div>
        <div className="grid gap-3" role="status" aria-atomic="true">
          <ActivityBar usage={usage} mine={mine} />
          <dl className="flex flex-wrap gap-x-6 gap-y-1.5 text-[13px]">
            {user && (
              <>
                <UsageItem
                  dot="bg-primary"
                  label={t(($) => {
                    return $.settings.workspace.members.you;
                  })}
                  value={mine}
                />
                <UsageItem
                  dot={full ? "bg-foreground/75" : "bg-muted-foreground/60"}
                  label={t(($) => {
                    return $.computers.others;
                  })}
                  value={Math.max(0, active - mine)}
                />
              </>
            )}
            {available >= 0 && (
              <UsageItem
                dot="border border-muted-foreground/40 bg-muted"
                label={t(($) => {
                  return $.computers.available;
                })}
                value={available}
              />
            )}
          </dl>
          {full && <WaitHint />}
        </div>
      </div>
    </SettingsGroup>
  );
}

/** The usage group before its numbers arrive, at the height they will take. */
function WorkspaceUsageSkeleton() {
  return (
    <SettingsGroup aria-busy="true">
      <div className="grid gap-4 py-4">
        <div className="flex h-8 items-center">
          <Skeleton className="h-4 w-28" />
        </div>
        <div className="grid gap-3">
          <Skeleton className="h-1.5" />
          <div className="flex h-5 items-center">
            <Skeleton className="h-3 w-64 max-w-full" />
          </div>
        </div>
      </div>
    </SettingsGroup>
  );
}

function UsageItem({
  dot,
  value,
  label,
}: {
  readonly dot: string;
  readonly value: number;
  readonly label: string;
}) {
  return (
    <div className="flex items-center gap-2">
      <dt className="flex items-center gap-2 text-muted-foreground">
        <span
          aria-hidden
          className={cn("size-1.5 shrink-0 rounded-full", dot)}
        />
        {label}
      </dt>
      <dd className="font-medium text-foreground tabular-nums">{value}</dd>
    </div>
  );
}

export function CloudComputers({
  action: Action,
  surface,
}: {
  readonly action: ComponentType<{ readonly usage: Usage | undefined }>;
  readonly surface: Surface;
}) {
  const { t } = useTranslation();
  const load = useLastLoadable(queueData$);
  const refresh = useSet(reloadQueueData$);
  const admin = useLastResolved(isOrgAdmin$);
  const usage = load.state === "hasData" ? load.data.concurrency : undefined;
  const controls =
    admin &&
    load.state !== "hasError" &&
    (surface === "panel" || usage?.limit !== 0) ? (
      <Action usage={usage} />
    ) : null;
  return (
    <div className="flex min-w-0 flex-col gap-8">
      {load.state === "hasError" ? (
        <SettingsGroup>
          <div
            role="alert"
            className="flex min-h-15 items-center justify-between gap-3 py-3.5 text-sm text-muted-foreground"
          >
            {t(($) => {
              return $.chat.relations.loadFailed;
            })}
            <Button
              size="sm"
              variant="neutral"
              onClick={() => {
                refresh();
              }}
            >
              {t(($) => {
                return $.chat.workspace.retry;
              })}
            </Button>
          </div>
        </SettingsGroup>
      ) : usage ? (
        <WorkspaceUsage usage={usage} action={controls} />
      ) : (
        <WorkspaceUsageSkeleton />
      )}
      <ActiveChats usage={usage} surface={surface} />
    </div>
  );
}
