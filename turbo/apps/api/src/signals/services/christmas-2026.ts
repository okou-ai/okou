import { christmasOfferState, offerActive } from "./christmas-offer";
import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import type { Db } from "../external/db";
import {
  christmasLaunches as launches,
  christmasClaims as claims,
} from "@okouai/db/schema/christmas-2026";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements as plans } from "@okouai/db/runtime/org-plan-entitlement";
import { randomUUID } from "node:crypto";
import { and, eq, isNotNull, isNull, sql } from "drizzle-orm";
import type { ChristmasStatus } from "@okouai/api-contracts/contracts/christmas";

const start = Date.parse("2026-12-19T08:00:00Z");
const end = Date.parse("2026-12-28T08:00:00Z");

interface Owner {
  userId: string;
  orgId: string;
}
export function windowAt(at: Date) {
  const t = at.getTime();
  const active =
    optionalEnv("CHRISTMAS_2026_ENABLED") === "true" && t >= start && t < end;
  return { active, bonus: offerActive(at) };
}

export async function readChristmas(
  db: Db,
  { userId, orgId }: Owner,
): Promise<ChristmasStatus> {
  const phase = windowAt(nowDate());
  const offer = phase.bonus
    ? await christmasOfferState(db, userId, orgId)
    : "closed";
  if (!phase.active) {
    return { ...phase, offer, completed: [], claims: [] };
  }
  const tasks = await db
    .selectDistinct({ task: launches.task })
    .from(launches)
    .where(
      and(
        eq(launches.userId, userId),
        eq(launches.orgId, orgId),
        isNotNull(launches.acceptedAt),
      ),
    );
  const grants = await db
    .select()
    .from(claims)
    .where(eq(claims.userId, userId));
  return {
    ...phase,
    offer,
    completed: tasks.map((t) => {
      return t.task;
    }),
    claims: grants.map((g) => {
      return {
        gift: g.gift,
        requestId: g.requestId,
        credits: g.credits,
        expiresAt: g.expiresAt?.toISOString() ?? null,
        here: g.orgId === orgId,
      };
    }),
  };
}

export async function reserveChristmas(
  db: Db,
  owner: Owner,
  input: { threadId: string; eventId: string; task: number },
) {
  const at = nowDate();
  if (!windowAt(at).active) {
    return false;
  }
  // Never attach a reservation to an existing conversation or an old input.
  const { rowCount } =
    await db.execute(sql`INSERT INTO christmas_2026_launches (event_id,thread_id,task,user_id,org_id,reserved_at)
 SELECT ${input.eventId}::uuid,${input.threadId}::uuid,${input.task},${owner.userId},${owner.orgId},${at.toISOString()}::timestamp
 WHERE NOT EXISTS (SELECT 1 FROM chat_threads WHERE id=${input.threadId}::uuid)
 AND NOT EXISTS (SELECT 1 FROM chat_events WHERE id=${input.eventId}::uuid)
 ON CONFLICT DO NOTHING`);
  return rowCount === 1;
}

export async function recordChristmasStart(
  db: Db,
  head: Owner & {
    id: string;
    chatThreadId: string;
    contextType: string | null;
  },
  runId: string,
) {
  const at = nowDate();
  if (head.contextType !== "web" || !windowAt(at).active) {
    return;
  }
  await db
    .update(launches)
    .set({ runId, acceptedAt: at })
    .where(
      and(
        eq(launches.eventId, head.id),
        eq(launches.threadId, head.chatThreadId),
        eq(launches.userId, head.userId),
        eq(launches.orgId, head.orgId),
        isNull(launches.runId),
      ),
    );
}

export async function claimChristmas(
  db: Db,
  { userId, orgId }: Owner,
  gift: number,
  signal: AbortSignal,
) {
  const at = nowDate();
  const phase = windowAt(at);
  if (!phase.active) {
    return false;
  }
  signal.throwIfAborted();
  // An accepted run in the current workspace is the only source of a claim.
  // The first claim fixes the destination across workspaces, including retries.
  const { rowCount } = await db.execute(sql`
    INSERT INTO ${claims} (request_id,user_id,org_id,gift,claimed_at)
    SELECT ${randomUUID()}::uuid, ${userId}, p.org_id, ${gift}, ${at.toISOString()}::timestamptz
    FROM ${plans} p JOIN ${orgMetadata} m ON m.org_id=p.org_id
    WHERE p.org_id=${orgId} AND EXISTS (
      SELECT 1 FROM ${launches} l WHERE l.user_id=${userId}
        AND l.org_id=p.org_id AND l.task=${gift} AND l.accepted_at IS NOT NULL
    )
    ON CONFLICT (user_id,gift) DO NOTHING
  `);
  signal.throwIfAborted();
  if (rowCount === 1) {
    return true;
  }
  // A fresh snapshot sees the winning concurrent claim after ON CONFLICT.
  const [prior] = await db
    .select({ gift: claims.gift })
    .from(claims)
    .where(and(eq(claims.userId, userId), eq(claims.gift, gift)));
  return !!prior;
}
