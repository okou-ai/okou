import { createHmac, timingSafeEqual } from "node:crypto";
import { okouApiWorkerPreviewJobRef } from "@okouai/core/platform-service-origin";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import {
  dataRouterBillingRuns,
  dataRouterRequests,
} from "@okouai/db/schema/data-router-request";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import { uuid } from "zod";
import { pgInt8ToSafeIntegerDecoder } from "../../lib/db-structured-result";
import { apiBackendUrl } from "../../lib/api-backend-url";
import { env } from "../../lib/env";
import { writeDb$ } from "../external/db";
import type { DataRouterUsageTarget } from "./data-router-usage.service";

const RECEIPT_NAMESPACE = "82d8b34f-74b5-4ce2-9f33-6319b4fe37ec";

/** Never hand a caller-provided callback URL to a supplier. */
export function dataRouterBillingTarget() {
  const backend = new URL(apiBackendUrl());
  if (backend.origin === "https://api.okou.ai") {
    return "production";
  }
  return backend.protocol === "https:"
    ? okouApiWorkerPreviewJobRef(backend.hostname)
    : null;
}

/** Called only for a verified, active firewall claim, before a paid request. */
export const bindDataRouterBilling$ = command(
  async (
    { set },
    owner: DataRouterUsageTarget,
    negotiate: boolean,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    // Runs predating this table may already have legacy registrations.
    // First writer wins even if two firewall requests arrive concurrently.
    await db
      .insert(dataRouterBillingRuns)
      .values({
        ...owner,
        billingRef: negotiate
          ? sql`CASE WHEN EXISTS (
            SELECT 1 FROM ${dataRouterRequests}
            WHERE ${dataRouterRequests.runId} = ${owner.runId}
          ) THEN NULL ELSE gen_random_uuid() END`
          : null,
      })
      .onConflictDoNothing({
        target: dataRouterBillingRuns.runId,
      });
    signal.throwIfAborted();
    const [binding] = await db
      .select({
        ref: dataRouterBillingRuns.billingRef,
        credits:
          sql`coalesce(sum(${dataRouterRequests.credits}), 0)::bigint`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
      })
      .from(dataRouterBillingRuns)
      .leftJoin(
        dataRouterRequests,
        eq(dataRouterRequests.runId, dataRouterBillingRuns.runId),
      )
      .where(
        and(
          eq(dataRouterBillingRuns.runId, owner.runId),
          eq(dataRouterBillingRuns.orgId, owner.orgId),
          eq(dataRouterBillingRuns.userId, owner.userId),
        ),
      )
      .groupBy(dataRouterBillingRuns.runId);
    signal.throwIfAborted();
    if (!binding) {
      throw new Error("Invalid Data Router billing binding");
    }
    return binding;
  },
);

function verifyReceipt(receipt: string) {
  const token = env("OKOU_DATA_TOKEN");
  if (!token) {
    return null;
  }
  const parts = receipt.split(".");
  const [version, target, billingRef, requestId, amount, supplied] = parts;
  if (
    parts.length !== 6 ||
    version !== "v1" ||
    !billingRef ||
    !requestId ||
    !amount ||
    !supplied
  ) {
    return null;
  }
  const payload = parts.slice(0, 5).join(".");
  const expected = createHmac("sha256", token)
    .update(`okou-data-receipt:${payload}`)
    .digest("base64url");
  const candidate = Buffer.from(supplied);
  if (
    candidate.length !== expected.length ||
    !timingSafeEqual(candidate, Buffer.from(expected)) ||
    target !== dataRouterBillingTarget() ||
    !uuid().safeParse(billingRef).success ||
    !uuid().safeParse(requestId).success
  ) {
    return null;
  }
  if (amount === "pending") {
    return { billingRef, requestId, credits: null };
  }
  const credits = Number(amount);
  if (
    !Number.isSafeInteger(credits) ||
    credits < 0 ||
    String(credits) !== amount
  ) {
    return null;
  }
  return { billingRef, requestId, credits };
}

/** The same signed receipt can arrive via MITM, cron, or a repeated status read. */
export const acceptDataRouterReceipt$ = command(
  async (
    { set },
    encoded: string,
    runId: string | undefined,
    signal: AbortSignal,
  ) => {
    const receipt = verifyReceipt(encoded);
    if (!receipt) {
      return "unauthorized" as const;
    }
    const { billingRef, requestId, credits } = receipt;
    const db = set(writeDb$);
    const [owner] = await db
      .select()
      .from(dataRouterBillingRuns)
      .where(eq(dataRouterBillingRuns.billingRef, billingRef));
    signal.throwIfAborted();
    if (!owner || (runId !== undefined && owner.runId !== runId)) {
      return "unauthorized" as const;
    }

    // Only the first final receipt may publish a debit. A conflict on the
    // financial event itself must abort the entire statement. Do not use
    // usage_event existence as proof after compaction.
    const key = uuidv5(`data-router:${requestId}`, RECEIPT_NAMESPACE);
    await db.execute(sql`
      WITH accepted AS (
        INSERT INTO ${dataRouterRequests} AS previous
          (request_id, billing_ref, run_id, org_id, user_id, credits)
        VALUES (${requestId}, ${billingRef}, ${owner.runId}, ${owner.orgId}, ${owner.userId}, ${credits})
        ON CONFLICT (request_id) DO UPDATE SET credits = EXCLUDED.credits
        WHERE previous.billing_ref = EXCLUDED.billing_ref
          AND previous.credits IS NULL AND EXCLUDED.credits IS NOT NULL
        RETURNING run_id, org_id, user_id, credits
      )
      INSERT INTO ${usageEvent}
        (idempotency_key, run_id, org_id, user_id, thread_id, kind, provider, category, quantity)
      SELECT ${key}::uuid, run_id, org_id, user_id, ${owner.threadId}::uuid,
             'data-search', 'data-router', 'credits', credits
      FROM accepted WHERE credits > 0
    `);
    signal.throwIfAborted();
    const [saved] = await db
      .select({ credits: dataRouterRequests.credits })
      .from(dataRouterRequests)
      .where(
        and(
          eq(dataRouterRequests.requestId, requestId),
          eq(dataRouterRequests.billingRef, billingRef),
        ),
      );
    signal.throwIfAborted();
    // Never let pending overwrite final. Reject a supplier changing the charge.
    if (!saved || (credits !== null && credits !== saved.credits)) {
      return "conflict" as const;
    }
    return "accepted" as const;
  },
);
