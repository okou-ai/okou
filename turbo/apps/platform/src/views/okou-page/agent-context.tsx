import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { Popover, PopoverTrigger, PopoverContent } from "@okouai/ui";
import { useGet } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { Computed } from "ccstate";
import {
  compactNumberFormat$,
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
  const estimate = snapshot.runtime === "pi" ? "≈" : "";
  const label = t(($) => {
    return $.agentContext.title;
  });
  const value = estimate + percent.format(ratio);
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
                  input: estimate + format.format(input),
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

function Rate({
  value,
  estimated = false,
}: {
  value: number;
  estimated?: boolean;
}) {
  const { t } = useTranslation();
  const decimal = useGet(oneDecimalFormat$);
  return (
    <span>
      {estimated && value > 0 ? "≈" : ""}
      {t(
        ($) => {
          return $.agentContext.rate;
        },
        { rate: decimal.format(value) },
      )}
    </span>
  );
}

function UsageRows({ usage }: { usage: Usage }) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  const percent = useGet(percentFormat$);
  const input = usage.input + usage.cacheRead + usage.cacheCreation;
  const rows = [
    [
      t(($) => {
        return $.agentContext.uncached;
      }),
      format.format(usage.input),
    ],
    [
      t(($) => {
        return $.agentContext.read;
      }),
      format.format(usage.cacheRead),
    ],
    [
      t(($) => {
        return $.agentContext.write;
      }),
      format.format(usage.cacheCreation),
    ],
    [
      t(($) => {
        return $.agentContext.output;
      }),
      format.format(usage.output),
    ],
    [
      t(($) => {
        return $.agentContext.total;
      }),
      format.format(input + usage.output),
    ],
  ] as const;
  return (
    <div className="space-y-1.5">
      <div className="flex justify-between font-medium">
        {t(($) => {
          return $.agentContext.hit;
        })}
        <span>{input ? percent.format(usage.cacheRead / input) : "—"}</span>
      </div>
      {input > 0 ? <Meter fraction={usage.cacheRead / input} /> : null}
      {rows.map(([label, value]) => {
        return (
          <div key={label} className="flex justify-between gap-2">
            <span className="text-muted-foreground">{label}</span>
            {value}
          </div>
        );
      })}
      {usage.timing?.generationMs ? (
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
      {usage.timing ? (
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
  rate,
}: {
  usage: Usage;
  rate: number | undefined;
}) {
  const { t } = useTranslation();
  const compact = useGet(compactNumberFormat$);

  const total =
    usage.input + usage.cacheRead + usage.cacheCreation + usage.output;
  const amount = compact.format(total) + (usage.partial ? "+" : "");
  return (
    <Metric details={<UsageRows usage={usage} />}>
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
      {rate !== undefined ? (
        <span className="hidden items-center gap-1.5 @2xs/thinking:inline-flex">
          <span aria-hidden>·</span>
          <Rate value={rate} estimated />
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
  const rate =
    data?.recentOutputTokens === undefined
      ? undefined
      : data.recentOutputTokens / 3;
  if (!usage && !context && rate === undefined) {
    return null;
  }
  return (
    <span className="ml-2 inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap text-xs tabular-nums text-muted-foreground/70 empty:hidden">
      {usage ? (
        <TokenMetric usage={usage} rate={rate} />
      ) : rate !== undefined ? (
        <Rate value={rate} estimated />
      ) : null}
      {context ? (
        <ContextMetric
          snapshot={context}
          separator={!!usage || rate !== undefined}
        />
      ) : null}
    </span>
  );
}
