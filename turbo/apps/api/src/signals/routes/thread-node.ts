import { command, computed } from "ccstate";
import { union } from "zod";
import { CLIENT_VERSION_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { deviceNodeContract } from "@okouai/api-contracts/contracts/computer-use";
import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import {
  and,
  eq,
  exists,
  inArray,
  isNotNull,
  isNull,
  ne,
  sql,
} from "drizzle-orm";
import {
  type ThreadNodeConnectRequest,
  type ThreadNodeTransport,
  threadNodeBrowserConnectSchema,
  threadNodeContract,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import {
  desktopHostUpgradeMinimum,
  desktopMinimumSupportedVersion,
} from "../../lib/desktop-compatibility";
import {
  badRequest,
  badRequestMessage,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { now } from "../../lib/time";
import type { NodeAssignment } from "../../types/auth";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import {
  request$,
  type SandboxRelayState,
  setResHeader$,
  setSandboxRelayLog$,
} from "../context/hono";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
  createNodePresenceToken$,
  requestThreadNodeRelay$,
  threadNodePresenceEpoch$,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  resolveIrohRelaySession$,
  verifyIrohTransportRegistration,
} from "../services/iroh-transport";
import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import { sandboxNodeSources } from "../services/run-execution-defaults";
import { settle } from "../utils";
import {
  desktopGenerationStop,
  deviceHostHandlers,
  deviceHostRouteContracts,
} from "./computer-use-session-hosts";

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

function sandboxRelayFields(
  transport: ThreadNodeTransport,
  regions: Record<string, string>,
): SandboxRelayState {
  const index = transport.relayStatus?.connectedIndex;
  if (index === undefined) {
    return { relay_state: "unreported" };
  }
  if (index === null) {
    return { relay_state: "none_connected" };
  }
  // The index refers to the verified request before URL deduplication.
  // Only log a label from the authorized directory, never a reported host.
  const url = transport.relayUrls[index];
  const region = url && regions[new URL(url).host];
  return typeof region === "string"
    ? { relay_state: "connected", relay_region: region }
    : { relay_state: "unmapped" };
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
    const [registered] = await set(writeDb$)
      .update(runs)
      .set({ irohTransport: transport })
      .where(
        and(
          dispatch.predicate,
          operation === "state"
            ? matchesEndpoint(transport.endpointId)
            : isNull(runs.irohTransport),
        ),
      )
      .returning({ runId: runs.runId });
    signal.throwIfAborted();
    if (!registered) {
      return missing;
    }
    if (operation === "state") {
      set(
        setSandboxRelayLog$,
        dispatch.runId,
        sandboxRelayFields(body.data.irohTransport, relay.relayRegions),
      );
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
        relayOnDemand: true as const,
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

function threadGrant(
  target: ThreadNodeConnectRequest["target"],
  epoch: string,
  direct: boolean,
) {
  switch (target) {
    case "svc:fs":
    case "svc:exec": {
      return { service: "control", scope: [target] } as const;
    }
    case "svc:network": {
      return {
        service: "network",
        scope: ["tcp"],
        directLoopback: direct ? true : undefined,
      } as const;
    }
    case "svc:agent":
    case "svc:agent:context": {
      return { epoch, scope: [target] } as const;
    }
  }
}

export const connectThreadNode$ = command(
  async (
    { get, set },
    request: ThreadNodeConnectRequest,
    direct: boolean,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const dispatch = get(dispatch$);
    const browser = auth.tokenType === "session";
    if (
      browser
        ? !threadNodeBrowserConnectSchema.safeParse(request).success
        : !dispatch || auth.tokenType !== "agent"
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
    const channelName = channel(node.runId, endpointId, {
      runnerId: node.runnerId,
      heartbeatGeneration: node.generation,
    });
    const epoch = await set(
      threadNodePresenceEpoch$,
      channelName,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!epoch) {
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
    // Runs register just the signed identity. Until the first state update,
    // dialers use the authorized directory while the host comes online.
    const relayWakeRequested =
      relayUrls.length === 0 && directAddrs.length === 0;
    if (relayWakeRequested) {
      const { ok: published } = await settle(
        set(requestThreadNodeRelay$, channelName, signal),
        signal,
      );
      set(setSandboxRelayLog$, node.runId, { relay_wake_published: published });
      if (!published) {
        return providerUnavailable("Node wake is temporarily unavailable");
      }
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
      ...threadGrant(request.target, epoch, direct),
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
          ...(browser ? { publicationEpoch: epoch, relayWakeRequested } : {}),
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
  agentAccess: "sandbox-node:publish",
} as const;
const threadHostHandlers: Readonly<typeof deviceHostHandlers> = {
  register: authRoute(hostAuth, registration("register")),
  state: authRoute(hostAuth, registration("state")),
  unregister: authRoute(hostAuth, unregister$),
  realtimeToken: authRoute(hostAuth, realtimeToken$),
};

function hostRoute(operation: keyof typeof threadHostHandlers): RouteEntry {
  const device = deviceHostRouteContracts[operation];
  const thread = threadNodeContract[operation];
  const strictBodySchema = union([
    thread.body,
    deviceNodeContract[operation].body,
  ]);
  const bodySchema = union([thread.body, device.body]);
  const route = {
    ...thread,
    body:
      operation === "unregister"
        ? bodySchema.or(desktopGenerationStop.body)
        : bodySchema,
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
      if ("connectionGeneration" in body.data) {
        if (desktopHostUpgradeMinimum(get(request$).raw.headers) === null) {
          return badRequestMessage("A registered endpoint ID is required");
        }
        return set(desktopGenerationStop.handler, signal);
      }
      if ("hostId" in body.data && body.data.endpointId === undefined) {
        const request = get(request$);
        const { headers } = request.raw;
        // Some old Desktop hosts report their version only in the state body.
        const oldDesktop =
          desktopHostUpgradeMinimum(headers) !== null ||
          (!headers.has(CLIENT_VERSION_HEADER) &&
            "appVersion" in body.data &&
            (body.data.hostKind ?? "desktop") === "desktop" &&
            hasComputerUpdate(
              body.data.appVersion,
              desktopMinimumSupportedVersion(),
            ));
        if (!oldDesktop) {
          const strict = strictBodySchema.safeParse(
            await request.json<unknown>(),
          );
          signal.throwIfAborted();
          if (!strict.success) {
            return badRequest(
              strict.error.issues[0] ?? {
                path: [],
                message: "Invalid input",
              },
            );
          }
        }
      }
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
