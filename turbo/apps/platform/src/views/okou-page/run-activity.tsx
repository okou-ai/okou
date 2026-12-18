import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { useCatalogAttachmentLink } from "./attachment-link.ts";
import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import { useGet, useLoadable, useSet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Circle,
  CircleCheck,
  CircleDot,
  CircleAlert,
  Blocks,
  Monitor,
  Files,
  History,
  ListChecks,
} from "lucide-react";
import {
  Button,
  buttonVariants,
  cn,
  Tooltip,
  TooltipContent,
  TooltipTrigger,
  TooltipProvider,
} from "@okouai/ui";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openThreadCatalogArtifact$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { Subagents } from "./agent-context.tsx";
import { ComputerIdentity } from "./computer-identity.tsx";

type Props = { readonly thread: ChatPanelSignals };

export function RunActivity({ thread }: Props) {
  const current = useLastLoadable(thread.runActivity.current$);
  const run = current.state === "hasData" ? current.data : null;
  return run ? (
    <ActivityPanel key={run.runId} thread={thread} run={run} />
  ) : null;
}

type Activity = NonNullable<
  Awaited<ReturnType<ChatPanelSignals["runActivity"]["current$"]["read"]>>
>;
type ActivityConnector = Awaited<
  ReturnType<Activity["connectors$"]["read"]>
>[number];

function ConnectorLogo({ connector }: { connector: ActivityConnector }) {
  const { label } = connector;
  return (
    <li>
      <Tooltip>
        <TooltipTrigger
          render={<span role="img" aria-label={label} />}
          className="flex size-7 items-center justify-center overflow-hidden rounded-full border border-surface-border bg-background"
        >
          {connector.customId ? (
            <CustomConnectorIcon
              id={connector.customId}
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

function ActivityPanel({ thread, run }: Props & { readonly run: Activity }) {
  const { t } = useTranslation();
  const { tasks, agents, devices, files, connectors, truncated } =
    useActivity(run);
  if (!(
    tasks.length ||
    agents.length ||
    devices.length ||
    connectors.length ||
    files.length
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
          {run.historical && (
            <p className="flex items-center gap-2 py-3 text-xs text-muted-foreground">
              <History aria-hidden="true" className="size-4" />
              {t(($) => {
                return $.chat.automations.lastRun;
              })}
            </p>
          )}
          {tasks.length > 0 && (
            <ActivityTasks
              tasks={tasks}
              truncated={truncated}
              historical={run.historical}
            />
          )}
          {agents.length > 0 && <Subagents agents={agents} />}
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
                      <ConnectorLogo key={connector.id} connector={connector} />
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
              <ul className="grid gap-2">
                {devices.map((computer) => {
                  return (
                    <li key={computer.connectionId}>
                      <ComputerIdentity computer={computer} />
                    </li>
                  );
                })}
              </ul>
            </section>
          )}
          {files.length > 0 && (
            <section>
              <h3 className={heading}>
                <Files className="size-4" />
                {t(($) => {
                  return $.agentContext.activity.artifacts;
                })}
              </h3>
              {files.map((artifact) => {
                return (
                  <ActivityFile
                    key={artifact.id}
                    thread={thread}
                    artifact={artifact}
                  />
                );
              })}
            </section>
          )}
        </div>
      </aside>
    </div>
  );
}

function ActivityFile({
  artifact,
  thread,
}: Props & { readonly artifact: ArtifactSummary }) {
  const open = useSet(openThreadCatalogArtifact$);
  const signal = useGet(pageSignal$);
  const link = useCatalogAttachmentLink(artifact);
  const label = <span className="truncate">{artifact.title}</span>;
  const className = "w-full justify-start px-0 text-left";
  return link ? (
    <a
      href={link.href}
      target="_blank"
      rel="noopener noreferrer"
      onClick={link.onClick}
      className={buttonVariants({ variant: "link", size: "sm", className })}
    >
      {label}
    </a>
  ) : (
    <Button
      type="button"
      variant="link"
      size="sm"
      className={className}
      onClick={() => {
        detach(open(thread, artifact.id, signal), Reason.DomCallback);
      }}
    >
      {label}
    </Button>
  );
}

const heading = "mb-2 flex items-center gap-2 font-medium text-foreground";
function ActivityTasks({
  tasks,
  truncated,
  historical,
}: {
  readonly historical: boolean;
  readonly tasks: NonNullable<LiveRunDiagnostics["panel"]>["tasks"];
  readonly truncated: boolean;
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
          // A checkpoint is evidence of work observed, not a final task verdict.
          const unfinished =
            historical && (status === "inProgress" || status === "pending");
          const Icon = unfinished
            ? Circle
            : {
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
                !historical &&
                  status === "inProgress" &&
                  "font-medium text-foreground [&>svg]:text-primary",
                status === "failed" && "text-destructive",
              )}
            >
              <Icon aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
              <span className="min-w-0 wrap-anywhere">
                {!unfinished && (
                  <span className="sr-only">{labels[status]} </span>
                )}
                {label}
              </span>
            </li>
          );
        })}
      </ol>
      {truncated && (
        <p className="mt-2 text-xs text-muted-foreground">
          {t(($) => {
            return $.agentContext.plan.partial;
          })}
        </p>
      )}
    </section>
  );
}

function useActivity(run: Activity) {
  const frame = useLoadable(run.frame$);
  const snapshot = frame.state === "hasData" ? frame.data : null;
  const summary = useLastLoadable(run.panel$);
  const panel = summary.state === "hasData" ? summary.data : undefined;
  const directory = useLastLoadable(run.devices$);
  const devices = directory.state === "hasData" ? directory.data : [];
  const artifacts = useLastLoadable(run.files$);
  const files = artifacts.state === "hasData" ? artifacts.data : [];
  const tasks =
    !panel?.tasks.length && snapshot?.plan?.steps.length
      ? snapshot.plan.steps.map(({ step, status }, i) => {
          return {
            id: String(i),
            label: step,
            status,
          };
        })
      : (panel?.tasks ?? []);
  const agents = snapshot?.subagents ?? [];
  const resources = useLastLoadable(run.connectors$);
  const connectors = resources.state === "hasData" ? resources.data : [];
  return {
    tasks,
    agents,
    devices,
    files,
    connectors,
    truncated: !panel?.tasks.length && (snapshot?.plan?.truncated ?? false),
  };
}
