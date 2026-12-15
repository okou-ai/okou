import { randomUUID } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import type { BackgroundJobData } from "@okouai/db/jsonb-contracts/background-job";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { command } from "ccstate";
import { and, asc, eq, inArray, sql } from "drizzle-orm";
import type { PgUpdateSetSource } from "drizzle-orm/pg-core";
import { writeDb$ } from "../external/db";
import {
  backgroundJobActiveLease,
  backgroundJobClaimSet,
  backgroundJobClaimableWhere,
  backgroundJobDatabaseNow,
  requireClaimedBackgroundJob,
  type ClaimBackgroundJobArgs,
  type ClaimedBackgroundJob,
} from "./background-job.service";

interface EnqueueBackgroundJobArgs {
  readonly id: string;
  readonly kind: string;
  readonly handlerVersion: number;
  readonly userId: string;
  readonly orgId: string;
  readonly input: BackgroundJobData;
  readonly checkpoint?: BackgroundJobData;
}

/**
 * Safe to repeat after a lost commit receipt. An ID can never be reused for a
 * different handler, owner, or input, and replay never resets durable progress.
 */
export const enqueueBackgroundJob$ = command(
  async (
    { set },
    args: EnqueueBackgroundJobArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    const inserted = await db
      .insert(backgroundJobs)
      .values({
        ...args,
        availableAt: backgroundJobDatabaseNow,
        createdAt: backgroundJobDatabaseNow,
        updatedAt: backgroundJobDatabaseNow,
      })
      .onConflictDoNothing({ target: backgroundJobs.id });
    signal.throwIfAborted();
    if (inserted.rowCount) {
      return;
    }
    const [existing] = await db
      .select({
        kind: backgroundJobs.kind,
        handlerVersion: backgroundJobs.handlerVersion,
        userId: backgroundJobs.userId,
        orgId: backgroundJobs.orgId,
        input: backgroundJobs.input,
      })
      .from(backgroundJobs)
      .where(eq(backgroundJobs.id, args.id))
      .limit(1);
    signal.throwIfAborted();
    if (
      !existing ||
      existing.kind !== args.kind ||
      existing.handlerVersion !== args.handlerVersion ||
      existing.userId !== args.userId ||
      existing.orgId !== args.orgId ||
      !isDeepStrictEqual(existing.input, args.input)
    ) {
      throw new Error(
        "Background job identity conflicts with its durable input",
      );
    }
  },
);

/**
 * Claim exactly one compatible job with one conditional UPDATE.
 *
 * The bounded candidate subquery picks the oldest claimable row; the outer
 * predicate re-checks claimability against the current row version, so two
 * workers racing for the same candidate cannot both win. The loser gets `null`
 * (nothing claimed this round) instead of waiting for or skipping a row lock.
 */
export const claimBackgroundJob$ = command(
  async (
    { set },
    args: ClaimBackgroundJobArgs,
    signal: AbortSignal,
  ): Promise<ClaimedBackgroundJob | null> => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    const claimable = backgroundJobClaimableWhere(args);
    const candidate = db
      .select({ id: backgroundJobs.id })
      .from(backgroundJobs)
      .where(claimable)
      .orderBy(asc(backgroundJobs.availableAt), asc(backgroundJobs.id))
      .limit(1);
    const leaseId = randomUUID();
    const [claimed] = await db
      .update(backgroundJobs)
      .set(backgroundJobClaimSet(leaseId))
      .where(and(inArray(backgroundJobs.id, candidate), claimable))
      .returning();
    signal.throwIfAborted();
    return requireClaimedBackgroundJob(claimed, leaseId);
  },
);

type BackgroundJobTransition =
  | { readonly kind: "checkpoint"; readonly checkpoint: BackgroundJobData }
  | { readonly kind: "complete"; readonly checkpoint: BackgroundJobData }
  | { readonly kind: "defer"; readonly availableAt: Date }
  | {
      readonly kind: "retry";
      readonly error: string;
      readonly availableAt: Date;
    }
  | { readonly kind: "fail"; readonly error: string };

function transitionValues(
  transition: BackgroundJobTransition,
): PgUpdateSetSource<typeof backgroundJobs> {
  switch (transition.kind) {
    case "defer": {
      return {
        status: "pending",
        availableAt: transition.availableAt,
        leaseId: null,
        leaseExpiresAt: null,
      };
    }
    case "checkpoint": {
      return {
        checkpoint: transition.checkpoint,
        failureCount: 0,
        lastError: null,
      };
    }
    case "complete": {
      return {
        status: "completed",
        checkpoint: transition.checkpoint,
        leaseId: null,
        leaseExpiresAt: null,
        lastError: null,
        completedAt: backgroundJobDatabaseNow,
      };
    }
    case "retry": {
      return {
        status: "pending",
        failureCount: sql`${backgroundJobs.failureCount} + 1`,
        lastError: transition.error.slice(0, 4096),
        availableAt: transition.availableAt,
        leaseId: null,
        leaseExpiresAt: null,
      };
    }
    case "fail": {
      return {
        status: "failed",
        failureCount: sql`${backgroundJobs.failureCount} + 1`,
        lastError: transition.error.slice(0, 4096),
        leaseId: null,
        leaseExpiresAt: null,
        completedAt: backgroundJobDatabaseNow,
      };
    }
  }
}

/**
 * Commit one existing job's business transition under its current lease.
 *
 * One conditional UPDATE: the lease predicate (including the wall-clock expiry)
 * is evaluated against the current row version, so a lost or expired lease
 * returns `false` without a separate row lock.
 */
export const transitionBackgroundJob$ = command(
  async (
    { set },
    job: ClaimedBackgroundJob,
    transition: BackgroundJobTransition,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const values = transitionValues(transition);
    signal.throwIfAborted();
    const updated = await db
      .update(backgroundJobs)
      .set({ ...values, updatedAt: backgroundJobDatabaseNow })
      .where(backgroundJobActiveLease(job));
    signal.throwIfAborted();
    return Boolean(updated.rowCount);
  },
);
