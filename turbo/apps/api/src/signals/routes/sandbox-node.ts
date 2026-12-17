import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { readSandboxActivity$ } from "../services/activity-panel.service";
import { sandboxNodeSources } from "../services/run-execution-defaults";
import { command } from "ccstate";
import {
  and,
  eq,
  exists,
  gt,
  lte,
  inArray,
  isNotNull,
  ne,
  or,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { chatEvents } from "@okouai/db/schema/chat-event";
import {
  nodeTunnelContract,
  type IrohSandboxTransport,
  type SandboxV3Connect,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import {
  sandboxNodes as nodes,
  sandboxPorts as ports,
} from "@okouai/db/schema/sandbox-node";
import { notFound } from "../../lib/error";
import { now } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  nodeTicketPublicKeys,
  signBridgeToken,
  signNodeTicket,
} from "../services/node-ticket";
import { listLocalBridgeHosts$ } from "../services/computer-use.service";
import {
  isTunnelV3Enabled,
  resolveIrohRelaySession,
  resolveTargetRelayUrls,
  verifySandboxIrohTransport,
} from "../services/iroh-transport";
import {
  sandboxClientGrant,
  createHostPipeGrant,
  pipeRelayUrl,
} from "../services/pipe-grant";

const LEASE_SECONDS = 60;
const RELAY_SECONDS = 300;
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
        "This service already has a publisher or its previous lease expired.",
    },
  },
} as const;

function ownedRun(auth: { orgId: string; userId: string }, runId: string) {
  return and(
    eq(runs.runId, runId),
    eq(runs.orgId, auth.orgId),
    eq(runs.userId, auth.userId),
    eq(runs.status, "running"),
    inArray(runs.triggerSource, [...sandboxNodeSources]),
    isNotNull(runs.chatThreadId),
    isNotNull(runs.runnerId),
    isNotNull(runs.runnerHeartbeatGeneration),
  );
}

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

type SandboxV3ConnectResult =
  | { readonly status: "disabled" }
  | { readonly status: "relay_unavailable" }
  | { readonly status: "ready"; readonly connect: SandboxV3Connect };

type StoredSandboxIroh = NonNullable<
  ReturnType<typeof verifySandboxIrohTransport>
>;

function verifyOfferIrohTransport(
  irohTransport: IrohSandboxTransport | null | undefined,
  runId: string,
  nodeId: string,
  instantMs: number,
):
  | { readonly ok: true; readonly transport: StoredSandboxIroh | null }
  | { readonly ok: false } {
  if (!irohTransport) {
    return { ok: true, transport: null };
  }
  const verified = verifySandboxIrohTransport(
    irohTransport,
    `sandbox:${runId.toLowerCase()}:${nodeId.toLowerCase()}`,
    Math.floor(instantMs / 1000),
  );
  return verified ? { ok: true, transport: verified } : { ok: false };
}

