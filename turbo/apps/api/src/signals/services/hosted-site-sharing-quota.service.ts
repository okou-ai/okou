import { createHash } from "node:crypto";
import { command } from "ccstate";
import { lte, sql } from "drizzle-orm";
import { int, object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { hostedSiteShareRateLimits } from "@okouai/db/schema/hosted-site-share-rate-limit";
import { nowDate, timestampWithoutTimeZone } from "../../lib/time";
import { writeDb$ } from "../external/db";

export type SharingQuotaRequest = {
  readonly userId: string;
  readonly orgId: string;
} & (
  | { readonly kind: "content-edit"; readonly artifactId: string }
  | { readonly kind: "search" }
  | { readonly kind: "share"; readonly email: string }
  | { readonly kind: "user-share"; readonly recipientKey: string }
  | { readonly kind: "channel-share" }
  | { readonly kind: "channel-recipient"; readonly email: string }
);

interface Quota {
  readonly key: string;
  readonly limit: number;
  readonly windowMs: number;
}

function quota(
  identity: readonly string[],
  limit: number,
  windowMs: number,
): Quota {
  return {
    key: createHash("sha256").update(JSON.stringify(identity)).digest("hex"),
    limit,
    windowMs,
  };
}

function quotas(args: SharingQuotaRequest): readonly Quota[] {
  if (args.kind === "content-edit") {
    return [
      quota(["edit", args.artifactId, args.userId], 10, 60_000),
      quota(["edit", args.orgId], 120, 60_000),
    ];
  }
  if (args.kind === "search") {
    return [
      quota(["search", "user", args.userId], 30, 60_000),
      quota(["search", "org", args.orgId], 120, 60_000),
    ];
  }
  const operation = quota(["share", "user", args.userId], 10, 60_000);
  if (args.kind === "channel-share") {
    return [operation];
  }
  if (args.kind === "user-share") {
    return [
      operation,
      quota(["share", "user-hour", args.userId], 60, 3_600_000),
      quota(["share", "org", args.orgId], 60, 3_600_000),
      quota(
        ["share", "recipient", args.orgId, args.recipientKey],
        3,
        3_600_000,
      ),
    ];
  }
  return [
    ...(args.kind === "share" ? [operation] : []),
    quota(["share", "user-hour", args.userId], 60, 3_600_000),
    quota(["share", "org", args.orgId], 60, 3_600_000),
    quota(["share", "recipient", args.orgId, args.email], 3, 3_600_000),
  ];
}

/** Gate each counter on the preceding one, preserving admission order in a single round trip. */
export const consumeHostedSiteSharingQuota$ = command(
  async ({ set }, args: SharingQuotaRequest, signal: AbortSignal) => {
    const startedAt = nowDate();
    const checks = quotas(args).map((policy, index) => {
      const name = sql.identifier(`sharing_quota_${index}`);
      const previous =
        index === 0
          ? sql``
          : sql`FROM ${sql.identifier(`sharing_quota_${index - 1}`)}`;
      const expired = lte(
        hostedSiteShareRateLimits.windowStartedAt,
        new Date(startedAt.getTime() - policy.windowMs),
      );
      return {
        admission: sql`${name} AS (
          INSERT INTO ${hostedSiteShareRateLimits} (key, window_started_at, requests)
          SELECT ${policy.key}, ${timestampWithoutTimeZone(startedAt)}::timestamp, 1 ${previous}
          ON CONFLICT (key) DO UPDATE SET
            window_started_at = CASE WHEN ${expired} THEN EXCLUDED.window_started_at ELSE ${hostedSiteShareRateLimits.windowStartedAt} END,
            requests = CASE WHEN ${expired} THEN 1 ELSE ${hostedSiteShareRateLimits.requests} + 1 END
          WHERE ${expired} OR ${hostedSiteShareRateLimits.requests} < ${policy.limit}
          RETURNING key
        )`,
        rejection: sql`WHEN NOT EXISTS (SELECT 1 FROM ${name}) THEN ${Math.ceil(policy.windowMs / 1000)}::int`,
      };
    });
    const [row] = parseRawRows(
      object({ retry_after: int().nullable() }),
      await set(writeDb$).execute(sql`WITH ${sql.join(
        checks.map(({ admission }) => {
          return admission;
        }),
        sql`, `,
      )}
      SELECT CASE ${sql.join(
        checks.map(({ rejection }) => {
          return rejection;
        }),
        sql` `,
      )} ELSE NULL END AS retry_after`),
    );
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Sharing quota admission returned no result");
    }
    return row.retry_after;
  },
);
