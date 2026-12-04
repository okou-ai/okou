import { getStartedTaskFacts } from "@okouai/db/schema/get-started-task";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { command } from "ccstate";
import {
  and,
  count,
  eq,
  inArray,
  isNotNull,
  notExists,
  sql,
} from "drizzle-orm";

import { env } from "../../lib/env";
import { writeDb$ } from "../external/db";
import { captureMarketingInvitationAuthority$ } from "./marketing-invitation-observation.service";
import { archiveLegacyRewardEvents$ } from "./marketing-reward-event-delivery.service";
import { MARKETING_REWARD_EVENT_JOB_KIND } from "./marketing-reward-event-publication";

/** Operational source preparation never invokes campaign or financial processing. */
export const prepareMarketingRewardSources$ = command(
  async ({ set }, maxJobs: number, signal: AbortSignal) => {
    const observations = await set(
      captureMarketingInvitationAuthority$,
      { maxJobs: 10 },
      signal,
    );
    signal.throwIfAborted();
    const events = await set(archiveLegacyRewardEvents$, { maxJobs }, signal);
    signal.throwIfAborted();
    const db = set(writeDb$);
    const facts = getStartedTaskFacts;
    const pending = await db
      .select({ total: count() })
      .from(backgroundJobs)
      .where(
        and(
          eq(backgroundJobs.kind, MARKETING_REWARD_EVENT_JOB_KIND),
          inArray(backgroundJobs.status, ["pending", "running", "failed"]),
        ),
      );
    signal.throwIfAborted();
    const unobserved = await db
      .select({ total: count() })
      .from(getStartedClaims)
      .where(
        and(
          eq(getStartedClaims.questKey, "invite"),
          inArray(getStartedClaims.status, ["pending", "reviewing"]),
          isNotNull(getStartedClaims.invitationId),
          notExists(
            db
              .select({ id: facts.id })
              .from(facts)
              .where(
                and(
                  sql`${facts.input}->>'type'='invitation.status-observed'`,
                  eq(facts.userId, getStartedClaims.actorUserId),
                  eq(facts.orgId, getStartedClaims.orgId),
                  sql`${facts.input}->>'environment' = ${env("ENV")}`,
                  sql`${facts.input}->>'claimId' = ${getStartedClaims.id}::text`,
                  sql`${facts.input}->>'invitationId' = ${getStartedClaims.invitationId}`,
                ),
              ),
          ),
        ),
      );
    signal.throwIfAborted();
    const pendingTotal = pending[0];
    const unobservedTotal = unobserved[0];
    if (!pendingTotal || !unobservedTotal) {
      throw new Error("Source preparation counts were not returned");
    }
    return {
      processed: events.processed + observations.processed,
      cleaned: 0,
      sourcePending: pendingTotal.total,
      unobservedInvitations: unobservedTotal.total,
    };
  },
);
