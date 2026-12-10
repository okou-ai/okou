import { command } from "ccstate";
import { runnersRunStartupContract } from "@okouai/api-contracts/contracts/runner-startup";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq, isNull, or } from "drizzle-orm";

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
  const ownedRun = and(
    eq(agentRuns.id, runId),
    eq(agentRuns.userId, auth.userId),
    eq(agentRuns.orgId, auth.orgId),
  );
  // The first actual resource is immutable; identical replay remains successful.
  const db = set(writeDb$);
  const updatedRun = db.$with("startup_updated_run").as(
    db
      .update(agentRuns)
      .set({ sandboxStartupPath })
      .where(
        and(
          ownedRun,
          or(
            isNull(agentRuns.sandboxStartupPath),
            eq(agentRuns.sandboxStartupPath, sandboxStartupPath),
          ),
        ),
      )
      .returning({
        id: agentRuns.id,
        userId: agentRuns.userId,
        orgId: agentRuns.orgId,
      }),
  );
  const updatedActive = db.$with("startup_updated_active").as(
    db
      .update(activeAgentRuns)
      .set({ sandboxStartupPath })
      .from(updatedRun)
      .where(
        and(
          eq(activeAgentRuns.runId, updatedRun.id),
          eq(activeAgentRuns.userId, updatedRun.userId),
          eq(activeAgentRuns.orgId, updatedRun.orgId),
        ),
      )
      .returning({ runId: activeAgentRuns.runId }),
  );
  const [updated] = await db
    .with(updatedRun, updatedActive)
    .select({ id: updatedRun.id })
    .from(updatedRun)
    .leftJoin(updatedActive, eq(updatedActive.runId, updatedRun.id));
  signal.throwIfAborted();
  if (updated) {
    return { status: 204 as const, body: undefined };
  }

  const [run] = await get(db$)
    .select({ id: agentRuns.id })
    .from(agentRuns)
    .where(ownedRun)
    .limit(1);
  signal.throwIfAborted();
  return run
    ? conflict("Sandbox startup path is already recorded")
    : notFound("Agent run not found");
});

export const runnersStartupRoutes: readonly RouteEntry[] = [
  { route: runnersRunStartupContract.setStartup, handler: setStartup$ },
];
