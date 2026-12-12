import { command } from "ccstate";
import { and, eq, gt, lte } from "drizzle-orm";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import { sandboxNodes as nodes } from "@okouai/db/schema/sandbox-node";
import { notFound } from "../../lib/error";
import { now } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { nodeTicketPublicKeys } from "../services/node-ticket";
import { createHostPipeGrant, pipeRelayUrl } from "../services/pipe-grant";

const LEASE_SECONDS = 60;
const offerBody$ = bodyResultOf(nodeTunnelContract.offerSandbox);
const releaseBody$ = bodyResultOf(nodeTunnelContract.releaseSandbox);
const unavailable = () => {
  return notFound("No matching published Sandbox service");
};
const occupied = {
  status: 409,
  body: {
    error: {
      code: "SANDBOX_NODE_BUSY",
      message:
        "This Sandbox already has a publisher or the previous lease expired.",
    },
  },
} as const;

function ownedRun(auth: { orgId: string; userId: string }, runId: string) {
  return and(
    eq(runs.runId, runId),
    eq(runs.orgId, auth.orgId),
    eq(runs.userId, auth.userId),
    eq(runs.status, "running"),
  );
}

// Sandbox publishes an outbound, single-use relay instead of receiving device
// wakes. Only the current Runner assignment may replace its waiting relay.
const offer$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const body = await get(offerBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (auth.tokenType !== "agent" || !auth.runId) {
    return unavailable();
  }
  const { nodeId, targets, previousPipeId } = body.data;
  const db = set(writeDb$);
  const runId = auth.runId;
  const [assignment] = await db
    .select({
      runnerId: runs.runnerId,
      generation: runs.runnerHeartbeatGeneration,
    })
    .from(runs)
    .where(ownedRun(auth, runId));
  signal.throwIfAborted();
  if (!assignment?.runnerId || assignment.generation === null) {
    return unavailable();
  }
  const grant = createHostPipeGrant({
    orgId: auth.orgId,
    userId: auth.userId,
  });
  const { pipeId, port, sub, hostSig, exp } = grant;
  const instant = now();
  const values = {
    nodeId,
    runnerId: assignment.runnerId,
    runnerGeneration: assignment.generation,
    targets,
    pipeId,
    pipeExp: exp,
    // Keep older API instances from handing this relay to a user during rollout.
    claimed: true,
    leaseUntil: new Date(instant + LEASE_SECONDS * 1000),
  };
  const result = previousPipeId
    ? await db
        .update(nodes)
        .set(values)
        .where(
          and(
            eq(nodes.runId, runId),
            eq(nodes.nodeId, nodeId),
            eq(nodes.pipeId, previousPipeId),
            eq(nodes.runnerId, assignment.runnerId),
            eq(nodes.runnerGeneration, assignment.generation),
            gt(nodes.leaseUntil, new Date(instant)),
          ),
        )
        .returning({ id: nodes.nodeId })
    : await db
        .insert(nodes)
        .values({ ...values, runId })
        .onConflictDoUpdate({
          target: nodes.runId,
          set: values,
          setWhere: lte(nodes.leaseUntil, new Date(instant)),
        })
        .returning({ id: nodes.nodeId });
  signal.throwIfAborted();
  if (!result.length) {
    return occupied;
  }
  return {
    status: 200 as const,
    body: {
      runId,
      nodeId,
      leaseSeconds: LEASE_SECONDS,
      keys: nodeTicketPublicKeys(),
      grant: {
        mode: "tunnel" as const,
        pipeId,
        port,
        sub,
        hostSig,
        exp,
        relayUrl: pipeRelayUrl(),
      },
    },
  };
});

const release$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const body = await get(releaseBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (auth.tokenType !== "agent" || !auth.runId) {
    return unavailable();
  }
  await set(writeDb$)
    .delete(nodes)
    .where(
      and(eq(nodes.runId, auth.runId), eq(nodes.nodeId, body.data.nodeId)),
    );
  signal.throwIfAborted();
  return { status: 200 as const, body: { ok: true as const } };
});

const hostAuth = {
  requireOrganization: true,
  accept: ["agent"],
  requiredCapability: "sandbox-node:publish",
} as const;
export const sandboxNodeRoutes: readonly RouteEntry[] = [
  {
    route: nodeTunnelContract.offerSandbox,
    handler: authRoute(hostAuth, offer$),
  },
  {
    route: nodeTunnelContract.releaseSandbox,
    handler: authRoute(hostAuth, release$),
  },
];
