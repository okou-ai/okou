import type { UsageRecordRange } from "@okouai/api-contracts/contracts/usage-record";
import type {
  UsageSubscriptionTokenBucket,
  UsageSubscriptionTokenGranularity,
  UsageSubscriptionTokenModelSummary,
  UsageSubscriptionTokensResponse,
} from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { command } from "ccstate";

import { getDatasetName } from "../external/axiom";
import { safeJsonParse, settle } from "../utils";
import { getOrgBillingPeriod$ } from "./org-billing-period.service";
import {
  addCalendarDays,
  calendarDateInTz,
  fixedRangeToPeriod,
  partsInTz,
  startOfCalendarDateInTz,
  type UsagePeriod,
} from "./usage-period";

const AXIOM_APL_URL =
  "https://us-east-1.aws.edge.axiom.co/v1/query/_apl?format=tabular";
const SAFE_IDENTIFIER = /^[a-zA-Z0-9_-]{1,128}$/;
const HOUR_MS = 3_600_000;

const MODEL_DISPLAY_NAMES: Readonly<Record<string, string>> = {
  // Anthropic / Claude Code
  "claude-opus-5-5": "Claude Opus 5.5",
  "claude-opus-5": "Claude Opus 5",
  "claude-opus-4-8": "Claude Opus 4.8",
  "claude-opus-4-6": "Claude Opus 4.6",
  "claude-opus-4-5": "Claude Opus 4.5",
  "claude-opus-4-1": "Claude Opus 4.1",
  "claude-opus-4": "Claude Opus 4",
  "claude-sonnet-5-5": "Claude Sonnet 5.5",
  "claude-sonnet-5": "Claude Sonnet 5",
  "claude-sonnet-4-6": "Claude Sonnet 4.6",
  "claude-sonnet-4-5": "Claude Sonnet 4.5",
  "claude-sonnet-4": "Claude Sonnet 4",
  "claude-haiku-4-5": "Claude Haiku 4.5",
  // OpenAI / Codex
  "gpt-6.2-sol": "GPT 6.2 Sol",
  "gpt-6.2-astra": "GPT 6.2 Astra",
  "gpt-6.1-sol": "GPT 6.1 Sol",
  "gpt-6.1-terra": "GPT 6.1 Terra",
  "gpt-6-sol": "GPT 6 Sol",
  "gpt-6-astra": "GPT 6 Astra",
  "gpt-6-luna": "GPT 6 Luna",
  "gpt-5.6-sol": "GPT 5.6 Sol",
  "gpt-5.6-luna": "GPT 5.6 Luna",
  "gpt-5.5": "GPT 5.5",
  "gpt-5.4": "GPT 5.4",
  "gpt-5.4-pro": "GPT 5.4 Pro",
  "gpt-5.4-mini": "GPT 5.4 Mini",
  "gpt-5.3-codex": "GPT 5.3 Codex",
  "gpt-5.2-codex": "GPT 5.2 Codex",
  "gpt-5.1-codex": "GPT 5.1 Codex",
  "gpt-5.1-codex-mini": "GPT 5.1 Codex Mini",
  "gpt-5-codex": "GPT 5 Codex",
  // Google AI / Antigravity
  "gemini-4-neon": "Gemini 4 Neon",
  "gemini-4-carbon": "Gemini 4 Carbon",
  "gemini-4-hydrogen": "Gemini 4 Hydrogen",
  "gemini-3.1-pro": "Gemini 3.1 Pro",
  "gemini-3-flash": "Gemini 3 Flash",
  "gemini-3.1-flash-lite": "Gemini 3.1 Flash Lite",
  "gemini-2.5-pro": "Gemini 2.5 Pro",
  "gemini-2.5-flash": "Gemini 2.5 Flash",
  "gemini-2.5-flash-lite": "Gemini 2.5 Flash Lite",
};

type SubscriptionTokenUsageQueryResult =
  | { readonly ok: true; readonly body: UsageSubscriptionTokensResponse }
  | { readonly ok: false };

