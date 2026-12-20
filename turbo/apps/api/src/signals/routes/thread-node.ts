import { command, computed } from "ccstate";
import {
  and,
  eq,
  exists,
  gt,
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
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import { sandboxNodes } from "@okouai/db/schema/sandbox-node";
import { notFound } from "../../lib/error";
import { now } from "../../lib/time";
import type { NodeAssignment } from "../../types/auth";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { createNodePresenceToken, threadNodeEpoch } from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  resolveIrohRelaySession$,
  verifyIrohTransportRegistration,
} from "../services/iroh-transport";
import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import {
  invalidSandboxIroh,
  irohRelayUnavailable,
  ownedRun,
} from "./sandbox-node";

const missing = notFound("No matching Thread node");
const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
const enabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.ThreadNodes, await get(features$));
});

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
      ownedRun(auth, runId, nodeAssignment),
      eq(runs.chatThreadId, threadId),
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

const register$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const dispatch = get(dispatch$);
  if (!dispatch || !(await get(enabled$))) {
    return missing;
  }
  signal.throwIfAborted();
  const body = await get(bodyResultOf(threadNodeContract.register));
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
        or(isNull(runs.irohTransport), matchesEndpoint(transport.endpointId)),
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

const unregister$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const dispatch = get(dispatch$);
  if (!dispatch || !(await get(enabled$))) {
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
  set(setResHeader$, "Cache-Control", "private, no-store");
  const dispatch = get(dispatch$);
  if (!dispatch || !(await get(enabled$))) {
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
  const token = await createNodePresenceToken(
    channel(dispatch.runId, endpointId, dispatch.nodeAssignment),
    get(organizationAuthContext$).userId,
    signal,
  );
  signal.throwIfAborted();
  return { status: 200 as const, body: token };
});

const legacyContext$ = command(
  async ({ get }, threadId: string, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const db = get(db$);
    // During activation only an actual outgoing Context publisher can
    // direct the Web client to its Run-scoped claim. Never downgrade an
    // offline Thread endpoint or a rejected authorization.
    // Remove with the Web 409 branch after legacy Runners finish finalization,
    // captured CLI clients drain and Web and rollback floors exclude lease users.
    const [legacy] = await db
      .select({ runId: runs.runId })
      .from(runs)
      .innerJoin(
        sandboxNodes,
        and(
          eq(sandboxNodes.runId, runs.runId),
          eq(sandboxNodes.runnerId, runs.runnerId),
          eq(sandboxNodes.runnerGeneration, runs.runnerHeartbeatGeneration),
        ),
      )
      .where(
        and(
          ownedRun(auth, { threadId }),
          isNull(runs.irohTransport),
          gt(sandboxNodes.leaseUntil, new Date(now())),
          eq(sandboxNodes.targets, ["svc:agent:context"]),
        ),
      );
    signal.throwIfAborted();
    if (legacy) {
      return {
        status: 409,
        body: {
          error: {
            code: "LEGACY_CONTEXT",
            message: "Use the Run's Context publication",
          },
        },
      } as const;
    }
    return missing;
  },
);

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
          (!request.target.startsWith("tcp://") &&
            !auth.capabilities.includes("chat-event:write"))
    ) {
      return missing;
    }
    if (!(await get(enabled$))) {
      return missing;
    }
    signal.throwIfAborted();
    const db = get(db$);
    const threadId = request.threadId.toLowerCase();
    const eligible = and(
      ownedRun(auth, { threadId }),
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
      return browser ? set(legacyContext$, threadId, signal) : missing;
    }
    const { endpointId, relayUrls, directAddrs } = node.transport;
    const epoch = await threadNodeEpoch(
      channel(node.runId, endpointId, {
        runnerId: node.runnerId,
        heartbeatGeneration: node.generation,
      }),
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
      epoch,
      scope: [request.target],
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
export const threadNodeRoutes: readonly RouteEntry[] = [
  {
    route: threadNodeContract.register,
    handler: authRoute(hostAuth, register$),
  },
  {
    route: threadNodeContract.unregister,
    handler: authRoute(hostAuth, unregister$),
  },
  {
    route: threadNodeContract.realtimeToken,
    handler: authRoute(hostAuth, realtimeToken$),
  },
];
