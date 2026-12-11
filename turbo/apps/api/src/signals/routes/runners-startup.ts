import { command } from "ccstate";
import { runnersRunStartupContract } from "@okouai/api-contracts/contracts/runner-startup";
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
  // The first actual resource is immutable; identical replay remains successful.
  const ownedActive = and(
    eq(activeAgentRuns.runId, runId),
    eq(activeAgentRuns.userId, auth.userId),
    eq(activeAgentRuns.orgId, auth.orgId),
  );
  // The active row alone decides the outcome.
  const [updated] = await set(writeDb$)
    .update(activeAgentRuns)
    .set({ sandboxStartupPath })
    .where(
      and(
        ownedActive,
        or(
          isNull(activeAgentRuns.sandboxStartupPath),
          eq(activeAgentRuns.sandboxStartupPath, sandboxStartupPath),
        ),
      ),
    )
    .returning({ id: activeAgentRuns.runId });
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
