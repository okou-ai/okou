import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { Popover, PopoverTrigger, PopoverContent } from "@okouai/ui";
import { useGet } from "ccstate-react";
import { ChevronRight } from "lucide-react";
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

function contextUsage(
  snapshot: ContextSnapshot | undefined,
  percent: Intl.NumberFormat,
) {
  if (!snapshot || snapshot.input === null || !snapshot.window) {
    return undefined;
  }
  const ratio = snapshot.input / snapshot.window;
  return {
    snapshot,
    input: snapshot.input,
    limit: snapshot.window,
    ratio,
    value: percent.format(ratio),
  };
}

type ContextUsage = NonNullable<ReturnType<typeof contextUsage>>;

function ContextRow({ context }: { context: ContextUsage }) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  return (
    <details className="group">
      <summary className="flex cursor-default list-none items-center justify-between gap-2 rounded-sm hover:bg-state-hover [&::-webkit-details-marker]:hidden">
        <span className="inline-flex items-center gap-1 text-muted-foreground">
          {t(($) => {
            return $.agentContext.title;
          })}
          <ChevronRight
            aria-hidden
            className="size-3 shrink-0 group-open:rotate-90"
          />
        </span>
        {context.value}
      </summary>
      <div className="space-y-2 py-2 text-xs">
        <div className="text-muted-foreground">
          {t(
            ($) => {
              return $.agentContext.tokens;
            },
            {
              input: format.format(context.input),
              limit: format.format(context.limit),
            },
          )}
        </div>
        <Meter fraction={context.ratio} />
        <ContextBreakdown snapshot={context.snapshot} />
      </div>
    </details>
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
      {context ? <ContextRow context={context} /> : null}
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
  const amount =
    total === undefined
      ? undefined
      : compact.format(total) + (usage?.partial ? "+" : "");
  const rate = rates?.tps.at(-1);

  const showRing = context && context.ratio >= 0.8;
  if (!usage && !showRing && !rates) {
    return null;
  }
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={0}
        className="ml-2 inline-flex min-h-7 shrink-0 items-center gap-1.5 whitespace-nowrap text-xs tabular-nums text-muted-foreground/70 hover:text-foreground aria-expanded:text-foreground"
      >
        {rate !== undefined ? (
          <span
            className={
              amount === undefined
                ? "inline-flex"
                : "hidden items-center gap-1.5 @2xs/thinking:inline-flex"
            }
          >
            <Rate value={rate} />
            {amount !== undefined ? <span aria-hidden>·</span> : null}
          </span>
        ) : null}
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
