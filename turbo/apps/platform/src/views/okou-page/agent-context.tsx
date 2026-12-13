import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { Popover, PopoverTrigger, PopoverContent } from "@okouai/ui";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { Computed } from "ccstate";
import {
  compactNumberFormat$,
  millisecondFormat$,
  numberFormat$,
  oneDecimalFormat$,
  percentFormat$,
} from "../../signals/locale-formatters.ts";

type Usage = NonNullable<LiveRunDiagnostics["usage"]>;

function contextUsage(
  snapshot: ContextSnapshot | undefined,
  percent: Intl.NumberFormat,
) {
  if (!snapshot || snapshot.input === null || !snapshot.window) {
    return undefined;
  }
  const ratio = snapshot.input / snapshot.window;
  return {
    ratio,
    value: percent.format(ratio),
  };
}

type ContextUsage = NonNullable<ReturnType<typeof contextUsage>>;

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
  total,
  rates,
}: {
  usage: Usage | undefined;
  context: ContextUsage | undefined;
  total: number | undefined;
  rates: LiveRunDiagnostics["liveRates"];
}) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  const ms = useGet(millisecondFormat$);
  return (
    <div className="space-y-1.5">
      {rates ? (
        <div className="mb-2.5 border-b pb-2.5">
          <SpeedChart points={rates.tps} />
        </div>
      ) : null}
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
      {context ? (
        <div className="flex justify-between gap-2">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.agentContext.title;
            })}
          </span>
          {context.value}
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
      {rates?.averageTtftMs !== undefined ? (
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

export function ThinkingUsage({
  diagnostics$,
}: {
  diagnostics$: Computed<LiveRunDiagnostics | null>;
}) {
  const data = useGet(diagnostics$);
  const usage = data?.usage;
  const percent = useGet(percentFormat$);
  const context = contextUsage(data?.context, percent);
  const rates = data?.liveRates;
  const { t } = useTranslation();
  const compact = useGet(compactNumberFormat$);
  const total = usage
    ? usage.input + usage.cacheRead + usage.cacheCreation + usage.output
    : undefined;
  const amount = total === undefined ? undefined : compact.format(total);
  const rate = rates?.tps.at(-1);

  const showRing = context && context.ratio >= 0.8;
  if (!usage && !showRing && !rates) {
    return null;
  }
  return (
    <Popover>
      {rate !== undefined ? (
        <PopoverTrigger
          openOnHover
          delay={0}
          className="ml-1 min-h-7 shrink-0 whitespace-nowrap text-sm tabular-nums text-muted-foreground/80 hover:text-foreground aria-expanded:text-foreground"
        >
          <Rate value={rate} />
        </PopoverTrigger>
      ) : null}
      {amount !== undefined || showRing ? (
        <PopoverTrigger
          openOnHover
          delay={0}
          className="ml-auto inline-flex min-h-7 shrink-0 items-center gap-1.5 whitespace-nowrap pl-2 text-xs tabular-nums text-muted-foreground/70 hover:text-foreground aria-expanded:text-foreground"
        >
          {amount !== undefined ? (
            <>
              <span aria-hidden className="@sm/thinking:hidden">
                {amount}
              </span>
              <span className="sr-only @sm/thinking:not-sr-only">
                {t(
                  ($) => {
                    return $.agentContext.inputTokens;
                  },
                  { input: amount },
                )}
              </span>
            </>
          ) : null}
          {showRing ? (
            <svg
              aria-hidden
              className="size-3 shrink-0 -rotate-90"
              viewBox="0 0 16 16"
              fill="none"
              stroke="currentColor"
              strokeWidth="2.25"
            >
              <circle cx="8" cy="8" r="6" opacity="0.25" />
              <circle
                cx="8"
                cy="8"
                r="6"
                pathLength="100"
                strokeDasharray="100"
                strokeDashoffset={100 - Math.min(100, 100 * context.ratio)}
              />
            </svg>
          ) : null}
          {context ? (
            <span className="sr-only">
              {t(($) => {
                return $.agentContext.title;
              })}{" "}
              {context.value}
            </span>
          ) : null}
        </PopoverTrigger>
      ) : null}
      <PopoverContent
        align="end"
        side="bottom"
        sideOffset={8}
        className="max-h-[var(--available-height)] max-w-[var(--available-width)] overflow-y-auto p-3 text-sm tabular-nums"
      >
        <UsageRows
          usage={usage}
          total={total}
          rates={rates}
          context={context}
        />
      </PopoverContent>
    </Popover>
  );
}
