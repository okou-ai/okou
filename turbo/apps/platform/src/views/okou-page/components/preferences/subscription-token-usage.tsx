import { useGet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Bar,
  BarChart,
  CartesianGrid,
  ResponsiveContainer,
  Tooltip as RechartsTooltip,
  XAxis,
  YAxis,
} from "recharts";
import type { UsageRecordRange } from "@okouai/api-contracts/contracts/usage-record";
import type {
  UsageSubscriptionTokenBucket,
  UsageSubscriptionTokenModelSummary,
  UsageSubscriptionTokensResponse,
} from "@okouai/api-contracts/contracts/usage-subscription-tokens";

import {
  compactNumberFormat$,
  numberFormat$,
} from "../../../../signals/locale-formatters.ts";
import { mySubscriptionTokenUsageAsync$ } from "../../../../signals/okou-page/settings/personal-usage-record.ts";

const SERIES_COLORS = [
  "#e1701a",
  "#2563eb",
  "#0d9488",
  "#9333ea",
  "#dc2626",
  "#ca8a04",
  "#0284c7",
  "#db2777",
  "#16a34a",
  "#4f46e5",
  "#ea580c",
  "#64748b",
] as const;

interface ModelSeries {
  readonly model: UsageSubscriptionTokenModelSummary;
  readonly color: string;
}

function formatTokenCount(
  value: number,
  compactFormat: Intl.NumberFormat,
  numberFormat: Intl.NumberFormat,
): string {
  if (value >= 10_000) {
    return compactFormat.format(value);
  }
  return numberFormat.format(value);
}

function buildChartRows(
  buckets: readonly UsageSubscriptionTokenBucket[],
): readonly Record<string, string | number>[] {
  return buckets.map((bucket) => {
    const row: Record<string, string | number> = {
      bucketKey: bucket.bucketKey,
      label: bucket.label,
    };
    for (const model of bucket.byModel) {
      row[model.modelKey] = model.totalTokens;
    }
    return row;
  });
}

interface ChartTooltipProps {
  readonly active?: boolean;
  readonly label?: string | number;
  readonly bucketByKey: ReadonlyMap<string, UsageSubscriptionTokenBucket>;
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
}

