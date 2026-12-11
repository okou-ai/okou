import { command } from "ccstate";
import { runnersRunStartupContract } from "@okouai/api-contracts/contracts/runner-startup";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, count, eq, gte, isNull, or, sql } from "drizzle-orm";

import { conflict, notFound } from "../../lib/error";
import { authorization$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

const startupBody$ = bodyResultOf(runnersRunStartupContract.setStartup);
const setStartup$ = command(async ({ get, set }, signal: AbortSignal) => {
  const bodyResult = await get(startupBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const { runId } = get(pathParamsOf(runnersRunStartupContract.setStartup));
  const auth = getSandboxAuthForRun(runId, get(authorization$));
  if (!auth) {
    return unauthorizedRunMismatch;
  }

  const { sandboxStartupPath } = bodyResult.data;
  // The first actual resource is immutable; identical replay remains successful.
  const db = set(writeDb$);
  const updatedRun = db.$with("startup_updated_run").as(
    db
      .update(agentRuns)
      .set({ sandboxStartupPath })
      .where(
        and(
          eq(agentRuns.id, runId),
          eq(agentRuns.userId, auth.userId),
          eq(agentRuns.orgId, auth.orgId),
          or(
            isNull(agentRuns.sandboxStartupPath),
            eq(agentRuns.sandboxStartupPath, sandboxStartupPath),
          ),
        ),
      )
      .returning({ id: agentRuns.id }),
  );
  const ownedActive = and(
    eq(activeAgentRuns.runId, runId),
    eq(activeAgentRuns.userId, auth.userId),
    eq(activeAgentRuns.orgId, auth.orgId),
  );
  // The Run dual-write keeps the existing Run -> active lock order; the active
  // row alone decides the outcome.
  const updatedActive = db.$with("startup_updated_active").as(
    db
      .update(activeAgentRuns)
      .set({ sandboxStartupPath })
      .where(
        and(
          ownedActive,
          or(
            isNull(activeAgentRuns.sandboxStartupPath),
            eq(activeAgentRuns.sandboxStartupPath, sandboxStartupPath),
          ),
          gte(sql`(SELECT ${count()} FROM startup_updated_run)`, 0),
        ),
      )
      .returning({ runId: activeAgentRuns.runId }),
  );
  const [updated] = await db
    .with(updatedRun, updatedActive)
    .select({ id: updatedActive.runId })
    .from(updatedActive);
  signal.throwIfAborted();
  if (updated) {
    return { status: 204 as const, body: undefined };
  }

  const [run] = await get(db$)
    .select({ id: activeAgentRuns.runId })
    .from(activeAgentRuns)
    .where(ownedActive)
    .limit(1);
  signal.throwIfAborted();
  return run
    ? conflict("Sandbox startup path is already recorded")
    : notFound("Agent run not found");
});

export const runnersStartupRoutes: readonly RouteEntry[] = [
  { route: runnersRunStartupContract.setStartup, handler: setStartup$ },
];
