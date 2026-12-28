import {
  makeIrohTransport,
  setupOkouRelayEnv,
  standardRelayUrls,
  standardRelayUrlsWithWnamHome,
} from "./helpers/iroh-host";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createPublicKey, randomUUID, verify } from "node:crypto";
import {
  NODE_TUNNEL_V3_CAPABILITY,
  nodeTunnelContract,
} from "@okouai/api-contracts/contracts/node-tunnel";

import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";

import { describe, expect, it } from "vitest";
import { number as zNumber, object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";

import { auditEventsRoutes } from "../audit-events";
import { nodeTunnelRoutes } from "../node-tunnel";
import { remoteDevicesRoutes } from "../remote-devices";
import { serveAblyPresence } from "./helpers/ably-publications";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { publishedChannelMessages } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import {
  createInvoiceGrantFixture,
  ends as grantEnds,
  grantInvoice,
  teamPrice,
} from "./helpers/stripe-invoice-grants";

function serviceCapabilities(...extra: string[]) {
  return [
    NODE_TUNNEL_V3_CAPABILITY,
    "node.v3.presence.v1",
    "node.service.v1",
    "node.resources.v1",
    ...extra,
  ];
}

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [...nodeTunnelRoutes, ...remoteDevicesRoutes],
});
const nodeTunnelApi = app(nodeTunnelContract);
const remoteDevicesApi = app(remoteDevicesContract);

function member(): ApiTestUser & { readonly orgId: string } {
  const userId = `user_${randomUUID()}`;
  return {
    userId,
    orgId: `org_${randomUUID()}`,
    orgRole: "org:admin",
    email: `${userId}@example.test`,
  };
}

function decodeSegment(segment: string | undefined): unknown {
  return JSON.parse(Buffer.from(segment ?? "", "base64url").toString("utf8"));
}

