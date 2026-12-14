import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import {
  Button,
  cn,
  Popover,
  PopoverTrigger,
  PopoverContent,
} from "@okouai/ui";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";
import type { Computed } from "ccstate";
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

export function ThinkingUsageRow({
  children,
  className,
  diagnostics$,
}: {
  children: ReactNode;
  className: string;
  diagnostics$: Computed<LiveRunDiagnostics | null>;
}) {
  const formatRate = useTokenRate();
  const data = useGet(diagnostics$);
  const rates = data?.liveRates;
  const rate = rates?.tps.at(-1);
  if (!data || !rates || rate === undefined) {
    return <div className={className}>{children}</div>;
  }
  return (
    <Popover>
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
        {rate > 0 ? (
          <span className="ml-1 shrink-0 whitespace-nowrap text-sm tabular-nums text-muted-foreground/80 group-hover/thinking:text-foreground group-aria-expanded/thinking:text-foreground">
            {formatRate(rate)}
          </span>
        ) : null}
      </PopoverTrigger>
      <PopoverContent
        align="start"
        side="bottom"
        sideOffset={8}
        className="max-h-[var(--available-height)] max-w-[var(--available-width)] overflow-y-auto p-3 text-sm tabular-nums"
      >
        <UsageRows usage={data.usage} rates={rates} context={data.context} />
      </PopoverContent>
    </Popover>
  );
}