interface RawAxiomUsageRow {
  readonly bucketTime: Date;
  readonly providerType: string;
  readonly model: string;
  readonly speed: string | null;
  readonly serviceTier: string | null;
  readonly inputTokens: number;
  readonly outputTokens: number;
  readonly cacheReadTokens: number;
  readonly cacheWriteTokens: number;
  readonly requests: number;
}

interface AxiomTabularField {
  readonly name?: unknown;
}

interface AxiomTabularTable {
  readonly fields?: unknown;
  readonly columns?: unknown;
}

interface AxiomTabularResponse {
  readonly tables?: unknown;
}

interface MutableTokenAccumulator {
  totalTokens: number;
  inputTokens: number;
  outputTokens: number;
  cacheReadTokens: number;
  cacheWriteTokens: number;
  requests: number;
}

interface MutableBucket {
  readonly bucketStart: string;
  readonly bucketKey: string;
  readonly label: string;
  totalTokens: number;
  requests: number;
  readonly byModel: Map<string, MutableTokenAccumulator>;
}

function zeroTotals() {
  return {
    totalTokens: 0,
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    requests: 0,
  };
}

function granularityForRange(
  range: UsageRecordRange,
): UsageSubscriptionTokenGranularity {
  switch (range) {
    case "today":
    case "yesterday":
    case "24h": {
      return "hour";
    }
    case "7d":
    case "billingPeriod": {
      return "day";
    }
  }
}

function asNonNegativeInt(value: unknown): number {
  const num =
    typeof value === "number"
      ? value
      : typeof value === "string"
        ? Number(value)
        : 0;
  return Number.isFinite(num) && num > 0 ? Math.round(num) : 0;
}

