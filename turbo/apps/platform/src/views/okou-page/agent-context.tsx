import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import {
  Button,
  cn,
  Popover,
  PopoverTrigger,
  PopoverContent,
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

function LiveUsage({
  diagnostics,
}: {
  diagnostics: ChatPanelSignals["diagnostics"];
}) {
  const { t } = useTranslation();
  const frame = useLastLoadable(diagnostics.frame$);
  if (frame.state === "loading") {
    return (
      <span role="status">
        {t(($) => {
          return $.settings.shared.loading;
        })}
      </span>
    );
  }
  if (frame.state === "hasData" && frame.data === undefined) {
    return null;
  }
  if (frame.state === "hasError" || !frame.data?.liveRates) {
    return (
      <span className="text-muted-foreground">
        {t(($) => {
          return $.billing.common.unavailable;
        })}
      </span>
    );
  }
  return (
    <UsageRows
      usage={frame.data.usage}
      rates={frame.data.liveRates}
      context={frame.data.context}
    />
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
      </PopoverContent>
    </Popover>
  );
}
