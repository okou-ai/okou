import { command, computed } from "ccstate";
import { union } from "zod";
import { deviceNodeContract } from "@okouai/api-contracts/contracts/computer-use";
import {
  and,
  eq,
  exists,
  inArray,
  isNotNull,
  isNull,
  ne,
  or,
  sql,
} from "drizzle-orm";
import {
  type ThreadNodeConnectRequest,
  threadNodeBrowserConnectSchema,
  threadNodeContract,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import { notFound } from "../../lib/error";
import { now } from "../../lib/time";
import type { NodeAssignment } from "../../types/auth";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
  createNodePresenceToken$,
  threadNodePresence$,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  resolveIrohRelaySession$,
  verifyIrohTransportRegistration,
} from "../services/iroh-transport";
import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import { sandboxNodeSources } from "../services/run-execution-defaults";
import { deviceHostHandlers } from "./computer-use-session-hosts";

const missing = notFound("No matching Thread node");
const invalidSandboxIroh = {
  status: 400,
  body: {
    error: {
      code: "INVALID_IROH_TRANSPORT",
      message: "Invalid iroh sandbox endpoint proof or untrusted relay URL.",
    },
  },
} as const;

const irohRelayUnavailable = {
  status: 503,
  body: {
    error: {
      code: "IROH_RELAY_UNAVAILABLE",
      message:
        "Unable to resolve Okou iroh relays or issue a relay auth token.",
    },
  },
} as const;

function ownedRun(auth: { orgId: string; userId: string }, threadId: string) {
  return and(
    eq(runs.chatThreadId, threadId),
    eq(runs.orgId, auth.orgId),
    eq(runs.userId, auth.userId),
    eq(runs.status, "running"),
    inArray(runs.triggerSource, [...sandboxNodeSources]),
    isNotNull(runs.runnerId),
    isNotNull(runs.runnerHeartbeatGeneration),
  );
}

// The token carries the dispatch receipt. Never infer the caller's assignment
// from a later read of the Run, which could already have another owner.
const dispatch$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (
    auth.tokenType !== "agent" ||
    !auth.nodeAssignment ||
    !auth.chatThreadId
  ) {
    return null;
  }
  const { runId, chatThreadId: threadId, nodeAssignment } = auth;
  return {
    runId,
    threadId,
    nodeAssignment,
    proofBinding: `thread:${threadId}:${runId}:${nodeAssignment.runnerId}:${nodeAssignment.heartbeatGeneration}`,
    predicate: and(
      ownedRun(auth, threadId),
      eq(runs.runId, runId),
      eq(runs.runnerId, nodeAssignment.runnerId),
      eq(runs.runnerHeartbeatGeneration, nodeAssignment.heartbeatGeneration),
    ),
  };
});

function channel(
  runId: string,
  endpointId: string,
  assignment: NodeAssignment,
) {
  return `thread-node:${runId}:${assignment.runnerId}:${assignment.heartbeatGeneration}:${endpointId}`;
}

function matchesEndpoint(endpointId: string) {
  return sql`${runs.irohTransport} ->> 'endpointId' = ${endpointId}`;
}

function registration(operation: "register" | "state") {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const dispatch = get(dispatch$);
    if (!dispatch) {
      return missing;
    }
    signal.throwIfAborted();
    const body = await get(bodyResultOf(threadNodeContract[operation]));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const transport = verifyIrohTransportRegistration(
      body.data.irohTransport,
      dispatch.proofBinding,
      Math.floor(now() / 1000),
    );
    if (!transport) {
      return invalidSandboxIroh;
    }
    const { orgId, userId } = get(organizationAuthContext$);
    const relay = await set(
      resolveIrohRelaySession$,
      { orgId, userId, targetRelayUrls: transport.relayUrls },
      signal,
    );
    signal.throwIfAborted();
    if (!relay) {
      return irohRelayUnavailable;
    }
    // Refreshing the same endpoint is safe. A replacement requires an exact
    // withdrawal or an assignment change, both of which clear the old binding.
    const [registered] = await set(writeDb$)
      .update(runs)
      .set({ irohTransport: transport })
      .where(
        and(
          dispatch.predicate,
          operation === "state"
            ? matchesEndpoint(transport.endpointId)
            : or(
                isNull(runs.irohTransport),
                matchesEndpoint(transport.endpointId),
              ),
        ),
      )
      .returning({ runId: runs.runId });
    signal.throwIfAborted();
    if (!registered) {
      return missing;
    }
    return {
      status: 200 as const,
      body: {
        runId: dispatch.runId,
        nodeId: dispatch.threadId,
        v3Channel: channel(
          dispatch.runId,
          transport.endpointId,
          dispatch.nodeAssignment,
        ),
        subject: `${orgId}:${userId}`,
        keys: nodeTicketPublicKeys(),
        irohRelays: [...relay.relayUrls],
        irohRelayToken: relay.relayToken,
      },
    };
  });
}

const unregister$ = command(async ({ get, set }, signal: AbortSignal) => {
  const dispatch = get(dispatch$);
  if (!dispatch) {
    return missing;
  }
  signal.throwIfAborted();
  const body = await get(bodyResultOf(threadNodeContract.unregister));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  await set(writeDb$)
    .update(runs)
    .set({ irohTransport: null })
    .where(and(dispatch.predicate, matchesEndpoint(body.data.endpointId)));
  signal.throwIfAborted();
  return { status: 200 as const, body: { ok: true as const } };
});