function asOptionalText(value: unknown): string | null {
  if (typeof value !== "string") {
    return null;
  }
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function normalizeBaseModel(rawModel: string): string {
  const stripped = rawModel
    .trim()
    .toLowerCase()
    .replace(/^(anthropic|openai|google)\//, "")
    .replace(/-preview$/, "")
    .replace(/-\d{8}$/, "")
    .replace(/-\d{4}-\d{2}-\d{2}$/, "");
  if (stripped.startsWith("claude-")) {
    return stripped.replace(/(\d)\.(\d)/g, "$1-$2");
  }
  return stripped;
}

function isFastUsageRow(row: {
  readonly providerType: string;
  readonly model: string;
  readonly speed: string | null;
  readonly serviceTier: string | null;
}): boolean {
  if (row.speed?.toLowerCase() === "fast") {
    return true;
  }
  const tier = row.serviceTier?.toLowerCase();
  const isCodex =
    row.providerType === "codex-oauth-token" ||
    /^(openai\/)?(gpt-|o[134])/i.test(row.model);
  return (
    isCodex && (tier === "priority" || tier === "fast" || tier === "ultrafast")
  );
}

function resolveModelSeriesIdentity(row: {
  readonly providerType: string;
  readonly model: string;
  readonly speed: string | null;
  readonly serviceTier: string | null;
}): { readonly modelKey: string; readonly label: string } {
  const base = normalizeBaseModel(row.model);
  const isFast = isFastUsageRow(row);
  let displayName = MODEL_DISPLAY_NAMES[base];
  if (!displayName) {
    const prefixMatch = Object.keys(MODEL_DISPLAY_NAMES)
      .filter((key) => {
        return base.startsWith(`${key}-`);
      })
      .sort((a, b) => {
        return b.length - a.length;
      })[0];
    if (prefixMatch) {
      displayName = MODEL_DISPLAY_NAMES[prefixMatch];
    }
  }
  const baseLabel = displayName ?? base;
  return {
    modelKey: isFast ? `${base}::fast` : base,
    label: isFast ? `${baseLabel} (Fast)` : baseLabel,
  };
}

function buildUserSubscriptionUsageApl(params: {
  readonly dataset: string;
  readonly orgId: string;
  readonly userId: string;
  readonly startTime: string;
  readonly endTime: string;
  readonly binSize: "15m" | "1h";
}): string {
  return [
    `['${params.dataset}']`,
    `| where _time between (datetime(${params.startTime}) .. datetime(${params.endTime}))`,
    `| where tostring(column_ifexists("org_id", "")) == "${params.orgId}"`,
    `| where tostring(column_ifexists("user_id", "")) == "${params.userId}"`,
    `| extend bucket_time = bin(_time, ${params.binSize}),`,
    `    provider_type = tostring(column_ifexists("provider_type", "")),`,
    `    model = tostring(column_ifexists("model", "")),`,
    `    speed = tostring(column_ifexists("speed", "")),`,
    `    service_tier = tostring(column_ifexists("service_tier", ""))`,
    `| where isnotempty(model)`,
    `| summarize`,
    `    input_tokens = sum(coalesce(tolong(column_ifexists("input_tokens", 0)), 0)),`,
    `    output_tokens = sum(coalesce(tolong(column_ifexists("output_tokens", 0)), 0)),`,
    `    cache_read_tokens = sum(coalesce(tolong(column_ifexists("cache_read_tokens", 0)), 0)),`,
    `    cache_write_tokens = sum(coalesce(tolong(column_ifexists("cache_write_tokens", 0)), 0)),`,
    `    requests = count()`,
    `  by bucket_time, provider_type, model, speed, service_tier`,
  ].join(" ");
}

function parseTabularRows(payload: unknown): RawAxiomUsageRow[] | null {
  if (!payload || typeof payload !== "object") {
    return null;
  }
  const tables = (payload as AxiomTabularResponse).tables;
  if (!Array.isArray(tables) || tables.length === 0) {
    return [];
  }
  const table = tables[0] as AxiomTabularTable | undefined;
  if (!table) {
    return null;
  }
  const { fields, columns } = table;
  if (!Array.isArray(fields) || !Array.isArray(columns)) {
    return null;
  }
  const indexByName = new Map<string, number>();
  for (let i = 0; i < fields.length; i += 1) {
    const name = (fields[i] as AxiomTabularField | undefined)?.name;
    if (typeof name === "string") {
      indexByName.set(name, i);
    }
  }
  const col = (name: string): unknown[] => {
    const idx = indexByName.get(name);
    if (idx === undefined) {
      return [];
    }
    const column = columns[idx];
    return Array.isArray(column) ? column : [];
  };

  const bucketTimes = col("bucket_time");
  const providerTypes = col("provider_type");
  const models = col("model");
  const speeds = col("speed");
  const serviceTiers = col("service_tier");
  const inputTokens = col("input_tokens");
  const outputTokens = col("output_tokens");
  const cacheReadTokens = col("cache_read_tokens");
  const cacheWriteTokens = col("cache_write_tokens");
  const requests = col("requests");

  const rows: RawAxiomUsageRow[] = [];
  for (let i = 0; i < bucketTimes.length; i += 1) {
    const rawTime = asOptionalText(bucketTimes[i]);
    const model = asOptionalText(models[i]);
    if (!rawTime || !model) {
      continue;
    }
    const bucketTime = new Date(rawTime);
    if (Number.isNaN(bucketTime.getTime())) {
      continue;
    }
    rows.push({
      bucketTime,
      providerType: asOptionalText(providerTypes[i]) ?? "",
      model,
      speed: asOptionalText(speeds[i]),
      serviceTier: asOptionalText(serviceTiers[i]),
      inputTokens: asNonNegativeInt(inputTokens[i]),
      outputTokens: asNonNegativeInt(outputTokens[i]),
      cacheReadTokens: asNonNegativeInt(cacheReadTokens[i]),
      cacheWriteTokens: asNonNegativeInt(cacheWriteTokens[i]),
      requests: asNonNegativeInt(requests[i]),
    });
  }
  return rows;
}

function localHourKey(
  date: Date,
  tz: string,
): {
  readonly key: string;
  readonly label: string;
} {
  const parts = partsInTz(date, tz);
  const year = parts.year.toString().padStart(4, "0");
  const month = parts.month.toString().padStart(2, "0");
  const day = parts.day.toString().padStart(2, "0");
  const hour = parts.hour.toString().padStart(2, "0");
  return {
    key: `${year}-${month}-${day}T${hour}:00`,
    label: `${hour}:00`,
  };
}

function buildEmptyBuckets(
  range: UsageRecordRange,
  period: UsagePeriod,
  granularity: UsageSubscriptionTokenGranularity,
  tz: string,
): MutableBucket[] {
  const buckets: MutableBucket[] = [];
  const seenKeys = new Set<string>();

  if (granularity === "hour") {
    let cursorMs: number;
    let endExclusiveMs: number;

    if (range === "today") {
      const todayDate = calendarDateInTz(period.start, tz);
      cursorMs = period.start.getTime();
      endExclusiveMs = startOfCalendarDateInTz(
        addCalendarDays(todayDate, 1),
        tz,
      ).getTime();
    } else if (range === "yesterday") {
      cursorMs = period.start.getTime();
      endExclusiveMs = period.end.getTime();
    } else {
      // Rolling 24h: include every local hour intersecting [period.start, period.end].
      const startParts = partsInTz(period.start, tz);
      cursorMs =
        period.start.getTime() -
        (startParts.minute * 60 + startParts.second) * 1000 -
        (period.start.getTime() % 1000);
      endExclusiveMs = period.end.getTime() + 1;
    }

    while (cursorMs < endExclusiveMs) {
      const date = new Date(cursorMs);
      const { key, label } = localHourKey(date, tz);
      if (!seenKeys.has(key)) {
        seenKeys.add(key);
        buckets.push({
          bucketStart: date.toISOString(),
          bucketKey: key,
          label,
          totalTokens: 0,
          requests: 0,
          byModel: new Map(),
        });
      }
      cursorMs += HOUR_MS;
    }
    return buckets;
  }

  const startDay = calendarDateInTz(period.start, tz);
  const endInclusive = new Date(
    Math.max(period.start.getTime(), period.end.getTime() - 1),
  );
  const endDay = calendarDateInTz(endInclusive, tz);
  let cursorDay = startDay;
  let guard = 0;
  while (cursorDay <= endDay && guard < 400) {
    buckets.push({
      bucketStart: startOfCalendarDateInTz(cursorDay, tz).toISOString(),
      bucketKey: cursorDay,
      label: cursorDay.slice(5),
      totalTokens: 0,
      requests: 0,
      byModel: new Map(),
    });
    cursorDay = addCalendarDays(cursorDay, 1);
    guard += 1;
  }
  return buckets;
}

function addTokens(
  target: MutableTokenAccumulator,
  row: RawAxiomUsageRow,
  totalTokens: number,
): void {
  target.totalTokens += totalTokens;
  target.inputTokens += row.inputTokens;
  target.outputTokens += row.outputTokens;
  target.cacheReadTokens += row.cacheReadTokens;
  target.cacheWriteTokens += row.cacheWriteTokens;
  target.requests += row.requests;
}

function aggregateRows(params: {
  readonly rows: readonly RawAxiomUsageRow[];
  readonly range: UsageRecordRange;
  readonly period: UsagePeriod;
  readonly granularity: UsageSubscriptionTokenGranularity;
  readonly tz: string;
}): UsageSubscriptionTokensResponse {
  const buckets = buildEmptyBuckets(
    params.range,
    params.period,
    params.granularity,
    params.tz,
  );
  const bucketByKey = new Map<string, MutableBucket>(
    buckets.map((bucket) => {
      return [bucket.bucketKey, bucket];
    }),
  );

  const totals = zeroTotals();
  const modelsByKey = new Map<
    string,
    { readonly label: string; readonly acc: MutableTokenAccumulator }
  >();

  for (const row of params.rows) {
    const bucketKey =
      params.granularity === "hour"
        ? localHourKey(row.bucketTime, params.tz).key
        : calendarDateInTz(row.bucketTime, params.tz);
    const bucket = bucketByKey.get(bucketKey);
    if (!bucket) {
      continue;
    }

    const rowTokens =
      row.inputTokens +
      row.outputTokens +
      row.cacheReadTokens +
      row.cacheWriteTokens;
    if (rowTokens === 0 && row.requests === 0) {
      continue;
    }

    const identity = resolveModelSeriesIdentity(row);
    addTokens(totals, row, rowTokens);
    bucket.totalTokens += rowTokens;
    bucket.requests += row.requests;

    let bucketModel = bucket.byModel.get(identity.modelKey);
    if (!bucketModel) {
      bucketModel = zeroTotals();
      bucket.byModel.set(identity.modelKey, bucketModel);
    }
    addTokens(bucketModel, row, rowTokens);

    let modelEntry = modelsByKey.get(identity.modelKey);
    if (!modelEntry) {
      modelEntry = { label: identity.label, acc: zeroTotals() };
      modelsByKey.set(identity.modelKey, modelEntry);
    }
    addTokens(modelEntry.acc, row, rowTokens);
  }

  const models: UsageSubscriptionTokenModelSummary[] = Array.from(
    modelsByKey.entries(),
  )
    .map(([modelKey, { label, acc }]) => {
      return {
        modelKey,
        label,
        ...acc,
      };
    })
    .sort((a, b) => {
      return (
        b.totalTokens - a.totalTokens ||
        b.requests - a.requests ||
        a.modelKey.localeCompare(b.modelKey)
      );
    });

  const finalizedBuckets: UsageSubscriptionTokenBucket[] = buckets.map(
    (bucket) => {
      return {
        bucketStart: bucket.bucketStart,
        bucketKey: bucket.bucketKey,
        label: bucket.label,
        totalTokens: bucket.totalTokens,
        requests: bucket.requests,
        byModel: Array.from(bucket.byModel.entries())
          .map(([modelKey, acc]) => {
            return {
              modelKey,
              ...acc,
            };
          })
          .sort((a, b) => {
            return (
              b.totalTokens - a.totalTokens ||
              a.modelKey.localeCompare(b.modelKey)
            );
          }),
      };
    },
  );

  return {
    period: {
      start: params.period.start.toISOString(),
      end: params.period.end.toISOString(),
    },
    granularity: params.granularity,
    timezone: params.tz,
    totals,
    models,
    buckets: finalizedBuckets,
  };
}

interface UsageSubscriptionTokensArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly range: UsageRecordRange;
  readonly tz: string;
  readonly axiomToken: string;
}

export const querySubscriptionTokenUsage$ = command(
  async (
    { set },
    args: UsageSubscriptionTokensArgs,
    signal: AbortSignal,
  ): Promise<SubscriptionTokenUsageQueryResult> => {
    const granularity = granularityForRange(args.range);
    const period =
      args.range === "billingPeriod"
        ? await set(getOrgBillingPeriod$, args.orgId, signal)
        : fixedRangeToPeriod(args.range, args.tz);
    signal.throwIfAborted();

    if (!period) {
      return {
        ok: true,
        body: {
          period: null,
          granularity,
          timezone: args.tz,
          totals: zeroTotals(),
          models: [],
          buckets: [],
        },
      };
    }

    const dataset = getDatasetName("subscription-llm-usage");
    if (
      !SAFE_IDENTIFIER.test(dataset) ||
      !SAFE_IDENTIFIER.test(args.orgId) ||
      !SAFE_IDENTIFIER.test(args.userId)
    ) {
      return { ok: false };
    }

    const startTime = period.start.toISOString();
    const endTime = period.end.toISOString();
    const apl = buildUserSubscriptionUsageApl({
      dataset,
      orgId: args.orgId,
      userId: args.userId,
      startTime,
      endTime,
      binSize: granularity === "hour" ? "15m" : "1h",
    });

    const settledResponse = await settle(
      fetch(AXIOM_APL_URL, {
        method: "POST",
        signal,
        redirect: "error",
        headers: {
          Authorization: `Bearer ${args.axiomToken}`,
          "Content-Type": "application/json",
          Accept: "application/json",
        },
        body: JSON.stringify({
          apl,
          startTime,
          endTime,
        }),
      }),
      signal,
    );
    if (!settledResponse.ok || !settledResponse.value.ok) {
      return { ok: false };
    }

    const settledText = await settle(settledResponse.value.text(), signal);
    if (!settledText.ok) {
      return { ok: false };
    }

    const payload = safeJsonParse(settledText.value);
    const rows = parseTabularRows(payload);
    if (!rows) {
      return { ok: false };
    }

    return {
      ok: true,
      body: aggregateRows({
        rows,
        range: args.range,
        period,
        granularity,
        tz: args.tz,
      }),
    };
  },
);
