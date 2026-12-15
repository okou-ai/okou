import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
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
  const total = usage
    ? usage.input + usage.cacheRead + usage.cacheCreation + usage.output
    : undefined;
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
      {total !== undefined ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.total;
            })}
          </span>
          {format.format(total)}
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

function Subagents({
  agents,
}: {
  agents: NonNullable<LiveRunDiagnostics["subagents"]>;
}) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  return (
    <section className="mt-3 border-t pt-2">
      <h3 className="mb-2 font-medium">
        {t(($) => {
          return $.agentContext.subagents.title;
        })}
      </h3>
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
          return (
            <li key={agent.id}>
              <div className="flex items-baseline justify-between gap-2">
                <bdi className="truncate font-medium" title={name}>
                  {name}
                </bdi>
                <span className="shrink-0 text-xs text-muted-foreground">
                  {Math.floor(agent.elapsed / 60)}:
                  {String(agent.elapsed % 60).padStart(2, "0")}
                </span>
              </div>
              <div className="text-xs text-muted-foreground">
                {agent.task && agent.task !== name ? (
                  <bdi className="block wrap-anywhere">{agent.task}</bdi>
                ) : null}
                <span
                  className={cn(
                    agent.status === "failed" && "text-destructive",
                  )}
                >
                  {t(($) => {
                    return $.agentContext.subagents[state];
                  })}
                </span>
              </div>
            </li>
          );
        })}
      </ul>
    </section>
  );
}

function LiveUsage({
  diagnostics,
}: {
  diagnostics: ChatPanelSignals["diagnostics"];
}) {
  const { t } = useTranslation();
  const frame = useLastLoadable(diagnostics.frame$);
  if (frame.state === "hasData" && frame.data === undefined) {
    return null;
  }
  if (
    frame.state === "hasError" ||
    (frame.state === "hasData" && frame.data === null)
  ) {
    return (
      <span className="text-muted-foreground">
        {t(($) => {
          return $.billing.common.unavailable;
        })}
      </span>
    );
  }
  // The stream can send cached usage before the first live speed sample.
  if (frame.state === "loading" || !frame.data) {
    return <UsageSkeleton />;
  }
  return (
    <>
      {frame.data.liveRates ? (
        <UsageRows
          usage={frame.data.usage}
          rates={frame.data.liveRates}
          context={frame.data.context}
        />
      ) : (
        <UsageSkeleton />
      )}
      {frame.data.subagents?.length ? (
        <Subagents agents={frame.data.subagents} />
      ) : null}
    </>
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
        className="max-h-[var(--available-height)] max-w-[var(--available-width)] overflow-y-auto p-3 text-sm tabular-nums"
      >
        <h2 className="mb-2 text-sm font-semibold">{title}</h2>
        <LiveUsage diagnostics={diagnostics} />
      </PopoverContent>
    </Popover>
  );
}
