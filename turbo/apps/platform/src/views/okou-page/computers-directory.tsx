import { Collapsible } from "@base-ui/react/collapsible";
import {
  useGet,
  useSet,
  useLastLoadable,
  useLastResolved,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ArrowUpRight, ChevronDown, Plus } from "lucide-react";
import { Button, Card, Skeleton, cn } from "@okouai/ui";
import type { QueueResponse } from "@okouai/api-contracts/contracts/runs";
import { formatRelativeTimestamp } from "../../i18n/format.ts";
import {
  relativeTimeFormat$,
  monthDayTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import { openQueueDrawer$ } from "../../signals/queue-page/queue-drawer-state.ts";
import {
  computersData$,
  monitorComputers$,
  reloadQueueData$,
} from "../../signals/queue-page/queue-signals.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { Link } from "../router/link.tsx";
import {
  RemoteAccessDirectory,
  ResourceControls,
} from "./remote-access-directory.tsx";

function ActivityBar({ data }: { readonly data: QueueResponse }) {
  const { active, limit, available } = data.concurrency;
  const occupied = Math.min(data.myComputers?.length ?? 0, active);
  if (!limit) {
    return <div aria-hidden className="h-1.5" />;
  }
  return (
    <div
      aria-hidden
      className="flex h-1.5 gap-1 overflow-hidden rounded-full bg-muted"
    >
      {limit <= 32 ? (
        Array.from({ length: limit }, (_, index) => {
          return (
            <span
              key={index}
              className={cn(
                "flex-1 rounded-full",
                index < occupied
                  ? "bg-primary"
                  : index < active
                    ? "bg-muted-foreground/70"
                    : "bg-muted",
              )}
            />
          );
        })
      ) : (
        <>
          <span className="bg-primary" style={{ flex: occupied }} />
          <span
            className="bg-muted-foreground/70"
            style={{ flex: active - occupied }}
          />
          <span style={{ flex: Math.max(0, available) }} />
        </>
      )}
    </div>
  );
}

// Reserve the same rows while loading, including space for wrapped translations.
const usageHeight = "min-h-19 @xs:min-h-13 @lg:min-h-6";
const legendHeight = "min-h-14 @lg:min-h-7";

function Capacity({ data }: { readonly data: QueueResponse | undefined }) {
  const { t } = useTranslation();
  const admin = useLastResolved(isOrgAdmin$);
  const open = useSet(openQueueDrawer$);
  const canIncrease = data && data.concurrency.limit > 0;
  return (
    <Card aria-busy={!data} className="@container flex flex-col gap-3 p-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="min-w-0 flex-1 basis-64">
          <h2 className="text-base font-semibold">
            {t(($) => {
              return $.computers.okou;
            })}
          </h2>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.computers.one;
            })}
          </p>
        </div>
        {admin && (
          <Button
            disabled={!canIncrease}
            variant="outline"
            size="sm"
            className={cn(
              "border-transparent bg-foreground text-background hover:bg-foreground/85",
              !canIncrease && "invisible",
            )}
            onClick={() => {
              open();
            }}
          >
            <Plus />
            {t(($) => {
              return $.computers.increase;
            })}
          </Button>
        )}
      </div>
      {data ? (
        <CapacityUsage data={data} />
      ) : (
        <>
          <Skeleton className={usageHeight} />
          <Skeleton className="h-1.5" />
          <Skeleton className={legendHeight} />
        </>
      )}
    </Card>
  );
}

function CapacityUsage({ data }: { readonly data: QueueResponse }) {
  const { t } = useTranslation();
  const { active, limit, available, memberUsage } = data.concurrency;
  const mine = data.myComputers?.length;

  return (
    <>
      <div
        className={cn(
          usageHeight,
          "flex flex-col items-baseline justify-center gap-2 @lg:flex-row @lg:justify-between",
        )}
      >
        <span className="text-base font-medium tabular-nums">
          {t(
            ($) => {
              return $.computers.usage;
            },
            { active, limit: limit || "∞" },
          )}
        </span>
        {available >= 0 && (
          <span className="text-sm text-muted-foreground">
            {t(($) => {
              return $.queue.status.availableNow;
            })}{" "}
            · {available}
          </span>
        )}
      </div>
      <ActivityBar data={data} />
      <Collapsible.Root className="text-sm">
        <div
          className={cn(
            legendHeight,
            "flex flex-wrap items-center gap-x-3 gap-y-2",
          )}
        >
          {mine !== undefined && (
            <div className="flex w-full flex-wrap gap-3 @lg:w-auto">
              <span className="inline-flex items-center gap-2">
                <span className="size-2 rounded-full bg-primary" />
                {t(($) => {
                  return $.computers.you;
                })}{" "}
                · {mine}
              </span>
              <span className="inline-flex items-center gap-2">
                <span className="size-2 rounded-full bg-muted-foreground/70" />
                {t(($) => {
                  return $.computers.others;
                })}{" "}
                · {Math.max(0, active - mine)}
              </span>
            </div>
          )}
          <Collapsible.Trigger
            render={<Button variant="quiet" size="xs" />}
            className="group -mr-2.5 ml-auto gap-1"
          >
            {t(($) => {
              return $.computers.members;
            })}
            <ChevronDown
              aria-hidden
              className="motion-safe:transition-transform group-aria-expanded:rotate-180"
            />
          </Collapsible.Trigger>
        </div>
        <Collapsible.Panel>
          <ul className="mt-2 grid gap-2 border-t border-divider pt-3">
            {memberUsage.map((member) => {
              return (
                <li key={member.userId} className="flex justify-between gap-2">
                  <span className="truncate">{member.displayName}</span>
                  {member.active}
                </li>
              );
            })}
          </ul>
        </Collapsible.Panel>
      </Collapsible.Root>
    </>
  );
}

