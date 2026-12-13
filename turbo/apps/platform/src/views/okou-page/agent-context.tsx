import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { Popover, PopoverTrigger, PopoverContent } from "@okouai/ui";
import { useGet } from "ccstate-react";
import type { ReactNode } from "react";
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
function Meter({ fraction }: { fraction: number }) {
  return (
    <span
      aria-hidden
      className="block h-1 overflow-hidden rounded-full bg-muted"
    >
      <span
        className="block h-full rounded-full bg-foreground/60"
        style={{ width: Math.min(100, 100 * fraction) + "%" }}
      />
    </span>
  );
}
function Metric({
  children,
  details,
}: {
  children: ReactNode;
  details: ReactNode;
}) {
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={0}
        className="inline-flex min-h-7 items-center gap-1 hover:text-foreground aria-expanded:text-foreground"
      >
        {children}
      </PopoverTrigger>
      <PopoverContent
        side="bottom"
        sideOffset={8}
        className="p-3 text-sm tabular-nums"
      >
        {details}
      </PopoverContent>
    </Popover>
  );
}
function ContextMetric({
  snapshot,
  separator,
}: {
  snapshot: ContextSnapshot;
  separator: boolean;
}) {
  const { t } = useTranslation();
  const percent = useGet(percentFormat$);
  const format = useGet(numberFormat$);
  const { input, window: limit } = snapshot;
  if (input === null || !limit) {
    return null;
  }
  const ratio = input / limit;
  const label = t(($) => {
    return $.agentContext.title;
  });
  const value = percent.format(ratio);
  return (
    <>
      {separator ? <span aria-hidden>·</span> : null}
      <Metric
        details={
          <div className="space-y-3">
            <div className="flex justify-between font-medium">
              {label}
              <span>{value}</span>
            </div>
            <div className="text-muted-foreground">
              {t(
                ($) => {
                  return $.agentContext.tokens;
                },
                {
                  input: format.format(input),
                  limit: format.format(limit),
                },
              )}
            </div>
            <Meter fraction={ratio} />
            <ContextBreakdown snapshot={snapshot} />
          </div>
        }
      >
        <svg
          aria-hidden
          className="size-3.5 shrink-0 -rotate-90"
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
            strokeDashoffset={100 - Math.min(100, 100 * ratio)}
          />
        </svg>
        <span className="sr-only @md/thinking:not-sr-only">{label}</span>
        {value}
      </Metric>
    </>
  );
}
function ContextBreakdown({ snapshot }: { snapshot: ContextSnapshot }) {
  const { t } = useTranslation();
  const percent = useGet(percentFormat$);
  const total = Object.values(snapshot.bytes).reduce((a, b) => {
    return a + b;
  }, 0);
  if (!total) {
    return null;
  }
  const categories = [
    [
      "results",
      t(($) => {
        return $.agentContext.results;
      }),
    ],
    [
      "calls",
      t(($) => {
        return $.agentContext.calls;
      }),
    ],
    [
      "instructions",
      t(($) => {
        return $.agentContext.instructions;
      }),
    ],
    [
      "user",
      t(($) => {
        return $.agentContext.user;
      }),
    ],
    [
      "assistant",
      t(($) => {
        return $.agentContext.assistant;
      }),
    ],
  ] as const;
  return (
    <div className="space-y-2">
      {categories.map(([key, label]) => {
        if (!snapshot.bytes[key]) {
          return null;
        }
        const share = snapshot.bytes[key] / total;
        return (
          <div key={key} className="flex items-center gap-2">
            <span className="mr-auto text-muted-foreground">{label}</span>
            <span className="w-16">
              <Meter fraction={share} />
            </span>
            <span className="w-12 text-right">{percent.format(share)}</span>
          </div>
        );
      })}
    </div>
  );
}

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
  usage,
  total,
  rates,
}: {
  usage: Usage | undefined;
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

function TokenMetric({
  usage,
  rates,
}: {
  usage: Usage | undefined;
  rates: LiveRunDiagnostics["liveRates"];
}) {
  const { t } = useTranslation();
  const compact = useGet(compactNumberFormat$);
  const total = usage
    ? usage.input + usage.cacheRead + usage.cacheCreation + usage.output
    : undefined;
  const amount =
    total === undefined
      ? undefined
      : compact.format(total) + (usage?.partial ? "+" : "");
  const rate = rates?.tps.at(-1);
  return (
    <Metric details={<UsageRows usage={usage} total={total} rates={rates} />}>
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
      {rate !== undefined ? (
        <span
          className={
            amount === undefined
              ? "inline-flex"
              : "hidden items-center gap-1.5 @2xs/thinking:inline-flex"
          }
        >
          {amount !== undefined ? <span aria-hidden>·</span> : null}
          <Rate value={rate} />
        </span>
      ) : null}
    </Metric>
  );
}
export function ThinkingUsage({
  diagnostics$,
}: {
  diagnostics$: Computed<LiveRunDiagnostics | null>;
}) {
  const data = useGet(diagnostics$);
  const usage = data?.usage;
  const context = data?.context;
  const rates = data?.liveRates;
  if (!usage && !context && !rates) {
    return null;
  }
  return (
    <span className="ml-2 inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap text-xs tabular-nums text-muted-foreground/70 empty:hidden">
      {usage || rates ? <TokenMetric usage={usage} rates={rates} /> : null}
      {context ? (
        <ContextMetric snapshot={context} separator={!!usage || !!rates} />
      ) : null}
    </span>
  );
}
