import { command } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { builtInGenerationJobs } from "@okouai/db/schema/built-in-generation-job";
import { freeImageQuotas } from "@okouai/db/schema/free-image-quota";
import { and, count, eq, ne, sql } from "drizzle-orm";

import { nowDate } from "../../lib/time";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import { writeDb$ } from "../external/db";
import { organizationTier } from "./agent-runs.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";

const FREE_TIER = "limited-free-1";
const FREE_IMAGE_RUN_LIMIT = 4;
const FREE_IMAGE_PERIOD_LIMIT = 10;
const FREE_IMAGE_PERIOD_MS = 30 * 24 * 60 * 60 * 1000;

interface FreeImageQuotaIdentity {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string | undefined;
}

function freeImageLimitReached(message: string, code: string) {
  return { status: 402 as const, body: { error: { message, code } } };
}

function runLimitReached() {
  return freeImageLimitReached(
    `Free plan limit reached: up to ${FREE_IMAGE_RUN_LIMIT} images per run. Deliver the images already generated in this run and do not retry. Tell the user they can send a new message to generate more, and run \`okou upgrade pro\` to offer the upgrade.`,
    "FREE_IMAGE_RUN_LIMIT",
  );
}

function periodLimitReached(resetsAt: Date) {
  return freeImageLimitReached(
    `Free plan limit reached: ${FREE_IMAGE_PERIOD_LIMIT} images every 30 days. The allowance resets at ${resetsAt.toISOString()}. Deliver the images already generated and do not retry. Tell the user when the allowance resets, and run \`okou upgrade pro\` to offer the upgrade.`,
    "FREE_IMAGE_QUOTA_EXHAUSTED",
  );
}

/** The first 30-day boundary after `now`, counted from `anchor`. */
function nextResetAt(anchor: Date, now: Date): Date {
  const periods =
    Math.floor((now.getTime() - anchor.getTime()) / FREE_IMAGE_PERIOD_MS) + 1;
  return new Date(anchor.getTime() + periods * FREE_IMAGE_PERIOD_MS);
}

/**
 * Current-cycle usage of a free-plan member. Creates the row on first use, with
 * cycles anchored to the Clerk registration time, and starts a new cycle once
 * the stored one has ended.
 */
const currentFreeImageUsage$ = command(
  async (
    { get, set },
    userId: string,
    signal: AbortSignal,
  ): Promise<{ readonly usedCount: number; readonly resetsAt: Date }> => {
    const db = set(writeDb$);
    const now = nowDate();
    const [row] = await db
      .select({
        usedCount: freeImageQuotas.usedCount,
        resetsAt: freeImageQuotas.resetsAt,
      })
      .from(freeImageQuotas)
      .where(eq(freeImageQuotas.userId, userId))
      .limit(1);
    signal.throwIfAborted();
    if (row && row.resetsAt > now) {
      return row;
    }
    if (row) {
      const resetsAt = nextResetAt(row.resetsAt, now);
      // Only the request that observed the ended cycle starts the next one.
      await db
        .update(freeImageQuotas)
        .set({ usedCount: 0, resetsAt })
        .where(
          and(
            eq(freeImageQuotas.userId, userId),
            eq(freeImageQuotas.resetsAt, row.resetsAt),
          ),
        );
      signal.throwIfAborted();
      return { usedCount: 0, resetsAt };
    }
    const user = await findClerkUser(get(clerk$), userId, signal);
    signal.throwIfAborted();
    const registeredAt =
      user?.createdAt === undefined ? now : new Date(user.createdAt);
    const resetsAt = nextResetAt(registeredAt, now);
    await db
      .insert(freeImageQuotas)
      .values({ userId, usedCount: 0, resetsAt })
      .onConflictDoNothing({ target: freeImageQuotas.userId });
    signal.throwIfAborted();
    return { usedCount: 0, resetsAt };
  },
);

/**
 * Admission for built-in images. Free-plan members get at most four images per
 * Run and ten per 30-day cycle; generation from a paid workspace removes the
 * member's free-plan usage row. Returns the rejection, or null to proceed.
 */
export const checkFreeImageQuota$ = command(
  async ({ get, set }, args: FreeImageQuotaIdentity, signal: AbortSignal) => {
    const features = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.FreeImageQuota, features)) {
      return null;
    }
    const tier = await get(organizationTier(args.orgId));
    signal.throwIfAborted();
    const db = set(writeDb$);
    if (tier !== FREE_TIER) {
      await db
        .delete(freeImageQuotas)
        .where(eq(freeImageQuotas.userId, args.userId));
      signal.throwIfAborted();
      return null;
    }

    const usage = await set(currentFreeImageUsage$, args.userId, signal);
    if (usage.usedCount >= FREE_IMAGE_PERIOD_LIMIT) {
      return periodLimitReached(usage.resetsAt);
    }
    if (args.runId === undefined) {
      return null;
    }
    // In-flight images count toward the Run so concurrent batches stop at four.
    const [runImages] = await db
      .select({ value: count() })
      .from(builtInGenerationJobs)
      .where(
        and(
          eq(builtInGenerationJobs.runId, args.runId),
          eq(builtInGenerationJobs.type, "image"),
          ne(builtInGenerationJobs.status, "failed"),
        ),
      );
    signal.throwIfAborted();
    if ((runImages?.value ?? 0) >= FREE_IMAGE_RUN_LIMIT) {
      return runLimitReached();
    }
    return null;
  },
);

/**
 * Counts one completed image. Only members admitted under the free-plan limit
 * have a row, so paid generations leave usage unchanged.
 */
export const recordFreeImageUsage$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<void> => {
    await set(writeDb$)
      .update(freeImageQuotas)
      .set({ usedCount: sql`${freeImageQuotas.usedCount} + 1` })
      .where(eq(freeImageQuotas.userId, userId));
    signal.throwIfAborted();
  },
);
