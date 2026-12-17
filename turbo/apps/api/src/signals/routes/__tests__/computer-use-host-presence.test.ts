import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";

import { computerUseSessionHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { server } from "../../../mocks/server";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { computerUseRoutes } from "../computer-use";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";

const context = testContext();
const computerUse = createComputerUseBddApi(context);
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

interface PresenceHost {
  readonly actor: ApiTestUser;
  readonly hostId: string;
  readonly connectionGeneration: number;
  readonly installationId: string;
}

function sessionHosts() {
  return setupApp({ context, routes: computerUseRoutes })(
    computerUseSessionHostsContract,
  );
}

function desktopSession(actor: ApiTestUser, status = "active") {
  const sessionId = `sess_${actor.userId}`;
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { ...actor, sessionId };
    },
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId: actor.userId,
    status,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [
        {
          organization: { id: actor.orgId ?? "" },
          publicUserData: { userId: actor.userId },
          role: actor.orgRole ?? "org:admin",
        },
      ],
      totalCount: 1,
    },
  );
}

function runtimeBody(
  hostName = "BDD Desktop",
  supportedCapabilities = ["node.tunnel.v2"],
) {
  return {
    hostName,
    appVersion: "1.9.1",
    osVersion: "macOS 15",
    supportedCapabilities,
    permissions: { accessibility: true, screenRecording: true },
  };
}

function setPresence(present: boolean | ((channelName: string) => boolean)) {
  context.mocks.ably.presenceGet.mockImplementation((channelName: unknown) => {
    const isPresent =
      typeof present === "function"
        ? typeof channelName === "string" && present(channelName)
        : present;
    return Promise.resolve({
      items: isPresent ? [{ clientId: "desktop" }] : [],
    });
  });
}

interface TokenRequestParams {
  readonly capability: Record<string, readonly string[]>;
  readonly ttl: number;
  readonly clientId: string;
}

function isTokenRequestParams(value: unknown): value is TokenRequestParams {
  return (
    typeof value === "object" &&
    value !== null &&
    "capability" in value &&
    "ttl" in value &&
    "clientId" in value
  );
}

function issueAblyTokenRequests(): TokenRequestParams[] {
  const requested: TokenRequestParams[] = [];
  context.mocks.ably.createTokenRequest.mockImplementation(
    (params: unknown) => {
      if (!isTokenRequestParams(params)) {
        throw new Error("Unexpected Ably token request parameters");
      }
      requested.push(params);
      return Promise.resolve({
        keyName: "app.key",
        ttl: params.ttl,
        timestamp: now(),
        capability: JSON.stringify(params.capability),
        clientId: params.clientId,
        nonce: randomUUID(),
        mac: randomUUID(),
      });
    },
  );
  return requested;
}

async function registerPresenceHost(
  actor: ApiTestUser,
  options: { installationId?: string; presenceOnly?: true } = {},
): Promise<PresenceHost> {
  desktopSession(actor);
  const installationId = options.installationId ?? randomUUID();
  const response = await accept(
    sessionHosts().register({
      headers: sessionHeaders,
      body: {
        ...runtimeBody(),
        installationId,
        livenessMode: "presence",
        ...(options.presenceOnly ? { presenceOnly: true } : {}),
      },
    }),
    [200],
  );
  return {
    actor,
    hostId: response.body.hostId,
    connectionGeneration: response.body.connectionGeneration,
    installationId,
  };
}

async function presentAdminHost(
  options: { presenceOnly?: true } = {},
): Promise<PresenceHost> {
  const bdd = createBddApi(context);
  const admin = bdd.user();
  await bdd.provisionWorkspace(admin);
  setPresence(true);
  return await registerPresenceHost(admin, options);
}

async function liveHost(host: PresenceHost) {
  return await computerUse.readComputerUseHost(host.actor, host.hostId);
}

function hostPath(host: PresenceHost) {
  desktopSession(host.actor);
  return {
    headers: sessionHeaders,
    params: { hostId: host.hostId },
    body: { connectionGeneration: host.connectionGeneration },
  };
}

test("computer-use-host-presence-001 keeps an idle present host online and follows presence leave", async () => {
  const host = await presentAdminHost();
  mockNow(now() + 120_000);

  await expect(liveHost(host)).resolves.toMatchObject({ status: "online" });

  setPresence(false);
  await expect(liveHost(host)).resolves.toMatchObject({
    status: "offline",
  });
});

test("a replaced connection cannot borrow another host's presence", async () => {
  const first = await presentAdminHost({ presenceOnly: true });
  await publicPlanLifecycle(context, first.actor).update("active");
  const second = await registerPresenceHost(first.actor, {
    presenceOnly: true,
  });
  await registerPresenceHost(first.actor, {
    installationId: first.installationId,
    presenceOnly: true,
  });
  setPresence((channel) => {
    return [first, second].some((host) => {
      return channel.endsWith(`:${host.hostId}:${host.connectionGeneration}`);
    });
  });
  mockNow(now() + 31_000);

  await expect(liveHost(first)).resolves.toMatchObject({ status: "offline" });
  await expect(liveHost(second)).resolves.toMatchObject({ status: "online" });
});

