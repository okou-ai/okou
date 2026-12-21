import { randomUUID } from "node:crypto";

import { sandboxNodeSources } from "../services/run-execution-defaults";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { command, computed } from "ccstate";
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
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import {
  sandboxNodes as nodes,
  sandboxPorts as ports,
} from "@okouai/db/schema/sandbox-node";
import { notFound } from "../../lib/error";
import { now } from "../../lib/time";
import type { NodeAssignment } from "../../types/auth";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import {
  resolveIrohRelaySession$,
  verifyIrohTransportRegistration,
} from "../services/iroh-transport";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
export const threadNodesEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.ThreadNodes, await get(features$));
});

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
        "This service already has a publisher or its previous lease expired.",
    },
  },
} as const;

export function ownedRun(
  auth: Principal,
  target: string | { threadId: string },
  assignment?: NodeAssignment,
) {
  return and(
    typeof target === "string"
      ? eq(runs.runId, target)
      : eq(runs.chatThreadId, target.threadId),
    eq(runs.orgId, auth.orgId),
    eq(runs.userId, auth.userId),
    eq(runs.status, "running"),
    inArray(runs.triggerSource, [...sandboxNodeSources]),
    isNotNull(runs.chatThreadId),
    // Keep unbound lease callers (including release$) until pre-claim dispatchers
    // are excluded from rollback and their last Runners finish finalization.
    assignment
      ? eq(runs.runnerId, assignment.runnerId)
      : isNotNull(runs.runnerId),
    assignment
      ? eq(runs.runnerHeartbeatGeneration, assignment.heartbeatGeneration)
      : isNotNull(runs.runnerHeartbeatGeneration),
  );
}

export const invalidSandboxIroh = {
  status: 400,
  body: {
    error: {
      code: "INVALID_IROH_TRANSPORT",
      message: "Invalid iroh sandbox endpoint proof or untrusted relay URL.",
    },
  },
} as const;

export const irohRelayUnavailable = {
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
  ReturnType<typeof verifyIrohTransportRegistration>
>;

type Principal = { readonly userId: string; readonly orgId: string };

const authorizeSandbox$ = command(
  async (
    { set },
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
    if (!transport) {
      return unavailable();
    }
    const relay = await set(
      resolveIrohRelaySession$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        targetRelayUrls: transport.relayUrls,
      },
      signal,
    );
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
        endpointId: transport.endpointId,
      },
      issuedAt,
    );
    if (!relay) {
      return irohRelayUnavailable;
    }
    return {
      status: 200 as const,
      body: {
        authorization: { ...ticket, nodeId },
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

const offerTransport$ = command(
  async (
    { set },
    auth: { orgId: string; userId: string },
    instant: number,
    signal: AbortSignal,
  ) => {
    const session = await set(
      resolveIrohRelaySession$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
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
  const {
    nodeId,
    targets,
    previousLeaseId: previous,
    irohTransport,
  } = body.data;
  const db = set(writeDb$);
  const runId = auth.runId;
  const instant = now();
  const verified = verifyIrohTransportRegistration(
    irohTransport,
    `sandbox:${runId.toLowerCase()}:${nodeId.toLowerCase()}`,
    Math.floor(instant / 1000),
  );
  if (!verified) {
    return invalidSandboxIroh;
  }
  const [assignment] = await db
    .select({
      runnerId: runs.runnerId,
      generation: runs.runnerHeartbeatGeneration,
    })
    .from(runs)
    .where(ownedRun(auth, runId, auth.nodeAssignment));
  signal.throwIfAborted();
  if (!assignment?.runnerId || assignment.generation === null) {
    return unavailable();
  }
  const tcpPort = offeredPort(targets);
  const transport = await set(offerTransport$, auth, instant, signal);
  if (!transport) {
    return irohRelayUnavailable;
  }
  const values = {
    nodeId,
    runnerId: assignment.runnerId,
    runnerGeneration: assignment.generation,
    leaseId: transport.id,
    expiresAtSeconds: transport.exp,
    irohTransport: verified,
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
  const { runId, nodeAssignment } = auth;
  // Remove the unbound lease path with the same dispatch drain as ownedRun.
  const publication = (table: typeof nodes | typeof ports) => {
    return and(
      eq(table.runId, runId),
      eq(table.nodeId, body.data.nodeId),
      nodeAssignment ? eq(table.runnerId, nodeAssignment.runnerId) : undefined,
      nodeAssignment
        ? eq(table.runnerGeneration, nodeAssignment.heartbeatGeneration)
        : undefined,
    );
  };
  await db.delete(ports).where(publication(ports));
  signal.throwIfAborted();
  await db.delete(nodes).where(publication(nodes));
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
  signal.throwIfAborted();
  const db = set(writeDb$);
  const instant = now();
  // One conditional write authorizes both live Runs and consumes the pending publication.
  const [offer] = await db
    .update(ports)
    .set({ claimed: true })
    .where(
      and(
        isNotNull(ports.irohTransport),
        eq(ports.runId, runId),
        eq(ports.port, port),
        eq(ports.claimed, false),
        gt(ports.leaseUntil, new Date(instant)),
        gt(ports.expiresAtSeconds, Math.floor(instant / 1000)),
        exists(
          db
            .select({ id: runs.runId })
            .from(runs)
            .where(ownedRun(auth, auth.runId, auth.nodeAssignment)),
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
              ownedRun(auth, auth.runId, auth.nodeAssignment),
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
        isNotNull(nodes.irohTransport),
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
    // An already-open Web tab can still have the pre-GA switch value.
    // Reload only for an owned Thread publication, never for a missing
    // legacy offer alone. Retire with the legacy Context claim.
    if (auth.tokenType === "session") {
      const [published] = await get(db$)
        .select({ runId: runs.runId })
        .from(runs)
        .where(and(ownedRun(auth, runId), isNotNull(runs.irohTransport)));
      signal.throwIfAborted();
      if (published && (await get(threadNodesEnabled$))) {
        signal.throwIfAborted();
        return {
          status: 426 as const,
          body: {
            error: {
              code: "CLIENT_UPGRADE_REQUIRED",
              message: "Refresh to use Thread Context",
            },
          },
        };
      }
    }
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

const hostAuth = {
  requireOrganization: true,
  accept: ["agent"],
  requiredCapability: "sandbox-node:publish",
} as const;
export const sandboxNodeRoutes: readonly RouteEntry[] = [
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
