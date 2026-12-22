import { command } from "ccstate";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { and, asc, eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { visibleChatBroadcastTargets$ } from "./chat-event-publication.service";
import { publishChatDatabaseSignal$ } from "../external/realtime";
import { logger } from "../../lib/log";
import { tapError } from "../utils";
import { enqueueCreditLowBalanceAlert$ } from "./credit-low-balance-alert.service";
import { triggerAutoRecharge$ } from "./credit-recharge.service";
import { USAGE_SETTLEMENT_BATCH_SIZE } from "./credit-usage-batch";
import { steerRunsLowOnCredits$ } from "./run-budget-input.service";
import { settleOrgUsage$ } from "./credit-usage-settlement.service";
import type { ProcessOrgUsageEventsResult } from "./credit-usage-pricing";
const L = logger("CreditUsage");

export const publishVisibleChatUsage$ = command(
  async (
    { set },
    orgId: string,
    targets: ProcessOrgUsageEventsResult["threadTargets"],
    signal: AbortSignal,
  ) => {
    const visible = await set(
      visibleChatBroadcastTargets$,
      orgId,
      targets,
      signal,
    );
    for (const target of visible) {
      await set(
        publishChatDatabaseSignal$,
        { userId: target.userId, orgId },
        `chatThreadUsageChanged:${target.threadId}`,
      );
      signal.throwIfAborted();
    }
  },
);

export const completeProcessedOrgUsage$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly result: ProcessOrgUsageEventsResult;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { orgId, result } = args;
    const { sharedCreditsCharged, threadTargets, lowBalanceAlert } = result;
    signal.throwIfAborted();
    if (sharedCreditsCharged > 0) {
      // Auto-recharge runs OUTSIDE the deduction transaction (Stripe
      // can't be transactional with DB). triggerAutoRecharge$ catches
      // its own errors (clearPendingFlag in catch); the await here is
      // bounded by the route handler's outer waitUntil envelope.
      await set(triggerAutoRecharge$, orgId, signal);
      signal.throwIfAborted();
    }

    if (result.chargedRunIds.length > 0) {
      await tapError(
        set(
          steerRunsLowOnCredits$,
          { orgId, runIds: result.chargedRunIds },
          signal,
        ),
        (error) => {
          L.warn("Credit budget warning failed after settlement", {
            orgId,
            error,
          });
        },
      );
      signal.throwIfAborted();
    }

    if (lowBalanceAlert) {
      await tapError(
        set(enqueueCreditLowBalanceAlert$, lowBalanceAlert, signal),
        (error) => {
          L.error("Failed to enqueue low-credit alert after usage processing", {
            orgId,
            error,
          });
        },
      );
      signal.throwIfAborted();
    }

    await set(publishVisibleChatUsage$, orgId, threadTargets, signal);
  },
);

/**
 * Atomically settle pending usage using member credit packs and shared credits,
 * before running recharge, notification, and usage-event delivery effects.
 * Effects run after COMMIT so callers never retain ledger locks during I/O.
 */
export const processUsageEventKeys$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly idempotencyKeys: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<void> => {
    for (
      let offset = 0;
      offset < args.idempotencyKeys.length;
      offset += USAGE_SETTLEMENT_BATCH_SIZE
    ) {
      const idempotencyKeys = args.idempotencyKeys.slice(
        offset,
        offset + USAGE_SETTLEMENT_BATCH_SIZE,
      );
      const result = await set(
        settleOrgUsage$,
        { orgId: args.orgId, idempotencyKeys },
        signal,
      );
      if (result) {
        await set(
          completeProcessedOrgUsage$,
          { orgId: args.orgId, result },
          signal,
        );
      }
    }
  },
);

/**
 * Background catch-up: one read of the pending identities, then committed
 * batches of them, never inside one transaction. A batch whose snapshot was
 * rejected stays pending for the next settlement cycle; nothing is re-read or
 * re-run here.
 */
export const processOrgUsageEvents$ = command(
  async ({ set }, orgId: string, signal: AbortSignal): Promise<void> => {
    const pending = await set(writeDb$)
      .select({ key: usageEvent.idempotencyKey })
      .from(usageEvent)
      .where(and(eq(usageEvent.orgId, orgId), eq(usageEvent.status, "pending")))
      .orderBy(asc(usageEvent.id));
    signal.throwIfAborted();
    await set(
      processUsageEventKeys$,
      {
        orgId,
        idempotencyKeys: pending.map((row) => {
          return row.key;
        }),
      },
      signal,
    );
  },
);