test("host detail reports only fresh Ably latency without changing availability", async () => {
  const host = await presentAdminHost({ presenceOnly: true });
  const timestamp = now();
  const data = { ablyLatencyMs: 37 };
  context.mocks.ably.presenceGet.mockResolvedValue({
    items: [{ clientId: "desktop", timestamp, data }],
  });
  await expect(liveHost(host)).resolves.toMatchObject({
    status: "online",
    ablyLatencyMs: 37,
  });

  mockNow(timestamp + 60_000);
  const stale = await liveHost(host);
  expect(stale.status).toBe("online");
  expect(stale.ablyLatencyMs).toBeUndefined();

  context.mocks.ably.presenceGet.mockResolvedValue({
    items: [
      { clientId: "desktop", timestamp: now(), data: { ablyLatencyMs: -1 } },
    ],
  });
  const invalid = await liveHost(host);
  expect(invalid.status).toBe("online");
  expect(invalid.ablyLatencyMs).toBeUndefined();

  setPresence(false);
  const offline = await liveHost(host);
  expect(offline.status).toBe("offline");
  expect(offline.ablyLatencyMs).toBeUndefined();
});

test("the host list reports registration state while presence is unavailable", async () => {
  const host = await presentAdminHost({ presenceOnly: true });
  context.mocks.ably.presenceGet.mockRejectedValue(
    new Error("Presence unavailable"),
  );

  const { hosts } = await computerUse.listComputerUseHosts(host.actor);

  expect(hosts).toStrictEqual([
    expect.objectContaining({ id: host.hostId, status: "online" }),
  ]);
});

test("an unreachable rendezvous makes only that host's presence unavailable", async () => {
  const healthy = await presentAdminHost();
  await publicPlanLifecycle(context, healthy.actor).update("active");
  const unreachable = await computerUse.startComputerUseHost(healthy.actor, {
    rendezvous: true,
  });
  server.use(
    http.get(
      `*/v1/nodes/${unreachable.hostId}/${unreachable.connectionGeneration}/presence`,
      () => {
        return new HttpResponse(null, { status: 502 });
      },
    ),
  );

  const { hosts } = await computerUse.listComputerUseHosts(healthy.actor);
  expect(
    hosts.map((listed) => {
      return listed.id;
    }),
  ).toStrictEqual(expect.arrayContaining([healthy.hostId, unreachable.hostId]));
  await expect(liveHost(healthy)).resolves.toMatchObject({ status: "online" });
  const failed = await computerUse.requestReadComputerUseHost(
    healthy.actor,
    unreachable.hostId,
    [503],
  );
  expect(failed.body.error).toStrictEqual({
    code: "PROVIDER_UNAVAILABLE",
    message: "Computer presence is temporarily unavailable",
  });
});

test("another member's host is not readable", async () => {
  const host = await presentAdminHost();
  const bdd = createBddApi(context);
  const other = bdd.user();
  await bdd.provisionWorkspace(other);

  const missing = await computerUse.requestReadComputerUseHost(
    other,
    host.hostId,
    [404],
  );
  expect(missing.body.error.code).toBe("NOT_FOUND");
});

test("computer-use-host-presence-008 syncs changed capabilities and keeps stop authoritative over presence", async () => {
  const host = await presentAdminHost();

  await accept(
    sessionHosts().state({
      ...hostPath(host),
      body: {
        ...runtimeBody("Updated Mac", ["app.state"]),
        connectionGeneration: host.connectionGeneration,
      },
    }),
    [200],
  );
  await expect(liveHost(host)).resolves.toMatchObject({
    displayName: "Updated Mac",
    supportedCapabilities: ["app.state"],
  });

  await accept(sessionHosts().stop(hostPath(host)), [200]);
  await expect(liveHost(host)).resolves.toMatchObject({
    status: "offline",
  });
  await accept(sessionHosts().realtimeToken(hostPath(host)), [409]);
});

test("computer-use-host-presence-006 removes a revoked host session despite retained presence", async () => {
  const host = await presentAdminHost();
  mockNow(now() + 31_000);
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: `sess_${host.actor.userId}`,
    userId: host.actor.userId,
    status: "revoked",
  });

  await expect(liveHost(host)).resolves.toMatchObject({
    status: "offline",
  });
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { ...host.actor, sessionId: `sess_${host.actor.userId}` };
    },
  });
  await accept(
    sessionHosts().next({
      headers: sessionHeaders,
      params: { hostId: host.hostId },
      body: {
        connectionGeneration: host.connectionGeneration,
        supportedCapabilities: ["apps.list", "app.state"],
      },
    }),
    [409],
  );
});

test("computer-use-host-presence-002 issues current-generation realtime capabilities and rejects a replaced connection", async () => {
  const host = await presentAdminHost();
  const requested = issueAblyTokenRequests();

  const token = await accept(
    sessionHosts().realtimeToken(hostPath(host)),
    [200],
  );
  expect(requested).toHaveLength(1);
  const params = requested[0];
  if (!params) {
    throw new Error("Expected one Ably token request");
  }
  const hostChannel = `computer-use-host:${host.actor.userId}:${host.actor.orgId}:${host.hostId}:${host.connectionGeneration}`;
  expect(params).toStrictEqual({
    capability: {
      [hostChannel]: ["subscribe", "presence"],
      [`rtc-host:${host.hostId}:${host.connectionGeneration}:*`]: [
        "subscribe",
        "history",
      ],
    },
    ttl: 60 * 60 * 1000,
    clientId: host.actor.userId,
  });
  expect(token.body).toMatchObject({
    capability: JSON.stringify(params.capability),
    clientId: host.actor.userId,
  });
  setPresence((channelName) => {
    return channelName === hostChannel;
  });

  await registerPresenceHost(host.actor, {
    installationId: host.installationId,
  });
  await accept(sessionHosts().realtimeToken(hostPath(host)), [409]);

  mockNow(now() + 120_000);
  await expect(liveHost(host)).resolves.toMatchObject({
    status: "offline",
  });
});
