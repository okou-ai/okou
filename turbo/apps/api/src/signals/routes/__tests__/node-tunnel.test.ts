import { server } from "../../../mocks/server";
import { http, HttpResponse } from "msw";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createPublicKey, randomUUID, verify } from "node:crypto";
import {
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUsePipeWakeEvent } from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { describe, expect, it } from "vitest";
import { number, object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now, withMockNowForTest } from "../../../lib/time";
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
      localPort: 43_127,
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const params = { deviceId: connectionId };
    const delegate = (...services: NodeTunnelService[]) => {
      return nodeTunnelApi.delegate({
        headers,
        body: { connectionId, services },
      });
    };
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.NodeOwnerAccess]: true,
      [FeatureSwitchKey.RemoteServicePermissions]: true,
      [FeatureSwitchKey.NodeWebRtc]: false,
    });
    await accept(delegate("tcp"), [404]);
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.NodeWebRtc]: true,
    });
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
      grant: { port: 16, webRtcToken: expect.any(String), exp: ticketExp },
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
        body: { service: "mac", action: "deny" },
      }),
      [204],
    );
    expect(revoked.sort()).toStrictEqual(
      [grant.pipeId, fileGrant.grant.pipeId].sort(),
    );
    await accept(delegate("tcp"), [403]);
    await accept(delegate("svc:fs"), [403]);
  });

  it("keeps owner sessions independent of denied agent services and limits them to owned devices", async () => {
    const owner = member();
    const desktops = createComputerUseBddApi(context);
    const capabilities = ["node.tunnel.v2", "node.resources.v1"];
    const { hostId: connectionId } = await desktops.startComputerUseHost(
      owner,
      { supportedCapabilities: capabilities },
    );
    const foreign = await desktops.startComputerUseHost(
      { ...member(), orgId: owner.orgId },
      { supportedCapabilities: capabilities },
    );
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.NodeOwnerAccess]: true,
      [FeatureSwitchKey.RemoteServicePermissions]: true,
    });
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
        body: { connectionId, services: ["svc:resources"] },
      }),
      [200],
    );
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
      nodeTunnelApi.openDesktop({ headers, body: { connectionId } }),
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
        body: { connectionId: foreign.hostId, services: ["svc:resources"] },
      }),
      [404],
    );
  });
  it("issues Ed25519 node tickets, loopback-only until the device is approved, and tunnel pipes only for approved hosts", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const nodeHost = await desktops.startComputerUseHost(owner, {
      hostName: "Node Mac",
      supportedCapabilities: ["node.tunnel.v2", "node.webrtc.v1"],
      localPort: 43_127,
    });
    const legacyHost = await desktops.startComputerUseHost(owner, {
      hostName: "Legacy Mac",
      supportedCapabilities: [],
      localPort: 43_128,
    });
    const remoteHost = await desktops.startComputerUseHost(owner, {
      hostName: "Headless Linux",
      supportedCapabilities: ["node.tunnel.v2"],
    });

    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const ticketBody: {
      readonly connectionId: string;
      readonly services: NodeTunnelService[];
    } = {
      connectionId: nodeHost.hostId,
      services: ["svc:meta", "svc:fs"],
    };

    // Without Remote Device approval, the browser may still reach its own
    // host on the same machine: the ticket is valid on the loopback link only.
    const loopback = await accept(
      nodeTunnelApi.createTicket({ headers, body: { ...ticketBody } }),
      [200],
    );
    expect(loopback.body).toMatchObject({
      nodeId: nodeHost.hostId,
      localPort: 43_127,
    });
    expect(decodeSegment(loopback.body.ticket.split(".")[1])).toMatchObject({
      aud: nodeHost.hostId,
      link: "loopback",
    });
    // Reaching it over the network still needs approval.
    await accept(
      nodeTunnelApi.openDesktop({
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [403],
    );
    const unapprovedPipe = await accept(
      nodeTunnelApi.createPipe({
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [403],
    );
    expect(unapprovedPipe.body.error.code).toBe(
      "REMOTE_DEVICE_ACCESS_REQUIRED",
    );
    // A host without a loopback port can only be reached over the network.
    const unapprovedRemote = await accept(
      nodeTunnelApi.createTicket({
        headers,
        body: { ...ticketBody, connectionId: remoteHost.hostId },
      }),
      [403],
    );
    expect(unapprovedRemote.body.error.code).toBe(
      "REMOTE_DEVICE_ACCESS_REQUIRED",
    );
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
    await Promise.all(
      directory.body.devices.map((device) => {
        return accept(
          remoteDevicesApi.setAccess({
            headers,
            params: { deviceId: device.id },
            body: { mode: "always" },
          }),
          [200],
        );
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
      localPort: 43_127,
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
      sub: `${owner.orgId}:${owner.userId}`,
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
    expect(pipe.body.webRtcToken).toBeUndefined();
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
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.NodeWebRtc]: true,
    });
    const {
      body: { authorization, grant, pairingKey },
    } = await accept(
      nodeTunnelApi.openDesktop({
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [200],
    );
    const hostToken = object({ webRtcToken: string() }).parse(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent).at(-1)
        ?.payload,
    ).webRtcToken;
    const offer = `okou-rtc-${grant.pipeId}-offer`;
    const answer = `okou-rtc-${grant.pipeId}-answer`;
    const signaling = (token: string) => {
      const claims = object({
        "x-ably-capability": string(),
        iat: number(),
        exp: number(),
      }).parse(decodeSegment(token.split(".")[1]));
      expect(claims.exp).toBeLessThanOrEqual(
        Math.min(grant.exp, claims.iat + 30),
      );
      return JSON.parse(claims["x-ably-capability"]);
    };
    expect(signaling(string().parse(grant.webRtcToken))).toStrictEqual({
      [offer]: ["publish"],
      [answer]: ["history"],
    });
    expect(signaling(hostToken)).toStrictEqual({
      [offer]: ["history"],
      [answer]: ["publish"],
    });
    const desktopClaims = decodeSegment(authorization.ticket.split(".")[1]);
    expect(desktopClaims).toMatchObject({
      aud: nodeHost.hostId,
      scope: ["svc:vnc"],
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
        headers,
        body: { connectionId: nodeHost.hostId },
      }),
      [503],
    );
    expect(unavailable.body.error.code).toBe("DESKTOP_WAKE_FAILED");
  });

  it("hides connections the caller does not own, never outlives a time-limited approval, and reports a stopped host as offline", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const teammate = { ...member(), orgId: owner.orgId };
    const host = await desktops.startComputerUseHost(owner, {
      hostName: "Node Mac",
      supportedCapabilities: ["node.tunnel.v2"],
      localPort: 43_127,
    });
    const teammateHost = await desktops.startComputerUseHost(teammate, {
      hostName: "Teammate Mac",
      supportedCapabilities: ["node.tunnel.v2"],
      localPort: 43_127,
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
        nodeTunnelApi.openDesktop({ headers, body: { connectionId } }),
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

    // An approval that ends in two minutes caps the five-minute ticket and
    // the fifteen-minute browser pipe.
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const device = directory.body.devices.find((candidate) => {
      return candidate.connections.some((connection) => {
        return connection.id === host.hostId;
      });
    });
    if (!device) {
      throw new Error("Expected the owner's Remote Device");
    }
    const approvedAt = now();
    await accept(
      remoteDevicesApi.setAccess({
        headers,
        params: { deviceId: device.id },
        body: {
          mode: "until",
          expiresAt: new Date(approvedAt + 120_000).toISOString(),
        },
      }),
      [200],
    );
    const capped = await withMockNowForTest(approvedAt, () => {
      return requestBoth(host.hostId, 200);
    });
    for (const ticket of [
      capped.ticket.body.ticket,
      capped.desktop.body.authorization.ticket,
    ]) {
      expect(decodeSegment(ticket.split(".")[1])).toMatchObject({
        access_exp: Math.floor(approvedAt / 1000) + 120,
      });
    }
    expect(capped.ticket.body.ticketExp).toBe(
      Math.floor(approvedAt / 1000) + 120,
    );
    expect(capped.desktop.body.authorization.ticketExp).toBe(
      Math.floor(approvedAt / 1000) + 120,
    );
    expect(capped.pipe.body.exp).toBe(Math.floor(approvedAt / 1000) + 120);

    // A stopped host is offline, not missing.
    await desktops.stopComputerUseHost(host.connection);
    const offline = await requestBoth(host.hostId, 409);
    expect(offline.ticket.body.error.code).toBe("HOST_OFFLINE");
    expect(offline.pipe.body.error.code).toBe("HOST_OFFLINE");
  });

  it("applies one Mac deadline to files and desktop and rejects stale single-service grants", async () => {
    const owner = member();
    const { hostId: connectionId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, { localPort: 43_127 });
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteServicePermissions]: true,
    });
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const params = { deviceId: connectionId };
    const policies = async () => {
      const result = await accept(remoteDevicesApi.list({ headers }), [200]);
      return result.body.devices.find((d) => {
        return d.id === connectionId;
      });
    };
    expect((await policies())?.unifiedAccess).toBeTruthy();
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
      [404],
    );
    const fileTicket = () => {
      return nodeTunnelApi.createTicket({
        headers,
        body: { connectionId, services: ["svc:meta", "svc:fs"] },
      });
    };
    await accept(fileTicket(), [403]);
    await accept(
      nodeTunnelApi.openDesktop({ headers, body: { connectionId } }),
      [403],
    );
    await accept(
      remoteDevicesApi.setServiceAccess({
        headers,
        params,
        body: { service: "mac", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const file = await accept(fileTicket(), [200]);
    const renewed = await accept(fileTicket(), [200]);
    const desktop = await accept(
      nodeTunnelApi.openDesktop({ headers, body: { connectionId } }),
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
    ).toMatchObject({ scope: ["svc:vnc"] });
    expect(decodeSegment(file.body.ticket.split(".")[1])).toMatchObject({
      scope: ["svc:meta", "svc:fs"],
    });
    await withMockNowForTest(now() + 3_601_000, async () => {
      await accept(fileTicket(), [403]);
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
    await accept(fileTicket(), [403]);
    await accept(
      nodeTunnelApi.openDesktop({ headers, body: { connectionId } }),
      [403],
    );
  });
});
