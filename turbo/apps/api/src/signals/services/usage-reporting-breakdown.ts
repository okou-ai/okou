import { modelUsageDisplayProviderSql } from "@okouai/db/runtime/model-usage-reporting";
import {
  usageRecordKindSchema,
  type UsageRecordKind,
  type UsageRecordKindBreakdown,
} from "@okouai/api-contracts/contracts/usage-record";
import { inArray, sql, sum, type SQLWrapper } from "drizzle-orm";

import {
  pgInt8ToSafeIntegerDecoder,
  pgTextDecoder,
  zodEnumDriverValueDecoder,
} from "../../lib/db-structured-result";
import type { FinalizedUsageRelation } from "./finalized-usage-relation";
import {
  usageModelDisplayNameResolver,
  type ModelCatalog,
} from "./model-catalog.service";

const REPORTING_KINDS = ["model", "image", "video", "connector"] as const;
const usageRecordKindDecoder = zodEnumDriverValueDecoder(usageRecordKindSchema);

export interface UsageBreakdownSqlRow {
  readonly key: string;
  readonly kind: UsageRecordKind;
  readonly usageKind: string;
  readonly provider: string;
  readonly credits: number;
}

interface ProviderAccumulator {
  readonly provider: string;
  readonly displayName?: string;
  credits: number;
  readonly usageKinds: {
    readonly kind: string;
    readonly credits: number;
  }[];
}

export function usageBreakdownKindExpr(usage: FinalizedUsageRelation) {
  return sql`
    CASE
      WHEN ${inArray(usage.kind, REPORTING_KINDS)} THEN ${usage.kind}
      ELSE 'other'
    END`.mapWith(usageRecordKindDecoder);
}

/** Reporting uses the ledger's captured provider, independently of Run history. */
export function usageDisplayProviderExpr(usage: FinalizedUsageRelation) {
  return modelUsageDisplayProviderSql(usage).mapWith(pgTextDecoder);
}

export function usageCreditsExpr(usage: FinalizedUsageRelation) {
  return sql`${usage.creditsCharged}::bigint`.mapWith(
    pgInt8ToSafeIntegerDecoder,
  );
}

export function safeUsageIntegerSum(value: SQLWrapper) {
  return sql`COALESCE(${sum(value)}, 0)::bigint`.mapWith(
    pgInt8ToSafeIntegerDecoder,
  );
}

export function buildUsageBreakdowns(
  rows: readonly UsageBreakdownSqlRow[],
  catalog?: ModelCatalog,
): Map<string, UsageRecordKindBreakdown[]> {
  const byKey = new Map<
    string,
    Map<UsageRecordKind, Map<string, ProviderAccumulator>>
  >();

  const displayNameOf = catalog && usageModelDisplayNameResolver(catalog);
  for (const row of rows) {
    const kinds = byKey.get(row.key) ?? new Map();
    const providers = kinds.get(row.kind) ?? new Map();
    let provider = providers.get(row.provider);
    if (!provider) {
      const displayName =
        row.kind === "model" && displayNameOf
          ? displayNameOf(row.provider)
          : undefined;
      provider = {
        provider: row.provider,
        ...(displayName !== undefined ? { displayName } : {}),
        credits: 0,
        usageKinds: [],
      };
    }
    provider.credits += row.credits;
    provider.usageKinds.push({
      kind: row.usageKind,
      credits: row.credits,
    });
    providers.set(row.provider, provider);
    kinds.set(row.kind, providers);
    byKey.set(row.key, kinds);
  }

  const breakdownByKey = new Map<string, UsageRecordKindBreakdown[]>();
  for (const [key, kindMap] of byKey) {
    const breakdown: UsageRecordKindBreakdown[] = [];
    for (const kind of [
      "model",
      "image",
      "video",
      "connector",
      "other",
    ] as const) {
      const providers = Array.from(kindMap.get(kind)?.values() ?? []);
      if (providers.length === 0) {
        continue;
      }
      breakdown.push({
        kind,
        credits: providers.reduce((total, provider) => {
          return total + provider.credits;
        }, 0),
        providers,
      });
    }
    breakdownByKey.set(key, breakdown);
  }

  return breakdownByKey;
}