const buildSandboxV3Connect$ = command(
  async (
    { set },
    params: {
      readonly auth: {
        readonly orgId: string;
        readonly userId: string;
        readonly tokenType: string;
      };
      readonly nodeId: string;
      readonly includeLocalBridges: boolean;
      readonly transport: StoredSandboxIroh | null;
    },
    signal: AbortSignal,
  ): Promise<SandboxV3ConnectResult> => {
    const { auth, nodeId, includeLocalBridges, transport } = params;
    if (!transport) {
      return { status: "disabled" };
    }
    const featureFlags = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!isTunnelV3Enabled(featureFlags)) {
      return { status: "disabled" };
    }
    const relaySession = await resolveIrohRelaySession(
      { userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    signal.throwIfAborted();
    if (!relaySession) {
      return { status: "relay_unavailable" };
    }
    const relayUrls = resolveTargetRelayUrls(
      transport.relayUrls,
      relaySession.relayUrls,
    );
    if (relayUrls.length === 0) {
      return { status: "relay_unavailable" };
    }
    const directAddrs = [...transport.directAddrs];
    const bridgeHosts =
      includeLocalBridges && auth.tokenType === "session"
        ? await set(
            listLocalBridgeHosts$,
            { orgId: auth.orgId, userId: auth.userId },
            signal,
          )
        : [];
    signal.throwIfAborted();
    const localBridges = bridgeHosts.map((candidate) => {
      const { bridgeToken } = signBridgeToken({
        localEndpointId: candidate.endpointId,
        targetEndpointId: transport.endpointId,
        orgId: auth.orgId,
        userId: auth.userId,
        relayUrls,
        relayToken: relaySession.relayToken,
        directAddrs,
      });
      return {
        hostId: candidate.hostId,
        hostName: candidate.hostName,
        localEndpointId: candidate.endpointId,
        wtPort: candidate.localBridge.wtPort,
        wsPort: candidate.localBridge.wsPort,
        wtCertSha256: candidate.localBridge.wtCertSha256,
        wtCertExp: candidate.localBridge.wtCertExp,
        bridgeSig: candidate.localBridge.bridgeSig,
        bridgeToken,
      };
    });
    return {
      status: "ready",
      connect: {
        target: {
          nodeId,
          endpointId: transport.endpointId,
          relayUrls,
          relayToken: relaySession.relayToken,
          directAddrs,
        },
        localBridges,
      },
    };
  },
);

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
  const { nodeId, targets, previousPipeId, irohTransport } = body.data;
  const db = set(writeDb$);
  const runId = auth.runId;
  const instant = now();
  const irohCheck = verifyOfferIrohTransport(
    irohTransport,
    runId,
    nodeId,
    instant,
  );
  if (!irohCheck.ok) {
    return invalidSandboxIroh;
  }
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
  const tcpTarget =
    targets.length === 1 && targets[0]?.startsWith("tcp://")
      ? targets[0]
      : undefined;
  const tcpPort = tcpTarget ? Number(tcpTarget.split(":").at(-1)) : undefined;
  const grant = createHostPipeGrant({
    // Bound existing streams as well as new opens. The relay closes at expiry.
    maxTtlSeconds: RELAY_SECONDS,
    orgId: auth.orgId,
    userId: auth.userId,
  });
  const { pipeId, port, sub, hostSig, exp } = grant;
  const values = {
    nodeId,
    runnerId: assignment.runnerId,
    runnerGeneration: assignment.generation,
    pipeId,
    pipeExp: exp,
    irohTransport: irohCheck.transport,
    claimed: tcpPort === undefined,
    leaseUntil: new Date(instant + LEASE_SECONDS * 1000),
  };
  // The original agent slot stays isolated from independently owned TCP leases.
  const table = tcpPort === undefined ? nodes : ports;
  const result = previousPipeId
    ? await db
        .update(table)
        .set({ ...values, ...(tcpPort === undefined ? { targets } : {}) })
        .where(
          and(
            eq(table.runId, runId),
            tcpPort === undefined ? undefined : eq(ports.port, tcpPort),
            eq(table.nodeId, nodeId),
            eq(table.pipeId, previousPipeId),
            eq(table.runnerId, assignment.runnerId),
            eq(table.runnerGeneration, assignment.generation),
            gt(table.leaseUntil, new Date(instant)),
          ),
        )
    : tcpPort === undefined
      ? await db
          .insert(nodes)
          .values({ ...values, runId, targets })
          .onConflictDoUpdate({
            target: nodes.runId,
            set: { ...values, targets },
            setWhere: lte(nodes.leaseUntil, new Date(instant)),
          })
      : await db
          .insert(ports)
          .values({ ...values, runId, port: tcpPort })
          .onConflictDoUpdate({
            target: [ports.runId, ports.port],
            set: values,
            setWhere: lte(ports.leaseUntil, new Date(instant)),
          });
  signal.throwIfAborted();
  if (!result.rowCount) {
    return occupied;
  }
  const relaySession = irohCheck.transport
    ? await resolveIrohRelaySession(
        { userId: auth.userId, orgId: auth.orgId },
        signal,
      )
    : null;
  signal.throwIfAborted();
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
      ...(relaySession
        ? {
            irohRelays: [...relaySession.relayUrls],
            irohRelayToken: relaySession.relayToken,
          }
        : {}),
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
  const db = set(writeDb$);
  await db
    .delete(ports)
    .where(
      and(eq(ports.runId, auth.runId), eq(ports.nodeId, body.data.nodeId)),
    );
  signal.throwIfAborted();
  await db
    .delete(nodes)
    .where(
      and(eq(nodes.runId, auth.runId), eq(nodes.nodeId, body.data.nodeId)),
    );
  signal.throwIfAborted();
  return { status: 200 as const, body: { ok: true as const } };
});