function SubscriptionTokenChartTooltip({
  active,
  label,
  bucketByKey,
  series,
  compactFormat,
  numberFormat,
}: ChartTooltipProps) {
  const { t } = useTranslation();
  if (!active || typeof label !== "string") {
    return null;
  }
  const bucket = bucketByKey.get(label);
  if (!bucket) {
    return null;
  }

  const byModelMap = new Map(
    bucket.byModel.map((entry) => {
      return [entry.modelKey, entry.totalTokens];
    }),
  );
  const entries = series
    .map((item) => {
      const tokens = byModelMap.get(item.model.modelKey) ?? 0;
      return tokens > 0 ? { item, tokens } : null;
    })
    .filter(
      (
        entry,
      ): entry is { readonly item: ModelSeries; readonly tokens: number } => {
        return entry !== null;
      },
    )
    .sort((a, b) => {
      return b.tokens - a.tokens;
    });

  return (
    <div className="min-w-52 rounded-lg border border-surface-border bg-popover p-3 text-xs text-foreground shadow-md">
      <div className="mb-2 flex items-baseline justify-between gap-4 border-b border-border/50 pb-1.5">
        <span className="font-medium text-foreground">{bucket.label}</span>
        <span className="font-mono font-medium text-foreground tabular-nums">
          {t(
            ($) => {
              return $.usage.subscriptionTokens.tokenCount;
            },
            {
              value: formatTokenCount(
                bucket.totalTokens,
                compactFormat,
                numberFormat,
              ),
            },
          )}
        </span>
      </div>
      {entries.length === 0 ? (
        <p className="text-muted-foreground">
          {t(($) => {
            return $.usage.subscriptionTokens.noBucketUsage;
          })}
        </p>
      ) : (
        <div className="flex flex-col gap-1.5">
          {entries.map(({ item, tokens }) => {
            return (
              <div
                key={item.model.modelKey}
                className="flex items-center justify-between gap-4"
              >
                <span className="flex min-w-0 items-center gap-1.5">
                  <span
                    aria-hidden="true"
                    className="h-2 w-2 shrink-0 rounded-xs"
                    style={{ backgroundColor: item.color }}
                  />
                  <span className="truncate text-foreground">
                    {item.model.label}
                  </span>
                </span>
                <span className="shrink-0 font-mono text-muted-foreground tabular-nums">
                  {formatTokenCount(tokens, compactFormat, numberFormat)}
                </span>
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

function SubscriptionTokenUsageSkeleton() {
  return (
    <div
      className="flex flex-col gap-4 rounded-xl border border-surface-border bg-card p-5"
      data-testid="subscription-token-usage-skeleton"
    >
      <div className="flex flex-col gap-2">
        <span className="h-3.5 w-36 animate-pulse rounded bg-muted/50" />
        <span className="h-8 w-28 animate-pulse rounded bg-muted/60" />
        <span className="h-3.5 w-52 animate-pulse rounded bg-muted/40" />
      </div>
      <div className="h-52 w-full animate-pulse rounded-lg bg-muted/30" />
      <div className="flex flex-wrap gap-3 border-t border-border/50 pt-3">
        <span className="h-4 w-28 animate-pulse rounded bg-muted/40" />
        <span className="h-4 w-32 animate-pulse rounded bg-muted/40" />
        <span className="h-4 w-24 animate-pulse rounded bg-muted/40" />
      </div>
    </div>
  );
}

function SubscriptionTokenChart({
  chartData,
  bucketByKey,
  series,
  compactFormat,
  numberFormat,
}: {
  readonly chartData: readonly Record<string, string | number>[];
  readonly bucketByKey: ReadonlyMap<string, UsageSubscriptionTokenBucket>;
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
}) {
  return (
    <div className="h-56 w-full" data-testid="subscription-token-usage-chart">
      <ResponsiveContainer
        width="100%"
        height="100%"
        minWidth={0}
        minHeight={224}
      >
        <BarChart
          data={chartData}
          margin={{ top: 8, right: 8, left: 0, bottom: 0 }}
        >
          <CartesianGrid
            vertical={false}
            strokeDasharray="3 3"
            className="stroke-border"
          />
          <XAxis
            dataKey="bucketKey"
            tickFormatter={(value: string) => {
              return bucketByKey.get(value)?.label ?? value;
            }}
            tickLine={false}
            axisLine={false}
            tickMargin={8}
            minTickGap={16}
            className="fill-muted-foreground text-xs"
          />
          <YAxis
            width={54}
            tickLine={false}
            axisLine={false}
            tickFormatter={(val: number) => {
              return compactFormat.format(val);
            }}
            className="fill-muted-foreground text-xs"
          />
          <RechartsTooltip
            cursor={{ fill: "var(--color-state-hover)" }}
            content={
              <SubscriptionTokenChartTooltip
                bucketByKey={bucketByKey}
                series={series}
                compactFormat={compactFormat}
                numberFormat={numberFormat}
              />
            }
          />
          {series.map(({ model, color }) => {
            return (
              <Bar
                key={model.modelKey}
                dataKey={model.modelKey}
                name={model.label}
                stackId="subscription-tokens"
                fill={color}
                maxBarSize={36}
                isAnimationActive={false}
              />
            );
          })}
        </BarChart>
      </ResponsiveContainer>
    </div>
  );
}

function SubscriptionTokenModelList({
  series,
  compactFormat,
  numberFormat,
}: {
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
}) {
  const { t } = useTranslation();
  return (
    <ul
      className="grid grid-cols-1 gap-x-6 gap-y-2 border-t border-border/50 pt-3 sm:grid-cols-2"
      data-testid="subscription-token-model-list"
    >
      {series.map(({ model, color }) => {
        return (
          <li
            key={model.modelKey}
            className="flex items-center justify-between gap-3 text-xs"
          >
            <span className="flex min-w-0 items-center gap-2">
              <span
                aria-hidden="true"
                className="h-2.5 w-2.5 shrink-0 rounded-xs"
                style={{ backgroundColor: color }}
              />
              <span className="truncate font-medium text-foreground">
                {model.label}
              </span>
            </span>
            <span className="shrink-0 font-mono text-muted-foreground tabular-nums">
              {t(
                ($) => {
                  return $.usage.subscriptionTokens.tokenCount;
                },
                {
                  value: formatTokenCount(
                    model.totalTokens,
                    compactFormat,
                    numberFormat,
                  ),
                },
              )}
            </span>
          </li>
        );
      })}
    </ul>
  );
}

function SubscriptionTokenUsageHeader({
  data,
  compactFormat,
  numberFormat,
}: {
  readonly data: UsageSubscriptionTokensResponse;
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
}) {
  const { t } = useTranslation();
  const cacheTokens =
    data.totals.cacheReadTokens + data.totals.cacheWriteTokens;
  const granularityLabel =
    data.granularity === "hour"
      ? t(($) => {
          return $.usage.subscriptionTokens.granularityHourly;
        })
      : t(($) => {
          return $.usage.subscriptionTokens.granularityDaily;
        });

  return (
    <div className="flex flex-wrap items-start justify-between gap-3">
      <div className="flex flex-col gap-1">
        <p className="text-xs font-medium text-muted-foreground">
          {t(($) => {
            return $.usage.subscriptionTokens.title;
          })}
        </p>
        <p className="flex items-baseline gap-1.5">
          <span
            className="font-mono text-2xl font-semibold tracking-tight text-foreground tabular-nums"
            data-testid="subscription-token-total"
          >
            {formatTokenCount(
              data.totals.totalTokens,
              compactFormat,
              numberFormat,
            )}
          </span>
          <span className="text-xs text-muted-foreground">
            {t(($) => {
              return $.usage.subscriptionTokens.tokensUnit;
            })}
          </span>
        </p>
        <p className="font-mono text-xs text-muted-foreground tabular-nums">
          {t(
            ($) => {
              return $.usage.subscriptionTokens.breakdownShort;
            },
            {
              input: formatTokenCount(
                data.totals.inputTokens,
                compactFormat,
                numberFormat,
              ),
              output: formatTokenCount(
                data.totals.outputTokens,
                compactFormat,
                numberFormat,
              ),
              cache: formatTokenCount(cacheTokens, compactFormat, numberFormat),
            },
          )}
        </p>
      </div>
      <p className="text-xs text-muted-foreground tabular-nums">
        {t(
          ($) => {
            return $.usage.subscriptionTokens.periodMeta;
          },
          {
            granularity: granularityLabel,
            requests: numberFormat.format(data.totals.requests),
          },
        )}
      </p>
    </div>
  );
}

function SubscriptionTokenUsageCard({
  data,
  range,
}: {
  readonly data: UsageSubscriptionTokensResponse;
  readonly range: UsageRecordRange;
}) {
  const { t } = useTranslation();
  const compactFormat = useGet(compactNumberFormat$);
  const numberFormat = useGet(numberFormat$);

  const series: readonly ModelSeries[] = data.models.map((model, index) => {
    return {
      model,
      color: SERIES_COLORS[index % SERIES_COLORS.length] ?? SERIES_COLORS[0],
    };
  });
  const bucketByKey = new Map(
    data.buckets.map((bucket) => {
      return [bucket.bucketKey, bucket];
    }),
  );
  const chartData = buildChartRows(data.buckets);
  const emptyMessage =
    range === "billingPeriod" && !data.period
      ? t(($) => {
          return $.usage.subscriptionTokens.emptyBillingPeriod;
        })
      : t(($) => {
          return $.usage.subscriptionTokens.emptyRange;
        });

  return (
    <section
      className="flex flex-col gap-4 rounded-xl border border-surface-border bg-card p-5"
      data-testid="subscription-token-usage-card"
    >
      <SubscriptionTokenUsageHeader
        data={data}
        compactFormat={compactFormat}
        numberFormat={numberFormat}
      />
      {series.length === 0 ? (
        <div
          className="flex h-36 items-center justify-center rounded-lg border border-dashed border-border/70 px-4 text-center text-sm text-muted-foreground"
          data-testid="subscription-token-usage-empty"
        >
          {emptyMessage}
        </div>
      ) : (
        <>
          <SubscriptionTokenChart
            chartData={chartData}
            bucketByKey={bucketByKey}
            series={series}
            compactFormat={compactFormat}
            numberFormat={numberFormat}
          />
          <SubscriptionTokenModelList
            series={series}
            compactFormat={compactFormat}
            numberFormat={numberFormat}
          />
        </>
      )}
    </section>
  );
}

export function SubscriptionTokenUsage({
  range,
}: {
  readonly range: UsageRecordRange;
}) {
  const { t } = useTranslation();
  const loadable = useLastLoadable(mySubscriptionTokenUsageAsync$);

  if (loadable.state === "loading") {
    return <SubscriptionTokenUsageSkeleton />;
  }

  if (loadable.state === "hasError") {
    return (
      <section
        className="rounded-xl border border-surface-border bg-card px-5 py-4"
        data-testid="subscription-token-usage-error"
      >
        <p className="text-sm text-muted-foreground" role="alert">
          {t(($) => {
            return $.usage.subscriptionTokens.loadError;
          })}
        </p>
      </section>
    );
  }

  return <SubscriptionTokenUsageCard data={loadable.data} range={range} />;
}