function ActiveComputers({ data }: { readonly data: QueueResponse }) {
  const { t } = useTranslation();
  const term = useGet(connectorsSearch$).trim().toLocaleLowerCase();
  const relative = useGet(relativeTimeFormat$);
  const date = useGet(monthDayTimeFormat$);
  const untitled = t(($) => {
    return $.projects.untitledThread;
  });
  const matches = data.myComputers?.filter((item) => {
    return (item.title || untitled).toLocaleLowerCase().includes(term);
  });
  if (!matches) {
    return null;
  }
  return (
    <section className="grid min-w-0 grid-cols-1 gap-2">
      <h2 className="text-sm font-semibold">
        {t(($) => {
          return $.computers.active;
        })}{" "}
        <span className="font-normal text-muted-foreground">
          {matches.length}
        </span>
      </h2>
      {matches.length === 0 && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return term ? $.remoteDevices.noMatches : $.computers.empty;
          })}
        </p>
      )}
      {matches.map((item) => {
        const body = (
          <>
            <span className="relative grid size-8 shrink-0 place-items-center rounded-lg bg-nested-fill">
              <OkouLogomark className="size-4" />
              <span className="absolute right-0 bottom-0 size-2 rounded-full bg-emerald-500 ring-2 ring-background" />
            </span>
            <span className="min-w-0 flex-1 truncate text-sm font-medium">
              {item.title || untitled}
            </span>
            <time
              className="shrink-0 text-xs text-muted-foreground"
              dateTime={item.activeSince}
            >
              {formatRelativeTimestamp(item.activeSince, relative, date)}
            </time>
          </>
        );
        return item.threadId ? (
          <Link
            key={item.runId}
            pathname="/chats/:threadId"
            options={{ pathParams: { threadId: item.threadId } }}
            className="flex items-center gap-3 rounded-xl p-2 hover:bg-state-hover"
          >
            {body}
            <ArrowUpRight className="text-muted-foreground" size={15} />
          </Link>
        ) : (
          <div key={item.runId} className="flex items-center gap-3 p-2">
            {body}
          </div>
        );
      })}
    </section>
  );
}

export function ComputersDirectory() {
  const { t } = useTranslation();
  const load = useLastLoadable(computersData$);
  const refresh = useSet(reloadQueueData$);
  const monitor = useSet(monitorComputers$);
  return (
    <PageScrollArea className="px-4 pt-6 pb-safe-or-16 sm:px-6 md:pt-10">
      <div
        ref={monitor}
        className="mx-auto grid w-full max-w-[900px] min-w-0 grid-cols-1 gap-6"
      >
        <div className="flex flex-wrap items-center gap-3">
          <h1 className="hidden text-lg font-semibold tracking-tight md:block">
            {t(($) => {
              return $.computers.title;
            })}
          </h1>
          <ResourceControls />
        </div>
        {load.state === "hasError" ? (
          <div role="alert">
            {t(($) => {
              return $.chat.relations.loadFailed;
            })}{" "}
            <Button
              size="sm"
              variant="outline"
              onClick={() => {
                refresh();
              }}
            >
              {t(($) => {
                return $.chat.workspace.retry;
              })}
            </Button>
          </div>
        ) : (
          <Capacity data={load.state === "hasData" ? load.data : undefined} />
        )}
        {load.state === "hasData" && <ActiveComputers data={load.data} />}
        <RemoteAccessDirectory />
      </div>
    </PageScrollArea>
  );
}
