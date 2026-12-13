import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import { Popover, PopoverTrigger, PopoverContent } from "@okouai/ui";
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

function Rate({ value }: { value: number }) {
  const { t } = useTranslation();
  const decimal = useGet(oneDecimalFormat$);
  return (
    <span>
      {t(
        ($) => {
          return $.agentContext.rate;
        },
        { rate: decimal.format(value) },
      )}
    </span>
  );
}

function SpeedChart({ points }: { points: readonly number[] }) {
  const { t } = useTranslation();
  const format = useGet(oneDecimalFormat$);
  const current = points.at(-1);
  if (current === undefined) {
    throw new Error("Missing live speed samples");
  }
  const peak = Math.max(...points);
  const y = (value: number) => {
    return peak === 0 ? 55 : 55 - (value / peak) * 50;
  };
  const line = points
    .map((value, index) => {
      return `${index * 8},${y(value)}`;
    })
    .join(" ");
  const label = t(($) => {
    return $.agentContext.speedHistory;
  });
  return (
    <div className="space-y-1">
      <div className="flex items-baseline justify-between gap-2 text-xs">
        <span className="text-muted-foreground">{label}</span>
        <Rate value={current} />
      </div>
      <svg
        role="img"
        aria-label={label}
        viewBox="-4 0 240 60"
        className="w-full text-primary"
      >
        <path
          d="M0 5H232 M0 30H232 M0 55H232"
          className="stroke-border"
          strokeDasharray="3 3"
        />
        <polygon
          points={`0,55 ${line} 232,55`}
          fill="currentColor"
          fillOpacity="0.09"
        />
        <polyline
          points={line}
          fill="none"
          stroke="currentColor"
          strokeWidth="1.75"
          strokeLinejoin="round"
          strokeLinecap="round"
        />
        <circle cx="232" cy={y(current)} r="3" fill="currentColor" />
      </svg>
      <div className="flex justify-between text-xs text-muted-foreground">
        <span>
          {t(($) => {
            return $.agentContext.secondsAgo;
          })}
        </span>
        <span>
          {t(
            ($) => {
              return $.agentContext.peak;
            },
            { rate: format.format(peak) },
          )}
        </span>
        <span>
          {t(($) => {
            return $.agentContext.now;
          })}
        </span>
      </div>
    </div>
  );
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
        <SpeedChart points={rates.tps} />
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
          <Rate
            value={(usage.timing.generated * 1000) / usage.timing.generationMs}
          />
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
  const data = useGet(diagnostics$);
  const rates = data?.liveRates;
  const rate = rates?.tps.at(-1);
  if (!data || !rates || rate === undefined) {
    return <div className={className}>{children}</div>;
  }
  return (
    <Popover>
      <PopoverTrigger openOnHover delay={0} className={className}>
        {children}
        {rate > 0 ? (
          <span className="ml-1 shrink-0 whitespace-nowrap text-sm tabular-nums text-muted-foreground/80 group-hover/thinking:text-foreground group-aria-expanded/thinking:text-foreground">
            <Rate value={rate} />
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
