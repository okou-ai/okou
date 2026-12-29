import type { RunActivity as ActivityData } from "@okouai/api-contracts/validators/run-diagnostics";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Circle,
  CircleCheck,
  CircleDot,
  CircleAlert,
  Blocks,
  Monitor,
  ListChecks,
} from "lucide-react";
import {
  cn,
  IconButton,
  Tooltip,
  TooltipContent,
  TooltipTrigger,
  TooltipProvider,
} from "@okouai/ui";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  openBuiltinAccountManager$,
  openCustomAccountManager$,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { LiveUpdatesPaused, Subagents } from "./agent-context.tsx";
import { now } from "../../lib/time.ts";
import { NodeShortcut } from "./composer-remote-devices.tsx";

type Props = { readonly thread: ChatPanelSignals };

export function RunActivity({ thread }: Props) {
  const run = useLastResolved(thread.agentActivity.current$);
  return run ? (
    <ActivityPanel key={run.runId} run={run} threadId={thread.threadId} />
  ) : null;
}

type Activity = NonNullable<
  Awaited<ReturnType<ChatPanelSignals["agentActivity"]["current$"]["read"]>>
>;
type ActivityConnector = Awaited<
  ReturnType<Activity["connectors$"]["read"]>
>[number];

function ConnectorButton({ kind, connector }: ActivityConnector) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const openBuiltin = useSet(openBuiltinAccountManager$);
  const openCustom = useSet(openCustomAccountManager$);
  const label = kind === "custom" ? connector.displayName : connector.label;
  return (
    <li>
      <Tooltip>
        <TooltipTrigger
          render={
            <IconButton
              aria-label={t(
                ($) => {
                  return $.connectors.accounts.managerTitle;
                },
                { connector: label },
              )}
              aria-haspopup="dialog"
              className="size-7 overflow-hidden rounded-full border border-surface-border bg-background"
              onClick={() => {
                if (kind === "custom") {
                  openCustom(connector, signal);
                } else {
                  openBuiltin(connector, signal);
                }
              }}
            />
          }
        >
          {kind === "custom" ? (
            <CustomConnectorIcon
              id={connector.id}
              displayName={label}
              iconDataUrl={connector.iconDataUrl}
              size={connector.iconDataUrl ? 18 : 28}
            />
          ) : (
            <ConnectorIcon icon={connector.icon} size={18} />
          )}
        </TooltipTrigger>
        <TooltipContent>{label}</TooltipContent>
      </Tooltip>
    </li>
  );
}

function ActivityPanel({
  run,
  threadId,
}: {
  readonly run: Activity;
  readonly threadId: string;
}) {
  const { t } = useTranslation();
  const tasks = useGet(run.panel$)?.tasks ?? [];
  const agents = useGet(run.subagents$) ?? [];
  const devices = useLastResolved(run.devices$) ?? [];
  const connectors = useLastResolved(run.connectors$) ?? [];
  const paused = useGet(run.paused$);
  const time = now();
  if (!(
    paused ||
    tasks.length ||
    agents.length ||
    devices.length ||
    connectors.length
  )) {
    return null;
  }
  return (
    <div className="@container/run-activity pointer-events-none absolute inset-0">
      <aside
        aria-label={t(($) => {
          return $.agentContext.activity.title;
        })}
        className="pointer-events-auto absolute top-4 right-4 hidden max-h-[calc(100%-2rem)] w-80 overflow-y-auto rounded-2xl border border-surface-border bg-background/90 px-4 text-sm shadow-sm backdrop-blur-sm run-activity-wide:block"
      >
        <div className="divide-y divide-divider [&>section]:py-4">
          {paused && (
            <section>
              <LiveUpdatesPaused />
            </section>
          )}
          {tasks.length > 0 && <ActivityTasks tasks={tasks} />}
          {agents.length > 0 && (
            <Subagents
              agents={agents}
              title={t(($) => {
                return $.agentContext.activity.subagents;
              })}
            />
          )}
          {connectors.length > 0 && (
            <section>
              <h3 className={heading}>
                <Blocks className="size-4" />
                {t(($) => {
                  return $.agentContext.activity.connectors;
                })}
              </h3>
              <TooltipProvider>
                <ul className="flex flex-wrap gap-1.5">
                  {connectors.map((connector) => {
                    return (
                      <ConnectorButton key={connector.id} {...connector} />
                    );
                  })}
                </ul>
              </TooltipProvider>
            </section>
          )}
          {devices.length > 0 && (
            <section>
              <h3 className={heading}>
                <Monitor className="size-4" />
                {t(($) => {
                  return $.agentContext.activity.computers;
                })}
              </h3>
              <ul className="-my-1.5 grid grid-cols-1 gap-0.5">
                {devices.map(({ device, connection }) => {
                  return (
                    <li key={connection.id}>
                      <NodeShortcut
                        compact
                        device={device}
                        connection={connection}
                        threadId={threadId}
                        time={time}
                      />
                    </li>
                  );
                })}
              </ul>
            </section>
          )}
        </div>
      </aside>
    </div>
  );
}

const heading = "mb-2 flex items-center gap-2 font-medium text-foreground";
function ActivityTasks({
  tasks,
}: {
  readonly tasks: ActivityData["panel"]["tasks"];
}) {
  const { t } = useTranslation();
  const labels = {
    completed: t(($) => {
      return $.activity.statuses.completed;
    }),
    pending: t(($) => {
      return $.agentContext.plan.pending;
    }),
    inProgress: t(($) => {
      return $.agentContext.plan.inProgress;
    }),
    failed: t(($) => {
      return $.agentContext.subagents.failed;
    }),
  };
  return (
    <section>
      <h3 className={heading}>
        <ListChecks className="size-4" />
        {t(($) => {
          return $.agentContext.activity.tasks;
        })}
      </h3>
      <ol className="space-y-2">
        {tasks.map(({ id, label, status }) => {
          const Icon = {
            completed: CircleCheck,
            pending: Circle,
            inProgress: CircleDot,
            failed: CircleAlert,
          }[status];
          return (
            <li
              key={id}
              className={cn(
                "flex items-start gap-2 text-muted-foreground",
                status === "inProgress" &&
                  "font-medium text-foreground [&>svg]:text-primary",
                status === "failed" && "text-destructive",
              )}
            >
              <Icon aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
              <span className="min-w-0 wrap-anywhere mac-window:select-text">
                <span className="sr-only mac-window:select-none">
                  {labels[status]}{" "}
                </span>
                {label}
              </span>
            </li>
          );
        })}
      </ol>
    </section>
  );
}
