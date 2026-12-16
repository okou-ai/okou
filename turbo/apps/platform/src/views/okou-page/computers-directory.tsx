import { Collapsible } from "@base-ui/react/collapsible";
import {
  useGet,
  useSet,
  useLastLoadable,
  useLastResolved,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ArrowUpRight, ChevronDown, Plus, Clock3 } from "lucide-react";
import { Button, Skeleton, buttonVariants, cn } from "@okouai/ui";
import type { QueueResponse } from "@okouai/api-contracts/contracts/runs";
import { user$ } from "../../signals/auth.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import { openQueueDrawer$ } from "../../signals/queue-page/queue-drawer-state.ts";
import {
  activeComputerThreads$,
  queueData$,
  reloadQueueData$,
} from "../../signals/queue-page/queue-signals.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { ChatThreadStateIndicator } from "./sidebar-shared.tsx";
import { Link } from "../router/link.tsx";
import {
  ComputerSectionHeader,
  computerRowRadius,
  computerSectionClassName,
} from "./computer-section.tsx";
import {
  RemoteAccessDirectory,
  ResourceControls,
} from "./remote-access-directory.tsx";

type Usage = QueueResponse["concurrency"];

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

function MemberUsage({ usage }: { readonly usage: Usage }) {
  const { t } = useTranslation();
  const { active, limit, memberUsage } = usage;
  return (
    <Collapsible.Root className="text-sm">
      <div className="flex flex-wrap items-center justify-between gap-x-3 text-muted-foreground">
        <span className="tabular-nums">
          {t(
            ($) => {
              return $.computers.usage;
            },
            { active, limit: limit || "∞" },
          )}
        </span>
        {memberUsage.length > 0 && (
          <Collapsible.Trigger
            render={<Button variant="quiet" size="xs" />}
            className="group -mr-2.5 gap-1"
          >
            {t(($) => {
              return $.computers.members;
            })}
            <ChevronDown
              aria-hidden
              className="motion-safe:transition-transform group-aria-expanded:rotate-180"
            />
          </Collapsible.Trigger>
        )}
      </div>
      <Collapsible.Panel className="h-(--collapsible-panel-height) overflow-hidden data-ending-style:h-0 data-starting-style:h-0 motion-safe:transition-[height] motion-safe:duration-200">
        <ul className="mt-2 grid gap-2 border-t border-divider pt-3">
          {memberUsage.map((member) => {
            return (
              <li key={member.userId} className="flex justify-between gap-2">
                <span className="truncate">{member.displayName}</span>
                <span className="tabular-nums">{member.active}</span>
              </li>
            );
          })}
        </ul>
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

function UsageStat({
  value,
  label,
  dot,
  emphasis = false,
}: {
  readonly value: number;
  readonly label: string;
  readonly dot: string;
  readonly emphasis?: boolean;
}) {
  // Every stat shares one type scale and starts at the top of its cell, so the
  // three numbers sit on one baseline even when a label wraps.
  return (
    <div className="grid min-w-0 content-start gap-1">
      <span
        key={value}
        className="text-2xl leading-8 font-semibold tabular-nums motion-safe:animate-thinking-in"
      >
        {value}
      </span>
      <span
        className={cn(
          "flex min-w-0 items-start gap-1.5 text-sm",
          !emphasis && "text-muted-foreground",
        )}
      >
        <span
          aria-hidden
          className={cn("mt-1.5 size-2 shrink-0 rounded-full", dot)}
        />
        {label}
      </span>
    </div>
  );
}

function CapacityUsage({ usage }: { readonly usage: Usage }) {
  const { t } = useTranslation();
  const user = useLastResolved(user$);
  const mine =
    usage.memberUsage.find((member) => {
      return member.userId === user?.id;
    })?.active ?? 0;
  const { active, available } = usage;
  const full = available === 0;
  return (
    <div className="grid gap-3">
      <div
        className="grid grid-cols-3 gap-x-4 gap-y-3 pb-1"
        role="status"
        aria-atomic="true"
      >
        {user && (
          <>
            <UsageStat
              emphasis
              value={mine}
              dot="bg-primary"
              label={t(($) => {
                return $.computers.working;
              })}
            />
            <UsageStat
              value={Math.max(0, active - mine)}
              dot={full ? "bg-foreground/75" : "bg-muted-foreground/60"}
              label={t(($) => {
                return $.computers.others;
              })}
            />
          </>
        )}
        {available >= 0 && (
          <UsageStat
            value={available}
            dot="border border-muted-foreground/40 bg-muted"
            label={t(($) => {
              return $.queue.status.availableNow;
            })}
          />
        )}
      </div>
      <ActivityBar usage={usage} mine={mine} />
      <MemberUsage usage={usage} />
      {full && (
        <p
          role="status"
          className="flex items-start gap-2 rounded-lg bg-brand-subtle p-3 text-sm"
        >
          <Clock3 aria-hidden className="mt-0.5 size-4 shrink-0" />
          {t(($) => {
            return $.computers.waitHint;
          })}
        </p>
      )}
    </div>
  );
}

// A chat can disappear before its slot is released. Never infer capacity,
// task completion, or device assignment from this filtered list.
function ActiveChats({ usage }: { readonly usage: Usage | undefined }) {
  const { t } = useTranslation();
  const term = useGet(connectorsSearch$).trim().toLocaleLowerCase();
  const threads = useLastLoadable(activeComputerThreads$);
  const user = useLastResolved(user$);
  const untitled = t(($) => {
    return $.projects.untitledThread;
  });
  const chats = threads.state === "hasData" ? threads.data : undefined;
  const matches = chats?.filter((item) => {
    return (item.title || untitled).toLocaleLowerCase().includes(term);
  });
  const mine =
    usage?.memberUsage.find((member) => {
      return member.userId === user?.id;
    })?.active ?? 0;
  return (
    <div className="grid min-w-0 gap-2 border-t border-divider pt-4">
      <h3 className="flex items-center gap-2 text-sm font-medium">
        {t(($) => {
          return $.computers.active;
        })}
        <span className="font-normal text-muted-foreground tabular-nums">
          {matches?.length}
        </span>
      </h3>
      {threads.state === "hasError" ? (
        <p role="alert">
          {t(($) => {
            return $.chat.relations.loadFailed;
          })}
        </p>
      ) : !matches ? (
        <Skeleton className="h-9" />
      ) : (
        <>
          {matches.length === 0 && (term || !usage || !mine) && (
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return term ? $.computers.noChats : $.computers.empty;
              })}
            </p>
          )}
          {matches.map((item, index) => {
            return (
              <Link
                key={item.id}
                pathname="/chats/:threadId"
                options={{ pathParams: { threadId: item.id } }}
                className={cn(
                  "group -mx-2 flex min-w-0 items-center gap-3 px-2 py-2 transition-colors hover:bg-state-hover focus-visible:bg-state-hover motion-safe:animate-thinking-in",
                  computerRowRadius,
                )}
              >
                {/* The same breathing glyph the chat list shows for this chat. */}
                <span className="flex size-4 shrink-0 items-center justify-center">
                  <ChatThreadStateIndicator state="running" rowIndex={index} />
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
          {!term && user && usage && mine !== matches.length && (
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

function CloudComputers() {
  const { t } = useTranslation();
  const load = useLastLoadable(queueData$);
  const refresh = useSet(reloadQueueData$);
  const admin = useLastResolved(isOrgAdmin$);
  const open = useSet(openQueueDrawer$);
  const usage = load.state === "hasData" ? load.data.concurrency : undefined;
  return (
    <section className={computerSectionClassName}>
      <ComputerSectionHeader
        title={t(($) => {
          return $.computers.cloud;
        })}
        description={t(($) => {
          return $.computers.rule;
        })}
        actions={
          admin &&
          load.state !== "hasError" &&
          usage?.limit !== 0 && (
            <Button
              variant="neutral"
              disabled={!usage}
              className={!usage ? "invisible" : undefined}
              onClick={() => {
                open();
              }}
            >
              <Plus />
              {t(($) => {
                return $.queue.purchase.title;
              })}
            </Button>
          )
        }
      />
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
        <CapacityUsage usage={usage} />
      ) : (
        <Skeleton className="h-44 @lg:h-29" aria-busy="true" />
      )}
      <ActiveChats usage={usage} />
    </section>
  );
}

export function ComputersDirectory() {
  const { t } = useTranslation();
  return (
    <main className="flex min-h-0 flex-1 flex-col">
      <header className="shrink-0 px-4 sm:px-6 md:pt-10">
        <div className="mx-auto hidden max-w-[900px] md:block">
          <h1 className="text-lg font-semibold tracking-tight text-foreground">
            {t(($) => {
              return $.computers.title;
            })}
          </h1>
          <p className="mt-0.5 text-sm text-muted-foreground">
            {t(($) => {
              return $.computers.description;
            })}
          </p>
        </div>
        <div className="@container mx-auto flex max-w-[900px] items-center justify-between gap-2 pt-6">
          <ResourceControls computers />
          <Link
            pathname="/"
            // The page's dark primary, as on Access history: foreground fill
            // with its own hover and pressed tokens. Square while icon-only.
            className={cn(
              buttonVariants(),
              "w-9 shrink-0 bg-foreground px-0 text-background hover:bg-foreground-hover active:bg-foreground-pressed @md:w-auto @md:px-4",
            )}
          >
            <Plus aria-hidden />
            <span className="sr-only @md:not-sr-only">
              {t(($) => {
                return $.chat.newChat;
              })}
            </span>
          </Link>
        </div>
      </header>
      <PageScrollArea className="px-4 pt-6 pb-safe-or-16 sm:px-6">
        <div className="mx-auto grid w-full max-w-[900px] min-w-0 grid-cols-1 gap-6">
          <CloudComputers />
          <RemoteAccessDirectory />
        </div>
      </PageScrollArea>
    </main>
  );
}
