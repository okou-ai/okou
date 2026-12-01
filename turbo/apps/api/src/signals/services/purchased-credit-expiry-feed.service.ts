import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { feedItems } from "@okouai/db/schema/feed-item";
import { feedPreferences } from "@okouai/db/schema/feed-preference";
import { usagePackCreditGrants as grants } from "@okouai/db/schema/usage-pack-credit-grant";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  gt,
  lte,
  or,
  sql,
  sum,
  inArray,
  exists,
  not,
  type SQL,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { v5 as uuidv5 } from "uuid";

import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  pgTextDecoder,
  pgInt8ToSafeIntegerDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishAgentSuggestionsChangedSafely } from "../external/realtime";

const DAY_MS = 86_400_000;
const BATCH_SIZE = 250;
const REMINDER_NAMESPACE = "9d1ddb00-671f-4aad-8a8f-21b91d468efd";
const reminderType = "purchased-credit-expiry";
const active = sql`${feedItems.state}->>'status' = 'active'`;

// Grants use UTC timestamps without a timezone. Convert the event deadline,
// keeping the indexed grant column bare for the member and deadline lookup.
const matchingGrant = and(
  eq(grants.orgId, feedItems.orgId),
  eq(grants.userId, feedItems.userId),
  eq(grants.grantType, "purchased"),
  gt(grants.remainingAmount, 0),
  eq(
    grants.expiresAt,
    sql`(${feedItems.content}->>'creditExpiresAt')::timestamptz AT TIME ZONE 'UTC'`,
  ),
);
const hasPurchasedCredits = exists(
  new QueryBuilder()
    .select({ id: grants.id })
    .from(grants)
    .where(matchingGrant),
);

/** Both list and unread summary apply expiry and spend eligibility before the five-card limit. */
export function activeFeedEvent(at: Date, includeCreditExpiry: boolean) {
  return and(
    active,
    or(
      eq(feedItems.type, "event"),
      includeCreditExpiry
        ? and(
            eq(feedItems.type, reminderType),
            gt(feedItems.expiresAt, at),
            hasPurchasedCredits,
          )
        : undefined,
    ),
  );
}

export const currentReminderCredits =
  sql`CASE WHEN ${feedItems.type} = 'purchased-credit-expiry'
  THEN (SELECT SUM(${grants.remainingAmount})::bigint FROM ${grants} WHERE ${matchingGrant})
  ELSE NULL END`.mapWith(
    nullableDriverValueDecoder(pgInt8ToSafeIntegerDecoder),
  );

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
interface ExpiryGroup extends Owner {
  readonly creditExpiresAt: string;
}

function reminderForGroup(
  row: ExpiryGroup & { readonly remaining: number; readonly lastDay: boolean },
  at: Date,
): typeof feedItems.$inferInsert {
  const daysBeforeExpiry = row.lastDay ? 1 : 7;
  const creditExpiresAt = row.creditExpiresAt;
  return {
    orgId: row.orgId,
    userId: row.userId,
    id: uuidv5(
      JSON.stringify([
        row.orgId,
        row.userId,
        creditExpiresAt,
        daysBeforeExpiry,
      ]),
      REMINDER_NAMESPACE,
    ),
    type: reminderType,
    // Time-sensitive billing notices belong on the visible page; the last day comes first.
    priority: daysBeforeExpiry === 1 ? 2_147_483_647 : 2_147_483_646,
    state: { status: "active" },
    content: {
      eventType: reminderType,
      daysBeforeExpiry,
      creditExpiresAt,
      remainingCredits: row.remaining,
    },
    createdAt: at,
    updatedAt: at,
    expiresAt:
      daysBeforeExpiry === 1
        ? new Date(creditExpiresAt)
        : new Date(Date.parse(creditExpiresAt) - DAY_MS),
  };
}

async function notifyOwners(owners: readonly Owner[]) {
  const unique = new Map(
    owners.map((owner) => {
      return [JSON.stringify([owner.orgId, owner.userId]), owner];
    }),
  );
  await Promise.all(
    Array.from(unique.values(), publishAgentSuggestionsChangedSafely),
  );
}

const ownerColumns = Object.freeze({
  orgId: feedItems.orgId,
  userId: feedItems.userId,
});