const portBody$ = bodyResultOf(nodeTunnelContract.openSandboxPort);
const openPort$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const body = await get(portBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { port } = body.data;
  // PostgreSQL treats UUIDs case-insensitively. Match the Guest's canonical audience.
  const runId = body.data.runId.toLowerCase();
  if (
    auth.tokenType !== "agent" ||
    !auth.runId ||
    auth.runId.toLowerCase() === runId
  ) {
    return unavailable();
  }
  const db = set(writeDb$);
  const instant = now();
  // One conditional write authorizes both live Runs and consumes the pending relay.
  const [offer] = await db
    .update(ports)
    .set({ claimed: true })
    .where(
      and(
        eq(ports.runId, runId),
        eq(ports.port, port),
        eq(ports.claimed, false),
        gt(ports.leaseUntil, new Date(instant)),
        gt(ports.pipeExp, Math.floor(instant / 1000)),
        exists(
          db
            .select({ id: runs.runId })
            .from(runs)
            .where(ownedRun(auth, auth.runId)),
        ),
        exists(
          db
            .select({ id: runs.runId })
            .from(runs)
            .where(
              and(
                ownedRun(auth, runId),
                eq(runs.runnerId, ports.runnerId),
                eq(runs.runnerHeartbeatGeneration, ports.runnerGeneration),
              ),
            ),
        ),
      ),
    )
    .returning({
      nodeId: ports.nodeId,
      pipeId: ports.pipeId,
      exp: ports.pipeExp,
      irohTransport: ports.irohTransport,
    });
  signal.throwIfAborted();
  const issuedAt = Math.floor(now() / 1000);
  if (!offer || offer.exp <= issuedAt) {
    return unavailable();
  }
  const nodeId = `sandbox:${runId}:${offer.nodeId}`;
  const v3Result = await set(
    buildSandboxV3Connect$,
    {
      auth,
      nodeId,
      includeLocalBridges: false,
      transport: offer.irohTransport,
    },
    signal,
  );
  if (v3Result.status === "relay_unavailable") {
    return irohRelayUnavailable;
  }
  const v3 = v3Result.status === "ready" ? v3Result.connect : undefined;
  const ticket = signNodeTicket(
    {
      nodeId,
      orgId: auth.orgId,
      userId: auth.userId,
      maxTtlSeconds: offer.exp - issuedAt,
      scope: [`tcp://127.0.0.1:${port}`],
      ...(v3 ? { endpointId: v3.target.endpointId } : {}),
    },
    issuedAt,
  );
  return {
    status: 200 as const,
    body: {
      authorization: { ...ticket, nodeId, localPort: null },
      grant: sandboxClientGrant(
        auth.orgId,
        auth.userId,
        offer.pipeId,
        offer.exp,
      ),
      ...(v3 ? { v3 } : {}),
    },
  };
});

