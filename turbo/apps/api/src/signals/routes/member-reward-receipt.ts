import { memberRewardReceiptContract } from "@okouai/api-contracts/contracts/member-reward-receipt";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { usagePackCreditGrants } from "@okouai/db/schema/usage-pack-credit-grant";
import { command, computed } from "ccstate";
import { and, asc, eq, gte, lte, or, sql } from "drizzle-orm";
import { timingSafeEqual } from "node:crypto";
import { env } from "../../lib/env";
import { marketingRewardSourceEventSchema } from "../../lib/marketing-reward-events";
import { authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  MARKETING_REWARD_EVENT_JOB_KIND,
  MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION,
} from "../services/marketing-reward-event-publication";
import { workflowRewardSourceEventId } from "../services/workflow-reward-source-publication";

function invoiceReceiptOf(orgId: string, userId: string, invoiceId: string) {
  return computed(async (get) => {
    const [grant] = await get(db$)
      .select({ credits: usagePackCreditGrants.originalAmount })
      .from(usagePackCreditGrants)
      .where(
        and(
          eq(
            usagePackCreditGrants.idempotencyKey,
            `atom-usage-pack:${invoiceId}:${userId}`,
          ),
          eq(usagePackCreditGrants.orgId, orgId),
          eq(usagePackCreditGrants.userId, userId),
          eq(usagePackCreditGrants.grantType, "bonus"),
        ),
      )
      .limit(1);
    return grant
      ? { status: "settled" as const, credits: grant.credits }
      : { status: "pending" as const };
  });
}
function completedWorkflowOf(
  orgId: string,
  userId: string,
  runId: string,
  since?: string,
) {
  return computed(async (get) => {
    const eventId = workflowRewardSourceEventId("completed", runId);
    const owner = and(
      eq(backgroundJobs.kind, MARKETING_REWARD_EVENT_JOB_KIND),
      eq(
        backgroundJobs.handlerVersion,
        MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION,
      ),
      eq(backgroundJobs.orgId, orgId),
      eq(backgroundJobs.userId, userId),
    );
    const db = get(db$);
    const [job] = await db
      .select({ input: backgroundJobs.input })
      .from(backgroundJobs)
      .where(and(owner, eq(backgroundJobs.id, eventId)))
      .limit(1);
    if (!job) {
      return null;
    }
    const anchor = marketingRewardSourceEventSchema.parse(job.input);
    if (
      anchor.type !== "workflow.run-completed" ||
      anchor.id !== eventId ||
      anchor.runId !== runId ||
      anchor.environment !== env("ENV") ||
      anchor.orgId !== orgId ||
      anchor.userId !== userId ||
      anchor.creatorUserId !== userId
    ) {
      return null;
    }
    if (!since) {
      return anchor;
    }
    // Webhook delivery order can differ from completion order. The transactional
    // facts use canonical millisecond UTC timestamps and survive source deletion.
    const occurredAt = sql`${backgroundJobs.input}->>'occurredAt'`;
    const [first] = await db
      .select({ input: backgroundJobs.input })
      .from(backgroundJobs)
      .where(
        and(
          owner,
          eq(sql`${backgroundJobs.input}->>'type'`, "workflow.run-completed"),
          eq(sql`${backgroundJobs.input}->>'environment'`, anchor.environment),
          eq(sql`${backgroundJobs.input}->>'creatorUserId'`, userId),
          gte(occurredAt, new Date(since).toISOString()),
          lte(occurredAt, anchor.occurredAt),
        ),
      )
      .orderBy(asc(occurredAt), asc(sql`${backgroundJobs.input}->>'runId'`))
      .limit(1);
    if (!first) {
      return null;
    }
    const event = marketingRewardSourceEventSchema.parse(first.input);
    if (
      event.type !== "workflow.run-completed" ||
      event.id !== workflowRewardSourceEventId("completed", event.runId)
    ) {
      return null;
    }
    return event;
  });
}
function workflowReceiptOf(
  orgId: string,
  userId: string,
  runId: string,
  since?: string,
) {
  return computed(async (get) => {
    const event = await get(completedWorkflowOf(orgId, userId, runId, since));
    if (!event) {
      return { status: "pending" as const };
    }
    const source = since ? { sourceId: event.runId } : {};
    const rewardKey = `workflow:${userId}`;
    const claims = await get(db$)
      .select({
        orgId: getStartedClaims.orgId,
        runId: getStartedClaims.runId,
        status: getStartedClaims.status,
        rewardKey: getStartedClaims.rewardKey,
        credits: usagePackCreditGrants.originalAmount,
      })
      .from(getStartedClaims)
      .leftJoin(
        usagePackCreditGrants,
        and(
          eq(usagePackCreditGrants.id, getStartedClaims.memberCreditGrantId),
          eq(usagePackCreditGrants.orgId, getStartedClaims.orgId),
          eq(usagePackCreditGrants.userId, userId),
          eq(usagePackCreditGrants.grantType, "bonus"),
        ),
      )
      .where(
        and(
          eq(getStartedClaims.questKey, "workflow"),
          eq(getStartedClaims.beneficiaryUserId, userId),
          or(
            eq(getStartedClaims.rewardKey, rewardKey),
            and(
              eq(getStartedClaims.runId, event.runId),
              eq(getStartedClaims.orgId, orgId),
            ),
          ),
        ),
      );
    const granted = claims.find((c) => {
      return c.rewardKey === rewardKey && c.status === "granted";
    });
    if (granted) {
      if (granted.credits === null) {
        return { status: "pending" as const };
      }
      return {
        status: "settled" as const,
        ...source,
        credits:
          granted.runId === event.runId && granted.orgId === orgId
            ? granted.credits
            : 0,
      };
    }
    const terminal = claims.some((c) => {
      return (
        c.runId === event.runId &&
        c.orgId === orgId &&
        (c.status === "rejected" || c.status === "ineligible")
      );
    });
    return terminal
      ? { status: "settled" as const, credits: 0, ...source }
      : { status: "pending" as const };
  });
}
const read$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const secret = env("ATOM_REWARD_RECEIPTS_SECRET");
  if (!secret) {
    return createErrorResponse(
      "PROVIDER_UNAVAILABLE",
      "Reward receipt service is not configured",
    );
  }
  const provided = Buffer.from(get(authorization$) ?? ""),
    expected = Buffer.from(`Bearer ${secret}`);
  if (
    provided.length !== expected.length ||
    !timingSafeEqual(provided, expected)
  ) {
    return createErrorResponse("UNAUTHORIZED", "Invalid receipt credential");
  }
  const body = await get(bodyResultOf(memberRewardReceiptContract.read));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { kind, orgId, userId, sourceId, environment } = body.data;
  if (environment !== env("ENV")) {
    return createErrorResponse("CONFLICT", "Receipt environment mismatch");
  }
  const receipt = await get(
    kind === "invoice"
      ? invoiceReceiptOf(orgId, userId, sourceId)
      : workflowReceiptOf(orgId, userId, sourceId, body.data.since),
  );
  signal.throwIfAborted();
  return { status: 200 as const, body: receipt };
});
export const memberRewardReceiptRoutes: readonly RouteEntry[] = [
  {
    route: memberRewardReceiptContract.read,
    handler: read$,
    requestBodyPolicy: {
      maxBytes: 4096,
      tooLargeMessage: "Receipt request is too large",
    },
  },
];