const retireCreditExpiryReminders$ = command(
  async ({ set }, at: Date, signal: AbortSignal) => {
    const db = set(writeDb$);
    const elapsed = and(
      eq(feedItems.type, reminderType),
      lte(feedItems.expiresAt, at),
    );
    const exhausted = and(
      eq(feedItems.type, reminderType),
      active,
      gt(feedItems.expiresAt, at),
      sql`${feedItems.content}->>'remainingCredits' <> '0'`,
      not(hasPurchasedCredits),
    );
    const page = (condition: SQL | undefined) => {
      return inArray(
        sql`(${feedItems.orgId}, ${feedItems.userId}, ${feedItems.id})`,
        db
          .select({ ...ownerColumns, id: feedItems.id })
          .from(feedItems)
          .where(condition)
          .orderBy(
            asc(feedItems.expiresAt),
            asc(feedItems.orgId),
            asc(feedItems.userId),
            asc(feedItems.id),
          )
          .limit(BATCH_SIZE),
      );
    };
    let retired = 0;
    for (;;) {
      const expired = await db
        .delete(feedItems)
        .where(and(elapsed, page(elapsed)))
        .returning(ownerColumns);
      signal.throwIfAborted();
      // A later credit adjustment may restore a balance. Preserve the member's own read and dismissal receipts.
      const spent = await db
        .update(feedItems)
        .set({
          content: sql`jsonb_set(${feedItems.content}, '{remainingCredits}', '0'::jsonb)`,
          updatedAt: at,
        })
        .where(and(exhausted, page(exhausted)))
        .returning(ownerColumns);
      signal.throwIfAborted();
      await notifyOwners([...expired, ...spent]);
      signal.throwIfAborted();
      retired += expired.length + spent.length;
      if (expired.length < BATCH_SIZE && spent.length < BATCH_SIZE) {
        return retired;
      }
    }
  },
);

export const deliverPurchasedCreditExpiryReminders$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const db = get(db$);
    const writeDb = set(writeDb$);
    const at = nowDate();
    const lastDay = new Date(at.getTime() + DAY_MS);
    const week = new Date(at.getTime() + 7 * DAY_MS);
    const retired = await set(retireCreditExpiryReminders$, at, signal);
    signal.throwIfAborted();

    let after: ExpiryGroup | undefined;
    let published = 0;
    for (;;) {
      const rows = await db
        .select({
          orgId: grants.orgId,
          userId: grants.userId,
          creditExpiresAt:
            sql`to_char(${grants.expiresAt}, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')`.mapWith(
              pgTextDecoder,
            ),
          lastDay: sql`${lte(grants.expiresAt, lastDay)}`.mapWith(
            pgBooleanDecoder,
          ),
          remaining: sql`${sum(grants.remainingAmount)}::bigint`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
          overrides: userFeatureSwitches.switches,
        })
        .from(grants)
        .leftJoin(
          feedPreferences,
          and(
            eq(feedPreferences.orgId, grants.orgId),
            eq(feedPreferences.userId, grants.userId),
          ),
        )
        .leftJoin(
          userFeatureSwitches,
          and(
            eq(userFeatureSwitches.orgId, grants.orgId),
            eq(userFeatureSwitches.userId, grants.userId),
          ),
        )
        .where(
          and(
            eq(grants.grantType, "purchased"),
            gt(grants.remainingAmount, 0),
            gt(grants.expiresAt, at),
            lte(grants.expiresAt, week),
            sql`${feedPreferences.systemUpdates} IS DISTINCT FROM FALSE`,
            after
              ? sql`(${grants.expiresAt}, ${grants.orgId}, ${grants.userId}) > ((${after.creditExpiresAt}::timestamptz AT TIME ZONE 'UTC'), ${after.orgId}, ${after.userId})`
              : undefined,
          ),
        )
        .groupBy(
          grants.expiresAt,
          grants.orgId,
          grants.userId,
          userFeatureSwitches.switches,
        )
        .orderBy(asc(grants.expiresAt), asc(grants.orgId), asc(grants.userId))
        .limit(BATCH_SIZE);
      signal.throwIfAborted();
      const items: (typeof feedItems.$inferInsert)[] = [];
      for (const row of rows) {
        if (
          !isFeatureEnabled(FeatureSwitchKey.PurchasedCreditExpiryReminders, {
            orgId: row.orgId,
            userId: row.userId,
            overrides: row.overrides ?? {},
          })
        ) {
          continue;
        }
        items.push(reminderForGroup(row, at));
      }
      if (items.length) {
        const changed = await writeDb
          .insert(feedItems)
          .values(items)
          .onConflictDoUpdate({
            target: [feedItems.orgId, feedItems.userId, feedItems.id],
            set: { content: sql`excluded.content`, updatedAt: at },
            // A retry or a changed balance must never reset a read or dismissal receipt.
            setWhere: and(
              eq(feedItems.type, reminderType),
              active,
              sql`${feedItems.content} IS DISTINCT FROM excluded.content AND ${feedItems.updatedAt} <= excluded.updated_at`,
            ),
          })
          .returning(ownerColumns);
        signal.throwIfAborted();
        await notifyOwners(changed);
        signal.throwIfAborted();
        published += changed.length;
      }
      if (rows.length < BATCH_SIZE) {
        break;
      }
      after = rows.at(-1);
    }
    return { published, retired };
  },
);
