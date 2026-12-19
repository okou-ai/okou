import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { server } from "../../../mocks/server";
import { http, HttpResponse } from "msw";
import {
  createDecipheriv,
  createPublicKey,
  generateKeyPairSync,
  randomUUID,
  sign,
  verify,
} from "node:crypto";
import {
  NODE_TUNNEL_V3_CAPABILITY,
  nodeTunnelContract,
  type IrohHostTransport,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { computerUsePipeWakeEvent } from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";
import { literal, number, object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { computerUseRoutes } from "../computer-use";
import { featureSwitchesRoutes } from "../feature-switches";
import { nodeTunnelRoutes } from "../node-tunnel";
import { remoteDevicesRoutes } from "../remote-devices";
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

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...nodeTunnelRoutes,
    ...remoteDevicesRoutes,
    ...featureSwitchesRoutes,
  ],
});
const nodeTunnelApi = app(nodeTunnelContract);
const remoteDevicesApi = app(remoteDevicesContract);
const featureSwitchesApi = app(featureSwitchesContract);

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
  it.each([
    ["SIN", "zh-Hans", "新加坡"],
    ["SEA", "en-US", "Seattle"],
    ["TPE", "zh-Hant", "臺北"],
    ["ZZZ", "en-US", null],
  ])("returns the relay city for %s in %s", async (colo, locale, city) => {
    const owner = member();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const result = await accept(
      nodeTunnelApi.relayCity({ headers, query: { colo, locale } }),
      [200],
    );
    expect(result.body.city).toBe(city);
  });

  it("revokes every delegated agent pipe on a Mac", async () => {
    const owner = member();
    const { hostId: connectionId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.delegate.v1",
        "node.webrtc.v1",
      ],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const params = { deviceId: connectionId };
    const delegate = (...services: NodeTunnelService[]) => {
      return nodeTunnelApi.delegate({
        headers,
        body: { connectionId, services },
      });
    };
    await accept(delegate("tcp"), [403]);
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "mac", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await accept(delegate("tcp", "tcp"), [400]);
    const {
      body: { ticket, ticketExp },
    } = await accept(delegate("tcp"), [200]);
    const payload = decodeSegment(ticket.split(".")[1]);
    const { grant } = object({ grant: object({ pipeId: string() }) }).parse(
      payload,
    );
    expect(payload).toMatchObject({
      aud: connectionId,
      sub: `${owner.orgId}:${owner.userId}:${ticketExp}`,
      scope: ["tcp"],
      exp: ticketExp,
      access_exp: ticketExp,
      link: `relay:delegate:${grant.pipeId}`,
      grant: { port: 16, exp: ticketExp },
    });
    expect(ticketExp).toBeLessThanOrEqual(Math.floor(now() / 1000) + 300);
    const files = await accept(delegate("svc:fs"), [200]);
    const fileGrant = object({ grant: object({ pipeId: string() }) }).parse(
      decodeSegment(files.body.ticket.split(".")[1]),
    );
    const revoked: string[] = [];
    server.use(
      http.delete("*/v1/pipes/:pipeId", ({ params: keys }) => {
        revoked.push(String(keys.pipeId));
        return new HttpResponse(null, { status: 204 });
      }),
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );
    expect(revoked).toStrictEqual([fileGrant.grant.pipeId]);
    await accept(delegate("svc:fs"), [403]);
    await accept(delegate("tcp", "svc:fs"), [403]);
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "all", action: "allow", expiresIn: "2h" },
      }),
      [204],
    );
    await accept(delegate("svc:fs"), [403]);
    const another = await accept(delegate("tcp"), [200]);
    const anotherId = object({ grant: object({ pipeId: string() }) }).parse(
      decodeSegment(another.body.ticket.split(".")[1]),
    ).grant.pipeId;
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "mac", action: "deny" },
      }),
      [204],
    );
    expect(revoked.sort()).toStrictEqual(
      [grant.pipeId, fileGrant.grant.pipeId, anotherId].sort(),
    );
    await accept(delegate("tcp"), [403]);
    await accept(delegate("svc:fs"), [403]);
  });

  it("keeps owner sessions independent of denied agent services and limits them to owned devices", async () => {
    const owner = member();
    const desktops = createComputerUseBddApi(context);
    const capabilities = [
      "node.tunnel.v2",
      "node.resources.v1",
      "node.screen.v2",
    ];
    const { hostId: connectionId } = await desktops.startComputerUseHost(
      owner,
      { supportedCapabilities: capabilities },
    );
    const foreign = await desktops.startComputerUseHost(
      { ...member(), orgId: owner.orgId },
      { supportedCapabilities: capabilities },
    );
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params: { deviceId: connectionId },
        body: { service: "mac", action: "deny" },
      }),
      [204],
    );
    const result = await accept(remoteDevicesApi.list({ headers }), [200]);
    expect(result.body.devices).toContainEqual(
      expect.objectContaining({
        id: connectionId,
        ownerAccess: true,
        supportsResources: true,
        resourcePolicy: { action: "deny", expiresAt: null },
        services: expect.not.arrayContaining([
          expect.objectContaining({ service: "resources" }),
        ]),
        accessAllowed: false,
      }),
    );
    const ticket = await accept(
      nodeTunnelApi.createTicket({
        headers,
        query: { wake: "resources" },
        body: { connectionId, services: ["svc:resources"] },
      }),
      [200],
    );
    expect(ticket.body.grant).toMatchObject({
      mode: "tunnel",
      pipeId: expect.any(String),
    });
    const claims = decodeSegment(ticket.body.ticket.split(".")[1]);
    expect(claims).toMatchObject({
      owner: true,
      aud: connectionId,
      scope: ["svc:resources"],
    });
    expect(claims).not.toHaveProperty("link");
    await accept(
      nodeTunnelApi.createTicket({
        headers,
        body: { connectionId, services: ["svc:fs", "svc:meta"] },
      }),
      [200],
    );
    await accept(
      nodeTunnelApi.createPipe({ headers, body: { connectionId } }),
      [200],
    );
    await accept(
      nodeTunnelApi.openDesktop({
        query: { screen: "native" },
        headers,
        body: { connectionId },
      }),
      [200],
    );
    await accept(
      nodeTunnelApi.createTicket({
        headers,
        body: { connectionId, services: ["svc:exec"] },
      }),
      [403],
    );
    await accept(
      nodeTunnelApi.createTicket({
        headers,
        query: { wake: "resources" },
        body: { connectionId: foreign.hostId, services: ["svc:resources"] },
      }),
      [404],
    );
  });
  it("keeps legacy operations for old clients and pairs private streams without a second wake", async () => {
    const owner = member();
    const hosts = createComputerUseBddApi(context);
    const { connection } = await hosts.startComputerUseHost(owner, {
      rendezvous: true,
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.resources.v1",
        "node.service.v1",
        "node.webrtc.v1",
        "node.webrtc.trickle.v1",
        "node.screen.v2",
        "node.terminal.v1",
      ],
    });
    const { body: credentials } = await hosts.rendezvous(connection);
    const connectionId = connection.hostId;
    const prefix =
      "/v1/nodes/" + connectionId + "/" + connection.connectionGeneration + "/";
    const events: unknown[] = [];
    server.use(
      http.get("*" + prefix + "presence", () => {
        return new HttpResponse(null, { status: 204 });
      }),
      http.post("*" + prefix + "event", async ({ request }) => {
        const bytes = Buffer.from(await request.text(), "base64url");
        const decrypt = createDecipheriv(
          "aes-256-gcm",
          Buffer.from(credentials.key, "base64url"),
          bytes.subarray(0, 12),
          { authTagLength: 16 },
        );
        decrypt.setAuthTag(bytes.subarray(-16));
        events.push(
          JSON.parse(
            Buffer.concat([
              decrypt.update(bytes.subarray(12, -16)),
              decrypt.final(),
            ]).toString(),
          ),
        );
        return new HttpResponse(null, { status: 204 });
      }),
    );
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const services: NodeTunnelService[] = [
      "svc:meta",
      "svc:fs",
      "svc:resources",
    ];
    const body = { connectionId, services };
    const legacy = await accept(
      nodeTunnelApi.createTicket({ headers, body }),
      [200],
    );
    expect(decodeSegment(legacy.body.ticket.split(".")[1])).toMatchObject({
      scope: services,
    });
    await accept(
      nodeTunnelApi.createTicket({
        headers,
        body,
        query: { service: "network" },
      }),
      [403],
    );
    const issued = await accept(
      nodeTunnelApi.createTicket({
        headers,
        body,
        query: { service: "control", wake: "resources", rtcSocket: "1" },
      }),
      [200],
    );
    expect(issued.body.service).toBe("control");
    expect(issued.body.grant?.directOnly).toBeTruthy();
    expect(decodeSegment(issued.body.ticket.split(".")[1])).toMatchObject({
      scope: ["svc:control"],
      operations: ["meta", "fs", "resources", "terminal", "desktop"],
      owner: true,
    });
    const sessionId = randomUUID();
    const pair = await accept(
      nodeTunnelApi.pairStream({
        headers,
        body: { connectionId, sessionId, operation: "terminal" },
      }),
      [200],
    );
    expect(events).toStrictEqual([
      expect.objectContaining({
        name: "pipeWake",
        data: expect.objectContaining({ directOnly: true, direct: true }),
      }),
      expect.objectContaining({
        name: "pairStream",
        data: {
          ticketId:
            owner.orgId +
            ":" +
            owner.userId +
            ":owner/" +
            sessionId +
            "/svc:terminal/" +
            pair.body.pairId,
          pairingKey: pair.body.pairingKey,
        },
      }),
    ]);
  });

  it("authenticates a generation, checks socket presence and encrypts its private wake", async () => {
    const owner = member();
    const hosts = createComputerUseBddApi(context);
    const { connection, rendezvous } = await hosts.startComputerUseHost(owner, {
      rendezvous: true,
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.resources.v1",
        "node.webrtc.v1",
        "node.webrtc.trickle.v1",
      ],
    });
    expect(rendezvous).toBeTruthy();
    const { body: credentials } = await hosts.rendezvous(connection);
    const prefix = `/v1/nodes/${connection.hostId}/${connection.connectionGeneration}/`;
    expect(new URL(credentials.url).pathname).toBe(prefix + "host");
    let acceptWake = true;
    let online = true;
    server.use(
      http.get("*" + prefix + "presence", () => {
        return new HttpResponse(null, { status: online ? 204 : 409 });
      }),
      http.post("*" + prefix + "event", async ({ request }) => {
        const bytes = Buffer.from(await request.text(), "base64url");
        const decrypt = createDecipheriv(
          "aes-256-gcm",
          Buffer.from(credentials.key, "base64url"),
          bytes.subarray(0, 12),
          { authTagLength: 16 },
        );
        decrypt.setAuthTag(bytes.subarray(-16));
        const clear = Buffer.concat([
          decrypt.update(bytes.subarray(12, -16)),
          decrypt.final(),
        ]);
        const wake = object({
          name: literal("pipeWake"),
          data: object({ direct: literal(true), pipeId: string().length(43) }),
        }).safeParse(JSON.parse(clear.toString()));
        const received = wake.success && acceptWake;
        return new HttpResponse(null, { status: received ? 204 : 409 });
      }),
    );
    const open = () => {
      return nodeTunnelApi.createTicket({
        headers,
        query: { wake: "resources", rtcSocket: "1" },
        body: { connectionId: connection.hostId, services: ["svc:resources"] },
      });
    };
    const {
      body: { grant },
    } = await accept(open(), [200]);
    expect(new URL(string().parse(grant?.rtcSocket)).pathname).toBe(
      prefix + grant?.pipeId,
    );
    acceptWake = false;
    await accept(open(), [503]);
    online = false;
    await accept(open(), [409]);
  });
  it("limits trickle publication to the opposite peer of this resource wake", async () => {
    const owner = member();
    const { hostId: connectionId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.resources.v1",
        "node.webrtc.v1",
        "node.webrtc.trickle.v1",
      ],
    });
    const rtcSession = randomUUID();
    const {
      body: { grant },
    } = await accept(
      nodeTunnelApi.createTicket({
        headers,
        query: { wake: "resources", rtcSession },
        body: { connectionId, services: ["svc:resources"] },
      }),
      [200],
    );
    const wake = object({
      rtcChannels: object({ offer: string(), answer: string() }),
      webRtcToken: string(),
    }).parse(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent).at(-1)
        ?.payload,
    );
    const { offer, answer } = wake.rtcChannels;
    expect(grant?.rtcChannels).toStrictEqual(wake.rtcChannels);
    expect(offer.startsWith(`rtc-host:${connectionId}:`)).toBeTruthy();
    expect(offer.endsWith(`:${grant?.pipeId}`)).toBeTruthy();
    expect(answer).toBe(
      `rtc-client:${owner.orgId}:${owner.userId}:${rtcSession}:${grant?.pipeId}`,
    );
    const capability = (token: string) => {
      const jwt = object({
        "x-ably-capability": string(),
        iat: number(),
        exp: number(),
      }).parse(decodeSegment(token.split(".")[1]));
      expect(jwt.exp).toBeLessThanOrEqual(
        Math.min(number().parse(grant?.exp), jwt.iat + 30),
      );
      return JSON.parse(jwt["x-ably-capability"]);
    };
    expect(capability(string().parse(grant?.webRtcToken))).toStrictEqual({
      [offer]: ["publish"],
    });
    expect(capability(wake.webRtcToken)).toStrictEqual({
      [answer]: ["publish"],
    });
  });

  it("requires the paired video capability for desktop discovery and admission", async () => {
    const owner = member();
    const host = await createComputerUseBddApi(context).startComputerUseHost(
      owner,
      {
        hostName: "Tunnel host",
        supportedCapabilities: ["node.tunnel.v2", "node.screen.v1"],
      },
    );
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    expect(directory.body.devices).toContainEqual(
      expect.objectContaining({
        desktopUpdateRequired: true,
        connections: [
          expect.objectContaining({
            id: host.hostId,
            supportsRemoteDesktop: false,
          }),
        ],
      }),
    );
    await accept(
      nodeTunnelApi.createTicket({
        headers,
        query: { service: "control" },
        body: { connectionId: host.hostId, services: ["svc:fs"] },
      }),
      [409],
    );
    const desktop = await accept(
      nodeTunnelApi.openDesktop({
        query: { screen: "native" },
        headers,
        body: { connectionId: host.hostId },
      }),
      [409],
    );
    expect(desktop.body.error.code).toBe("HOST_UNSUPPORTED");
  });

  it("issues signed owner tickets and wakes the owned host for tunnel and desktop sessions", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    await publicPlanLifecycle(context, owner).update("active");
    const nodeHost = await desktops.startComputerUseHost(owner, {
      hostName: "Node Mac",
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.webrtc.v1",
        "node.screen.v2",
      ],
      localPort: 43_127,
    });
    const legacyHost = await desktops.startComputerUseHost(owner, {
      hostName: "Legacy Mac",
      supportedCapabilities: [],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const ticketBody: {
      readonly connectionId: string;
      readonly services: NodeTunnelService[];
    } = {
      connectionId: nodeHost.hostId,
      services: ["svc:meta", "svc:fs"],
    };

    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const channels = directory.body.devices.flatMap((device) => {
      return device.connections;
    });
    expect(channels).toContainEqual(
      expect.objectContaining({
        id: nodeHost.hostId,
        supportsRemoteDesktop: true,
      }),
    );
    expect(channels).toContainEqual(
      expect.objectContaining({
        id: legacyHost.hostId,
        supportsRemoteDesktop: false,
      }),
    );
    const unsupported = await accept(
      nodeTunnelApi.createTicket({
        headers,
        body: { ...ticketBody, connectionId: legacyHost.hostId },
      }),
      [409],
    );
    expect(unsupported.body.error.code).toBe("HOST_UNSUPPORTED");

    // Browsers never receive exec or TCP forwarding scopes.
    const browserTcp = await accept(
      nodeTunnelApi.createTicket({
        headers,
        body: { ...ticketBody, services: ["svc:fs", "tcp"] },
      }),
      [403],
    );
    expect(browserTcp.body.error.code).toBe("FORBIDDEN");

    const issued = await accept(
      nodeTunnelApi.createTicket({ headers, body: { ...ticketBody } }),
      [200],
    );
    expect(issued.body).toMatchObject({
      nodeId: nodeHost.hostId,
      localPort: null,
    });

    const keys = await accept(nodeTunnelApi.keys({}), [200]);
    const [header, payload, signature] = issued.body.ticket.split(".");
    const key = keys.body.keys.find((candidate) => {
      const parsedHeader = decodeSegment(header);
      return (
        typeof parsedHeader === "object" &&
        parsedHeader !== null &&
        "kid" in parsedHeader &&
        parsedHeader.kid === candidate.kid
      );
    });
    expect(key).toBeDefined();
    expect(
      verify(
        null,
        Buffer.from(`${header}.${payload}`, "utf8"),
        createPublicKey({
          key: { kty: "OKP", crv: "Ed25519", x: key?.publicKey ?? "" },
          format: "jwk",
        }),
        Buffer.from(signature ?? "", "base64url"),
      ),
    ).toBeTruthy();
    expect(decodeSegment(header)).toStrictEqual({
      alg: "EdDSA",
      typ: "okou-node-ticket",
      kid: key?.kid,
    });
    const claims = decodeSegment(payload);
    expect(claims).toStrictEqual({
      iss: "okou-api",
      aud: nodeHost.hostId,
      sub: `${owner.orgId}:${owner.userId}:owner`,
      owner: true,
      scope: ["svc:meta", "svc:fs"],
      iat: expect.any(Number),
      exp: issued.body.ticketExp,
      jti: expect.any(String),
    });
    // Tickets live five minutes from issuance.
    const { iat } = object({ iat: number() }).parse(claims);
    expect(issued.body.ticketExp - iat).toBe(300);
    expect(issued.body.ticketExp).toBeGreaterThan(Math.floor(now() / 1000));

    // The relay pipe wakes the node in tunnel mode; it opens no node port.
    const pipe = await accept(
      nodeTunnelApi.createPipe({
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [200],
    );
    expect(pipe.body).toMatchObject({ mode: "tunnel", port: 1 });
    expect("hostSig" in pipe.body).toBeFalsy();
    const wakes = publishedChannelMessages(
      context.mocks,
      computerUsePipeWakeEvent,
    );
    expect(wakes).toHaveLength(1);
    expect(wakes[0]?.payload).toMatchObject({
      pipeId: pipe.body.pipeId,
      sub: pipe.body.sub,
      port: 1,
      exp: pipe.body.exp,
      mode: "tunnel",
      relayUrl: pipe.body.relayUrl,
    });
    const {
      body: { authorization, grant, pairingKey },
    } = await accept(
      nodeTunnelApi.openDesktop({
        query: { screen: "native" },
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [200],
    );
    const desktopClaims = decodeSegment(authorization.ticket.split(".")[1]);
    expect(desktopClaims).toMatchObject({
      aud: nodeHost.hostId,
      scope: ["svc:screen"],
    });
    expect(
      JSON.stringify({ authorization, grant, desktopClaims }),
    ).not.toContain(pairingKey);
    expect(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent).at(-1)
        ?.payload,
    ).toMatchObject({
      pipeId: grant.pipeId,
      desktop: {
        ticketId: object({ jti: string() }).parse(desktopClaims).jti,
        pairingKey,
      },
    });

    context.mocks.ably.publish.mockRejectedValue(new Error("Wake failed"));
    const unavailable = await accept(
      nodeTunnelApi.openDesktop({
        query: { screen: "native" },
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [503],
    );
    expect(unavailable.body.error.code).toBe("DESKTOP_WAKE_FAILED");
  });

  it("hides foreign connections and reports a stopped host as offline", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const teammate = { ...member(), orgId: owner.orgId };
    const host = await desktops.startComputerUseHost(owner, {
      hostName: "Node Mac",
      supportedCapabilities: ["node.tunnel.v2"],
    });
    const teammateHost = await desktops.startComputerUseHost(teammate, {
      hostName: "Teammate Mac",
      supportedCapabilities: ["node.tunnel.v2"],
    });
    const requestBoth = async <Status extends 200 | 404 | 409>(
      connectionId: string,
      status: Status,
    ) => {
      createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
      const ticket = await accept(
        nodeTunnelApi.createTicket({
          headers,
          body: { connectionId, services: ["svc:fs"] },
        }),
        [status],
      );
      const pipe = await accept(
        nodeTunnelApi.createPipe({ headers, body: { connectionId } }),
        [status],
      );
      const desktop = await accept(
        nodeTunnelApi.openDesktop({
          query: { screen: "native" },
          headers,
          body: { connectionId },
        }),
        [status],
      );
      return { ticket, pipe, desktop };
    };

    // A teammate's connection answers exactly like one that does not exist.
    const missing = await requestBoth(randomUUID(), 404);
    const foreign = await requestBoth(teammateHost.hostId, 404);
    expect(missing.ticket.body.error.code).toBe("NOT_FOUND");
    expect(foreign.ticket.body).toStrictEqual(missing.ticket.body);
    expect(foreign.pipe.body).toStrictEqual(missing.pipe.body);

    // A stopped host is offline, not missing.
    await desktops.stopComputerUseHost(host.connection);
    const offline = await requestBoth(host.hostId, 409);
    expect(offline.ticket.body.error.code).toBe("HOST_OFFLINE");
    expect(offline.pipe.body.error.code).toBe("HOST_OFFLINE");
  });

  it("changes control together without changing the port forwarding grant", async () => {
    const owner = member();
    const { hostId: deviceId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.screen.v2",
        "node.resources.v1",
      ],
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
    const owner = member();
    const { hostId: connectionId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      supportedCapabilities: ["node.tunnel.v2", "node.screen.v2"],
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
      return nodeTunnelApi.createTicket({
        headers,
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
    const desktop = await accept(
      nodeTunnelApi.openDesktop({
        query: { screen: "native" },
        headers,
        body: { connectionId },
      }),
      [200],
    );
    const subject = (ticket: string) => {
      return object({ sub: string() }).parse(
        decodeSegment(ticket.split(".")[1]),
      ).sub;
    };
    expect(subject(renewed.body.ticket)).toBe(subject(file.body.ticket));
    expect(subject(desktop.body.authorization.ticket)).toBe(
      subject(file.body.ticket),
    );
    expect(
      decodeSegment(desktop.body.authorization.ticket.split(".")[1]),
    ).toMatchObject({ scope: ["svc:screen"] });
    expect(decodeSegment(file.body.ticket.split(".")[1])).toMatchObject({
      scope: ["svc:meta", "svc:fs"],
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

  const makeIrohTransport = (
    installationId: string,
    opts: { tamperProof?: boolean; relayUrls?: readonly string[] } = {},
  ): {
    endpointId: string;
    transport: IrohHostTransport;
    sign: (message: string) => string;
  } => {
    const { publicKey, privateKey } = generateKeyPairSync("ed25519");
    const spki = publicKey.export({ format: "der", type: "spki" });
    const endpointId = spki.subarray(-32).toString("hex");
    const nowSec = Math.floor(now() / 1000);
    const proofMsg = opts.tamperProof
      ? `okou-iroh-endpoint-proof-v3\nwrong-install\n${endpointId}\n${nowSec}`
      : `okou-iroh-endpoint-proof-v3\n${installationId}\n${endpointId}\n${nowSec}`;
    const endpointProof = sign(
      null,
      Buffer.from(proofMsg, "utf8"),
      privateKey,
    ).toString("base64url");

    return {
      endpointId,
      sign: (message) => {
        return sign(null, Buffer.from(message), privateKey).toString(
          "base64url",
        );
      },
      transport: {
        endpointId,
        proofTimestamp: nowSec,
        endpointProof,
        relayUrls: [...(opts.relayUrls ?? ["https://relay.okou.ai"])],
        directAddrs: ["192.168.1.50:51820"],
      },
    };
  };

  const OKOU_RELAY_LIST_URL = "https://relay.okou.site/v1/relays";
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

  const setupOkouRelayEnv = (
    relays: readonly string[] = [
      "https://wnam.relay.okou.site/",
      "https://apac.relay.okou.site/",
    ],
    relayEnv: "preview" | "staging" | "production" = "preview",
  ) => {
    const { publicKey, privateKey } = generateKeyPairSync("ed25519");
    const pkcs8 = privateKey.export({ format: "der", type: "pkcs8" });
    const seedBase64Url = pkcs8.subarray(-32).toString("base64url");
    const spki = publicKey.export({ format: "der", type: "spki" });
    const publicKeyBase64Url = spki.subarray(-32).toString("base64url");
    mockEnv("OKOU_RELAY_ENV", relayEnv);
    mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", seedBase64Url);
    server.use(
      http.get(OKOU_RELAY_LIST_URL, () => {
        return HttpResponse.json({ relays });
      }),
    );
    return { publicKeyBase64Url, seedBase64Url };
  };

  it("registers a dual-capable host without Pipe rendezvous when V3 is selected", async () => {
    setupOkouRelayEnv();
    const owner = member();
    const hosts = createComputerUseBddApi(context);
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    const installationId = randomUUID();
    const registration = await hosts.startComputerUseHost(owner, {
      installationId,
      rendezvous: true,
      supportedCapabilities: [
        "node.tunnel.v2",
        NODE_TUNNEL_V3_CAPABILITY,
        "node.service.v1",
        "node.resources.v1",
        "node.v3.presence.v1",
      ],
      irohTransport: makeIrohTransport(installationId).transport,
    });
    expect(registration.rendezvous).toBeFalsy();
    expect(registration.v3Channel).toBeTypeOf("string");
  });

  it("binds a browser bridge to the owner, fresh challenge and signed remote routes", async () => {
    setupOkouRelayEnv();
    const hosts = createComputerUseBddApi(context);
    const owner = member();
    const register = async (user: ApiTestUser & { orgId: string }) => {
      const installationId = randomUUID();
      const identity = makeIrohTransport(installationId);
      const { hostId } = await hosts.startComputerUseHost(user, {
        installationId,
        supportedCapabilities: [
          NODE_TUNNEL_V3_CAPABILITY,
          "node.service.v1",
          "node.resources.v1",
          "node.v3.presence.v1",
        ],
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
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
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

  it("uses independent presence and a generation-bound single-use pairing on a V3-only host", async () => {
    setupOkouRelayEnv();
    const owner = member();
    const hosts = createComputerUseBddApi(context);
    const installationId = randomUUID();
    const { connection, v3Channel } = await hosts.startComputerUseHost(owner, {
      installationId,
      supportedCapabilities: [
        NODE_TUNNEL_V3_CAPABILITY,
        "node.service.v1",
        "node.resources.v1",
        "node.terminal.v1",
        "node.v3.presence.v1",
      ],
      irohTransport: makeIrohTransport(installationId).transport,
    });
    const connectionId = connection.hostId;
    const prefix = `/v1/nodes/${connectionId}/${connection.connectionGeneration}/`;
    server.use(
      http.get("*" + prefix + "presence", () => {
        return new HttpResponse(null, { status: 409 });
      }),
      http.post("*" + prefix + "event", () => {
        return new HttpResponse(null, { status: 204 });
      }),
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const sessionId = randomUUID();
    const pair = () => {
      return nodeTunnelApi.pairStream({
        headers,
        body: {
          connectionId,
          sessionId,
          operation: "terminal",
          transport: "iroh",
        },
      });
    };
    await accept(pair(), [409]);
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: { connectionId, services: ["svc:meta", "svc:fs"] },
      }),
      [200],
    );
    const issued = await accept(pair(), [200]);
    const ticket = `${owner.orgId}:${owner.userId}:owner/${sessionId}/svc:terminal/${issued.body.pairId}`;
    const wrongUser = ticket.replace(owner.userId, randomUUID());
    expect((await hosts.v3Pair(connection, wrongUser)).status).toBe(409);
    expect(
      (
        await hosts.v3Pair(
          connection,
          ticket.replace("svc:terminal", "svc:screen"),
        )
      ).status,
    ).toBe(409);
    expect(
      (
        await hosts.v3Pair(
          {
            ...connection,
            connectionGeneration: connection.connectionGeneration + 1,
          },
          ticket,
        )
      ).status,
    ).toBe(409);
    expect((await hosts.v3Pair(connection, ticket)).body).toStrictEqual({
      pairingKey: issued.body.pairingKey,
    });
    expect((await hosts.v3Pair(connection, ticket)).status).toBe(409);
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
    const v2Owner = member();
    const owner = member();
    const computerUse = createComputerUseBddApi(context);

    // 1. Register a V2-only host: connectV3 must return 409 HOST_UNSUPPORTED.
    const v2Host = await computerUse.startComputerUseHost(v2Owner, {
      supportedCapabilities: ["node.tunnel.v2"],
      hostName: "Legacy V2 Mac",
    });
    createRouteMocks(context).clerk.session(v2Owner.userId, v2Owner.orgId);
    const v2Rejected = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: { connectionId: v2Host.hostId, services: ["svc:meta", "svc:fs"] },
      }),
      [409],
    );
    expect(v2Rejected.body.error.code).toBe("HOST_UNSUPPORTED");
    const v2Directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const dirV2 = v2Directory.body.devices.find((d) => {
      return d.id === v2Host.hostId;
    });
    expect(dirV2?.supportsTunnelV3).toBeUndefined();

    // 2. Register a V3 host.
    const v3Install = randomUUID();
    const v3Identity = makeIrohTransport(v3Install);
    const v3Host = await computerUse.startComputerUseHost(owner, {
      installationId: v3Install,
      hostName: "Okou V3 Mac",
      supportedCapabilities: [
        "node.v3.presence.v1",
        NODE_TUNNEL_V3_CAPABILITY,
        "node.resources.v1",
      ],
      irohTransport: v3Identity.transport,
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);

    // 2a. Capability switch defaults OFF: even a V3 host is hidden from
    // `supportsTunnelV3` and refused by `connectV3` until opted in.
    const defaultOffDir = await accept(
      remoteDevicesApi.list({ headers }),
      [200],
    );
    expect(
      defaultOffDir.body.devices.find((d) => {
        return d.id === v3Host.hostId;
      })?.supportsTunnelV3,
    ).toBeUndefined();
    const defaultOffConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: v3Host.hostId,
          services: ["svc:meta", "svc:fs"],
        },
      }),
      [409],
    );
    expect(defaultOffConnect.body.error.code).toBe("HOST_UNSUPPORTED");

    // 2b. Opt into Tunnel v3 via FeatureSwitchKey.NodeTunnelV3.
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );

    await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: { connectionId: v3Host.hostId, services: ["svc:exec"] },
      }),
      [403],
    );

    const connected = await accept(
      nodeTunnelApi.connectV3({
        headers,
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
      relayUrls: [
        "https://relay.okou.ai",
        "https://wnam.relay.okou.site",
        "https://apac.relay.okou.site",
      ],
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
      scope: ["svc:meta", "svc:fs"],
    });

    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const dirV3 = directory.body.devices.find((d) => {
      return d.id === v3Host.hostId;
    });
    expect(dirV3?.supportsTunnelV3).toBeTruthy();
  });

  it("rejects untrusted, plaintext HTTP, and public n0 relay URLs on host registration", async () => {
    const owner = member();
    const computerUse = createComputerUseBddApi(context);
    const installId = randomUUID();
    const base = makeIrohTransport(installId);

    // Default Okou allowlist rejects non-Okou HTTPS relays (403 INVALID_IROH_TRANSPORT)
    // and primes the authenticated Clerk host session for the raw schema checks below.
    const evilRelay = await computerUse.registerComputerUseHostRejected(owner, {
      installationId: installId,
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...base.transport,
        relayUrls: ["https://evil.example.com"],
      },
    });
    expect(evilRelay.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Unlisted non-relay okou.ai subdomains are rejected under default policy.
    const disallowedOkou = await computerUse.registerComputerUseHostRejected(
      owner,
      {
        installationId: installId,
        supportedCapabilities: [
          "node.v3.presence.v1",
          NODE_TUNNEL_V3_CAPABILITY,
        ],
        irohTransport: {
          ...base.transport,
          relayUrls: ["https://unlisted.okou.ai"],
        },
      },
    );
    expect(disallowedOkou.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Public n0 relays, plaintext HTTP, and userinfo URLs are rejected by the
    // single API allowlist in iroh-transport.ts.
    const rawRegister = setupRawAppRequest({
      context,
      routes: computerUseRoutes,
    });
    for (const badRelay of [
      "http://127.0.0.1:3340",
      "https://use1-1.relay.n0.iroh-canary.iroh.link",
      "https://relay.iroh.network",
      "https://relay.n0.computer",
      "https://relay.n0.network",
      "https://user:pass@relay.okou.ai",
    ]) {
      const rejected = await rawRegister("/api/computer-use/hosts/register", {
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
          supportedCapabilities: [
            "node.v3.presence.v1",
            NODE_TUNNEL_V3_CAPABILITY,
          ],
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
        supportedCapabilities: [
          "node.v3.presence.v1",
          NODE_TUNNEL_V3_CAPABILITY,
        ],
        irohTransport: badProof.transport,
      },
    );
    expect(badProofRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Stale proofTimestamp (> 300s skew)
    const good = makeIrohTransport(installId);
    const staleRes = await computerUse.registerComputerUseHostRejected(owner, {
      installationId: installId,
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...good.transport,
        proofTimestamp: good.transport.proofTimestamp - 600,
      },
    });
    expect(staleRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");
  });

  it("returns 503 IROH_TRANSPORT_UNAVAILABLE when a V3 host lacks verified irohTransport, delivers relay.okou.site relays + 24-hour tokens, and refreshes tokens on heartbeat past 5 minutes", async () => {
    const brokenOwner = member();
    const healthyOwner = member();
    const computerUse = createComputerUseBddApi(context);
    const { publicKeyBase64Url } = setupOkouRelayEnv(
      ["https://wnam.relay.okou.site/", "https://weur.relay.okou.site/"],
      "staging",
    );

    // 1. Host advertises node.tunnel.v3 without irohTransport -> connectV3 MUST
    // return 503 IROH_TRANSPORT_UNAVAILABLE.
    const brokenV3Host = await computerUse.startComputerUseHost(brokenOwner, {
      hostName: "Broken V3 Host",
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
    });
    expect(brokenV3Host.irohRelays).toStrictEqual([
      "https://wnam.relay.okou.site",
      "https://weur.relay.okou.site",
    ]);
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
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );

    const unavailable = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: brokenV3Host.hostId,
          services: ["svc:meta", "svc:fs"],
        },
      }),
      [503],
    );
    expect(unavailable.body.error.code).toBe("IROH_TRANSPORT_UNAVAILABLE");

    // 2. Healthy V3 host receives relay.okou.site relays + signed 24-hour token
    // on register, heartbeat, and /v3/connect.
    const installId = randomUUID();
    const healthyIdentity = makeIrohTransport(installId);
    const healthyV3Host = await computerUse.startComputerUseHost(healthyOwner, {
      installationId: installId,
      hostName: "Okou Relay V3 Mac",
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...healthyIdentity.transport,
        relayUrls: ["https://wnam.relay.okou.site"],
      },
    });
    expect(healthyV3Host.irohRelays).toStrictEqual([
      "https://wnam.relay.okou.site",
      "https://weur.relay.okou.site",
    ]);
    expect(healthyV3Host.irohRelayToken).toBeDefined();

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: healthyOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      healthyOwner.userId,
      healthyOwner.orgId,
    );
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );

    // 3. More than 5 minutes later (> 300s proof skew window), heartbeats
    // omitting irohTransport succeed, keep verified irohTransport live, and
    // return the full relay list with a freshly signed 24-hour token.
    await withMockNowForTest(now() + 600_000, async () => {
      const hb = await computerUse.heartbeatComputerUseHost(
        healthyV3Host.connection,
        {
          installationId: installId,
          hostName: "Okou Relay V3 Mac",
          supportedCapabilities: [
            "node.v3.presence.v1",
            NODE_TUNNEL_V3_CAPABILITY,
          ],
        },
      );
      expect(hb.ok).toBeTruthy();
      expect(hb.irohRelays).toStrictEqual([
        "https://wnam.relay.okou.site",
        "https://weur.relay.okou.site",
      ]);
      expect(
        verifyRelayToken(hb.irohRelayToken ?? "", publicKeyBase64Url),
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
          body: {
            connectionId: healthyV3Host.hostId,
            services: ["svc:meta", "svc:fs"],
          },
        }),
        [200],
      );
      expect(connected.body.target.endpointId).toBe(healthyIdentity.endpointId);
      expect(connected.body.target.relayUrls).toStrictEqual([
        "https://wnam.relay.okou.site",
        "https://weur.relay.okou.site",
      ]);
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

  it("caches relay.okou.site/v1/relays, reuses stale cache on failure, and fails closed with 503 IROH_RELAY_UNAVAILABLE when uncached or key is missing", async () => {
    const owner = member();
    const computerUse = createComputerUseBddApi(context);
    const installId = randomUUID();
    const identity = makeIrohTransport(installId);

    const { publicKeyBase64Url, seedBase64Url } = setupOkouRelayEnv();
    const host = await computerUse.startComputerUseHost(owner, {
      installationId: installId,
      hostName: "Fail-Closed V3 Mac",
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...identity.transport,
        relayUrls: ["https://wnam.relay.okou.site"],
      },
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );

    // 1. After 5-min TTL expires, a transient 502 reuses the stale cached relay list.
    await withMockNowForTest(now() + 6 * 60 * 1000, async () => {
      server.use(
        http.get(OKOU_RELAY_LIST_URL, () => {
          return new HttpResponse("bad gateway", { status: 502 });
        }),
      );
      await computerUse.heartbeatComputerUseHost(host.connection, {
        installationId: installId,
        hostName: "Fail-Closed V3 Mac",
        supportedCapabilities: [
          "node.v3.presence.v1",
          NODE_TUNNEL_V3_CAPABILITY,
        ],
      });
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: owner.userId }],
      });
      createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
      const staleOk = await accept(
        nodeTunnelApi.connectV3({
          headers,
          body: {
            connectionId: host.hostId,
            services: ["svc:meta"],
          },
        }),
        [200],
      );
      expect(staleOk.body.target.relayUrls).toStrictEqual([
        "https://wnam.relay.okou.site",
        "https://apac.relay.okou.site",
      ]);
      expect(
        verifyRelayToken(
          staleOk.body.target.relayToken ?? "",
          publicKeyBase64Url,
        ),
      ).toMatchObject({
        env: "preview",
        userId: owner.userId,
        orgId: owner.orgId,
      });
    });

    // 2. Fresh env scope (empty cache) + relay.okou.site HTTP 503 -> 503 IROH_RELAY_UNAVAILABLE.
    mockEnv("OKOU_RELAY_ENV", "preview");
    mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", seedBase64Url);
    server.use(
      http.get(OKOU_RELAY_LIST_URL, () => {
        return new HttpResponse("down", { status: 503 });
      }),
    );
    const downConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: host.hostId,
          services: ["svc:meta"],
        },
      }),
      [503],
    );
    expect(downConnect.body.error.code).toBe("IROH_RELAY_UNAVAILABLE");

    // 3. Missing OKOU_RELAY_TOKEN_PRIVATE_KEY -> 503 IROH_RELAY_UNAVAILABLE even if relay directory succeeds.
    server.use(
      http.get(OKOU_RELAY_LIST_URL, () => {
        return HttpResponse.json({
          relays: ["https://wnam.relay.okou.site/"],
        });
      }),
    );
    mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", undefined);
    const missingKeyConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: host.hostId,
          services: ["svc:meta"],
        },
      }),
      [503],
    );
    expect(missingKeyConnect.body.error.code).toBe("IROH_RELAY_UNAVAILABLE");
  });

  it("grants configured CN2 relays and signed scopes by org entitlement regardless of country or target home", async () => {
    const US_CN2_URL = "https://us-cn2.relay.okou.site";
    const AP_CN2_URL = "https://ap-cn2.relay.okou.site";
    // Neither the public directory nor an advertised home can grant CN2.
    const { publicKeyBase64Url } = setupOkouRelayEnv([
      "https://wnam.relay.okou.site/",
      "https://apac.relay.okou.site/",
      US_CN2_URL,
    ]);
    mockEnv("OKOU_RELAY_CN2_US_URL", US_CN2_URL);
    mockEnv("OKOU_RELAY_CN2_AP_URL", AP_CN2_URL);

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
        supportedCapabilities: [
          "node.v3.presence.v1",
          NODE_TUNNEL_V3_CAPABILITY,
        ],
        irohTransport: {
          ...unentitledIdentity.transport,
          relayUrls: [AP_CN2_URL, "https://apac.relay.okou.site"],
        },
        headers: { "cf-ipcountry": "CN" },
      },
    );
    expect(unentitledHost.irohRelays).toStrictEqual([
      "https://wnam.relay.okou.site",
      "https://apac.relay.okou.site",
    ]);
    const unentitledHostClaims = verifyRelayToken(
      unentitledHost.irohRelayToken ?? "",
      publicKeyBase64Url,
    );
    expect(unentitledHostClaims.scopes).toBeUndefined();

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: unentitledOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      unentitledOwner.userId,
      unentitledOwner.orgId,
    );
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    const unentitledConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        extraHeaders: { "cf-ipcountry": "US" },
        body: {
          connectionId: unentitledHost.hostId,
          services: ["svc:meta"],
        },
      }),
      [200],
    );
    expect(unentitledConnect.body.target.relayUrls).toStrictEqual([
      "https://apac.relay.okou.site",
      "https://wnam.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(
        unentitledConnect.body.target.relayToken ?? "",
        publicKeyBase64Url,
      ).scopes,
    ).toBeUndefined();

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
    // Re-register relay env and MSW handler after workspace() sets mockNow.
    const { publicKeyBase64Url: entitledPubKey } = setupOkouRelayEnv();
    mockEnv("OKOU_RELAY_CN2_US_URL", US_CN2_URL);
    mockEnv("OKOU_RELAY_CN2_AP_URL", AP_CN2_URL);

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
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...overseasIdentity.transport,
        relayUrls: ["https://wnam.relay.okou.site"],
      },
      headers: { "cf-ipcountry": "US" },
    });
    expect(overseasHost.irohRelays).toStrictEqual([
      AP_CN2_URL,
      US_CN2_URL,
      "https://wnam.relay.okou.site",
      "https://apac.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(overseasHost.irohRelayToken ?? "", entitledPubKey)
        .scopes,
    ).toStrictEqual(["standard", "cn2-us", "cn2-ap"]);

    const cnInstall = randomUUID();
    const cnIdentity = makeIrohTransport(cnInstall);
    const cnHost = await computerUse.startComputerUseHost(entitledOwner, {
      installationId: cnInstall,
      hostName: "Entitled CN DGX",
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...cnIdentity.transport,
        relayUrls: [AP_CN2_URL, US_CN2_URL, "https://apac.relay.okou.site"],
      },
      headers: { "cf-ipcountry": "CN" },
    });
    expect(cnHost.irohRelays).toStrictEqual([
      AP_CN2_URL,
      US_CN2_URL,
      "https://wnam.relay.okou.site",
      "https://apac.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(cnHost.irohRelayToken ?? "", entitledPubKey),
    ).toMatchObject({
      env: "preview",
      userId: entitledOwner.userId,
      orgId: entitledOwner.orgId,
      scopes: ["standard", "cn2-us", "cn2-ap"],
    });

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: entitledOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      entitledOwner.userId,
      entitledOwner.orgId,
    );
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );

    // The host's current relay stays first for all callers.
    for (const country of ["US", "CN"]) {
      const connected = await accept(
        nodeTunnelApi.connectV3({
          headers,
          extraHeaders: { "cf-ipcountry": country },
          body: {
            connectionId: cnHost.hostId,
            services: ["svc:meta", "svc:fs"],
          },
        }),
        [200],
      );
      expect(connected.body.target.relayUrls).toStrictEqual([
        AP_CN2_URL,
        US_CN2_URL,
        "https://apac.relay.okou.site",
        "https://wnam.relay.okou.site",
      ]);
      expect(
        verifyRelayToken(connected.body.target.relayToken ?? "", entitledPubKey)
          .scopes,
      ).toStrictEqual(["standard", "cn2-us", "cn2-ap"]);
    }

    // An older host may advertise only a standard relay.
    const standardHome = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: overseasHost.hostId,
          services: ["svc:meta"],
        },
      }),
      [200],
    );
    expect(standardHome.body.target.relayUrls).toStrictEqual([
      "https://wnam.relay.okou.site",
      AP_CN2_URL,
      US_CN2_URL,
      "https://apac.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(
        standardHome.body.target.relayToken ?? "",
        entitledPubKey,
      ).scopes,
    ).toStrictEqual(["standard", "cn2-us", "cn2-ap"]);

    // A dial can race a home relay change. Keep the advertised AP candidate
    // even when the last signed registration still lists US first.
    await computerUse.heartbeatComputerUseHost(cnHost.connection, {
      installationId: cnInstall,
      hostName: "Entitled CN DGX",
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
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
        extraHeaders: { "cf-ipcountry": "US" },
        body: { connectionId: cnHost.hostId, services: ["svc:meta"] },
      }),
      [200],
    );
    expect(duringSwitch.body.target.relayUrls).toStrictEqual([
      US_CN2_URL,
      AP_CN2_URL,
      "https://apac.relay.okou.site",
      "https://wnam.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(
        duringSwitch.body.target.relayToken ?? "",
        entitledPubKey,
      ).scopes,
    ).toStrictEqual(["standard", "cn2-us", "cn2-ap"]);

    // Removing AP from configuration revokes it even if still advertised.
    mockEnv("OKOU_RELAY_CN2_AP_URL", undefined);
    const cnIdentityUsHome = makeIrohTransport(cnInstall);
    const hbUsOnly = await computerUse.heartbeatComputerUseHost(
      cnHost.connection,
      {
        installationId: cnInstall,
        hostName: "Entitled CN DGX",
        supportedCapabilities: [
          "node.v3.presence.v1",
          NODE_TUNNEL_V3_CAPABILITY,
        ],
        irohTransport: {
          ...cnIdentityUsHome.transport,
          relayUrls: [US_CN2_URL, AP_CN2_URL, "https://apac.relay.okou.site"],
        },
      },
    );
    expect(hbUsOnly.irohRelays).toStrictEqual([
      US_CN2_URL,
      "https://wnam.relay.okou.site",
      "https://apac.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(hbUsOnly.irohRelayToken ?? "", entitledPubKey).scopes,
    ).toStrictEqual(["standard", "cn2-us"]);

    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: entitledOwner.userId }],
    });
    createRouteMocks(context).clerk.session(
      entitledOwner.userId,
      entitledOwner.orgId,
    );
    const usDialUsCn2 = await accept(
      nodeTunnelApi.connectV3({
        headers,
        extraHeaders: { "cf-ipcountry": "US" },
        body: {
          connectionId: cnHost.hostId,
          services: ["svc:meta"],
        },
      }),
      [200],
    );
    expect(usDialUsCn2.body.target.relayUrls).toStrictEqual([
      US_CN2_URL,
      "https://apac.relay.okou.site",
      "https://wnam.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(usDialUsCn2.body.target.relayToken ?? "", entitledPubKey)
        .scopes,
    ).toStrictEqual(["standard", "cn2-us"]);

    // Returning to a standard home keeps the configured US candidate.
    const cnIdentityCfFallback = makeIrohTransport(cnInstall);
    await computerUse.heartbeatComputerUseHost(cnHost.connection, {
      installationId: cnInstall,
      hostName: "Entitled CN DGX",
      supportedCapabilities: ["node.v3.presence.v1", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...cnIdentityCfFallback.transport,
        relayUrls: ["https://apac.relay.okou.site", US_CN2_URL],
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
    const usDialCfFallback = await accept(
      nodeTunnelApi.connectV3({
        headers,
        extraHeaders: { "cf-ipcountry": "US" },
        body: {
          connectionId: cnHost.hostId,
          services: ["svc:meta"],
        },
      }),
      [200],
    );
    expect(usDialCfFallback.body.target.relayUrls).toStrictEqual([
      "https://apac.relay.okou.site",
      US_CN2_URL,
      "https://wnam.relay.okou.site",
    ]);
    expect(
      verifyRelayToken(
        usDialCfFallback.body.target.relayToken ?? "",
        entitledPubKey,
      ).scopes,
    ).toStrictEqual(["standard", "cn2-us"]);
  });
});
