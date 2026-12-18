import {
  Circle,
  CircleCheck,
  CircleDot,
  CircleStop,
  CircleAlert,
} from "lucide-react";
import type {
  LiveRunDiagnostics,
  RunActivity,
} from "@okouai/api-contracts/validators/run-diagnostics";
import {
  Button,
  cn,
  Popover,
  PopoverTrigger,
  PopoverContent,
  Skeleton,
} from "@okouai/ui";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import {
  millisecondFormat$,
  numberFormat$,
  oneDecimalFormat$,
  percentFormat$,
} from "../../signals/locale-formatters.ts";
import { RateChart } from "./rate-chart.tsx";

function useTokenRate() {
  const { t } = useTranslation();
  const decimal = useGet(oneDecimalFormat$);
  return (value: number) => {
    return t(
      ($) => {
        return $.agentContext.rate;
      },
      { rate: decimal.format(value) },
    );
  };
}

function UsageRows({
  context,
  usage,
  rates,
}: {
  usage: LiveRunDiagnostics["usage"];
  context: LiveRunDiagnostics["context"];
  rates: NonNullable<LiveRunDiagnostics["liveRates"]>;
}) {
  const formatRate = useTokenRate();
  const percent = useGet(percentFormat$);
  const totalInput = usage
    ? usage.input + usage.cacheRead + usage.cacheCreation
    : 0;
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  const ms = useGet(millisecondFormat$);
  return (
    <div className="space-y-1.5">
      <div className="mb-2.5 border-b pb-2.5">
        <RateChart
          points={rates.tps}
          label={t(($) => {
            return $.agentContext.speedHistory;
          })}
          formatRate={formatRate}
        />
      </div>
      {usage ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.total;
            })}
          </span>
          {format.format(totalInput + usage.output)}
        </div>
      ) : null}
      {usage && totalInput > 0 ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.usage.subscriptionTokens.cacheHitRateTitle;
            })}
          </span>
          {percent.format(usage.cacheRead / totalInput)}
        </div>
      ) : null}
      {context && context.input !== null && context.window ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.title;
            })}
          </span>
          {percent.format(context.input / context.window)}
        </div>
      ) : null}
      {usage?.timing?.generationMs ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.averageRate;
            })}
          </span>
          <span>
            {formatRate(
              (usage.timing.generated * 1000) / usage.timing.generationMs,
            )}
          </span>
        </div>
      ) : null}
      {rates.averageTtftMs !== undefined ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.averageTtft;
            })}
          </span>
          {ms.format(rates.averageTtftMs)}
        </div>
      ) : null}
      {usage?.timing ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.calls;
            })}
          </span>
          {format.format(usage.timing.toolCalls)}
        </div>
      ) : null}
    </div>
  );
}

function UsageSkeleton() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.settings.shared.loading;
      })}
      className="space-y-1.5"
    >
      <div className="mb-2.5 space-y-1 border-b pb-2.5">
        <div className="flex h-4 items-center justify-between">
          <Skeleton className="h-2.5 w-14" />
          <Skeleton className="h-2.5 w-12" />
        </div>
        <Skeleton className="aspect-[4/1] w-full" />
        <div className="flex h-4 items-center justify-between">
          <Skeleton className="h-2.5 w-10" />
          <Skeleton className="h-2.5 w-16" />
          <Skeleton className="h-2.5 w-6" />
        </div>
      </div>
      {["w-20", "w-24", "w-16", "w-28", "w-14"].map((width) => {
        return (
          <div key={width} className="flex h-5 items-center justify-between">
            <Skeleton className={cn("h-3", width)} />
            <Skeleton className="h-3 w-12" />
          </div>
        );
      })}
    </div>
  );
}

function Plan({
  plan,
}: {
  plan: {
    steps: {
      step: string;
      status: RunActivity["panel"]["tasks"][number]["status"];
    }[];
    truncated: boolean;
  };
}) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  const completed = plan.steps.filter(({ status }) => {
    return status === "completed";
  }).length;
  // Codex supplies text and status only. Repeated steps need distinct keys.
  const occurrences = new Map<string, number>();
  const labels = {
    completed: t(($) => {
      return $.activity.statuses.completed;
    }),
    inProgress: t(($) => {
      return $.agentContext.plan.inProgress;
    }),
    failed: t(($) => {
      return $.agentContext.subagents.failed;
    }),
    pending: t(($) => {
      return $.agentContext.plan.pending;
    }),
  };
  return (
    <section className="space-y-2">
      <div className="flex items-baseline justify-between gap-2">
        <h3 className="font-medium">
          {t(($) => {
            return $.agentContext.plan.title;
          })}
        </h3>
        <span className="text-xs text-muted-foreground">
          {plan.truncated
            ? t(($) => {
                return $.agentContext.plan.partial;
              })
            : `${format.format(completed)} / ${format.format(plan.steps.length)}`}
        </span>
      </div>
      <ol className="space-y-1.5">
        {plan.steps.map(({ step, status }) => {
          const occurrence = (occurrences.get(step) ?? 0) + 1;
          occurrences.set(step, occurrence);
          const Icon = {
            completed: CircleCheck,
            inProgress: CircleDot,
            failed: CircleAlert,
            pending: Circle,
          }[status];
          return (
            <li
              key={`${occurrence}:${step}`}
              className={cn(
                "flex items-start gap-2",
                status === "inProgress"
                  ? "font-medium"
                  : "text-muted-foreground",
              )}
            >
              <Icon
                aria-hidden="true"
                className={cn(
                  "mt-0.5 size-4 shrink-0",
                  status === "inProgress" && "text-primary",
                )}
              />
              <span className="min-w-0 wrap-anywhere">
                <span className="sr-only">{labels[status]} </span>
                <bdi>{step}</bdi>
              </span>
            </li>
          );
        })}
      </ol>
    </section>
  );
}