const contextBody$ = bodyResultOf(nodeTunnelContract.openAgentContext);
const openContext$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const body = await get(contextBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const runId = body.data.runId.toLowerCase();
  const peer = auth.tokenType === "agent";
  if (peer && (!auth.runId || auth.runId.toLowerCase() === runId)) {
    return unavailable();
  }
  const db = set(writeDb$);
  const instant = now();
  const input = alias(chatEvents, "queued_input");
  // An agent-initiated Run inherits eligibility from the original queued
  // prompt. Background parents can send chat messages but cannot grant it.
  const inherited = exists(
    db
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .innerJoin(input, eq(input.id, chatEvents.revokesEventId))
      .where(
        and(eq(chatEvents.id, runs.runId), eq(input.sourceNodeAccess, true)),
      ),
  );
  const source = peer
    ? exists(
        db
          .select({ id: runs.runId })
          .from(runs)
          .where(
            and(
              ownedRun(auth, auth.runId),
              or(ne(runs.triggerSource, "agent"), inherited),
            ),
          ),
      )
    : undefined;
  // Keep the exact offer identity for the Guest audience as we consume
  // the targets. Never let a concurrent rotation substitute a different pipe.
  const pending = alias(nodes, "pending");
  const [offer] = await db
    .update(nodes)
    .set({ targets: [] })
    .from(pending)
    .where(
      and(
        eq(nodes.runId, runId),
        eq(pending.runId, nodes.runId),
        eq(pending.pipeId, nodes.pipeId),
        source,
        or(
          eq(nodes.targets, ["svc:agent:context"]),
          peer ? eq(nodes.targets, ["svc:agent"]) : undefined,
        ),
        gt(nodes.leaseUntil, new Date(instant)),
        gt(nodes.pipeExp, Math.floor(instant / 1000)),
        // Old API instances can still issue hour-long manual offers.
        lte(nodes.pipeExp, Math.floor(instant / 1000) + RELAY_SECONDS),
        exists(
          db
            .select({ id: runs.runId })
            .from(runs)
            .where(
              and(
                ownedRun(auth, runId),
                eq(runs.runnerId, nodes.runnerId),
                eq(runs.runnerHeartbeatGeneration, nodes.runnerGeneration),
              ),
            ),
        ),
      ),
    )
    .returning({
      nodeId: nodes.nodeId,
      pipeId: nodes.pipeId,
      exp: nodes.pipeExp,
      targets: pending.targets,
      irohTransport: nodes.irohTransport,
    });
  signal.throwIfAborted();
  const issuedAt = Math.floor(now() / 1000);
  if (!offer || offer.exp <= issuedAt) {
    return unavailable();
  }
  const nodeId =
    offer.targets[0] === "svc:agent:context"
      ? `context:${runId}:${offer.nodeId}:${offer.pipeId}`
      : `sandbox:${runId}:${offer.nodeId}`;
  const v3Result = await set(
    buildSandboxV3Connect$,
    {
      auth,
      nodeId,
      includeLocalBridges: true,
      transport: offer.irohTransport,
    },
    signal,
  );
  if (v3Result.status === "relay_unavailable") {
    return irohRelayUnavailable;
  }
  const v3 = v3Result.status === "ready" ? v3Result.connect : undefined;
  const ticket = signNodeTicket(
    {
      nodeId,
      orgId: auth.orgId,
      userId: auth.userId,
      maxTtlSeconds: offer.exp - issuedAt,
      scope: ["svc:agent"],
      ...(v3 ? { endpointId: v3.target.endpointId } : {}),
    },
    issuedAt,
  );
  return {
    status: 200 as const,
    body: {
      authorization: { ...ticket, nodeId, localPort: null },
      grant: sandboxClientGrant(
        auth.orgId,
        auth.userId,
        offer.pipeId,
        offer.exp,
      ),
      ...(v3 ? { v3 } : {}),
    },
  };
});

const activityBody$ = bodyResultOf(nodeTunnelContract.sandboxActivity);
const activity$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent" || !auth.runId) {
    return unavailable();
  }
  const body = await get(activityBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const flags = await set(
    loadUserFeatureSwitchContext$,
    auth.orgId,
    auth.userId,
    signal,
  );
  if (!isFeatureEnabled(FeatureSwitchKey.ChatRunActivity, flags)) {
    return unavailable();
  }
  const current = await set(
    readSandboxActivity$,
    { runId: auth.runId, orgId: auth.orgId, userId: auth.userId },
    body.data,
    signal,
  );
  return { status: 200 as const, body: { current } };
});

const hostAuth = {
  requireOrganization: true,
  accept: ["agent"],
  requiredCapability: "sandbox-node:publish",
} as const;
export const sandboxNodeRoutes: readonly RouteEntry[] = [
  {
    route: nodeTunnelContract.sandboxActivity,
    handler: authRoute(hostAuth, activity$),
  },
  {
    route: nodeTunnelContract.openSandboxPort,
    handler: authRoute(hostAuth, openPort$),
  },
  {
    route: nodeTunnelContract.openAgentContext,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session", "agent"],
        requiredCapability: "chat-event:write",
      },
      openContext$,
    ),
  },
  {
    route: nodeTunnelContract.offerSandbox,
    handler: authRoute(hostAuth, offer$),
  },
  {
    route: nodeTunnelContract.releaseSandbox,
    handler: authRoute(hostAuth, release$),
  },
];