describe("node tunnel routes", () => {
  it("approves, dials, renews and revokes a device for a standalone agent", async () => {
    setupOkouRelayEnv();
    const owner = member();
    const installationId = randomUUID();
    const { hostId, v3Channel } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      installationId,
      hostName: "Mac",
      supportedCapabilities: serviceCapabilities(
        "node.screen.v2",
        "node.chrome.v2",
      ),
      irohTransport: makeIrohTransport(installationId).transport,
    });
    serveAblyPresence(context, v3Channel, owner.userId);
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    await accept(
      remoteDevicesApi.createAgentSession({ headers, body: { connect: true } }),
      [404],
    );
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteAgentSessions]: true,
      [FeatureSwitchKey.OkouChromeExtension]: true,
    });
    const clerk = createRouteMocks(context).clerk;
    clerk.session(owner.userId, owner.orgId);
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [{ organization: { id: owner.orgId }, role: "org:admin" }],
      totalCount: 1,
    });
    const agent = async (connect: boolean) => {
      const session = await accept(
        remoteDevicesApi.createAgentSession({ headers, body: { connect } }),
        [200],
      );
      return { authorization: "Bearer " + session.body.token };
    };
    const caller = await agent(true);
    await accept(
      remoteDevicesApi.createAgentSession({
        headers: caller,
        body: { connect: true },
      }),
      [401],
    );
    const directory = await accept(
      remoteDevicesApi.listForAgent({ headers: caller, query: {} }),
      [200],
    );
    expect(directory.body.devices).toMatchObject([
      { id: hostId, accessAllowed: false },
    ]);
    const dial = (renewEndpoint?: string, credential = caller) => {
      return nodeTunnelApi.connectV3({
        headers: credential,
        query: { service: "control", renewEndpoint },
        body: { connectionId: hostId, services: ["svc:chrome"] },
      });
    };
    await accept(dial(), [403]);
    const items = JSON.stringify([
      {
        deviceId: hostId,
        service: "control",
        operations: ["exec", "fs", "desktop", "resources"],
        reason: "Test the build",
      },
    ]);
    const request = async () => {
      const actionId = randomUUID();
      await accept(
        remoteDevicesApi.requestAccess({
          headers: caller,
          body: { actionId, items },
        }),
        [204],
      );
      return { actionId };
    };
    const denied = await request();
    await accept(
      remoteDevicesApi.decideAccess({
        headers,
        params: denied,
        body: { action: "deny" },
      }),
      [204],
    );
    expect(
      (
        await accept(
          remoteDevicesApi.accessRequest({ headers: caller, params: denied }),
          [200],
        )
      ).body.status,
    ).toBe("denied");
    const approve = { action: "approve", expiresIn: "1h" } as const;
    await accept(
      remoteDevicesApi.decideAccess({ headers, params: denied, body: approve }),
      [404],
    );
    const params = await request();
    const read = await accept(
      remoteDevicesApi.accessRequest({ headers, params }),
      [200],
    );
    expect(read.body).toStrictEqual({ ...params, items, status: "pending" });
    const other = { ...member(), orgId: owner.orgId };
    await updateFeatureSwitchesForUser(context, other, {
      [FeatureSwitchKey.RemoteAgentSessions]: true,
    });
    await accept(remoteDevicesApi.accessRequest({ headers, params }), [404]);
    await accept(
      remoteDevicesApi.decideAccess({ headers, params, body: approve }),
      [404],
    );
    clerk.session(owner.userId, owner.orgId);
    await accept(
      remoteDevicesApi.decideAccess({ headers: caller, params, body: approve }),
      [401],
    );
    await accept(
      remoteDevicesApi.decideAccess({ headers, params, body: approve }),
      [204],
    );
    await accept(
      remoteDevicesApi.decideAccess({ headers, params, body: approve }),
      [404],
    );
    expect(
      (
        await accept(
          remoteDevicesApi.accessRequest({ headers: caller, params }),
          [200],
        )
      ).body.status,
    ).toBe("approved");
    await accept(dial(undefined, await agent(false)), [401]);
    const first = await accept(dial(), [200]);
    const endpoint = first.body.target.endpointId;
    const browserSession = (ticket: string) => {
      return object({ chrome_run: string() }).parse(
        decodeSegment(ticket.split(".")[1]),
      ).chrome_run;
    };
    const session = browserSession(first.body.ticket);
    await withMockNowForTest(now() + 601_000, async () => {
      await accept(dial(endpoint), [401]);
    });
    const renewed = await accept(dial(endpoint), [200]);
    expect(browserSession(renewed.body.ticket)).toBe(session);
    expect(
      browserSession(
        (await accept(dial(undefined, await agent(true)), [200])).body.ticket,
      ),
    ).not.toBe(session);
    await accept(
      nodeTunnelApi.connectV3({
        headers: caller,
        query: { service: "network" },
        body: { connectionId: hostId, services: ["tcp"] },
      }),
      [403],
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params: { deviceId: hostId },
        body: { service: "control", action: "deny" },
      }),
      [204],
    );
    await accept(dial(endpoint), [403]);
    await accept(dial(), [403]);
  });

  it("limits Chrome discovery to enabled Desktop hosts with a live Control grant, including on renewal", async () => {
    setupOkouRelayEnv();
    const owner = member();
    const installationId = randomUUID();
    const identity = makeIrohTransport(installationId);
    const { hostId, v3Channel } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      installationId,
      hostName: "Mac",
      supportedCapabilities: serviceCapabilities(
        "node.screen.v2",
        "node.chrome.v2",
      ),
      irohTransport: identity.transport,
    });
    const lookups = serveAblyPresence(context, v3Channel, owner.userId);
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const connect = (renewEndpoint?: string) => {
      return nodeTunnelApi.connectV3({
        headers,
        query: { service: "control", renewEndpoint },
        body: { connectionId: hostId, services: ["svc:chrome-profiles"] },
      });
    };
    const toggle = async (enabled: boolean) => {
      await updateFeatureSwitchesForUser(context, owner, {
        [FeatureSwitchKey.OkouChromeExtension]: enabled,
      });
    };
    await accept(connect(), [409]);
    await toggle(true);
    await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId: hostId, services: ["svc:chrome"] },
      }),
      [403],
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params: { deviceId: hostId },
        body: { service: "forward", action: "allow", expiresIn: "always" },
      }),
      [204],
    );
    await accept(connect(), [403]);
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params: { deviceId: hostId },
        body: { service: "control", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const allowed = await accept(connect(), [200]);
    expect(lookups).toContain(owner.userId);
    const payload = decodeSegment(allowed.body.ticket.split(".")[1]);
    expect(payload).toMatchObject({
      operations: ["chrome-profiles"],
      access_exp: expect.any(Number),
    });
    expect(payload).not.toHaveProperty("owner");
    expect(payload).not.toHaveProperty("chrome_run");
    expect(allowed.body.ticketExp).toBeLessThanOrEqual(
      Math.floor(now() / 1000) + 90,
    );
    const endpoint = allowed.body.target.endpointId;
    await accept(connect(endpoint), [200]);
    await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: hostId,
          services: ["svc:chrome-profiles", "svc:fs"],
        },
      }),
      [409],
    );
    await toggle(false);
    await accept(connect(endpoint), [409]);
    await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId: hostId, services: ["svc:fs"] },
      }),
      [200],
    );
    await toggle(true);
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params: { deviceId: hostId },
        body: { service: "control", action: "deny" },
      }),
      [204],
    );
    await accept(connect(endpoint), [403]);
  });
  it("hides foreign connections and reports a stopped host as offline", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const teammate = { ...member(), orgId: owner.orgId };
    const host = await desktops.startComputerUseHost(owner, {
      hostName: "Node Mac",
      supportedCapabilities: serviceCapabilities(),
    });
    const teammateHost = await desktops.startComputerUseHost(teammate, {
      hostName: "Teammate Mac",
      supportedCapabilities: serviceCapabilities(),
    });
    const requestAccess = async <Status extends 200 | 404 | 409>(
      connectionId: string,
      status: Status,
    ) => {
      createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
      const ticket = await accept(
        nodeTunnelApi.connectV3({
          headers,
          query: { service: "control" },
          body: { connectionId, services: ["svc:fs"] },
        }),
        [status],
      );
      return ticket;
    };

    // A teammate's connection answers exactly like one that does not exist.
    const missing = await requestAccess(randomUUID(), 404);
    const foreign = await requestAccess(teammateHost.hostId, 404);
    expect(missing.body.error.code).toBe("NOT_FOUND");
    expect(foreign.body).toStrictEqual(missing.body);

    // A stopped host is offline, not missing.
    await desktops.stopComputerUseHost(host.connection);
    const offline = await requestAccess(host.hostId, 409);
    expect(offline.body.error.code).toBe("HOST_OFFLINE");
  });

  it("changes control together without changing the port forwarding grant", async () => {
    const owner = member();
    const { hostId: deviceId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      supportedCapabilities: serviceCapabilities("node.screen.v2"),
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const params = { deviceId };
    const policies = async () => {
      const result = await accept(remoteDevicesApi.list({ headers }), [200]);
      return result.body.devices.find((d) => {
        return d.id === deviceId;
      });
    };
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "control", action: "allow", expiresIn: "2h" },
      }),
      [204],
    );
    const device = await policies();
    const expiresAt = device?.resourcePolicy?.expiresAt;
    expect(expiresAt).toStrictEqual(expect.any(String));
    expect(device?.services).toStrictEqual([
      { service: "exec", action: "allow", expiresAt },
      { service: "fs", action: "allow", expiresAt },
      { service: "forward", action: "ask", expiresAt: null },
      { service: "desktop", action: "allow", expiresAt },
    ]);
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "forward", action: "allow", expiresIn: "always" },
      }),
      [204],
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "control", action: "ask" },
      }),
      [204],
    );
    await expect(policies()).resolves.toMatchObject({
      resourcePolicy: { action: "ask" },
      services: [
        { action: "ask" },
        { action: "ask" },
        { service: "forward", action: "allow", expiresAt: null },
        { action: "ask" },
      ],
    });
  });

  it("keeps independent Mac deadlines after a batch grant", async () => {
    setupOkouRelayEnv();
    const owner = member();
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    const installationId = randomUUID();
    const { hostId: connectionId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      installationId,
      irohTransport: makeIrohTransport(installationId).transport,
      supportedCapabilities: serviceCapabilities("node.screen.v2"),
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const params = { deviceId: connectionId };
    const policies = async () => {
      const result = await accept(remoteDevicesApi.list({ headers }), [200]);
      return result.body.devices.find((d) => {
        return d.id === connectionId;
      });
    };
    await expect(policies()).resolves.toMatchObject({
      batchAccess: true,
      unifiedAccess: true,
    });
    expect(
      (await policies())?.services?.map(({ action }) => {
        return action;
      }),
    ).toStrictEqual(["ask", "ask", "ask", "ask"]);
    await accept(
      remoteDevicesApi.setAccess({ headers, params, body: { mode: "always" } }),
      [400],
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "desktop", action: "allow", expiresIn: "always" },
      }),
      [204],
    );
    const fileTicket = () => {
      return nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId, services: ["svc:meta", "svc:fs"] },
      });
    };
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "all", action: "allow", expiresIn: "2h" },
      }),
      [204],
    );
    const allowed = await policies();
    expect(allowed?.accessAllowed).toBeTruthy();
    expect(allowed?.accessExpiresAt).toStrictEqual(expect.any(String));
    expect(allowed?.services).toStrictEqual(
      expect.arrayContaining([
        { service: "fs", action: "allow", expiresAt: allowed?.accessExpiresAt },
        {
          service: "desktop",
          action: "allow",
          expiresAt: allowed?.accessExpiresAt,
        },
      ]),
    );
    const file = await accept(fileTicket(), [200]);
    const renewed = await accept(fileTicket(), [200]);
    const subject = (ticket: string) => {
      return object({ sub: string() }).parse(
        decodeSegment(ticket.split(".")[1]),
      ).sub;
    };
    expect(subject(renewed.body.ticket)).toBe(subject(file.body.ticket));
    expect(decodeSegment(file.body.ticket.split(".")[1])).toMatchObject({
      scope: ["svc:control"],
      operations: ["meta", "fs", "terminal", "desktop"],
    });
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    expect((await policies())?.unifiedAccess).toBeUndefined();
    await withMockNowForTest(now() + 3_601_000, async () => {
      expect((await policies())?.services).toStrictEqual(
        expect.arrayContaining([
          { service: "fs", action: "ask", expiresAt: null },
          {
            service: "desktop",
            action: "allow",
            expiresAt: allowed?.accessExpiresAt,
          },
        ]),
      );
    });
    await withMockNowForTest(now() + 7_201_000, async () => {
      expect((await policies())?.services).toStrictEqual(
        expect.arrayContaining([
          { service: "fs", action: "ask", expiresAt: null },
          { service: "desktop", action: "ask", expiresAt: null },
        ]),
      );
    });
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "mac", action: "deny" },
      }),
      [204],
    );
    expect((await policies())?.services).toStrictEqual(
      expect.arrayContaining([
        { service: "fs", action: "deny", expiresAt: null },
        { service: "desktop", action: "deny", expiresAt: null },
      ]),
    );
  });

  const ED25519_SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");

  const verifyRelayToken = (
    token: string,
    publicKeyBase64Url: string,
    nowSec = Math.floor(now() / 1000),
  ) => {
    const parts = token.split(".");
    expect(parts).toHaveLength(3);
    const [prefix, encodedPayload, encodedSig] = parts;
    expect(prefix).toBe("okr1");
    const publicKey = createPublicKey({
      key: Buffer.concat([
        ED25519_SPKI_PREFIX,
        Buffer.from(publicKeyBase64Url, "base64url"),
      ]),
      format: "der",
      type: "spki",
    });
    expect(
      verify(
        null,
        Buffer.from(`${prefix}.${encodedPayload}`, "utf8"),
        publicKey,
        Buffer.from(encodedSig ?? "", "base64url"),
      ),
    ).toBeTruthy();
    const payload = decodeSegment(encodedPayload) as {
      readonly env: string;
      readonly userId: string;
      readonly orgId: string;
      readonly exp: number;
      readonly scopes?: readonly string[];
    };
    expect(payload.exp).toBeGreaterThanOrEqual(nowSec + 86_395);
    expect(payload.exp).toBeLessThanOrEqual(nowSec + 86_460);
    return payload;
  };

  it("binds a browser bridge to the owner, fresh challenge and signed remote routes", async () => {
    setupOkouRelayEnv();
    const hosts = createComputerUseBddApi(context);
    const owner = member();
    const register = async (user: ApiTestUser & { orgId: string }) => {
      const installationId = randomUUID();
      const identity = makeIrohTransport(installationId);
      const { hostId } = await hosts.startComputerUseHost(user, {
        installationId,
        supportedCapabilities: serviceCapabilities(),
        irohTransport: identity.transport,
      });
      const challenge = randomUUID();
      const nonce = randomUUID();
      const signature = identity.sign(
        `okou-loopback-v3\n${hostId}\n${challenge}\n${nonce}`,
      );
      return { hostId, nonce, challenge, signature };
    };
    const foreign = await register(member());
    await publicPlanLifecycle(context, owner).update("active");
    const local = await register(owner);
    const remote = await register(owner);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const connect = (bridge: typeof local) => {
      return nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: remote.hostId,
          services: ["svc:meta", "svc:fs", "svc:resources"],
          bridge,
        },
      });
    };
    await accept(connect(foreign), [403]);
    await accept(connect({ ...local, challenge: randomUUID() }), [403]);
    const { body } = await accept(connect(local), [200]);
    expect(body.bridgeNonce).toBe(local.nonce);
    expect(decodeSegment(body.ticket.split(".")[1])).toMatchObject({
      aud: remote.hostId,
      eid: body.target.endpointId,
      bridge: {
        nonce: local.nonce,
        relayUrls: body.target.relayUrls,
        directAddrs: body.target.directAddrs,
      },
    });
  });

  it("gives a verified native bridge only direct routes while relay credentials are unavailable", async () => {
    setupOkouRelayEnv();
    const hosts = createComputerUseBddApi(context);
    const owner = member();
    const installationId = randomUUID();
    const identity = makeIrohTransport(installationId);
    const { hostId } = await hosts.startComputerUseHost(owner, {
      installationId,
      supportedCapabilities: serviceCapabilities(),
      irohTransport: identity.transport,
    });
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", undefined);
    const challenge = randomUUID();
    const nonce = randomUUID();
    const signature = identity.sign(
      `okou-loopback-v3\n${hostId}\n${challenge}\n${nonce}`,
    );
    const { body } = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: hostId,
          services: ["svc:meta"],
          bridge: { hostId, challenge, nonce, signature },
        },
      }),
      [200],
    );
    expect(body.target).toStrictEqual({
      nodeId: hostId,
      endpointId: identity.endpointId,
      relayUrls: [],
      directAddrs: identity.transport.directAddrs,
    });
    expect(decodeSegment(body.ticket.split(".")[1])).toMatchObject({
      eid: identity.endpointId,
      bridge: {
        nonce,
        relayUrls: [],
        directAddrs: identity.transport.directAddrs,
      },
    });
  });

  it("records a host kind on stream failure only after authorization", async () => {
    const owner = member();
    // Desktop can advertise terminal support without a fresh transport proof.
    const { hostId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      hostName: "Office Mac",
      supportedCapabilities: serviceCapabilities("node.terminal.v1"),
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const sessionId = randomUUID();
    for (const operation of ["desktop", "terminal"] as const) {
      const result = await accept(
        nodeTunnelApi.authorizeStream({
          headers,
          body: { connectionId: hostId, operation, sessionId },
        }),
        [409],
      );
      expect(result.body.error.code).toBe("HOST_UNSUPPORTED");
    }

    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const history = await accept(
      audit.list({ headers, query: { connectionId: hostId } }),
      [200],
    );
    expect(history.body.events).toMatchObject([
      {
        outcome: "failure",
        connectionKind: "desktop",
        deviceName: "Office Mac",
        details: { operation: "terminal", status: 409 },
      },
      {
        outcome: "failure",
        connectionKind: null,
        deviceName: null,
        details: { operation: "remote_desktop", status: 409 },
      },
    ]);
  });

  it.each([true, false])(
    "gates signed Agent grants on the switch and host capability (capable: %s)",
    async (capable) => {
      const owner = member();
      const installationId = randomUUID();
      const { connection: current } = await createComputerUseBddApi(
        context,
      ).startComputerUseHost(owner, {
        installationId,
        supportedCapabilities: serviceCapabilities(
          "node.terminal.v1",
          ...(capable ? ["node.agent.v1"] : []),
        ),
        irohTransport: makeIrohTransport(installationId).transport,
      });
      context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
      createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
      const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
      const host = directory.body.devices
        .flatMap((device) => {
          return device.connections;
        })
        .find((item) => {
          return item.id === current.hostId;
        });
      expect(host?.supportsTerminal).toBeTruthy();
      expect(!!host?.supportsAgent).toBe(capable);
      const sessionId = randomUUID();
      const authorize = (connectionId: string) => {
        return nodeTunnelApi.authorizeStream({
          headers,
          body: { connectionId, sessionId, operation: "agent" },
        });
      };
      await updateFeatureSwitchesForUser(context, owner, {
        [FeatureSwitchKey.LocalCodingAgents]: false,
      });
      await accept(authorize(current.hostId), [409]);
      await updateFeatureSwitchesForUser(context, owner, {
        [FeatureSwitchKey.LocalCodingAgents]: true,
      });
      if (!capable) {
        await accept(authorize(current.hostId), [409]);
        return;
      }
      const grant = await accept(authorize(current.hostId), [200]);
      expect(decodeSegment(grant.body.ticket.split(".")[1])).toMatchObject({
        aud: current.hostId,
        access_version: { generation: current.connectionGeneration },
        operation: "agent",
        sessionId,
      });
    },
  );

  it("signs a terminal grant for one browser session on the current host generation", async () => {
    const owner = member();
    const installationId = randomUUID();
    const { transport } = makeIrohTransport(installationId);
    const { connection } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      installationId,
      supportedCapabilities: serviceCapabilities("node.terminal.v1"),
      irohTransport: transport,
    });
    context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const sessionId = randomUUID();
    const before = Math.floor(now() / 1000);
    const grant = await accept(
      nodeTunnelApi.authorizeStream({
        headers,
        body: {
          connectionId: connection.hostId,
          sessionId,
          operation: "terminal",
        },
      }),
      [200],
    );
    const [header, claims, signature] = grant.body.ticket.split(".");
    const keys = await accept(nodeTunnelApi.keys({}), [200]);
    const [key] = keys.body.keys;
    if (!key || !signature) {
      throw new Error("Missing ticket signature or key");
    }
    expect(decodeSegment(header)).toMatchObject({
      typ: "okou-node-stream",
      kid: key.kid,
    });
    expect(
      verify(
        null,
        Buffer.from(`${header}.${claims}`),
        createPublicKey({
          key: Buffer.concat([
            ED25519_SPKI_PREFIX,
            Buffer.from(key.publicKey, "base64url"),
          ]),
          format: "der",
          type: "spki",
        }),
        Buffer.from(signature, "base64url"),
      ),
    ).toBeTruthy();
    const payload = decodeSegment(claims);
    expect(payload).toMatchObject({
      iss: "okou-api",
      aud: connection.hostId,
      eid: transport.endpointId,
      sub: `${owner.orgId}:${owner.userId}:owner`,
      access_version: { generation: connection.connectionGeneration },
      operation: "terminal",
      sessionId,
      jti: grant.body.id,
    });
    const expires = object({ exp: zNumber() }).parse(payload).exp;
    expect(expires).toBeGreaterThanOrEqual(before + 45);
    expect(expires).toBeLessThanOrEqual(Math.floor(now() / 1000) + 45);
  });

  it("publishes service revocation to the current V3 host generation", async () => {
    setupOkouRelayEnv();
    const owner = member();
    const hosts = createComputerUseBddApi(context);
    const installationId = randomUUID();
    const { connection, v3Channel } = await hosts.startComputerUseHost(owner, {
      installationId,
      supportedCapabilities: serviceCapabilities("node.terminal.v1"),
      irohTransport: makeIrohTransport(installationId).transport,
    });
    const connectionId = connection.hostId;
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId, services: ["svc:meta", "svc:fs"] },
      }),
      [200],
    );
    const initial = await hosts.v3Access(connection);
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const params = { deviceId: connectionId };
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );
    expect((await hosts.v3Access(connection)).body).toStrictEqual({
      generation: connection.connectionGeneration,
      control: initial.body.control + 1,
      network: initial.body.network,
    });
    expect(
      publishedChannelMessages(context.mocks, "accessChanged"),
    ).toContainEqual({ channel: v3Channel, payload: null });
  });

  it("registers verified iroh v3 hosts and mints eid-bound tickets + relay.okou.site relays + 24-hour relay tokens", async () => {
    const { publicKeyBase64Url } = setupOkouRelayEnv();
    const owner = member();
    const computerUse = createComputerUseBddApi(context);

    const v3Install = randomUUID();
    // An arbitrary home hint cannot add a relay to the directory.
    const v3Identity = makeIrohTransport(v3Install, {
      relayUrls: ["https://unlisted.example.org"],
    });
    const v3Host = await computerUse.startComputerUseHost(owner, {
      installationId: v3Install,
      hostName: "Okou V3 Mac",
      supportedCapabilities: serviceCapabilities(),
      irohTransport: v3Identity.transport,
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);

    await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId: v3Host.hostId, services: ["svc:exec"] },
      }),
      [403],
    );

    const connected = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: v3Host.hostId,
          services: ["svc:meta", "svc:fs"],
        },
      }),
      [200],
    );
    expect(connected.body.target).toMatchObject({
      nodeId: v3Host.hostId,
      endpointId: v3Identity.endpointId,
      relayUrls: standardRelayUrls,
      directAddrs: ["192.168.1.50:51820"],
    });
    expect(connected.body.target.relayToken).toBeDefined();
    expect(
      verifyRelayToken(
        connected.body.target.relayToken ?? "",
        publicKeyBase64Url,
      ),
    ).toMatchObject({
      env: "preview",
      userId: owner.userId,
      orgId: owner.orgId,
      scopes: ["standard"],
    });
    const ticketPayload = decodeSegment(connected.body.ticket.split(".")[1]);
    expect(ticketPayload).toMatchObject({
      aud: v3Host.hostId,
      access_version: {
        generation: v3Host.connection.connectionGeneration,
        control: 0,
        network: 0,
      },
      eid: v3Identity.endpointId,
      scope: ["svc:control"],
      operations: ["meta", "fs", "terminal", "desktop"],
    });

    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const dirV3 = directory.body.devices.find((d) => {
      return d.id === v3Host.hostId;
    });
    expect(dirV3?.supportsTunnelV3).toBeTruthy();
  });

  it("rejects malformed, plaintext HTTP, and public n0 relay origins on host registration", async () => {
    const owner = member();
    const computerUse = createComputerUseBddApi(context);
    const installId = randomUUID();
    const base = makeIrohTransport(installId);

    const invalid = await computerUse.registerComputerUseHostRejected(owner, {
      installationId: installId,
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...base.transport,
        relayUrls: ["https://relay.example.org/path"],
      },
    });
    expect(invalid.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    const rawRegister = setupRawAppRequest({
      context,
      routes: nodeTunnelRoutes,
    });
    for (const badRelay of [
      "http://127.0.0.1:3340",
      "https://use1-1.relay.n0.iroh-canary.iroh.link",
      "https://relay.iroh.network",
      "https://relay.n0.computer",
      "https://relay.n0.network",
      "https://user:pass@relay.okou.ai",
    ]) {
      const rejected = await rawRegister("/api/node-tunnel/v3/register", {
        method: "POST",
        headers: {
          ...headers,
          "content-type": "application/json",
        },
        body: JSON.stringify({
          installationId: installId,
          hostName: "Bad Relay Host",
          appVersion: "1.27.0",
          osVersion: "macOS 15",
          supportedCapabilities: serviceCapabilities(),
          permissions: { accessibility: true, screenRecording: true },
          irohTransport: {
            ...base.transport,
            relayUrls: [badRelay],
          },
        }),
      });
      expect(rejected.status).toBe(403);
      const payload = rejected.body as {
        readonly error?: { readonly code?: string };
      } | null;
      expect(payload?.error?.code).toBe("INVALID_IROH_TRANSPORT");
    }
  });

  it("rejects tampered endpointProof and stale proofTimestamp on host registration", async () => {
    const owner = member();
    const computerUse = createComputerUseBddApi(context);
    const installId = randomUUID();

    // Tampered endpointProof (signed for wrong installationId)
    const badProof = makeIrohTransport(installId, { tamperProof: true });
    const badProofRes = await computerUse.registerComputerUseHostRejected(
      owner,
      {
        installationId: installId,
        supportedCapabilities: serviceCapabilities(),
        irohTransport: badProof.transport,
      },
    );
    expect(badProofRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Stale proofTimestamp (> 300s skew)
    const good = makeIrohTransport(installId);
    const staleRes = await computerUse.registerComputerUseHostRejected(owner, {
      installationId: installId,
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...good.transport,
        proofTimestamp: good.transport.proofTimestamp - 600,
      },
    });
    expect(staleRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");
  });

  it("returns 503 IROH_TRANSPORT_UNAVAILABLE when a V3 host lacks verified irohTransport, delivers relay.okou.site relays + 24-hour tokens, and refreshes tokens on state sync after five minutes", async () => {
    const brokenOwner = member();
    const healthyOwner = member();
    const computerUse = createComputerUseBddApi(context);
    const { publicKeyBase64Url } = setupOkouRelayEnv("staging");

    // 1. Host advertises node.tunnel.v3 without irohTransport -> connectV3 MUST
    // return 503 IROH_TRANSPORT_UNAVAILABLE.
    const brokenV3Host = await computerUse.startComputerUseHost(brokenOwner, {
      hostName: "Broken V3 Host",
      supportedCapabilities: serviceCapabilities(),
    });
    expect(brokenV3Host.irohRelays).toStrictEqual(standardRelayUrls);
    expect(
      verifyRelayToken(brokenV3Host.irohRelayToken ?? "", publicKeyBase64Url),
    ).toMatchObject({
      env: "staging",
      userId: brokenOwner.userId,
      orgId: brokenOwner.orgId,
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: brokenOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      brokenOwner.userId,
      brokenOwner.orgId,
    );

    const unavailable = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: brokenV3Host.hostId,
          services: ["svc:meta", "svc:fs"],
        },
      }),
      [503],
    );
    expect(unavailable.body.error.code).toBe("IROH_TRANSPORT_UNAVAILABLE");

    // 2. Healthy V3 host receives relay.okou.site relays + signed 24-hour token
    // on register, state, and /v3/connect.
    const installId = randomUUID();
    const healthyIdentity = makeIrohTransport(installId);
    const healthyV3Host = await computerUse.startComputerUseHost(healthyOwner, {
      installationId: installId,
      hostName: "Okou Relay V3 Mac",
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...healthyIdentity.transport,
        relayUrls: ["https://wnam.relay.okou.site"],
      },
    });
    expect(healthyV3Host.irohRelays).toStrictEqual(standardRelayUrls);
    expect(healthyV3Host.irohRelayToken).toBeDefined();

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: healthyOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      healthyOwner.userId,
      healthyOwner.orgId,
    );

    // 3. More than 5 minutes later (> 300s proof skew window), state updates
    // omitting irohTransport succeed, keep verified irohTransport live, and
    // return the full relay list with a freshly signed 24-hour token.
    await withMockNowForTest(now() + 600_000, async () => {
      const state = await computerUse.syncComputerUseHostState(
        healthyV3Host.connection,
        {
          installationId: installId,
          hostName: "Okou Relay V3 Mac",
          supportedCapabilities: serviceCapabilities(),
        },
      );
      expect(state.ok).toBeTruthy();
      expect(state.irohRelays).toStrictEqual(standardRelayUrls);
      expect(
        verifyRelayToken(state.irohRelayToken ?? "", publicKeyBase64Url),
      ).toMatchObject({
        env: "staging",
        userId: healthyOwner.userId,
        orgId: healthyOwner.orgId,
      });

      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: healthyOwner.userId }],
      });
      createRouteMocks(context).clerk.session(
        healthyOwner.userId,
        healthyOwner.orgId,
      );
      const connected = await accept(
        nodeTunnelApi.connectV3({
          headers,
          query: { service: "control" },
          body: {
            connectionId: healthyV3Host.hostId,
            services: ["svc:meta", "svc:fs"],
          },
        }),
        [200],
      );
      expect(connected.body.target.endpointId).toBe(healthyIdentity.endpointId);
      expect(connected.body.target.relayUrls).toStrictEqual(
        standardRelayUrlsWithWnamHome,
      );
      expect(
        verifyRelayToken(
          connected.body.target.relayToken ?? "",
          publicKeyBase64Url,
        ),
      ).toMatchObject({
        env: "staging",
        userId: healthyOwner.userId,
        orgId: healthyOwner.orgId,
      });
    });
  });

  it("requires relays for browser WASM but renews the connected peer independently", async () => {
    const owner = member();
    const computerUse = createComputerUseBddApi(context);
    const installId = randomUUID();
    const identity = makeIrohTransport(installId);

    setupOkouRelayEnv();
    const host = await computerUse.startComputerUseHost(owner, {
      installationId: installId,
      hostName: "Fail-Closed V3 Mac",
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...identity.transport,
        relayUrls: ["https://wnam.relay.okou.site"],
      },
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);

    mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", undefined);
    const missingKeyConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: host.hostId,
          services: ["svc:meta"],
        },
      }),
      [503],
    );
    expect(missingKeyConnect.body.error.code).toBe("IROH_RELAY_UNAVAILABLE");
    context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
    const offline = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId: host.hostId, services: ["svc:meta"] },
      }),
      [409],
    );
    expect(offline.body.error.code).toBe("HOST_OFFLINE");
    const renew = (renewEndpoint: string) => {
      return nodeTunnelApi.connectV3({
        headers,
        query: { service: "control", renewEndpoint },
        body: { connectionId: host.hostId, services: ["svc:meta"] },
      });
    };
    await accept(renew("ab".repeat(32)), [403]);
    const renewed = await accept(renew(identity.endpointId), [200]);
    expect(renewed.body.target).toStrictEqual({
      nodeId: host.hostId,
      endpointId: identity.endpointId,
      relayUrls: [],
      directAddrs: [],
    });
    expect(decodeSegment(renewed.body.ticket.split(".")[1])).toMatchObject({
      aud: host.hostId,
      eid: identity.endpointId,
      scope: ["svc:control"],
    });

    await computerUse.stopComputerUseHost(host.connection);
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const stopped = await accept(renew(identity.endpointId), [409]);
    expect(stopped.body.error.code).toBe("HOST_OFFLINE");
  });

  it("updates relay access from a Stripe subscription and revokes removed scopes on the next sync", async () => {
    const owner = member();
    const plan = publicPlanLifecycle(context, owner);
    await plan.update("active");
    const computerUse = createComputerUseBddApi(context);
    const { publicKeyBase64Url } = setupOkouRelayEnv();
    const installationId = randomUUID();
    const runtime = {
      installationId,
      hostName: "Subscription host",
      irohTransport: makeIrohTransport(installationId).transport,
      supportedCapabilities: serviceCapabilities(),
    };
    const host = await computerUse.startComputerUseHost(owner, runtime);
    expect(host.irohRelays).toStrictEqual(standardRelayUrls);

    await plan.update("active", {
      cn2RelayAllowed: "true",
      relayScopes: " cn2-ap, cn2-ap, unknown-scope, ,",
    });
    const granted = await computerUse.syncComputerUseHostState(
      host.connection,
      runtime,
    );
    expect(granted.irohRelays).toContain("https://ap-cn2.relay.okou.site");
    expect(granted.irohRelays).not.toContain("https://us-cn2.relay.okou.site");
    expect(
      verifyRelayToken(granted.irohRelayToken ?? "", publicKeyBase64Url).scopes,
    ).toStrictEqual(["cn2-ap", "standard"]);

    // A ninth, IP-addressed relay must not evict any of the eight existing routes.
    await plan.update("active", {
      relayScopes: "cn-beijing,cn2-ap,cn2-us",
    });
    const expanded = await computerUse.syncComputerUseHostState(
      host.connection,
      runtime,
    );
    const relays = [
      "https://49.233.36.41",
      "https://ap-cn2.relay.okou.site",
      "https://us-cn2.relay.okou.site",
      ...standardRelayUrls,
    ].sort();
    expect(expanded.irohRelays).toStrictEqual(relays);
    expect(
      verifyRelayToken(expanded.irohRelayToken ?? "", publicKeyBase64Url)
        .scopes,
    ).toStrictEqual(["cn-beijing", "cn2-ap", "cn2-us", "standard"]);

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const dial = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: { connectionId: host.hostId, services: ["svc:meta"] },
      }),
      [200],
    );
    expect(dial.body.target.relayRegions).toMatchObject({
      "49.233.36.41": "cn-beijing",
      "ap-cn2.relay.okou.site": "ap-cn2",
      "us-cn2.relay.okou.site": "us-cn2",
    });

    // A host may still report the full list when it loses the grant.
    await plan.update("active");
    const revoked = await computerUse.syncComputerUseHostState(
      host.connection,
      {
        ...runtime,
        irohTransport: makeIrohTransport(installationId, { relayUrls: relays })
          .transport,
      },
    );
    expect(revoked.irohRelays).toStrictEqual(standardRelayUrls);
    expect(
      verifyRelayToken(revoked.irohRelayToken ?? "", publicKeyBase64Url).scopes,
    ).toStrictEqual(["standard"]);
  });

  it("grants configured CN2 relays and signed scopes by org entitlement regardless of country or target home", async () => {
    const US_CN2_URL = "https://us-cn2.relay.okou.site";
    const AP_CN2_URL = "https://ap-cn2.relay.okou.site";
    const { publicKeyBase64Url } = setupOkouRelayEnv();
    const entitledRelayUrls = [
      AP_CN2_URL,
      US_CN2_URL,
      ...standardRelayUrls,
    ].sort();
    const entitledScopes = ["cn2-ap", "cn2-us", "standard"];
    const computerUse = createComputerUseBddApi(context);

    // 1. Ordinary org (cn2RelayAllowed = false): even a China host gets only
    // standard CF relays + a standard token without CN2 scopes, and any CN2
    // URL advertised by an unentitled host is stripped on connectV3.
    const unentitledOwner = member();
    const unentitledInstall = randomUUID();
    const unentitledIdentity = makeIrohTransport(unentitledInstall);
    const unentitledHost = await computerUse.startComputerUseHost(
      unentitledOwner,
      {
        installationId: unentitledInstall,
        hostName: "Unentitled CN Mac",
        supportedCapabilities: serviceCapabilities(),
        irohTransport: {
          ...unentitledIdentity.transport,
          relayUrls: [AP_CN2_URL, "https://apac.relay.okou.site"],
        },
        headers: { "cf-ipcountry": "CN" },
      },
    );
    expect(unentitledHost.irohRelays).toStrictEqual(standardRelayUrls);
    const unentitledHostClaims = verifyRelayToken(
      unentitledHost.irohRelayToken ?? "",
      publicKeyBase64Url,
    );
    expect(unentitledHostClaims.scopes).toStrictEqual(["standard"]);

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: unentitledOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      unentitledOwner.userId,
      unentitledOwner.orgId,
    );
    const unentitledConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        extraHeaders: { "cf-ipcountry": "US" },
        body: {
          connectionId: unentitledHost.hostId,
          services: ["svc:meta"],
        },
      }),
      [200],
    );
    expect(unentitledConnect.body.target.relayUrls).toStrictEqual(
      standardRelayUrls,
    );
    expect(unentitledConnect.body.target.relayRegions).toStrictEqual({
      "apac.relay.okou.site": "apac",
      "eeur.relay.okou.site": "eeur",
      "enam.relay.okou.site": "enam",
      "sam.relay.okou.site": "sam",
      "weur.relay.okou.site": "weur",
      "wnam.relay.okou.site": "wnam",
    });
    expect(
      verifyRelayToken(
        unentitledConnect.body.target.relayToken ?? "",
        publicKeyBase64Url,
      ).scopes,
    ).toStrictEqual(["standard"]);

    // 2. Entitled org: grant cn2RelayAllowed via signed Stripe plan-grant invoice.
    const grants = createInvoiceGrantFixture(context);
    const workspace = await grants.workspace();
    await grants.deliver(
      "invoice.paid",
      grantInvoice(workspace.customer, teamPrice, 1, {
        orgId: workspace.orgId,
        planExpiresAt: grantEnds,
        cn2RelayAllowed: "true",
      }),
    );
    // Re-register signing credentials after workspace() sets mockNow.
    const { publicKeyBase64Url: entitledPubKey } = setupOkouRelayEnv();

    const entitledOwner: ApiTestUser & { readonly orgId: string } = {
      ...workspace.admin,
      orgId: workspace.orgId,
      orgRole: "org:admin",
    };

    // A proxy exit in the US must not change the entitlement.
    const overseasInstall = randomUUID();
    const overseasIdentity = makeIrohTransport(overseasInstall);
    const overseasHost = await computerUse.startComputerUseHost(entitledOwner, {
      installationId: overseasInstall,
      hostName: "Entitled US Mac",
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...overseasIdentity.transport,
        relayUrls: ["https://wnam.relay.okou.site"],
      },
      headers: { "cf-ipcountry": "US" },
    });
    expect(overseasHost.irohRelays).toStrictEqual(entitledRelayUrls);
    expect(
      verifyRelayToken(overseasHost.irohRelayToken ?? "", entitledPubKey)
        .scopes,
    ).toStrictEqual(entitledScopes);

    const cnInstall = randomUUID();
    const cnIdentity = makeIrohTransport(cnInstall);
    const cnHost = await computerUse.startComputerUseHost(entitledOwner, {
      installationId: cnInstall,
      hostName: "Entitled CN DGX",
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...cnIdentity.transport,
        relayUrls: [AP_CN2_URL, US_CN2_URL, "https://apac.relay.okou.site"],
      },
      headers: { "cf-ipcountry": "CN" },
    });
    expect(cnHost.irohRelays).toStrictEqual(entitledRelayUrls);
    expect(
      verifyRelayToken(cnHost.irohRelayToken ?? "", entitledPubKey),
    ).toMatchObject({
      env: "preview",
      userId: entitledOwner.userId,
      orgId: entitledOwner.orgId,
      scopes: entitledScopes,
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: entitledOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      entitledOwner.userId,
      entitledOwner.orgId,
    );

    // The host's current relay stays first for all callers.
    for (const country of ["US", "CN"]) {
      const connected = await accept(
        nodeTunnelApi.connectV3({
          headers,
          query: { service: "control" },
          extraHeaders: { "cf-ipcountry": country },
          body: {
            connectionId: cnHost.hostId,
            services: ["svc:meta", "svc:fs"],
          },
        }),
        [200],
      );
      expect(connected.body.target.relayUrls).toStrictEqual(entitledRelayUrls);
      expect(
        verifyRelayToken(connected.body.target.relayToken ?? "", entitledPubKey)
          .scopes,
      ).toStrictEqual(entitledScopes);
    }

    // An older host may advertise only a standard relay.
    const standardHome = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: overseasHost.hostId,
          services: ["svc:meta"],
        },
      }),
      [200],
    );
    expect(standardHome.body.target.relayUrls).toStrictEqual([
      "https://wnam.relay.okou.site",
      ...entitledRelayUrls.slice(0, -1),
    ]);
    expect(
      verifyRelayToken(
        standardHome.body.target.relayToken ?? "",
        entitledPubKey,
      ).scopes,
    ).toStrictEqual(entitledScopes);

    // A dial can race a home relay change. Keep the advertised AP candidate
    // even when the last signed registration still lists US first.
    await computerUse.syncComputerUseHostState(cnHost.connection, {
      installationId: cnInstall,
      hostName: "Entitled CN DGX",
      supportedCapabilities: serviceCapabilities(),
      irohTransport: {
        ...cnIdentity.transport,
        relayUrls: [US_CN2_URL, AP_CN2_URL, "https://apac.relay.okou.site"],
      },
      headers: { "cf-ipcountry": "CN" },
    });
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: entitledOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      entitledOwner.userId,
      entitledOwner.orgId,
    );
    const duringSwitch = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        extraHeaders: { "cf-ipcountry": "US" },
        body: { connectionId: cnHost.hostId, services: ["svc:meta"] },
      }),
      [200],
    );
    expect(duringSwitch.body.target.relayUrls).toStrictEqual([
      US_CN2_URL,
      ...entitledRelayUrls.filter((url) => {
        return url !== US_CN2_URL;
      }),
    ]);
    expect(
      verifyRelayToken(
        duringSwitch.body.target.relayToken ?? "",
        entitledPubKey,
      ).scopes,
    ).toStrictEqual(entitledScopes);
  });

  it("filters mixed Control tickets even when a host still advertises local agents", async () => {
    setupOkouRelayEnv();
    const owner = member();
    await publicPlanLifecycle(context, owner).update("active");
    const hosts = createComputerUseBddApi(context);
    const install = randomUUID();
    const host = await hosts.startComputerUseHost(owner, {
      installationId: install,
      supportedCapabilities: serviceCapabilities("node.local-agent.v1"),
      irohTransport: makeIrohTransport(install).transport,
    });
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);

    const mixed = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: host.hostId,
          services: ["svc:meta", "svc:fs", "svc:resources", "svc:local-agent"],
        },
      }),
      [200],
    );
    expect(decodeSegment(mixed.body.ticket.split(".")[1])).toMatchObject({
      operations: ["meta", "fs", "resources", "terminal", "desktop"],
    });

    const standalone = await accept(
      nodeTunnelApi.connectV3({
        headers,
        query: { service: "control" },
        body: {
          connectionId: host.hostId,
          services: ["svc:local-agent"],
        },
      }),
      [409],
    );
    expect(standalone.body.error.code).toBe("HOST_UNSUPPORTED");
  });
});
