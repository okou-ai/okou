import { runDataRouterRequestContract } from "@okouai/api-contracts/contracts/data-router";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  dataRouterBillingRuns,
  dataRouterRequests,
} from "@okouai/db/schema/data-router-request";
import { and, eq } from "drizzle-orm";
import { command } from "ccstate";
import { conflict, notFound } from "../../lib/error";
import { authorization$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

const body$ = bodyResultOf(runDataRouterRequestContract.register);
const register$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const auth = getSandboxAuthForRun(body.data.runId, get(authorization$));
  if (!auth) {
    return unauthorizedRunMismatch;
  }
  const db = set(writeDb$);
  const [run] = await db
    .select({
      id: activeAgentRuns.runId,
      billingRef: dataRouterBillingRuns.billingRef,
    })
    .from(activeAgentRuns)
    .leftJoin(
      dataRouterBillingRuns,
      eq(dataRouterBillingRuns.runId, activeAgentRuns.runId),
    )
    .where(
      and(
        eq(activeAgentRuns.runId, auth.runId),
        eq(activeAgentRuns.userId, auth.userId),
        eq(activeAgentRuns.orgId, auth.orgId),
        eq(activeAgentRuns.status, "running"),
      ),
    );
  signal.throwIfAborted();
  if (!run) {
    return notFound("Active Run not found");
  }
  if (run.billingRef) {
    return conflict("This Run requires signed Data Router receipts");
  }
  const registered = await db
    .insert(dataRouterRequests)
    .values({
      requestId: body.data.requestId,
      runId: run.id,
      orgId: auth.orgId,
      userId: auth.userId,
    })
    .onConflictDoNothing();
  signal.throwIfAborted();
  if (!registered.rowCount) {
    return conflict("Data Router request already registered");
  }
  return { status: 200 as const, body: { success: true as const } };
});

export const webhooksAgentDataRequestRoutes: readonly RouteEntry[] = [
  { route: runDataRouterRequestContract.register, handler: register$ },
];
