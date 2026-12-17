import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { server } from "../../../mocks/server";
import { http, HttpResponse } from "msw";
import {
  createDecipheriv,
  createHmac,
  createPublicKey,
  generateKeyPairSync,
  hkdfSync,
  randomBytes,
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
    opts: { withBridge?: boolean; tamperProof?: boolean } = {},
  ): { endpointId: string; transport: IrohHostTransport } => {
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

    let localBridge: IrohHostTransport["localBridge"] = null;
    if (opts.withBridge) {
      const wtCertSha256 = randomBytes(32).toString("base64url");
      const wtCertExp = nowSec + 10 * 86_400;
      const bridgeSig = sign(
        null,
        Buffer.from(
          `okou-bridge-descriptor-v3\n${endpointId}\n44101\n44102\n${wtCertSha256}\n${wtCertExp}`,
          "utf8",
        ),
        privateKey,
      ).toString("base64url");
      localBridge = {
        wtPort: 44_101,
        wsPort: 44_102,
        wtCertSha256,
        wtCertExp,
        bridgeSig,
      };
    }
    return {
      endpointId,
      transport: {
        endpointId,
        proofTimestamp: nowSec,
        endpointProof,
        relayUrls: ["https://relay.okou.ai"],
        directAddrs: ["192.168.1.50:51820"],
        localBridge,
      },
    };
  };

  it("registers verified iroh v3 hosts and mints eid-bound tickets + single-use bridge tokens", async () => {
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

    // 2. Register a V3 host with signed local bridge.
    const v3Install = randomUUID();
    const v3Identity = makeIrohTransport(v3Install, { withBridge: true });
    const v3Host = await computerUse.startComputerUseHost(owner, {
      installationId: v3Install,
      hostName: "Okou V3 Mac",
      supportedCapabilities: [
        "node.tunnel.v2",
        NODE_TUNNEL_V3_CAPABILITY,
        "node.resources.v1",
      ],
      irohTransport: v3Identity.transport,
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
    expect(connected.body.target).toStrictEqual({
      nodeId: v3Host.hostId,
      endpointId: v3Identity.endpointId,
      relayUrls: ["https://relay.okou.ai"],
      directAddrs: ["192.168.1.50:51820"],
    });
    const ticketPayload = decodeSegment(connected.body.ticket.split(".")[1]);
    expect(ticketPayload).toMatchObject({
      aud: v3Host.hostId,
      eid: v3Identity.endpointId,
      scope: ["svc:meta", "svc:fs"],
    });
    expect(connected.body.localBridges).toHaveLength(1);
    const bridge = connected.body.localBridges[0];
    expect(bridge?.hostId).toBe(v3Host.hostId);
    expect(bridge?.wtPort).toBe(44_101);
    expect(bridge?.wsPort).toBe(44_102);
    expect(decodeSegment(bridge?.bridgeToken.split(".")[0])).toMatchObject({
      alg: "EdDSA",
      typ: "okou-bridge-token",
    });
    expect(decodeSegment(bridge?.bridgeToken.split(".")[1])).toMatchObject({
      aud: v3Identity.endpointId,
      target: v3Identity.endpointId,
      relayUrls: ["https://relay.okou.ai"],
      directAddrs: ["192.168.1.50:51820"],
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
    const base = makeIrohTransport(installId, { withBridge: false });

    // Default Okou allowlist rejects non-Okou HTTPS relays (403 INVALID_IROH_TRANSPORT)
    // and primes the authenticated Clerk host session for the raw schema checks below.
    const evilRelay = await computerUse.registerComputerUseHostRejected(owner, {
      installationId: installId,
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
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
        supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
        irohTransport: {
          ...base.transport,
          relayUrls: ["https://unlisted.okou.ai"],
        },
      },
    );
    expect(disallowedOkou.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Public n0 relays, plaintext HTTP, and userinfo URLs are rejected by the
    // single API allowlist in iroh-transport.ts even if listed in OKOU_IROH_RELAY_ALLOWLIST.
    mockEnv(
      "OKOU_IROH_RELAY_ALLOWLIST",
      "https://relay.n0.computer,https://relay.enterprise.example",
    );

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
          supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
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

  it("rejects tampered endpointProof, tampered bridgeSig, and stale proofTimestamp on host registration", async () => {
    const owner = member();
    const computerUse = createComputerUseBddApi(context);
    const installId = randomUUID();

    // Tampered endpointProof (signed for wrong installationId)
    const badProof = makeIrohTransport(installId, { tamperProof: true });
    const badProofRes = await computerUse.registerComputerUseHostRejected(
      owner,
      {
        installationId: installId,
        supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
        irohTransport: badProof.transport,
      },
    );
    expect(badProofRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Tampered localBridge port (invalidates Ed25519 bridgeSig)
    const good = makeIrohTransport(installId, { withBridge: true });
    const badBridge = good.transport.localBridge
      ? { ...good.transport.localBridge, wtPort: 44_999 }
      : null;
    const badBridgeRes = await computerUse.registerComputerUseHostRejected(
      owner,
      {
        installationId: installId,
        supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
        irohTransport: { ...good.transport, localBridge: badBridge },
      },
    );
    expect(badBridgeRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Stale proofTimestamp (> 300s skew)
    const staleRes = await computerUse.registerComputerUseHostRejected(owner, {
      installationId: installId,
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...good.transport,
        proofTimestamp: good.transport.proofTimestamp - 600,
      },
    });
    expect(staleRes.body.error.code).toBe("INVALID_IROH_TRANSPORT");
  });

  it("returns 503 IROH_TRANSPORT_UNAVAILABLE when a V3 host lacks verified irohTransport, delivers RelayMap and enterprise allowlist, and keeps heartbeats valid past 5 minutes", async () => {
    const brokenOwner = member();
    const healthyOwner = member();
    const computerUse = createComputerUseBddApi(context);
    mockEnv("OKOU_IROH_RELAY_URL", "https://relay.okou.ai");
    mockEnv(
      "OKOU_IROH_RELAY_URLS",
      "https://relay.enterprise.example,https://relay.n0.computer",
    );

    // 1. Host advertises node.tunnel.v3 without irohTransport -> connectV3 MUST
    // return 503 IROH_TRANSPORT_UNAVAILABLE (never 409 HOST_UNSUPPORTED, which
    // would let CLI silently fall back to V2).
    const brokenV3Host = await computerUse.startComputerUseHost(brokenOwner, {
      hostName: "Broken V3 Host",
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
    });
    expect(brokenV3Host.irohRelays).toStrictEqual([
      "https://relay.okou.ai",
      "https://relay.enterprise.example",
    ]);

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

    // 2. Healthy V3 host using enterprise self-hosted relay succeeds and
    // receives API-configured irohRelays on register and /v3/connect.
    const installId = randomUUID();
    const enterpriseIdentity = makeIrohTransport(installId, {
      withBridge: false,
    });
    const healthyV3Host = await computerUse.startComputerUseHost(healthyOwner, {
      installationId: installId,
      hostName: "Enterprise V3 Mac",
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...enterpriseIdentity.transport,
        relayUrls: ["https://relay.enterprise.example"],
      },
    });
    expect(healthyV3Host.irohRelays).toStrictEqual([
      "https://relay.okou.ai",
      "https://relay.enterprise.example",
    ]);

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
    // omitting irohTransport succeed and keep the verified irohTransport live.
    await withMockNowForTest(now() + 600_000, async () => {
      const hb = await computerUse.heartbeatComputerUseHost(
        healthyV3Host.connection,
        {
          installationId: installId,
          hostName: "Enterprise V3 Mac",
          supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
        },
      );
      expect(hb.ok).toBeTruthy();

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
      expect(connected.body.target.endpointId).toBe(
        enterpriseIdentity.endpointId,
      );
      expect(connected.body.target.relayUrls).toStrictEqual([
        "https://relay.enterprise.example",
        "https://relay.okou.ai",
      ]);
    });
  });

  it("signs preview pipe-worker /v1/iroh/admit and /v1/iroh/revoke only when OKOU_IROH_RELAY_URLS targets the pipe worker", async () => {
    const masterKey =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const pipeSigningKey = Buffer.from(
      hkdfSync(
        "sha256",
        Buffer.from(masterKey, "hex"),
        "",
        "okou-pipe-signing-v1",
        32,
      ),
    );
    const previewOrigin = "https://okou-pipe-preview-pr-57192.vm0.workers.dev";
    const captured: {
      readonly pathname: string;
      readonly exp: string | null;
      readonly sig: string | null;
      readonly body: string;
    }[] = [];
    const prodRequests: string[] = [];

    server.use(
      http.post(`${previewOrigin}/v1/iroh/*`, async ({ request }) => {
        const url = new URL(request.url);
        captured.push({
          pathname: url.pathname,
          exp: url.searchParams.get("exp"),
          sig: url.searchParams.get("sig"),
          body: await request.text(),
        });
        return new HttpResponse(null, { status: 204 });
      }),
      http.post("https://pipe.okou.site/v1/iroh/*", ({ request }) => {
        prodRequests.push(request.url);
        return new HttpResponse(null, { status: 204 });
      }),
    );

    const computerUse = createComputerUseBddApi(context);

    // 1. Production / standalone relay: pipe.okou.site MUST NOT receive /v1/iroh/* calls.
    const prodOwner = member();
    const prodInstallId = randomUUID();
    mockEnv("SECRETS_ENCRYPTION_KEY", masterKey);
    mockEnv("OKOU_PIPE_RELAY_URL", "wss://pipe.okou.site");
    mockEnv("OKOU_IROH_RELAY_URLS", "https://relay.okou.site");
    mockEnv("OKOU_IROH_RELAY_URL", undefined);

    const prodIdentity = makeIrohTransport(prodInstallId, {
      withBridge: false,
    });
    const prodHost = await computerUse.startComputerUseHost(prodOwner, {
      installationId: prodInstallId,
      hostName: "Prod Standalone Relay Mac",
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...prodIdentity.transport,
        relayUrls: ["https://relay.okou.site"],
      },
    });
    await computerUse.stopComputerUseHost(prodHost.connection);
    expect(prodRequests).toStrictEqual([]);

    // 2. Preview pipe worker configured as OKOU_IROH_RELAY_URLS: register, connectV3, and stop
    // push HMAC-authenticated /v1/iroh/admit and /v1/iroh/revoke requests to the preview worker.
    const previewOwner = member();
    const previewInstallId = randomUUID();
    mockEnv(
      "OKOU_PIPE_RELAY_URL",
      "wss://okou-pipe-preview-pr-57192.vm0.workers.dev",
    );
    mockEnv("OKOU_IROH_RELAY_URLS", previewOrigin);
    mockEnv("OKOU_IROH_RELAY_URL", undefined);

    const previewIdentity = makeIrohTransport(previewInstallId, {
      withBridge: false,
    });
    const previewHost = await computerUse.startComputerUseHost(previewOwner, {
      installationId: previewInstallId,
      hostName: "Preview Relay Mac",
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...previewIdentity.transport,
        relayUrls: [previewOrigin],
      },
    });
    expect(previewHost.irohRelays).toStrictEqual([previewOrigin]);

    createRouteMocks(context).clerk.session(
      previewOwner.userId,
      previewOwner.orgId,
    );
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    const dialerEndpointId = randomBytes(32).toString("hex");
    const connected = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: previewHost.hostId,
          services: ["svc:meta", "svc:fs"],
          clientEndpointId: dialerEndpointId,
        },
      }),
      [200],
    );
    expect(connected.body.target.relayUrls).toStrictEqual([previewOrigin]);

    await computerUse.stopComputerUseHost(previewHost.connection);

    const verifySignedControl = (entry: (typeof captured)[number]) => {
      expect(entry.exp).toMatch(/^\d+$/u);
      const expectedSig = createHmac("sha256", pipeSigningKey)
        .update(`iroh-admit-v1:${entry.pathname}:${entry.exp}:${entry.body}`)
        .digest("base64url");
      expect(entry.sig).toBe(expectedSig);
    };

    const admits = captured.filter((entry) => {
      return entry.pathname === "/v1/iroh/admit";
    });
    const revokes = captured.filter((entry) => {
      return entry.pathname === "/v1/iroh/revoke";
    });
    expect(admits.length).toBeGreaterThanOrEqual(2);
    expect(revokes).toHaveLength(1);

    for (const entry of [...admits, ...revokes]) {
      verifySignedControl(entry);
    }
    expect(
      admits.every((entry) => {
        const parsed = JSON.parse(entry.body) as {
          readonly endpointIds?: readonly string[];
        };
        return parsed.endpointIds?.includes(previewIdentity.endpointId);
      }),
    ).toBeTruthy();
    expect(
      admits.some((entry) => {
        const parsed = JSON.parse(entry.body) as {
          readonly endpointIds?: readonly string[];
        };
        return parsed.endpointIds?.includes(dialerEndpointId);
      }),
    ).toBeTruthy();
    expect(JSON.parse(revokes[0]!.body)).toStrictEqual({
      endpointId: previewIdentity.endpointId,
    });

    // 3. When the co-hosted pipe-worker rejects /v1/iroh/admit, /v3/connect
    // must surface 503 IROH_RELAY_ADMISSION_FAILED instead of returning 200.
    const failingOwner = member();
    const failingInstallId = randomUUID();
    const failingIdentity = makeIrohTransport(failingInstallId, {
      withBridge: false,
    });
    const failingHost = await computerUse.startComputerUseHost(failingOwner, {
      installationId: failingInstallId,
      hostName: "Admit Fail Mac",
      supportedCapabilities: ["node.tunnel.v2", NODE_TUNNEL_V3_CAPABILITY],
      irohTransport: {
        ...failingIdentity.transport,
        relayUrls: [previewOrigin],
      },
    });
    createRouteMocks(context).clerk.session(
      failingOwner.userId,
      failingOwner.orgId,
    );
    await accept(
      featureSwitchesApi.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    server.use(
      http.post(`${previewOrigin}/v1/iroh/admit`, () => {
        return new HttpResponse("relay down", { status: 500 });
      }),
    );
    const failedConnect = await accept(
      nodeTunnelApi.connectV3({
        headers,
        body: {
          connectionId: failingHost.hostId,
          services: ["svc:meta"],
          clientEndpointId: randomBytes(32).toString("hex"),
        },
      }),
      [503],
    );
    expect(failedConnect.body.error.code).toBe("IROH_RELAY_ADMISSION_FAILED");
  });
});