const realtimeToken$ = command(async ({ get, set }, signal: AbortSignal) => {
  const dispatch = get(dispatch$);
  if (!dispatch) {
    return missing;
  }
  signal.throwIfAborted();
  const body = await get(bodyResultOf(threadNodeContract.realtimeToken));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { endpointId } = body.data;
  const [registered] = await get(db$)
    .select({ runId: runs.runId })
    .from(runs)
    .where(and(dispatch.predicate, matchesEndpoint(endpointId)));
  signal.throwIfAborted();
  if (!registered) {
    return missing;
  }
  const token = await set(
    createNodePresenceToken$,
    channel(dispatch.runId, endpointId, dispatch.nodeAssignment),
    get(organizationAuthContext$).userId,
    signal,
  );
  signal.throwIfAborted();
  return { status: 200 as const, body: token };
});

export const connectThreadNode$ = command(
  async (
    { get, set },
    request: ThreadNodeConnectRequest,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const dispatch = get(dispatch$);
    const browser = auth.tokenType === "session";
    if (
      browser
        ? !threadNodeBrowserConnectSchema.safeParse(request).success
        : !dispatch ||
          auth.tokenType !== "agent" ||
          (request.target !== "svc:network" &&
            !request.target.startsWith("tcp://") &&
            !auth.capabilities.includes("chat-event:write"))
    ) {
      return missing;
    }
    const db = get(db$);
    const threadId = request.threadId.toLowerCase();
    const eligible = and(
      ownedRun(auth, threadId),
      isNotNull(runs.irohTransport),
      dispatch
        ? and(
            ne(runs.runId, dispatch.runId),
            exists(
              db
                .select({ id: runs.runId })
                .from(runs)
                .where(dispatch.predicate),
            ),
          )
        : undefined,
    );
    const [node] = await db
      .select({
        runId: runs.runId,
        transport: runs.irohTransport,
        runnerId: runs.runnerId,
        generation: runs.runnerHeartbeatGeneration,
      })
      .from(runs)
      .where(eligible);
    signal.throwIfAborted();
    if (!node?.transport || !node.runnerId || node.generation === null) {
      return missing;
    }
    const { endpointId, relayUrls, directAddrs } = node.transport;
    const presence = await set(
      threadNodePresence$,
      channel(node.runId, endpointId, {
        runnerId: node.runnerId,
        heartbeatGeneration: node.generation,
      }),
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!presence) {
      return missing;
    }
    const network = request.target === "svc:network";
    if (network && !presence.network) {
      return missing;
    }
    const { orgId, userId } = auth;
    const relay = await set(
      resolveIrohRelaySession$,
      { orgId, userId, targetRelayUrls: relayUrls },
      signal,
    );
    signal.throwIfAborted();
    if (!relay) {
      return irohRelayUnavailable;
    }
    // Presence and relay I/O may outlive either Run. Pin the original instance
    // and recheck both sides immediately before signing.
    const [current] = await db
      .select({ runId: runs.runId })
      .from(runs)
      .where(
        and(
          eligible,
          eq(runs.runId, node.runId),
          eq(runs.runnerId, node.runnerId),
          eq(runs.runnerHeartbeatGeneration, node.generation),
          matchesEndpoint(endpointId),
        ),
      );
    signal.throwIfAborted();
    if (!current) {
      return missing;
    }
    const ticket = signNodeTicket({
      nodeId: threadId,
      runId: node.runId,
      orgId,
      userId,
      endpointId,
      ...(network
        ? ({ service: "network", scope: ["tcp"] } as const)
        : ({ epoch: presence.epoch, scope: [request.target] } as const)),
      maxTtlSeconds: 60,
    });
    return {
      status: 200 as const,
      body: {
        ...ticket,
        target: {
          nodeId: threadId,
          runId: node.runId,
          endpointId,
          relayUrls: [...relay.relayUrls],
          relayToken: relay.relayToken,
          relayRegions: relay.relayRegions,
          directAddrs: [...directAddrs],
        },
      },
    };
  },
);

const hostAuth = {
  requireOrganization: true,
  accept: ["agent"],
  requiredCapability: "sandbox-node:publish",
} as const;
const threadHostHandlers: Readonly<typeof deviceHostHandlers> = {
  register: authRoute(hostAuth, registration("register")),
  state: authRoute(hostAuth, registration("state")),
  unregister: authRoute(hostAuth, unregister$),
  realtimeToken: authRoute(hostAuth, realtimeToken$),
};

function hostRoute(operation: keyof typeof threadHostHandlers): RouteEntry {
  const device = deviceNodeContract[operation];
  const thread = threadNodeContract[operation];
  const route = {
    ...thread,
    body: union([thread.body, device.body]),
    responses: {
      ...device.responses,
      ...thread.responses,
      // The narrower device stop response includes hostId. Parse it before
      // the Thread acknowledgement, which would strip that field.
      200: union([device.responses[200], thread.responses[200]]),
    },
  };
  const body$ = bodyResultOf(route);
  return {
    route,
    handler: command(async ({ get, set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      const body = await get(body$);
      signal.throwIfAborted();
      if (!body.ok) {
        return body.response;
      }
      // Strict, disjoint schemas select the required verifier. Never retry
      // with another credential type if authentication fails.
      const deviceBody = "hostId" in body.data || "installationId" in body.data;
      return deviceBody
        ? set(deviceHostHandlers[operation], signal)
        : set(threadHostHandlers[operation], signal);
    }),
  };
}

export const threadNodeRoutes: readonly RouteEntry[] = [
  hostRoute("register"),
  hostRoute("state"),
  hostRoute("unregister"),
  hostRoute("realtimeToken"),
];
