import { usageEvent } from "@okouai/db/runtime/usage-event";
import { xResourceReads } from "@okouai/db/schema/x-resource-usage";
import { command } from "ccstate";
import { settle } from "../utils";
import type { SandboxAuth } from "../../types/auth";
import { writeDb$, type Db } from "../external/db";
import { xResourceClockQuery } from "./x-resource-usage-lifecycle";
import {
  type UsageBody,
  XResourceUsageError,
  orderedUsageSources,
  checkObservationTimes,
  xUsageActiveRunQuery,
  xUsageClaimedRunQuery,
  billableXUsage,
  usageSourceRetryQuery,
  checkUsageSourceRetries,
  xUsageResourceClaims,
  resourceUsagePublicationSql,
} from "./x-resource-usage-values";

type XUsageTx = Parameters<Parameters<Db["transaction"]>[0]>[0];

/**
 * Plain reads, no explicit row lock. Admission re-reads the Run with the
 * database clock before its final check, so a terminal event committed during
 * the transaction narrows the admitted window; one that commits later is
 * serially after this admission (every observation is at or before that clock
 * sample). `usage_event.run_id` has no foreign key: a Run whose active row and
 * claimed input are both gone is reported as 404 by this re-read.
 */
async function readXUsageRun(
  tx: XUsageTx,
  owner: {
    readonly orgId: string;
    readonly userId: string;
    readonly runId: string;
  },
) {
  const [active] = await tx.select().from(xUsageActiveRunQuery(owner));
  if (active) {
    return active;
  }
  const [claimed] = await tx.select().from(xUsageClaimedRunQuery(owner));
  if (!claimed) {
    throw new XResourceUsageError(404, "Run not found");
  }
  return claimed;
}

/** Complete batch ownership precedes resource claims; publication is one finite SQL commit. */
export const ingestXResourceUsage$ = command(
  async (
    { set },
    body: UsageBody,
    auth: SandboxAuth,
    signal: AbortSignal,
  ): Promise<void> => {
    const events = orderedUsageSources(body.events);
    const actor = { orgId: auth.orgId, userId: auth.userId, runId: body.runId };
    const db = set(writeDb$);
    const outcome = await settle(
      // eslint-disable-next-line api/no-db-transaction -- Billing atomicity: ordered source reservations, global resource claims, and billable winner quantities must commit or roll back together; single-statement alternative: one snapshot cannot read committed conflict receipts or fresh Run completion after native waits, so later READ COMMITTED clock and Run checks must reject the whole batch without leaving claims or placeholders.
      db.transaction(
        async (tx) => {
          const run = await readXUsageRun(tx, actor);
          const [before] = await tx.select().from(xResourceClockQuery());
          checkObservationTimes(before?.at, events, run);
          signal.throwIfAborted();
          const billable = billableXUsage(events, auth.modelBillable);
          if (billable.length === 0) {
            return;
          }
          const threadId = auth.threadId ?? run.threadId ?? null;
          // Reserve all ordered source identities before any shared resource identity.
          const inserted = await tx
            .insert(usageEvent)
            .values(
              billable.map((event) => {
                return {
                  orgId: auth.orgId,
                  userId: auth.userId,
                  runId: body.runId,
                  threadId,
                  kind: event.kind,
                  provider: event.provider,
                  category: event.category,
                  idempotencyKey: event.idempotencyKey,
                  quantity: 0,
                };
              }),
            )
            .onConflictDoNothing({ target: usageEvent.idempotencyKey })
            .returning({ source: usageEvent.idempotencyKey });
          const owned = new Set(
            inserted.map((row) => {
              return row.source;
            }),
          );
          const retries = billable.filter((event) => {
            return !owned.has(event.idempotencyKey);
          });
          if (retries.length > 0) {
            const prior = await tx.select().from(
              usageSourceRetryQuery(
                retries.map((event) => {
                  return event.idempotencyKey;
                }),
              ),
            );
            checkUsageSourceRetries(prior, retries, actor);
          }
          const [reservedAt] = await tx.select().from(xResourceClockQuery());
          checkObservationTimes(reservedAt?.at, events, run);
          const claims = xUsageResourceClaims(billable, owned);
          const reads =
            claims.ordered.length === 0
              ? []
              : await tx
                  .insert(xResourceReads)
                  .values(claims.ordered)
                  .onConflictDoNothing()
                  .returning();
          // A wait across midnight rolls source reservations and resource claims
          // back together. The Run is re-read after the clock sample so a
          // completion committed during this transaction is enforced here.
          const [claimedAt] = await tx.select().from(xResourceClockQuery());
          const current = await readXUsageRun(tx, actor);
          checkObservationTimes(claimedAt?.at, events, current);
          // Zero results keep resource claims but no usage receipt, matching existing replay semantics.
          await tx.execute(resourceUsagePublicationSql(claims, reads));
          signal.throwIfAborted();
        },
        { isolationLevel: "read committed" },
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!outcome.ok) {
      throw outcome.error;
    }
  },
);
