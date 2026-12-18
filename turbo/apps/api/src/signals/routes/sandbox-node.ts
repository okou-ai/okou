import { randomUUID } from "node:crypto";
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
  isNull,
  ne,
  or,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { chatEvents } from "@okouai/db/schema/chat-event";
import {
  nodeTunnelContract,
  type IrohSandboxTransport,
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
import { cfIpCountry$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import {
  isTunnelV3Enabled,
  resolveIrohRelaySession$,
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

type Principal = { readonly userId: string; readonly orgId: string };

const sandboxV3Enabled$ = command(
  async ({ set }, auth: Principal, signal: AbortSignal) => {
    const flags = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    return isTunnelV3Enabled(flags);
  },
);

// The conditional claim has already matched the caller's transport. Bind
// authorization to that exact lease even if the publisher rotates now.
const authorizeSandbox$ = command(
  async (
    { get, set },
    auth: Principal,
    offer: {
      nodeId: string;
      leaseId: string;
      exp: number;
      irohTransport: StoredSandboxIroh | null;
    },
    scope: readonly ["svc:agent"] | readonly [`tcp://127.0.0.1:${number}`],
    signal: AbortSignal,
  ) => {
    const { nodeId, irohTransport: transport } = offer;
    const relay = transport
      ? await set(
          resolveIrohRelaySession$,
          {
            userId: auth.userId,
            orgId: auth.orgId,
            callerCountry: get(cfIpCountry$),
            targetRelayUrls: transport.relayUrls,
          },
          signal,
        )
      : null;
    signal.throwIfAborted();
    const issuedAt = Math.floor(now() / 1000);
    if (offer.exp <= issuedAt) {
      return unavailable();
    }
    const ticket = signNodeTicket(
      {
        nodeId,
        orgId: auth.orgId,
        userId: auth.userId,
        maxTtlSeconds: offer.exp - issuedAt,
        scope,
        ...(transport ? { endpointId: transport.endpointId } : {}),
      },
      issuedAt,
    );
    const authorization = { ...ticket, nodeId, localPort: null };
    if (!transport) {
      return {
        status: 200 as const,
        body: {
          authorization,
          grant: sandboxClientGrant(
            auth.orgId,
            auth.userId,
            offer.leaseId,
            offer.exp,
          ),
        },
      };
    }
    if (!relay) {
      return irohRelayUnavailable;
    }
    return {
      status: 200 as const,
      body: {
        authorization,
        v3: {
          target: {
            nodeId,
            endpointId: transport.endpointId,
            relayUrls: [...relay.relayUrls],
            relayToken: relay.relayToken,
            directAddrs: [...transport.directAddrs],
          },
        },
      },
    };
  },
);

function offeredPort(targets: readonly string[]) {
  const tcpTarget =
    targets.length === 1 && targets[0]?.startsWith("tcp://")
      ? targets[0]
      : undefined;
  return tcpTarget ? Number(tcpTarget.split(":").at(-1)) : undefined;
}

// Both kinds of publication use the existing lease storage. Only V2 has
// a signed Pipe credential. V3 uses an opaque UUID for lease rotation.
const offerTransport$ = command(
  async (
    { get, set },
    auth: { orgId: string; userId: string },
    iroh: StoredSandboxIroh | null,
    instant: number,
    signal: AbortSignal,
  ) => {
    if (iroh) {
      const session = await set(
        resolveIrohRelaySession$,
        {
          userId: auth.userId,
          orgId: auth.orgId,
          callerCountry: get(cfIpCountry$),
        },
        signal,
      );
      signal.throwIfAborted();
      if (!session) {
        return undefined;
      }
      const leaseId = randomUUID();
      return {
        id: leaseId,
        exp: Math.floor(instant / 1000) + LEASE_SECONDS,
        credentials: {
          leaseId,
          subject: auth.orgId + ":" + auth.userId,
          irohRelays: [...session.relayUrls],
          irohRelayToken: session.relayToken,
        },
      };
    }
    if (await set(sandboxV3Enabled$, auth, signal)) {
      return undefined;
    }
    const grant = createHostPipeGrant({
      maxTtlSeconds: RELAY_SECONDS,
      orgId: auth.orgId,
      userId: auth.userId,
    });
    return {
      id: grant.pipeId,
      exp: grant.exp,
      credentials: {
        grant: {
          mode: "tunnel" as const,
          pipeId: grant.pipeId,
          port: grant.port,
          sub: grant.sub,
          hostSig: grant.hostSig,
          exp: grant.exp,
          relayUrl: pipeRelayUrl(),
        },
      },
    };
  },
);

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
  const { nodeId, targets, previousPipeId, previousLeaseId, irohTransport } =
    body.data;
  if (irohTransport ? previousPipeId : previousLeaseId) {
    return invalidSandboxIroh;
  }
  const previous = irohTransport ? previousLeaseId : previousPipeId;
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
  const tcpPort = offeredPort(targets);
  const transport = await set(
    offerTransport$,
    auth,
    irohCheck.transport,
    instant,
    signal,
  );
  if (!transport) {
    return irohCheck.transport ? irohRelayUnavailable : unavailable();
  }
  const values = {
    nodeId,
    runnerId: assignment.runnerId,
    runnerGeneration: assignment.generation,
    leaseId: transport.id,
    expiresAtSeconds: transport.exp,
    irohTransport: irohCheck.transport,
    claimed: tcpPort === undefined,
    leaseUntil: new Date(instant + LEASE_SECONDS * 1000),
  };
  // The original agent slot stays isolated from independently owned TCP leases.
  const table = tcpPort === undefined ? nodes : ports;
  const result = previous
    ? await db
        .update(table)
        .set({ ...values, ...(tcpPort === undefined ? { targets } : {}) })
        .where(
          and(
            eq(table.runId, runId),
            tcpPort === undefined ? undefined : eq(ports.port, tcpPort),
            eq(table.nodeId, nodeId),
            eq(table.leaseId, previous),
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
  return {
    status: 200 as const,
    body: {
      runId,
      nodeId,
      leaseSeconds: LEASE_SECONDS,
      keys: nodeTicketPublicKeys(),
      ...transport.credentials,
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
  const useV3 = await set(sandboxV3Enabled$, auth, signal);
  signal.throwIfAborted();
  const db = set(writeDb$);
  const instant = now();
  // One conditional write authorizes both live Runs and consumes the pending relay.
  const [offer] = await db
    .update(ports)
    .set({ claimed: true })
    .where(
      and(
        useV3 ? isNotNull(ports.irohTransport) : isNull(ports.irohTransport),
        eq(ports.runId, runId),
        eq(ports.port, port),
        eq(ports.claimed, false),
        gt(ports.leaseUntil, new Date(instant)),
        gt(ports.expiresAtSeconds, Math.floor(instant / 1000)),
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
      leaseId: ports.leaseId,
      exp: ports.expiresAtSeconds,
      irohTransport: ports.irohTransport,
    });
  signal.throwIfAborted();
  if (!offer) {
    return unavailable();
  }
  const nodeId = `sandbox:${runId}:${offer.nodeId}`;
  return set(
    authorizeSandbox$,
    auth,
    { ...offer, nodeId },
    [`tcp://127.0.0.1:${port}`],
    signal,
  );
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
  const useV3 = await set(sandboxV3Enabled$, auth, signal);
  signal.throwIfAborted();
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
  // the targets. Never let a concurrent rotation substitute a different lease.
  const pending = alias(nodes, "pending");
  const [offer] = await db
    .update(nodes)
    .set({ targets: [] })
    .from(pending)
    .where(
      and(
        useV3 ? isNotNull(nodes.irohTransport) : isNull(nodes.irohTransport),
        eq(nodes.runId, runId),
        eq(pending.runId, nodes.runId),
        eq(pending.leaseId, nodes.leaseId),
        source,
        or(
          eq(nodes.targets, ["svc:agent:context"]),
          peer ? eq(nodes.targets, ["svc:agent"]) : undefined,
        ),
        gt(nodes.leaseUntil, new Date(instant)),
        gt(nodes.expiresAtSeconds, Math.floor(instant / 1000)),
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
      leaseId: nodes.leaseId,
      exp: nodes.expiresAtSeconds,
      targets: pending.targets,
      irohTransport: nodes.irohTransport,
    });
  signal.throwIfAborted();
  if (!offer) {
    return unavailable();
  }
  const nodeId =
    offer.targets[0] === "svc:agent:context"
      ? `context:${runId}:${offer.nodeId}:${offer.leaseId}`
      : `sandbox:${runId}:${offer.nodeId}`;
  return set(
    authorizeSandbox$,
    auth,
    { ...offer, nodeId },
    ["svc:agent"],
    signal,
  );
});

const saveActivityBody$ = bodyResultOf(nodeTunnelContract.saveSandboxActivity);
const saveActivity$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent" || !auth.runId) {
    return unavailable();
  }
  const body = await get(saveActivityBody$);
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
  signal.throwIfAborted();
  if (!isFeatureEnabled(FeatureSwitchKey.ChatRunActivity, flags)) {
    return unavailable();
  }
  const rows = await set(writeDb$)
    .update(runs)
    .set({ activity: { runId: auth.runId, ...body.data } })
    .where(ownedRun(auth, auth.runId))
    .returning({ runId: runs.runId });
  signal.throwIfAborted();
  return { status: 200 as const, body: { saved: rows.length > 0 } };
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
    route: nodeTunnelContract.saveSandboxActivity,
    handler: authRoute(hostAuth, saveActivity$),
  },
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
