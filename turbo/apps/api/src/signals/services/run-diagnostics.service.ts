import { RUN_DIAGNOSTICS_RETENTION_MS } from "@okouai/api-contracts/validators/run-diagnostics";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { runDiagnostics } from "@okouai/db/schema/run-diagnostic";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq, gt, inArray, lte } from "drizzle-orm";
import { now } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";

export const diagnosticsEnabled$ = command(
  async ({ set }, orgId: string, userId: string, signal: AbortSignal) => {
    const switches = await set(
      loadUserFeatureSwitchContext$,
      orgId,
      userId,
      signal,
    );
    signal.throwIfAborted();
    return (
      isFeatureEnabled(FeatureSwitchKey.LiveAgentContext, switches) &&
      isFeatureEnabled(FeatureSwitchKey.SandboxNode, switches)
    );
  },
);

export const readDiagnostics$ = command(
  async (
    { get, set },
    args: { orgId: string; userId: string; threadId: string; runIds: string[] },
    signal: AbortSignal,
  ) => {
    if (!(await set(diagnosticsEnabled$, args.orgId, args.userId, signal))) {
      return null;
    }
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
