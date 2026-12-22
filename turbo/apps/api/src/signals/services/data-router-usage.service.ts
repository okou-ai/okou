import { v5 as uuidv5 } from "uuid";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { processUsageEventKeys$ } from "./credit-usage.service";

export interface DataRouterUsageTarget {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string | null;
}

export const recordDataRouterUsage$ = command(
  async (
    { set },
    target: DataRouterUsageTarget,
    credits: number,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    // Only legacy Runs produce an aggregate. Never replay historical charges.
    const idempotencyKey = uuidv5(
      `data-router-legacy:${target.runId}`,
      "82d8b34f-74b5-4ce2-9f33-6319b4fe37ec",
    );
    await db
      .insert(usageEvent)
      .values({
        idempotencyKey,
        orgId: target.orgId,
        userId: target.userId,
        runId: target.runId,
        threadId: target.threadId,
        kind: "data-search",
        provider: "data-router",
        category: "credits",
        quantity: credits,
      })
      .onConflictDoNothing({ target: usageEvent.idempotencyKey });
    signal.throwIfAborted();
    await set(
      processUsageEventKeys$,
      { orgId: target.orgId, idempotencyKeys: [idempotencyKey] },
      signal,
    );
    signal.throwIfAborted();
    const [processed] = await db
      .select({
        creditsCharged: usageEvent.creditsCharged,
        billingError: usageEvent.billingError,
      })
      .from(usageEvent)
      .where(eq(usageEvent.idempotencyKey, idempotencyKey));
    signal.throwIfAborted();
    if (!processed || processed.creditsCharged === null) {
      throw new Error("Failed to process Data Search usage event");
    }
    if (processed.billingError !== null) {
      throw new Error(
        `Failed to bill Data Search usage event: ${processed.billingError}`,
      );
    }
  },
);