export function Subagents({
  agents,
}: {
  agents: NonNullable<LiveRunDiagnostics["subagents"]>;
}) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  return (
    <section className="space-y-2">
      <div className="flex items-baseline justify-between gap-2">
        <h3 className="font-medium">
          {t(($) => {
            return $.agentContext.subagents.title;
          })}
        </h3>
        <span className="text-xs text-muted-foreground">
          {format.format(agents.length)}
        </span>
      </div>
      <ul className="space-y-2">
        {agents.map((agent) => {
          const state =
            agent.status === "running"
              ? (agent.activity ?? agent.status)
              : agent.status;
          const name =
            agent.name ??
            t(
              ($) => {
                return $.agentContext.subagents.agent;
              },
              { number: format.format(agent.id + 1) },
            );
          const Icon = {
            running: CircleDot,
            completed: CircleCheck,
            failed: CircleAlert,
            interrupted: CircleStop,
          }[agent.status];
          return (
            <li key={agent.id} className="flex items-start gap-2">
              <Icon
                aria-hidden="true"
                className={cn(
                  "mt-0.5 size-4 shrink-0 text-muted-foreground",
                  agent.status === "running" && "text-primary",
                  agent.status === "failed" && "text-destructive",
                )}
              />
              <div className="min-w-0 flex-1">
                <div className="flex items-baseline justify-between gap-2">
                  <bdi className="min-w-0 wrap-anywhere">{name}</bdi>
                  <span className="shrink-0 text-xs text-muted-foreground">
                    {Math.floor(agent.elapsed / 60)}:
                    {String(agent.elapsed % 60).padStart(2, "0")}
                  </span>
                </div>
                <div className="text-xs wrap-anywhere text-muted-foreground">
                  <span
                    className={cn(
                      agent.status === "failed" && "text-destructive",
                    )}
                  >
                    {t(($) => {
                      return $.agentContext.subagents[state];
                    })}
                  </span>
                  {agent.task && agent.task !== name ? (
                    <>
                      {" "}
                      · <bdi>{agent.task}</bdi>
                    </>
                  ) : null}
                </div>
              </div>
            </li>
          );
        })}
      </ul>
    </section>
  );
}

function useSavedPlan(diagnostics: ChatPanelSignals["diagnostics"]) {
  const stored = useLastLoadable(diagnostics.savedActivity$);
  const saved = stored.state === "hasData" ? stored.data : undefined;
  return saved?.panel.tasks.length
    ? {
        steps: saved.panel.tasks.map(({ label, status }) => {
          return { step: label, status };
        }),
        truncated: false,
      }
    : saved?.plan;
}

function LiveUsage({
  diagnostics,
}: {
  diagnostics: ChatPanelSignals["diagnostics"];
}) {
  const { t } = useTranslation();
  const frame = useLastLoadable(diagnostics.frame$);
  const plan = useSavedPlan(diagnostics);
  const snapshot = frame.state === "hasData" ? frame.data : undefined;
  const { subagents, liveRates, context, usage } = snapshot ?? {};
  if (!liveRates && !plan?.steps.length && !subagents?.length) {
    if (frame.state === "hasError" || snapshot === null) {
      return (
        <span className="text-muted-foreground">
          {t(($) => {
            return $.billing.common.unavailable;
          })}
        </span>
      );
    }
    if (frame.state === "hasData" && !snapshot) {
      return null;
    }
    return <UsageSkeleton />;
  }
  return (
    <div className="divide-y *:py-3 *:first:pt-0 *:last:pb-0">
      {plan?.steps.length ? <Plan plan={plan} /> : null}
      {subagents?.length ? <Subagents agents={subagents} /> : null}
      {liveRates ? (
        <UsageRows usage={usage} rates={liveRates} context={context} />
      ) : null}
    </div>
  );
}

export function ThinkingUsageRow({
  children,
  className,
  diagnostics,
}: {
  children: ReactNode;
  className: string;
  diagnostics: ChatPanelSignals["diagnostics"];
}) {
  const { t } = useTranslation();
  const runId = useGet(diagnostics.liveRunId$);
  const onOpenChange = useSet(diagnostics.openChange$);
  if (!runId) {
    return <div className={className}>{children}</div>;
  }
  const title = t(($) => {
    return $.agentContext.statsForNerds;
  });
  return (
    <Popover key={runId} onOpenChange={onOpenChange}>
      <PopoverTrigger
        render={
          <Button
            variant="quiet"
            highlightWhenOpen
            className={cn(
              "justify-start text-base font-normal whitespace-normal",
              className,
              // Extend the highlight to the stacked avatar's edge without moving the icon or text.
              "-ml-1.5 w-[calc(100%+0.375rem)] pr-0 pl-1.5",
            )}
          />
        }
      >
        {children}
      </PopoverTrigger>
      <PopoverContent
        aria-label={title}
        align="start"
        side="bottom"
        sideOffset={8}
        className="max-h-[var(--available-height)] max-w-[var(--available-width)] has-[section]:w-80 overflow-y-auto p-3 text-sm tabular-nums"
      >
        <h2 className="mb-2 text-sm font-semibold">{title}</h2>
        <LiveUsage diagnostics={diagnostics} />
      </PopoverContent>
    </Popover>
  );
}
