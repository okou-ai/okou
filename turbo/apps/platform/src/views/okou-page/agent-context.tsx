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
import { useLoadableSet } from "ccstate-react/experimental";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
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
  if (frame.state === "loading" || !frame.data?.liveRates) {
    return <UsageSkeleton />;
  }
  return (
    <UsageRows
      usage={frame.data.usage}
      rates={frame.data.liveRates}
      context={frame.data.context}
    />
  );
}

function LiveControls({
  diagnostics,
  runId,
}: {
  diagnostics: ChatPanelSignals["diagnostics"];
  runId: string;
}) {
  const { t } = useTranslation();
  const ms = useGet(millisecondFormat$);
  const rtt = useGet(diagnostics.roundTrip$);
  const signal = useGet(pageSignal$);
  const [sending, steer] = useLoadableSet(diagnostics.steer$);
  const [stopping, interrupt] = useLoadableSet(diagnostics.interrupt$);
  if (rtt === null) {
    return null;
  }
  return (
    <div className="mt-2 space-y-2 border-t pt-2">
      <div className="flex justify-between gap-2">
        <span className="text-muted-foreground">
          {t(($) => {
            return $.agentContext.roundTrip;
          })}
        </span>
        {ms.format(rtt)}
      </div>
      <form
        className="flex items-center gap-1"
        onSubmit={(event) => {
          event.preventDefault();
          const form = event.currentTarget;
          const text = new FormData(form).get("instruction");
          if (
            typeof text !== "string" ||
            !text.trim() ||
            sending.state === "loading"
          ) {
            return;
          }
          detach(
            steer(runId, text, signal),
            Reason.DomCallback,
            "Send a live follow-up",
          );
          form.reset();
        }}
      >
        <input
          className="w-36 min-w-0 flex-1 rounded-md border px-2 py-1"
          required
          name="instruction"
          aria-label={t(($) => {
            return $.agentContext.instruction;
          })}
          placeholder={t(($) => {
            return $.agentContext.instruction;
          })}
        />
        <Button type="submit" size="sm" disabled={sending.state === "loading"}>
          {t(($) => {
            return $.chat.actions.send;
          })}
        </Button>
        <Button
          type="button"
          size="sm"
          variant="quiet"
          disabled={stopping.state === "loading"}
          onClick={() => {
            detach(
              interrupt(runId, signal),
              Reason.DomCallback,
              "Interrupt the selected run",
            );
          }}
        >
          {t(($) => {
            return $.chat.actions.stop;
          })}
        </Button>
      </form>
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
  const runId = useGet(diagnostics.liveRunId$);
  const onOpenChange = useSet(diagnostics.openChange$);
  if (!runId) {
    return <div className={className}>{children}</div>;
  }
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
        align="start"
        side="bottom"
        sideOffset={8}
        className="max-h-[var(--available-height)] max-w-[var(--available-width)] overflow-y-auto p-3 text-sm tabular-nums"
      >
        <LiveUsage diagnostics={diagnostics} />
        <LiveControls diagnostics={diagnostics} runId={runId} />
      </PopoverContent>
    </Popover>
  );
}
