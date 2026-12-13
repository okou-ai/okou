import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { UsageRecordRange } from "@okouai/api-contracts/contracts/usage-record";
import type {
  UsageSubscriptionTokenBucket,
  UsageSubscriptionTokenBucketModel,
  UsageSubscriptionTokenModelSummary,
  UsageSubscriptionTokensResponse,
} from "@okouai/api-contracts/contracts/usage-subscription-tokens";

import {
  compactNumberFormat$,
  numberFormat$,
  percentFormat$,
} from "../../../../signals/locale-formatters.ts";
import {
  hoveredSubscriptionTokenBucketKey$,
  mySubscriptionTokenUsageAsync$,
  setHoveredSubscriptionTokenBucketKey$,
} from "../../../../signals/okou-page/settings/personal-usage-record.ts";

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

interface CacheInputCounts {
  readonly inputTokens: number;
  readonly cacheReadTokens: number;
  readonly cacheWriteTokens: number;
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

function totalInputTokens(tokens: CacheInputCounts): number {
  return tokens.inputTokens + tokens.cacheReadTokens + tokens.cacheWriteTokens;
}

function computeCacheHitRate(tokens: CacheInputCounts): number | null {
  const totalInput = totalInputTokens(tokens);
  if (totalInput <= 0) {
    return null;
  }
  return tokens.cacheReadTokens / totalInput;
}

function computeBucketCacheHitRate(
  bucket: UsageSubscriptionTokenBucket,
): number | null {
  let inputTokens = 0;
  let cacheReadTokens = 0;
  let cacheWriteTokens = 0;
  for (const entry of bucket.byModel) {
    inputTokens += entry.inputTokens;
    cacheReadTokens += entry.cacheReadTokens;
    cacheWriteTokens += entry.cacheWriteTokens;
  }
  return computeCacheHitRate({
    inputTokens,
    cacheReadTokens,
    cacheWriteTokens,
  });
}

function formatCacheHitRate(
  rate: number | null,
  percentFormat: Intl.NumberFormat,
): string {
  return rate === null ? "—" : percentFormat.format(rate);
}

const Y_AXIS_SEGMENTS = 4;
const MAX_X_AXIS_LABELS = 7;

function computeNiceYAxis(maxValue: number): {
  readonly max: number;
  readonly ticks: readonly number[];
} {
  if (maxValue <= 0) {
    return { max: 1, ticks: [0, 1] };
  }
  const rawStep = maxValue / Y_AXIS_SEGMENTS;
  const magnitude = 10 ** Math.floor(Math.log10(rawStep));
  const normalized = rawStep / magnitude;
  let niceFactor = 10;
  if (normalized <= 1) {
    niceFactor = 1;
  } else if (normalized <= 2) {
    niceFactor = 2;
  } else if (normalized <= 2.5 && magnitude >= 10) {
    niceFactor = 2.5;
  } else if (normalized <= 5) {
    niceFactor = 5;
  }
  const step = Math.max(1, niceFactor * magnitude);
  const count = Math.max(1, Math.ceil(maxValue / step));
  const ticks: number[] = [];
  for (let i = 0; i <= count; i += 1) {
    ticks.push(i * step);
  }
  return { max: step * count, ticks };
}

interface ChartTooltipProps {
  readonly bucket: UsageSubscriptionTokenBucket;
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
  readonly percentFormat: Intl.NumberFormat;
}

function SubscriptionTokenChartTooltip({
  bucket,
  series,
  compactFormat,
  numberFormat,
  percentFormat,
}: ChartTooltipProps) {
  const { t } = useTranslation();

  const bucketCacheHitRate = computeBucketCacheHitRate(bucket);
  const byModelMap = new Map(
    bucket.byModel.map((entry) => {
      return [entry.modelKey, entry];
    }),
  );
  const entries = series
    .map((item) => {
      const entry = byModelMap.get(item.model.modelKey);
      return entry && entry.totalTokens > 0 ? { item, entry } : null;
    })
    .filter(
      (
        item,
      ): item is {
        readonly item: ModelSeries;
        readonly entry: UsageSubscriptionTokenBucketModel;
      } => {
        return item !== null;
      },
    )
    .sort((a, b) => {
      return b.entry.totalTokens - a.entry.totalTokens;
    });

  return (
    <div className="min-w-52 rounded-lg border border-surface-border bg-popover p-3 text-xs text-foreground shadow-md">
      <div className="mb-2 flex items-baseline justify-between gap-4 border-b border-border/50 pb-1.5">
        <span className="font-medium text-foreground">{bucket.label}</span>
        <span className="flex items-baseline gap-1.5 font-mono tabular-nums">
          <span className="font-medium text-foreground">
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
          {bucketCacheHitRate !== null && (
            <>
              <span aria-hidden="true" className="text-muted-foreground">
                {"·"}
              </span>
              <span className="text-muted-foreground">
                {t(
                  ($) => {
                    return $.usage.subscriptionTokens.cacheHitRateShort;
                  },
                  {
                    rate: percentFormat.format(bucketCacheHitRate),
                  },
                )}
              </span>
            </>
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
          {entries.map(({ item, entry }) => {
            const entryCacheHitRate = computeCacheHitRate(entry);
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
                <span className="flex shrink-0 items-baseline gap-1.5 font-mono text-muted-foreground tabular-nums">
                  <span>
                    {formatTokenCount(
                      entry.totalTokens,
                      compactFormat,
                      numberFormat,
                    )}
                  </span>
                  {entryCacheHitRate !== null && (
                    <>
                      <span aria-hidden="true">{"·"}</span>
                      <span>
                        {t(
                          ($) => {
                            return $.usage.subscriptionTokens.cacheHitRateShort;
                          },
                          {
                            rate: percentFormat.format(entryCacheHitRate),
                          },
                        )}
                      </span>
                    </>
                  )}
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
      <div className="flex flex-wrap items-start justify-between gap-x-6 gap-y-3">
        <div className="flex flex-col gap-2">
          <span className="h-3.5 w-36 animate-pulse rounded bg-muted/50" />
          <span className="h-8 w-28 animate-pulse rounded bg-muted/60" />
          <span className="h-3.5 w-52 animate-pulse rounded bg-muted/40" />
        </div>
        <div className="flex flex-col gap-2 sm:items-end">
          <span className="h-3.5 w-24 animate-pulse rounded bg-muted/50" />
          <span className="h-8 w-20 animate-pulse rounded bg-muted/60" />
          <span className="h-3.5 w-32 animate-pulse rounded bg-muted/40" />
        </div>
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

interface ChartBarSegment {
  readonly key: string;
  readonly color: string;
  readonly tokens: number;
}

interface ChartColumn {
  readonly bucket: UsageSubscriptionTokenBucket;
  readonly segments: readonly ChartBarSegment[];
  readonly stackedTotal: number;
}

function buildChartColumns(
  buckets: readonly UsageSubscriptionTokenBucket[],
  series: readonly ModelSeries[],
): readonly ChartColumn[] {
  return buckets.map((bucket) => {
    const byModelMap = new Map(
      bucket.byModel.map((entry) => {
        return [entry.modelKey, entry.totalTokens];
      }),
    );
    const segments = series
      .map((item) => {
        const tokens = byModelMap.get(item.model.modelKey) ?? 0;
        return tokens > 0
          ? { key: item.model.modelKey, color: item.color, tokens }
          : null;
      })
      .filter((segment): segment is ChartBarSegment => {
        return segment !== null;
      });
    const stackedTotal = segments.reduce((sum, segment) => {
      return sum + segment.tokens;
    }, 0);
    return { bucket, segments, stackedTotal };
  });
}

function SubscriptionTokenChartYAxis({
  ticks,
  yMax,
  compactFormat,
}: {
  readonly ticks: readonly number[];
  readonly yMax: number;
  readonly compactFormat: Intl.NumberFormat;
}) {
  return (
    <div
      aria-hidden="true"
      className="relative w-14 shrink-0 pr-2 text-right text-xs text-muted-foreground tabular-nums"
    >
      {ticks.map((tick) => {
        const bottomPct = (tick / yMax) * 100;
        return (
          <span
            key={tick}
            className="absolute right-2 translate-y-1/2 leading-none"
            style={{ bottom: `${bottomPct}%` }}
          >
            {compactFormat.format(tick)}
          </span>
        );
      })}
    </div>
  );
}

function SubscriptionTokenChartXAxis({
  buckets,
}: {
  readonly buckets: readonly UsageSubscriptionTokenBucket[];
}) {
  const labelStep = Math.max(1, Math.ceil(buckets.length / MAX_X_AXIS_LABELS));
  return (
    <div
      aria-hidden="true"
      className="relative mt-2 ml-14 h-4 text-xs text-muted-foreground"
    >
      {buckets.map((bucket, index) => {
        if (index % labelStep !== 0) {
          return null;
        }
        const leftPct = ((index + 0.5) / buckets.length) * 100;
        return (
          <span
            key={bucket.bucketKey}
            className="absolute -translate-x-1/2 leading-none whitespace-nowrap"
            style={{ left: `${leftPct}%` }}
          >
            {bucket.label}
          </span>
        );
      })}
    </div>
  );
}

function tooltipPlacement(
  activeIndex: number,
  columnCount: number,
): {
  readonly className: string;
  readonly style: { readonly left?: string; readonly right?: string };
} {
  if (columnCount <= 1) {
    return {
      className: "-translate-x-1/2",
      style: { left: "50%" },
    };
  }
  if (activeIndex >= columnCount / 2) {
    return {
      className: "mr-2",
      style: {
        right: `${((columnCount - activeIndex - 0.5) / columnCount) * 100}%`,
      },
    };
  }
  return {
    className: "ml-2",
    style: {
      left: `${((activeIndex + 0.5) / columnCount) * 100}%`,
    },
  };
}

function SubscriptionTokenChartPlot({
  columns,
  yTicks,
  yMax,
  series,
  compactFormat,
  numberFormat,
  percentFormat,
}: {
  readonly columns: readonly ChartColumn[];
  readonly yTicks: readonly number[];
  readonly yMax: number;
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
  readonly percentFormat: Intl.NumberFormat;
}) {
  const hoveredBucketKey = useGet(hoveredSubscriptionTokenBucketKey$);
  const setHoveredBucketKey = useSet(setHoveredSubscriptionTokenBucketKey$);
  const activeIndex =
    hoveredBucketKey === null
      ? -1
      : columns.findIndex((column) => {
          return column.bucket.bucketKey === hoveredBucketKey;
        });
  const activeColumn = activeIndex >= 0 ? (columns[activeIndex] ?? null) : null;
  const placement =
    activeColumn !== null
      ? tooltipPlacement(activeIndex, columns.length)
      : null;

  return (
    <div
      className="relative flex-1"
      onMouseLeave={() => {
        setHoveredBucketKey(null);
      }}
    >
      <div aria-hidden="true" className="pointer-events-none absolute inset-0">
        {yTicks.map((tick) => {
          const bottomPct = (tick / yMax) * 100;
          return (
            <div
              key={tick}
              className="absolute inset-x-0 border-t border-dashed border-border"
              style={{ bottom: `${bottomPct}%` }}
            />
          );
        })}
      </div>

      <div
        className="relative grid h-full"
        style={{
          gridTemplateColumns: `repeat(${Math.max(columns.length, 1)}, minmax(0, 1fr))`,
        }}
      >
        {columns.map(({ bucket, segments, stackedTotal }, index) => {
          const isActive = activeIndex === index;
          const barHeightPct =
            stackedTotal > 0 ? Math.min(100, (stackedTotal / yMax) * 100) : 0;

          return (
            <div
              key={bucket.bucketKey}
              className={`relative flex h-full items-end justify-center px-0.5 sm:px-1${isActive ? " bg-state-hover" : ""}`}
              data-testid={`subscription-token-usage-bar-${bucket.bucketKey}`}
              onMouseEnter={() => {
                setHoveredBucketKey(bucket.bucketKey);
              }}
            >
              {barHeightPct > 0 && (
                <div
                  className="flex w-full max-w-9 flex-col-reverse overflow-hidden rounded-t-xs"
                  style={{ height: `${barHeightPct}%` }}
                >
                  {segments.map((segment) => {
                    return (
                      <div
                        key={segment.key}
                        style={{
                          flexGrow: segment.tokens,
                          backgroundColor: segment.color,
                        }}
                      />
                    );
                  })}
                </div>
              )}
            </div>
          );
        })}
      </div>

      {activeColumn !== null && placement !== null && (
        <div
          className={`pointer-events-none absolute top-2 z-10 ${placement.className}`}
          data-testid="subscription-token-usage-tooltip"
          style={placement.style}
        >
          <SubscriptionTokenChartTooltip
            bucket={activeColumn.bucket}
            series={series}
            compactFormat={compactFormat}
            numberFormat={numberFormat}
            percentFormat={percentFormat}
          />
        </div>
      )}
    </div>
  );
}

function SubscriptionTokenChart({
  buckets,
  series,
  compactFormat,
  numberFormat,
  percentFormat,
}: {
  readonly buckets: readonly UsageSubscriptionTokenBucket[];
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
  readonly percentFormat: Intl.NumberFormat;
}) {
  const columns = buildChartColumns(buckets, series);
  const maxBucketTokens = columns.reduce((max, column) => {
    return Math.max(max, column.stackedTotal, column.bucket.totalTokens);
  }, 0);
  const { max: yMax, ticks: yTicks } = computeNiceYAxis(maxBucketTokens);

  return (
    <div
      className="flex h-56 w-full flex-col pt-2 pr-2 select-none"
      data-testid="subscription-token-usage-chart"
    >
      <div className="flex min-h-0 flex-1">
        <SubscriptionTokenChartYAxis
          ticks={yTicks}
          yMax={yMax}
          compactFormat={compactFormat}
        />
        <SubscriptionTokenChartPlot
          columns={columns}
          yTicks={yTicks}
          yMax={yMax}
          series={series}
          compactFormat={compactFormat}
          numberFormat={numberFormat}
          percentFormat={percentFormat}
        />
      </div>
      <SubscriptionTokenChartXAxis buckets={buckets} />
    </div>
  );
}

function SubscriptionTokenModelList({
  series,
  compactFormat,
  numberFormat,
  percentFormat,
}: {
  readonly series: readonly ModelSeries[];
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
  readonly percentFormat: Intl.NumberFormat;
}) {
  const { t } = useTranslation();
  return (
    <ul
      className="grid grid-cols-1 gap-x-6 gap-y-2 border-t border-border/50 pt-3 sm:grid-cols-2"
      data-testid="subscription-token-model-list"
    >
      {series.map(({ model, color }) => {
        const cacheHitRate = computeCacheHitRate(model);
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
            <span className="flex shrink-0 items-baseline gap-1.5 font-mono text-muted-foreground tabular-nums">
              <span>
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
              {cacheHitRate !== null && (
                <>
                  <span aria-hidden="true">{"·"}</span>
                  <span>
                    {t(
                      ($) => {
                        return $.usage.subscriptionTokens.cacheHitRateShort;
                      },
                      {
                        rate: percentFormat.format(cacheHitRate),
                      },
                    )}
                  </span>
                </>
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
  percentFormat,
}: {
  readonly data: UsageSubscriptionTokensResponse;
  readonly compactFormat: Intl.NumberFormat;
  readonly numberFormat: Intl.NumberFormat;
  readonly percentFormat: Intl.NumberFormat;
}) {
  const { t } = useTranslation();
  const cacheTokens =
    data.totals.cacheReadTokens + data.totals.cacheWriteTokens;
  const cacheHitRate = computeCacheHitRate(data.totals);
  const totalInput = totalInputTokens(data.totals);

  return (
    <div className="flex flex-wrap items-start justify-between gap-x-6 gap-y-3">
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

      <div className="flex flex-col gap-1 sm:items-end sm:text-right">
        <p className="text-xs font-medium text-muted-foreground">
          {t(($) => {
            return $.usage.subscriptionTokens.cacheHitRateTitle;
          })}
        </p>
        <p
          className="font-mono text-2xl font-semibold tracking-tight text-foreground tabular-nums"
          data-testid="subscription-token-cache-hit-rate"
        >
          {formatCacheHitRate(cacheHitRate, percentFormat)}
        </p>
        <p className="font-mono text-xs text-muted-foreground tabular-nums">
          {t(
            ($) => {
              return $.usage.subscriptionTokens.cacheHitRateSummary;
            },
            {
              cacheRead: formatTokenCount(
                data.totals.cacheReadTokens,
                compactFormat,
                numberFormat,
              ),
              totalInput: formatTokenCount(
                totalInput,
                compactFormat,
                numberFormat,
              ),
            },
          )}
        </p>
      </div>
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
  const percentFormat = useGet(percentFormat$);

  const series: readonly ModelSeries[] = data.models.map((model, index) => {
    return {
      model,
      color: SERIES_COLORS[index % SERIES_COLORS.length] ?? SERIES_COLORS[0],
    };
  });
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
        percentFormat={percentFormat}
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
            buckets={data.buckets}
            series={series}
            compactFormat={compactFormat}
            numberFormat={numberFormat}
            percentFormat={percentFormat}
          />
          <SubscriptionTokenModelList
            series={series}
            compactFormat={compactFormat}
            numberFormat={numberFormat}
            percentFormat={percentFormat}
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
