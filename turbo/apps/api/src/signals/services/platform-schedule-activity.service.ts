import {
  chatEventManualInputPredicate,
  chatEvents,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, gte } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { db$ } from "../external/db";

/**
 * Platform schedules run at the platform's expense, so an occurrence is served
 * only when its owner sent a manual input in the same workspace within this
 * window.
 */
const PLATFORM_SCHEDULE_ACTIVITY_WINDOW_MS = 7 * 24 * 60 * 60_000;

function platformOwnerActivityCondition(
  owner: { readonly orgId: string; readonly userId: string },
  since: Date,
) {
  return and(
    eq(chatEvents.orgId, owner.orgId),
    eq(chatEvents.userId, owner.userId),
    gte(chatEvents.createdAt, since),
    chatEventManualInputPredicate(
      chatEvents.eventType,
      chatEvents.contextType,
      chatEvents.userId,
      chatEvents.orgId,
    ),
  );
}

function activityWindowStart(at: Date) {
  return new Date(at.getTime() - PLATFORM_SCHEDULE_ACTIVITY_WINDOW_MS);
}

export function activePlatformScheduleOwnerQuery(
  owner: { readonly orgId: string; readonly userId: string },
  at: Date,
) {
  return new QueryBuilder()
    .select({ id: chatEvents.id })
    .from(chatEvents)
    .where(platformOwnerActivityCondition(owner, activityWindowStart(at)))
    .limit(1);
}

/** Whether the owner sent a manual input in the same workspace since `since`. */
export const platformScheduleOwnerActiveSince$ = command(
  async (
    { get },
    owner: { readonly orgId: string; readonly userId: string },
    since: Date,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [manualInput] = await get(db$)
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(platformOwnerActivityCondition(owner, since))
      .limit(1);
    signal.throwIfAborted();
    return manualInput !== undefined;
  },
);

export const platformScheduleOwnerIsActive$ = command(
  (
    { set },
    owner: { readonly orgId: string; readonly userId: string },
    at: Date,
    signal: AbortSignal,
  ): Promise<boolean> => {
    return set(
      platformScheduleOwnerActiveSince$,
      owner,
      activityWindowStart(at),
      signal,
    );
  },
);
