import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { useCatalogAttachmentLink } from "./attachment-link.ts";
import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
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
  ListChecks,
} from "lucide-react";
import { Badge, Button, buttonVariants, cn } from "@okouai/ui";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openThreadCatalogArtifact$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { Subagents } from "./agent-context.tsx";

type Props = { readonly thread: ChatPanelSignals };

export function RunActivity({ thread }: Props) {
  const flags = useLoadable(featureSwitches$);
  if (
    flags.state !== "hasData" ||
    !flags.data[FeatureSwitchKey.ChatRunActivity]
  ) {
    return null;
  }
  return <ActivityHost thread={thread} />;
}

function ActivityHost({ thread }: Props) {
  const mount = useSet(thread.runActivity.mount$);
  const run = useGet(thread.runActivity.current$);
  return (
    <div ref={mount} className="pointer-events-none absolute inset-0">
      {run && <ActivityPanel key={run.runId} thread={thread} run={run} />}
    </div>
  );
}

type Activity = NonNullable<
  ReturnType<ChatPanelSignals["runActivity"]["current$"]["read"]>
>;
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
    <aside
      aria-label={t(($) => {
        return $.agentContext.activity.title;
      })}
      className="pointer-events-auto absolute top-4 right-4 max-h-[calc(100%-2rem)] w-80 overflow-y-auto rounded-2xl border border-surface-border bg-background/90 px-4 text-sm shadow-sm backdrop-blur-sm"
    >
      <div className="divide-y divide-divider [&>section]:py-4">
        {tasks.length > 0 && (
          <ActivityTasks tasks={tasks} truncated={truncated} />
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
            <ul className="flex flex-wrap gap-1.5">
              {connectors.map((name) => {
                return (
                  <Badge render={<li />} key={name} className="text-xs">
                    {name}
                  </Badge>
                );
              })}
            </ul>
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
            {devices.map((device) => {
              return (
                <p key={device.id} className="wrap-anywhere">
                  {device.displayName}
                </p>
              );
            })}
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
}: {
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
              <span className="min-w-0 wrap-anywhere">
                <span className="sr-only">{labels[status]} </span>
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
  const directory = useLoadable(run.devices$);
  const devices = directory.state === "hasData" ? directory.data : [];
  const artifacts = useLastLoadable(run.files$);
  const files = artifacts.state === "hasData" ? artifacts.data : [];
  const tasks = snapshot?.plan?.steps.length
    ? snapshot.plan.steps.map(({ step, status }, i) => {
        return {
          id: String(i),
          label: step,
          status,
        };
      })
    : (panel?.tasks ?? []);
  const agents = snapshot?.subagents ?? [];
  const connectors = panel?.connectors ?? [];
  return {
    tasks,
    agents,
    devices,
    files,
    connectors,
    truncated: snapshot?.plan?.truncated ?? false,
  };
}
