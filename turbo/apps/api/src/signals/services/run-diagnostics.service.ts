import { RUN_DIAGNOSTICS_RETENTION_MS } from "@okouai/api-contracts/validators/run-diagnostics";
import { runDiagnostics } from "@okouai/db/schema/run-diagnostic";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq, gt, inArray, lte } from "drizzle-orm";
import { now } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
export const readDiagnostics$ = command(
  async (
    { get },
    args: { orgId: string; userId: string; threadId: string; runIds: string[] },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const runs = await get(db$)
      .select({
        runId: runDiagnostics.runId,
        diagnostics: runDiagnostics.payload,
      })
      .from(runDiagnostics)
      .innerJoin(chatThreads, eq(chatThreads.id, runDiagnostics.threadId))
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatThreads.userId, args.userId),
          inArray(runDiagnostics.runId, args.runIds),
          gt(
            runDiagnostics.completedAt,
            new Date(now() - RUN_DIAGNOSTICS_RETENTION_MS),
          ),
        ),
      );
    signal.throwIfAborted();
    return { runs };
  },
);

export const cleanDiagnostics$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const cutoff = new Date(now() - RUN_DIAGNOSTICS_RETENTION_MS);
    while (!signal.aborted) {
      const batch = db
        .select({ id: runDiagnostics.runId })
        .from(runDiagnostics)
        .where(lte(runDiagnostics.completedAt, cutoff))
        .orderBy(runDiagnostics.completedAt, runDiagnostics.runId)
        .limit(1000);
      const removed = await db
        .delete(runDiagnostics)
        .where(inArray(runDiagnostics.runId, batch))
        .returning({ id: runDiagnostics.runId });
      signal.throwIfAborted();
      if (removed.length < 1000) {
        return;
      }
    }
  },
);
