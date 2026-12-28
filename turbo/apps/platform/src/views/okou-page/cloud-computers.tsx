import { useSet, useLastLoadable, useLastResolved } from "ccstate-react";
import type { ComponentType, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { ArrowUpRight, Clock3, LockKeyhole } from "lucide-react";
import { Button, Skeleton, cn } from "@okouai/ui";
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
    <div aria-hidden className="flex h-2 overflow-hidden rounded-full bg-muted">
      <span
        className={cn(
          "bg-primary motion-safe:transition-[flex-grow] motion-safe:duration-300",
          mine > 0 && "min-w-1",
        )}
        style={{ flex: Math.min(mine, active) }}
      />
      <span
        className={cn(
          "motion-safe:transition-[flex-grow] motion-safe:duration-300",
          available === 0 ? "bg-foreground/75" : "bg-muted-foreground/60",
        )}
        style={{ flex: Math.max(0, active - mine) }}
      />
      <span
        className="motion-safe:transition-[flex-grow] motion-safe:duration-300"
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
      className="flex items-start gap-2 rounded-lg bg-brand-subtle p-3 text-sm"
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
    <div className="grid min-w-0 gap-3">
      <h3 className="flex items-center gap-2 text-sm font-medium">
        {t(($) => {
          return $.computers.active;
        })}
        <span className="font-normal text-muted-foreground tabular-nums">
          {chats?.length}
        </span>
      </h3>
      {threads.state === "hasError" ? (
        <p role="alert">
          {t(($) => {
            return $.chat.relations.loadFailed;
          })}
        </p>
      ) : !chats ? (
        <Skeleton className="h-9" />
      ) : (
        <>
          <div
            className={
              chats.length
                ? "min-w-0 overflow-hidden rounded-xl border border-surface-border bg-card py-1.5"
                : "contents"
            }
          >
            {chats.length === 0 && !mine && (
              <p className="text-sm text-muted-foreground">
                {t(($) => {
                  return $.computers.empty;
                })}
              </p>
            )}
            {chats.map((item, index) => {
              return (
                <Link
                  key={item.id}
                  pathname="/chats/:threadId"
                  beforeNavigate={
                    surface === "settings" ? closeSettings : closePanel
                  }
                  options={{ pathParams: { threadId: item.id } }}
                  className="group flex min-w-0 items-center gap-3 px-4 py-3 transition-colors hover:bg-state-hover focus-visible:bg-state-hover motion-safe:animate-thinking-in @lg:px-5"
                >
                  {/* The same breathing glyph the chat list shows for this chat. */}
                  <span className="flex size-4 shrink-0 items-center justify-center">
                    <ChatThreadStateIndicator
                      state="running"
                      rowIndex={index}
                    />
                  </span>
                  <span className="min-w-0 flex-1 truncate text-sm font-medium">
                    {item.title || untitled}
                  </span>
                  <ArrowUpRight
                    aria-hidden
                    className="size-4 shrink-0 text-muted-foreground group-hover:text-foreground"
                  />
                </Link>
              );
            })}
          </div>
          {user && usage && mine !== chats.length && (
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return $.computers.scopeHint;
              })}
            </p>
          )}
        </>
      )}
    </div>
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
    <section className="grid min-w-0 grid-cols-1 gap-4 rounded-xl border border-surface-border bg-card p-4 @md:grid-cols-[minmax(0,1fr)_auto] @lg:p-5">
      <h3 className="self-center text-xl font-semibold tracking-tight text-foreground tabular-nums">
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
      <div
        className="col-span-full grid gap-4"
        role="status"
        aria-atomic="true"
      >
        <ActivityBar usage={usage} mine={mine} />
        <dl className="flex flex-wrap justify-between gap-x-2 gap-y-2 text-sm @md:justify-start @md:gap-x-8">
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
                shortLabel={t(($) => {
                  return $.computers.other;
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
      {action && (
        <div className="flex min-w-0 max-w-full @md:col-start-2 @md:row-start-1 [&>button]:w-full">
          {action}
        </div>
      )}
      <p className="col-span-full flex items-start gap-2 border-t border-divider pt-3 text-sm text-muted-foreground">
        <LockKeyhole aria-hidden className="mt-0.5 size-4 shrink-0" />
        {t(($) => {
          return $.computers.sharedPrivacy;
        })}
      </p>
    </section>
  );
}

function UsageItem({
  dot,
  value,
  label,
  shortLabel,
}: {
  readonly dot: string;
  readonly value: number;
  readonly label: string;
  readonly shortLabel?: string;
}) {
  return (
    <div className="flex flex-col gap-1 @md:flex-row @md:items-center @md:gap-2">
      <dt className="flex items-center gap-1 text-xs text-muted-foreground @md:gap-2 @md:text-sm">
        <span
          aria-hidden
          className={cn("size-1.5 shrink-0 rounded-full @md:size-2", dot)}
        />
        {shortLabel ? (
          <>
            <span className="@md:hidden">{shortLabel}</span>
            <span className="hidden @md:inline">{label}</span>
          </>
        ) : (
          label
        )}
      </dt>
      <dd className="text-base font-semibold tabular-nums @md:text-sm @md:font-medium">
        {value}
      </dd>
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
    <div className="@container flex min-w-0 flex-col gap-6 sm:gap-8">
      {load.state === "hasError" ? (
        <div role="alert">
          {t(($) => {
            return $.chat.relations.loadFailed;
          })}{" "}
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
      ) : usage ? (
        <WorkspaceUsage usage={usage} action={controls} />
      ) : (
        <Skeleton className="h-25 @lg:h-20" aria-busy="true" />
      )}
      <ActiveChats usage={usage} surface={surface} />
    </div>
  );
}
