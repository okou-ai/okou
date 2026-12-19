import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { orgReadRoutes } from "../org-read";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { projectRoutes } from "../projects";
import { v7 } from "uuid";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { auditEventsRoutes } from "../audit-events";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { generateKeyPairSync, randomUUID, sign } from "node:crypto";

import { computerUseSessionHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  computerUseAccessChangedEvent,
  computerUseAccessRevokedEvent,
} from "@okouai/api-contracts/contracts/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { featureSwitchesRoutes } from "../feature-switches";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import {
  accept,
  desktopCompatibility,
  nodeCompatibility,
  shippedDesktopMinimumVersion,
  shippedNodeMinimumVersion,
  testContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { authMeRoutes } from "../auth-me";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { computerUseRoutes } from "../computer-use";
import { nodeTunnelRoutes } from "../node-tunnel";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { countPublishedTo } from "./helpers/realtime-publications";

const context = testContext();
const previousDesktopVersion = "1.36.3";
const supportedDesktopVersion = "1.36.4";
const previousNodeVersion = "1.32.1";
const supportedNodeVersion = "1.32.2";
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

function sessionHosts() {
  return setupApp({ context, routes: computerUseRoutes })(
    computerUseSessionHostsContract,
  );
}

function runtimeBody(
  options: {
    readonly installationId?: string;
    readonly appVersion?: string;
    readonly supportedCapabilities?: readonly string[];
  } = {},
) {
  return {
    installationId: options.installationId ?? randomUUID(),
    hostName: "Session Desktop",
    appVersion: options.appVersion ?? supportedDesktopVersion,
    osVersion: "macOS 15",
    supportedCapabilities: [
      ...(options.supportedCapabilities ?? ["node.tunnel.v2"]),
    ],
    permissions: { accessibility: true, screenRecording: true },
  };
}

function setAuthToken(actor: ApiTestUser, sessionId: string | undefined): void {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return sessionId === undefined ? { ...actor } : { ...actor, sessionId };
    },
  });
}

function setProviderAuthority(
  actor: ApiTestUser,
  sessionId: string,
  options: {
    readonly sessionStatus?: "active" | "revoked";
    readonly hasMembership?: boolean;
  } = {},
): void {
  const sessionStatus = options.sessionStatus ?? "active";
  const hasMembership = options.hasMembership ?? true;
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId: actor.userId,
    status: sessionStatus,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    hasMembership
      ? {
          data: [
            {
              organization: { id: actor.orgId ?? "" },
              publicUserData: { userId: actor.userId },
              role: actor.orgRole ?? "org:admin",
            },
          ],
          totalCount: 1,
        }
      : { data: [], totalCount: 0 },
  );
}

function signInDesktop(
  actor: ApiTestUser,
  sessionId = `sess_${actor.userId}`,
  options: {
    readonly sessionStatus?: "active" | "revoked";
    readonly hasMembership?: boolean;
  } = {},
): string {
  setAuthToken(actor, sessionId);
  setProviderAuthority(actor, sessionId, options);
  return sessionId;
}

async function registerDesktopHost(
  admin: ApiTestUser,
  options: {
    readonly appVersion?: string;
    readonly installationId?: string;
  } = {},
) {
  const api = createComputerUseBddApi(context);
  const installationId = options.installationId ?? randomUUID();
  const sessionId = signInDesktop(admin);
  const registered = await accept(
    sessionHosts().register({
      headers: sessionHeaders,
      body: runtimeBody({
        installationId,
        appVersion: options.appVersion,
      }),
    }),
    [200],
  );
  return {
    api,
    sessionId,
    installationId,
    hostId: registered.body.hostId,
    connectionGeneration: registered.body.connectionGeneration,
  };
}

async function readListedHost(
  api: ReturnType<typeof createComputerUseBddApi>,
  actor: ApiTestUser,
  hostId: string,
) {
  const listing = await api.listComputerUseHosts(actor);
  const found = listing.hosts.find((host) => {
    return host.id === hostId;
  });
  if (!found) {
    throw new Error("Expected Desktop host in host directory");
  }
  return found;
}

describe("Native Computer Use session authentication", () => {
  it("computer-use-session-hosts-018 denies a missing session and an inactive provider session at registration", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    setAuthToken(admin, undefined);

    const missingSession = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody(),
      }),
      [401],
    );

    expect(missingSession.body.error.code).toBe("UNAUTHORIZED");

    signInDesktop(admin, `sess_${admin.userId}`, {
      sessionStatus: "revoked",
    });

    const inactiveSession = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody(),
      }),
      [401],
    );

    expect(inactiveSession.body.error.code).toBe("UNAUTHORIZED");
  });

  it("computer-use-session-hosts-001 enforces the supported Native version at registration", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;
    signInDesktop(admin);

    const rejected = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: previousDesktopVersion }),
      }),
      [426],
    );

    expect(rejected.body).toMatchObject({
      error: { code: "DESKTOP_UPDATE_REQUIRED" },
      minimumSupportedVersion: supportedDesktopVersion,
    });

    const accepted = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: supportedDesktopVersion }),
      }),
      [200],
    );

    expect(accepted.body.connectionGeneration).toBe(1);
  });

  it("computer-use-session-hosts-002 closes admission for existing old hosts while still allowing heartbeat and stop", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin, {
      appVersion: previousDesktopVersion,
    });
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;

    setAuthToken(admin, setup.sessionId);
    const poll = await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        extraHeaders: { "x-client-version": "99.0.0" },
        params: { hostId: setup.hostId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          supportedCapabilities: ["node.tunnel.v2"],
        },
      }),
      [426],
    );
    expect(poll.body.error.code).toBe("DESKTOP_UPDATE_REQUIRED");

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");

    setAuthToken(admin, setup.sessionId);
    const heartbeat = await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          ...runtimeBody({ appVersion: previousDesktopVersion }),
          connectionGeneration: setup.connectionGeneration,
        },
      }),
      [200],
    );
    expect(heartbeat.body.ok).toBeTruthy();

    setAuthToken(admin, setup.sessionId);
    const stopped = await accept(
      sessionHosts().stop({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: { connectionGeneration: setup.connectionGeneration },
      }),
      [200],
    );
    expect(stopped.body).toStrictEqual({ ok: true, hostId: setup.hostId });
  });

  it("requires an existing Desktop to upgrade on state sync until it reports a supported version", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const host = await registerDesktopHost(admin, {
      appVersion: previousDesktopVersion,
    });
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;

    const state = {
      headers: sessionHeaders,
      params: { hostId: host.hostId },
      body: {
        ...runtimeBody({
          installationId: host.installationId,
          appVersion: previousDesktopVersion,
        }),
        connectionGeneration: host.connectionGeneration,
      },
    };
    const stale = await accept(
      sessionHosts().state({
        ...state,
        body: {
          ...state.body,
          connectionGeneration: host.connectionGeneration + 1,
        },
      }),
      [409],
    );
    expect(stale.body.error.code).toBe("HOST_CONNECTION_INVALID");

    const rejected = await accept(sessionHosts().state(state), [426]);
    expect(rejected.body).toMatchObject({
      error: { code: "DESKTOP_UPDATE_REQUIRED" },
      minimumSupportedVersion: supportedDesktopVersion,
    });

    const updated = await accept(
      sessionHosts().state({
        ...state,
        body: { ...state.body, appVersion: supportedDesktopVersion },
      }),
      [200],
    );
    expect(updated.body.hostId).toBe(host.hostId);
  });

  it("computer-use-session-hosts-009 rejects another user, organization, session, and replaced connection", async () => {
    const bdd = createBddApi(context);
    const admin = bdd.user({ orgRole: "org:admin" });
    const otherUser = bdd.user({ orgId: admin.orgId, orgRole: "org:admin" });
    const otherOrg = bdd.user({ userId: admin.userId, orgRole: "org:admin" });
    const installationId = randomUUID();
    const ownerSessionId = signInDesktop(admin);

    const gen1 = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId }),
      }),
      [200],
    );

    signInDesktop(otherUser);
    await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        params: { hostId: gen1.body.hostId },
        body: { connectionGeneration: 1, supportedCapabilities: ["apps.list"] },
      }),
      [409],
    );

    signInDesktop(otherOrg, ownerSessionId);
    await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        params: { hostId: gen1.body.hostId },
        body: { connectionGeneration: 1, supportedCapabilities: ["apps.list"] },
      }),
      [409],
    );

    signInDesktop(admin, `sess_other_${randomUUID()}`);
    await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        params: { hostId: gen1.body.hostId },
        body: { connectionGeneration: 1, supportedCapabilities: ["apps.list"] },
      }),
      [409],
    );

    signInDesktop(admin, ownerSessionId);
    const gen2 = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId }),
      }),
      [200],
    );

    expect(gen2.body).toMatchObject({
      hostId: gen1.body.hostId,
      connectionGeneration: 2,
      commandNotifications: {
        channelName: `computer-use-host:${admin.userId}:${admin.orgId ?? ""}:${gen1.body.hostId}:2`,
        eventName: "commandsChanged",
      },
    });

    await accept(
      sessionHosts().stop({
        headers: sessionHeaders,
        params: { hostId: gen1.body.hostId },
        body: { connectionGeneration: 1 },
      }),
      [409],
    );

    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: gen1.body.hostId },
        body: {
          ...runtimeBody({ installationId }),
          connectionGeneration: 2,
        },
      }),
      [200],
    );
  });

  it("computer-use-session-hosts-010 expires cached authority after remote session revocation before heartbeat", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin);

    setProviderAuthority(admin, setup.sessionId, { sessionStatus: "revoked" });

    mockNow(start + 29_999);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          ...runtimeBody({ installationId: setup.installationId }),
          connectionGeneration: setup.connectionGeneration,
        },
      }),
      [200],
    );

    mockNow(start + 30_000);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          ...runtimeBody({ installationId: setup.installationId }),
          connectionGeneration: setup.connectionGeneration,
        },
      }),
      [409],
    );

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");
  });

  it("computer-use-session-hosts-011 expires cached authority after remote session revocation before next", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin);

    setProviderAuthority(admin, setup.sessionId, { sessionStatus: "revoked" });

    mockNow(start + 29_999);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          ...runtimeBody({ installationId: setup.installationId }),
          connectionGeneration: setup.connectionGeneration,
        },
      }),
      [200],
    );

    mockNow(start + 30_000);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          supportedCapabilities: ["node.tunnel.v2"],
        },
      }),
      [409],
    );

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");
  });

  it("computer-use-session-hosts-015 expires cached authority after remote membership revocation before next", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin);

    setProviderAuthority(admin, setup.sessionId, { hasMembership: false });

    mockNow(start + 29_999);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          ...runtimeBody({ installationId: setup.installationId }),
          connectionGeneration: setup.connectionGeneration,
        },
      }),
      [200],
    );

    mockNow(start + 30_000);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          supportedCapabilities: ["node.tunnel.v2"],
        },
      }),
      [409],
    );

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");
  });

  it("pf-149 deletes the Desktop device and registers a fresh device on reconnect", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin);
    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );

    setAuthToken(admin, setup.sessionId);
    const beforeDirectory = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    const originalDevice = beforeDirectory.body.devices.find((device) => {
      return device.connections.some((channel) => {
        return channel.kind === "desktop" && channel.id === setup.hostId;
      });
    });
    expect(originalDevice).toBeDefined();
    if (!originalDevice) {
      throw new Error("Expected Desktop channel in remote devices directory");
    }

    setAuthToken(admin, setup.sessionId);
    await accept(
      remoteDevices.delete({
        headers: sessionHeaders,
        params: { deviceId: originalDevice.id },
      }),
      [204],
    );

    const [afterDirectory, hostsAfter] = await Promise.all([
      accept(remoteDevices.list({ headers: sessionHeaders }), [200]),
      setup.api.listComputerUseHosts(admin),
    ]);

    expect(
      afterDirectory.body.devices.some((device) => {
        return device.id === originalDevice.id;
      }),
    ).toBeFalsy();
    expect(
      hostsAfter.hosts.some((host) => {
        return host.id === setup.hostId;
      }),
    ).toBeFalsy();

    signInDesktop(admin, setup.sessionId);
    const reconnected = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId: setup.installationId }),
      }),
      [200],
    );
    expect(reconnected.body.hostId).not.toBe(setup.hostId);
    expect(reconnected.body.connectionGeneration).toBe(1);

    const reconnectedDirectory = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    const freshDevice = reconnectedDirectory.body.devices.find((device) => {
      return device.connections.some((channel) => {
        return (
          channel.kind === "desktop" && channel.id === reconnected.body.hostId
        );
      });
    });
    expect(freshDevice).toBeDefined();
    expect(freshDevice?.id).not.toBe(originalDevice.id);
  });

  it("pf-156 renames an owned remote device and rejects another member's rename", async () => {
    const bdd = createBddApi(context);
    const owner = bdd.user({ orgRole: "org:admin" });
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    if (!owner.orgId) {
      throw new Error("Expected an org admin");
    }
    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );

    const desktopSessionId = `sess_${randomUUID()}`;
    signInDesktop(owner, desktopSessionId);
    const registered = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId: randomUUID() }),
      }),
      [200],
    );

    setAuthToken(owner, desktopSessionId);
    const beforeDirectory = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    const ownedDevice = beforeDirectory.body.devices.find((device) => {
      return device.connections.some((channel) => {
        return (
          channel.kind === "desktop" && channel.id === registered.body.hostId
        );
      });
    });
    expect(ownedDevice).toBeDefined();
    if (!ownedDevice) {
      throw new Error("Expected owned Desktop device in directory");
    }

    const renamed = await accept(
      remoteDevices.rename({
        headers: sessionHeaders,
        params: { deviceId: ownedDevice.id },
        body: { displayName: "Studio Mac" },
      }),
      [200],
    );
    expect(renamed.body.id).toBe(ownedDevice.id);
    expect(renamed.body.displayName).toBe("Studio Mac");

    setAuthToken(peer, undefined);
    await accept(
      remoteDevices.rename({
        headers: sessionHeaders,
        params: { deviceId: ownedDevice.id },
        body: { displayName: "Unauthorized Name" },
      }),
      [404],
    );

    setAuthToken(owner, desktopSessionId);
    const afterDirectory = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    const readBack = afterDirectory.body.devices.find((device) => {
      return device.id === ownedDevice.id;
    });
    expect(readBack?.displayName).toBe("Studio Mac");
  });

  const issuerKeys = generateKeyPairSync("rsa", { modulusLength: 2048 });

  function standaloneOwner() {
    const oauthIssuer = "https://clerk.node.example.test";
    const oauthResource = "https://api.node.example.test/mcp";
    const issuerKeyId = randomUUID();
    mockEnv("MCP_RESOURCE_URL", oauthResource);
    mockEnv("MCP_OAUTH_ISSUER", oauthIssuer);
    server.use(
      http.get("https://api.clerk.com/v1/jwks", () => {
        return HttpResponse.json({
          keys: [
            {
              ...issuerKeys.publicKey.export({ format: "jwk" }),
              kid: issuerKeyId,
              alg: "RS256",
              use: "sig",
            },
          ],
        });
      }),
    );

    const bdd = createBddApi(context);
    const owner = bdd.user({ orgRole: "org:admin" });
    if (!owner.orgId) {
      throw new Error("Expected an org admin");
    }

    const encode = (value: Record<string, unknown>) => {
      return Buffer.from(JSON.stringify(value)).toString("base64url");
    };
    const mintOAuthHeaders = (scope: string, expiresInSeconds = 3600) => {
      const nowSeconds = Math.floor(nowDate().getTime() / 1000);
      const input = `${encode({
        alg: "RS256",
        kid: issuerKeyId,
        typ: "at+jwt",
      })}.${encode({
        iss: oauthIssuer,
        aud: oauthResource,
        sub: owner.userId,
        org_id: owner.orgId,
        client_id: "RiFwZMIOtSyQVaC7",
        scope,
        iat: nowSeconds,
        exp: nowSeconds + expiresInSeconds,
      })}`;
      const signature = sign(
        "RSA-SHA256",
        Buffer.from(input),
        issuerKeys.privateKey,
      ).toString("base64url");
      return { authorization: `Bearer ${input}.${signature}` };
    };

    const oauthHeaders = mintOAuthHeaders(
      "openid profile user:org:read okou:gateway:host",
    );

    // Clerk membership lookup succeeds for the owner's organization.
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [
        {
          organization: { id: owner.orgId },
          role: "org:admin",
        },
      ],
      totalCount: 1,
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            organization: { id: owner.orgId },
            publicUserData: { userId: owner.userId },
            role: "org:admin",
          },
        ],
        totalCount: 1,
      },
    );

    return {
      owner: { ...owner, orgId: owner.orgId },
      mintOAuthHeaders,
      oauthHeaders,
    };
  }

  it("shares the free computer limit across Desktop and Node and releases it on revocation", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const api = createComputerUseBddApi(context);
    const body = runtimeBody({ appVersion: supportedNodeVersion });
    const node = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [200],
    );
    await api.requestStartComputerUseHost(owner, [403]);
    await accept(
      sessionHosts().revoke({
        headers: { authorization: "Bearer " + node.body.hostCredential },
        params: { hostId: node.body.hostId },
        body: {},
      }),
      [200],
    );
    await api.startComputerUseHost(owner);
    const rejected = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [403],
    );
    expect(rejected.body.error.code).toBe("COMPUTER_LIMIT_REACHED");
  });

  it("keeps shareable hosts without managed WebRTC on Pipe and hides unsupported shells", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const host = {
      installationId: randomUUID(),
      hostName: "Legacy node",
      appVersion: supportedNodeVersion,
      osVersion: "Linux",
      permissions: { accessibility: false, screenRecording: false },
    };
    const enrolled = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body: host }),
      [200],
    );
    const {
      body: { hostId: connectionId },
    } = await accept(
      sessionHosts().register({
        headers: { authorization: "Bearer " + enrolled.body.hostCredential },
        body: {
          ...host,
          livenessMode: "presence",
          presenceOnly: true,
          supportedCapabilities: [
            "node.tunnel.v2",
            "node.team.v1",
            "node.webrtc.v1",
            "node.resources.v1",
          ],
        },
      }),
      [200],
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: "node" }],
    });
    signInDesktop(owner);
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const headers = sessionHeaders;
    const pipe = await accept(
      node.createPipe({
        headers,
        body: { connectionId, services: ["svc:fs"] },
      }),
      [200],
    );
    expect(pipe.body.webRtcToken).toBeUndefined();
    const unsupported = await accept(
      node.openTerminal({ headers, body: { connectionId } }),
      [409],
    );
    expect(unsupported.body.error.code).toBe("HOST_UNSUPPORTED");
  });

  async function registerShareableConnection(
    oauthHeaders: {
      authorization: string;
    },
    dual = false,
  ) {
    const installationId = randomUUID();
    const host = {
      installationId,
      hostName: "Shared Linux",
      appVersion: supportedNodeVersion,
      osVersion: "Linux",
      permissions: { accessibility: false, screenRecording: false },
    };
    const enrolled = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body: host }),
      [200],
    );
    const register = await accept(
      sessionHosts().register({
        headers: { authorization: "Bearer " + enrolled.body.hostCredential },
        body: {
          ...host,
          livenessMode: "presence",
          presenceOnly: true,
          ...(dual ? { rendezvous: true } : {}),
          supportedCapabilities: [
            "node.tunnel.v2",
            ...(dual
              ? ["node.tunnel.v3", "node.v3.presence.v1", "node.service.v1"]
              : []),
            "node.team.v1",
            "node.update.v1",
            "node.resources.v1",
            "node.webrtc.v1",
            "node.webrtc.managed.v1",
            "node.terminal.v1",
            "node.screen.v2",
          ],
        },
      }),
      [200],
    );
    return {
      ...register.body,
      headers: { authorization: "Bearer " + enrolled.body.hostCredential },
    };
  }

  async function registerShareableNode(
    oauthHeaders: { authorization: string },
    dual = false,
  ) {
    return (await registerShareableConnection(oauthHeaders, dual)).hostId;
  }

  it("keeps V3 forward revocations separate for the node owner and each recipient across regrant", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = createBddApi(context).user({
      orgId: owner.orgId,
      orgRole: "org:member",
    });
    const headers = sessionHeaders;
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    signInDesktop(owner);
    const connection = await registerShareableConnection(oauthHeaders, true);
    const params = { deviceId: connection.hostId };
    const read = async () => {
      const result = await accept(
        sessionHosts().v3Access({
          headers: connection.headers,
          params: { hostId: connection.hostId },
          body: { connectionGeneration: connection.connectionGeneration },
        }),
        [200],
      );
      return result.body;
    };
    const forward = async (action: "allow" | "deny") => {
      await accept(
        devices.setServiceAccess({
          headers,
          params,
          body:
            action === "allow"
              ? { service: "forward", action, expiresIn: "1h" }
              : { service: "forward", action },
        }),
        [204],
      );
    };
    const initial = await read();
    await forward("allow");
    await forward("deny");
    await forward("allow");
    const ownerOnly = await read();
    expect(ownerOnly).toStrictEqual({
      ...initial,
      network: initial.network + 1,
    });
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [204],
    );
    signInDesktop(recipient);
    await forward("allow");
    const target = {
      channel: connection.v3Channel ?? "",
      topic: computerUseAccessChangedEvent,
    };
    const before = countPublishedTo(context.mocks, target);
    await forward("deny");
    expect(countPublishedTo(context.mocks, target)).toBe(before + 1);
    await forward("allow");
    const restored = await read();
    expect(restored).toStrictEqual({
      ...ownerOnly,
      members: [{ memberId: expect.any(String), control: 0, network: 1 }],
    });
    signInDesktop(owner);
    await accept(
      devices.setSharing({ headers, params, body: { scope: "private" } }),
      [204],
    );
    await expect(read()).resolves.toStrictEqual(ownerOnly);
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [204],
    );
    signInDesktop(recipient);
    await forward("allow");
    await forward("deny");
    const replacement = await read();
    expect(replacement.members).toHaveLength(1);
    expect(replacement.members?.[0]?.memberId).not.toStrictEqual(
      restored.members?.[0]?.memberId,
    );
  });

  it("selects presence for each caller sharing the same registered Node", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = createBddApi(context).user({
      orgId: owner.orgId,
      orgRole: "org:member",
    });
    const headers = sessionHeaders;
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const flags = setupApp({ context, routes: featureSwitchesRoutes })(
      featureSwitchesContract,
    );
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    signInDesktop(owner);
    await accept(
      flags.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    const connectionId = await registerShareableNode(oauthHeaders, true);
    const pair = (transport?: "iroh") => {
      return node.pairStream({
        headers,
        body: {
          connectionId,
          operation: "terminal",
          sessionId: randomUUID(),
          transport,
        },
      });
    };
    signInDesktop(recipient);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers,
        params: { deviceId: connectionId },
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    let v2Online = true;
    server.use(
      http.get("*/v1/nodes/" + connectionId + "/:generation/presence", () => {
        return new HttpResponse(null, { status: v2Online ? 204 : 409 });
      }),
      http.post("*/v1/nodes/" + connectionId + "/:generation/event", () => {
        return new HttpResponse(null, { status: 204 });
      }),
    );
    signInDesktop(recipient);
    await accept(pair(), [200]);
    v2Online = false;
    await accept(
      flags.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );
    await accept(pair("iroh"), [200]);
    signInDesktop(owner);
    await accept(
      flags.update({
        headers,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: false } },
      }),
      [200],
    );
    const mismatch = await accept(pair("iroh"), [409]);
    expect(mismatch.body.error.code).toBe("TRANSPORT_MISMATCH");
    const offline = await accept(pair(), [409]);
    expect(offline.body.error.code).toBe("HOST_OFFLINE");
  });

  it("keeps a device private when revocation wins during a stale session's audience edit", async () => {
    mockEnv("ENV", "development");
    const { owner, oauthHeaders } = standaloneOwner();
    const deviceId = await registerShareableNode(oauthHeaders);
    await purchaseUsagePacks(
      context,
      owner,
      [{ userId: owner.userId, usd: 20 }],
      { tier: "team" },
    );
    setAuthToken(owner, "sess_" + owner.userId);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
    const headers = sessionHeaders;
    const params = { deviceId };
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [204],
    );
    await accept(
      org.setReverification({ headers, body: { enabled: true } }),
      [200],
    );
    const member = "user_" + randomUUID();
    const body = { scope: "members" as const, userIds: [member] };
    const memberList = {
      data: [
        {
          organization: { id: owner.orgId },
          publicUserData: { userId: member },
          role: "org:member",
        },
      ],
      totalCount: 1,
    };
    const membership =
      context.mocks.clerk.organizations.getOrganizationMembershipList;
    membership.mockResolvedValue(memberList);
    await accept(devices.setSharing({ headers, params, body }), [204]);
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [403],
    );
    membership.mockImplementationOnce(async () => {
      await accept(
        devices.setSharing({ headers, params, body: { scope: "private" } }),
        [204],
      );
      return memberList;
    });
    const result = await accept(
      devices.setSharing({ headers, params, body }),
      [403],
    );
    expect(result.body.error.code).toBe("REVERIFICATION_REQUIRED");
    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const log = await accept(
      audit.list({ headers, query: { type: "security" } }),
      [200],
    );
    expect(
      log.body.events.map(({ details, outcome }) => {
        return [details.operation, outcome];
      }),
    ).toStrictEqual([
      ["deviceSharing", "denied"],
      ["deviceSharing", "denied"],
    ]);
    const list = await accept(devices.list({ headers }), [200]);
    expect(
      list.body.devices.find((device) => {
        return device.id === deviceId;
      })?.sharing,
    ).toStrictEqual({ scope: "private" });
  });

  it("caps existing owner and recipient grants without extending them when Team relaxes the policy", async () => {
    mockEnv("ENV", "development");
    const { owner, oauthHeaders } = standaloneOwner();
    const deviceId = await registerShareableNode(oauthHeaders);
    const recipient = {
      ...createBddApi(context).user({ orgRole: "org:member" }),
      orgId: owner.orgId,
    };
    const app = setupApp({
      context,
      routes: [...remoteDevicesRoutes, ...orgReadRoutes, ...auditEventsRoutes],
    });
    const org = app(orgContract);
    const devices = app(remoteDevicesContract);
    const headers = sessionHeaders;
    const params = { deviceId };
    const setLimit = (limit: ComputerAccessDuration) => {
      return org.setComputerAccessLimit({ headers, body: { limit } });
    };
    const grant = (expiresIn: ComputerAccessDuration | "2h") => {
      return devices.setServiceAccess({
        headers,
        params,
        body: { service: "exec", action: "allow", expiresIn },
      });
    };
    const read = async () => {
      const result = await accept(devices.list({ headers }), [200]);
      return result.body.devices.find((item) => {
        return item.id === deviceId;
      });
    };
    signInDesktop(owner);
    await accept(setLimit("7d"), [403]);
    await purchaseUsagePacks(
      context,
      owner,
      [{ userId: owner.userId, usd: 20 }],
      { tier: "team" },
    );
    setProviderAuthority(recipient, "sess_" + recipient.userId);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers,
        params,
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    await accept(grant("always"), [204]);
    signInDesktop(recipient);
    await accept(setLimit("24h"), [403]);
    await accept(grant("30d"), [204]);
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    signInDesktop(owner);
    const start = nowDate().getTime() + 60_000;
    mockNow(start);
    await accept(setLimit("14d"), [204]);
    await accept(grant("always"), [403]);
    await expect(read()).resolves.toMatchObject({
      accessDurations: ["1h", "24h", "7d", "14d"],
      services: expect.arrayContaining([
        expect.objectContaining({
          service: "exec",
          expiresAt: new Date(start + 14 * 86_400_000).toISOString(),
        }),
      ]),
    });
    await accept(grant("14d"), [204]);
    mockNow(start + 3_600_000);
    await accept(setLimit("1h"), [204]);
    await accept(grant("2h"), [403]);
    signInDesktop(recipient);
    await accept(grant("7d"), [403]);
    const deadline = new Date(start + 7_200_000).toISOString();
    await expect(read()).resolves.toMatchObject({
      accessDurations: ["1h"],
      services: expect.arrayContaining([
        { service: "exec", action: "allow", expiresAt: deadline },
        { service: "fs", action: "ask", expiresAt: null },
      ]),
    });
    signInDesktop(owner);
    await accept(setLimit("always"), [204]);
    await expect(read()).resolves.toMatchObject({
      services: expect.arrayContaining([
        { service: "exec", action: "allow", expiresAt: deadline },
      ]),
    });
    const history = await accept(
      app(auditEventsContract).list({
        headers,
        query: { action: "device.access_limit_changed" },
      }),
      [200],
    );
    expect(
      history.body.events.map((event) => {
        return event.details.operation;
      }),
    ).toStrictEqual(["always", "1h", "14d"]);
    mockNow(start + 7_200_000);
    signInDesktop(recipient);
    await expect(read()).resolves.toMatchObject({
      services: expect.arrayContaining([
        { service: "exec", action: "ask", expiresAt: null },
      ]),
    });
  });

  it("counts a shared computer only against its owner and frees the slot on removal", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const deviceId = await registerShareableNode(oauthHeaders);
    const recipient = createBddApi(context).user({
      orgId: owner.orgId,
      orgRole: "org:member",
    });
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const api = createComputerUseBddApi(context);
    setProviderAuthority(recipient, "sess_" + recipient.userId);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers: sessionHeaders,
        params: { deviceId },
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    await api.startComputerUseHost(recipient);
    const denied = await api.requestStartComputerUseHost(owner, [403]);
    expect(denied.body).toMatchObject({
      error: { code: "COMPUTER_LIMIT_REACHED" },
    });
    signInDesktop(owner);
    await accept(
      devices.delete({
        headers: sessionHeaders,
        params: { deviceId },
        body: undefined,
      }),
      [204],
    );
    await api.startComputerUseHost(owner);
  });

  it("keeps Node additions, shares and removals in the owner's history only", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = {
      ...createBddApi(context).user({ orgRole: "org:member" }),
      orgId: owner.orgId,
    };
    const deviceId = await registerShareableNode(oauthHeaders);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const headers = sessionHeaders;
    const params = { deviceId };
    const history = async () => {
      const result = await accept(
        audit.list({ headers, query: { deviceId } }),
        [200],
      );
      return result.body.events.map((event) => {
        return [event.action, event.details.displayName];
      });
    };
    setProviderAuthority(recipient, "sess_" + recipient.userId);
    setAuthToken(owner, "sess_" + owner.userId);
    const share = () => {
      return accept(
        devices.setSharing({
          headers,
          params,
          body: { scope: "members", userIds: [recipient.userId] },
        }),
        [204],
      );
    };
    await share();
    await share();
    signInDesktop(recipient);
    await expect(history()).resolves.toStrictEqual([]);
    signInDesktop(owner);
    await accept(devices.delete({ headers, params, body: undefined }), [204]);
    await expect(history()).resolves.toStrictEqual([
      ["connection.node_removed", "Shared Linux"],
      ["connection.node_shared", "Shared Linux"],
      ["connection.node_added", "Shared Linux"],
    ]);
  });

  it(
    "inspects and updates an owned Node without granting the Run access",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owner, oauthHeaders } = standaloneOwner();
      const id = await registerShareableNode(oauthHeaders);
      const chat = await publicChatActor(context, {
        actor: owner,
        skipPersonalModel: true,
      });
      const devices = setupApp({ context, routes: remoteDevicesRoutes })(
        remoteDevicesContract,
      );
      const recipient = createBddApi(context).user({
        orgId: owner.orgId,
        orgRole: "org:member",
      });
      signInDesktop(recipient);
      setAuthToken(owner, "sess_" + owner.userId);
      const sharing = {
        scope: "members" as const,
        userIds: [recipient.userId],
      };
      await accept(
        devices.setSharing({
          headers: sessionHeaders,
          params: { deviceId: id },
          body: sharing,
        }),
        [204],
      );
      await chat.requestSendEvent(
        owner,
        { prompt: "Inspect my node", model: null, clientEventId: randomUUID() },
        [201],
      );
      const execution = await createRunsApi(context).nextReceivedExecution(
        chat.runnerGroup,
      );
      chat.rememberExecution(execution.runId, execution.sandboxToken);
      const headers = {
        authorization: "Bearer " + okouTokenFromExecution(execution),
      };
      signInDesktop(owner);
      const read = async (inspect?: string) => {
        const response = await accept(
          devices.listForRun({ headers, query: { inspect } }),
          [200],
        );
        return response.body.devices.find((device) => {
          return device.id === id;
        });
      };
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [
          {
            clientId: owner.userId,
            timestamp: nowDate().getTime(),
            data: { ablyLatencyMs: 37 },
          },
        ],
      });
      await expect(read("all")).resolves.toMatchObject({
        id,
        status: "online",
        ablyLatencyMs: 37,
        sharing,
        accessAllowed: false,
      });
      await expect(read(id)).resolves.toMatchObject({
        software: {
          product: "node",
          version: supportedNodeVersion,
          supportsRemoteUpdate: true,
        },
      });
      const update = {
        headers,
        params: { deviceId: id },
        body: { currentVersion: supportedNodeVersion },
      };
      await accept(devices.update(update), [202]);
      await expect(read(id)).resolves.toMatchObject({ accessAllowed: false });
      context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
      await expect(read(id)).resolves.toMatchObject({
        id,
        status: "offline",
        sharing,
        accessAllowed: false,
      });
      context.mocks.ably.presenceGet.mockRejectedValue(
        new Error("Presence unavailable"),
      );
      const unavailable = await read(id);
      expect(unavailable).toMatchObject({ sharing, accessAllowed: false });
      expect(unavailable?.status).toBeUndefined();
      await accept(devices.update(update), [503]);
      const plain = await read();
      expect(plain?.sharing).toBeUndefined();
      expect(plain?.status).toBeUndefined();
    },
  );

  const installedIOS = {
    "X-Client-Type": "iOS",
    "X-Client-Version": "0.105.0",
    "X-Client-Distribution": "testflight",
  };

  async function approvalFor(deviceId: string) {
    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const thread = await accept(
      threads.create({ headers: sessionHeaders, body: { model: null } }),
      [201],
    );
    return {
      headers: sessionHeaders,
      params: { threadId: thread.body.id },
      body: { deviceId },
      extraHeaders: installedIOS,
    };
  }

  it(
    "approves one remote batch atomically across devices without replaying or overriding policy",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owner, oauthHeaders } = standaloneOwner();
      const chat = await publicChatActor(context, {
        actor: owner,
        skipPersonalModel: true,
      });
      const first = await registerShareableNode(oauthHeaders);
      const second = await registerShareableNode(oauthHeaders);
      await chat.requestSendEvent(
        owner,
        {
          prompt: "Check both nodes",
          model: null,
          clientEventId: randomUUID(),
        },
        [201],
      );
      const execution = await createRunsApi(context).nextReceivedExecution(
        chat.runnerGroup,
      );
      chat.rememberExecution(execution.runId, execution.sandboxToken);
      const headers = {
        authorization: "Bearer " + okouTokenFromExecution(execution),
      };
      signInDesktop(owner);
      const client = setupApp({ context, routes: remoteDevicesRoutes })(
        remoteDevicesContract,
      );
      const {
        body: { chatThreadId },
      } = await accept(client.listForRun({ headers, query: {} }), [200]);
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [
          {
            clientId: owner.userId,
            timestamp: nowDate().getTime(),
            data: { ablyLatencyMs: 37 },
          },
        ],
      });
      const request = {
        actionId: randomUUID(),
        threadId: chatThreadId,
        callbackPrompt: "Check both",
        items: JSON.stringify([
          {
            deviceId: first,
            service: "control",
            operations: ["exec", "fs", "desktop", "resources"],
            reason: "Check build",
          },
          ...[first, second].map((deviceId) => {
            return {
              deviceId,
              service: "network",
              operations: ["forward"],
              reason: "Transfer",
            };
          }),
        ]),
      };
      const flags = setupApp({ context, routes: featureSwitchesRoutes })(
        featureSwitchesContract,
      );
      const switchBatch = (enabled: boolean) => {
        return accept(
          flags.update({
            headers: sessionHeaders,
            body: {
              switches: { [FeatureSwitchKey.RemoteBatchApproval]: enabled },
            },
          }),
          [200],
        );
      };
      await switchBatch(false);
      await accept(client.requestBatch({ headers, body: request }), [404]);
      await switchBatch(true);
      await accept(client.requestBatch({ headers, body: request }), [204]);
      const approve = () => {
        return client.approveBatch({
          headers: sessionHeaders,
          body: { ...request, expiresIn: "24h" },
        });
      };
      const change = (action: "ask" | "deny") => {
        return client.setServiceAccess({
          headers: sessionHeaders,
          params: { deviceId: second },
          body: { service: "forward", action },
        });
      };
      const read = async () => {
        return (await accept(client.list({ headers: sessionHeaders }), [200]))
          .body.devices;
      };
      await switchBatch(false);
      await accept(approve(), [404]);
      await accept(change("deny"), [204]);
      await switchBatch(true);
      await accept(approve(), [409]);
      expect(
        (await read()).find((d) => {
          return d.id === first;
        }),
      ).toMatchObject({ accessAllowed: false });
      await accept(change("ask"), [204]);
      await accept(
        client.approveBatch({
          headers: sessionHeaders,
          body: { ...request, callbackPrompt: "Changed", expiresIn: "always" },
        }),
        [409],
      );
      await accept(approve(), [204]);
      const devices = await read();
      const deadline = devices.find((d) => {
        return d.id === first;
      })?.resourcePolicy?.expiresAt;
      expect(Date.parse(deadline ?? "") - nowDate().getTime()).toBeGreaterThan(
        23 * 3_600_000,
      );
      expect(
        devices.find((d) => {
          return d.id === second;
        })?.services,
      ).toStrictEqual([
        { service: "exec", action: "ask", expiresAt: null },
        { service: "fs", action: "ask", expiresAt: null },
        { service: "forward", action: "allow", expiresAt: deadline },
        { service: "desktop", action: "ask", expiresAt: null },
      ]);
      await accept(change("ask"), [204]);
      await accept(approve(), [409]);
      expect(
        (await read()).find((d) => {
          return d.id === second;
        }),
      ).toMatchObject({ accessAllowed: false });
    },
  );
  it("approves Control without modifying Network, shortening a grant or bypassing a denial", async () => {
    const owner = createBddApi(context).user({ orgRole: "org:admin" });
    signInDesktop(owner);
    const registered = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({
          supportedCapabilities: [
            "node.tunnel.v2",
            "node.screen.v2",
            "node.resources.v1",
          ],
        }),
      }),
      [200],
    );
    const deviceId = registered.body.hostId;
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const thread = await approvalFor(deviceId);
    const request = { headers: sessionHeaders, params: { deviceId } };
    const approve = () => {
      return devices.setServiceAccess({
        ...request,
        body: {
          service: "control",
          action: "approve",
          threadId: thread.params.threadId,
        },
      });
    };
    const read = async () => {
      return (
        await accept(devices.list({ headers: sessionHeaders }), [200])
      ).body.devices.find((item) => {
        return item.id === deviceId;
      });
    };
    await accept(
      devices.setServiceAccess({
        ...request,
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );
    await accept(approve(), [404]);
    await expect(read()).resolves.toMatchObject({ accessAllowed: false });
    await accept(
      devices.setServiceAccess({
        ...request,
        body: { service: "fs", action: "allow", expiresIn: "always" },
      }),
      [204],
    );
    await accept(
      devices.setServiceAccess({
        ...request,
        body: { service: "forward", action: "deny" },
      }),
      [204],
    );
    await accept(approve(), [204]);
    const device = await read();
    const expiresAt = device?.resourcePolicy?.expiresAt;
    expect(expiresAt).toStrictEqual(expect.any(String));
    expect(device?.services).toStrictEqual([
      { service: "exec", action: "allow", expiresAt },
      { service: "fs", action: "allow", expiresAt: null },
      { service: "forward", action: "deny", expiresAt: null },
      { service: "desktop", action: "allow", expiresAt },
    ]);
  });

  it("honors the installed iOS one-hour connection approval without replacing a Node deny or longer grant", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const deviceId = await registerShareableNode(oauthHeaders);
    signInDesktop(owner);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const approval = await approvalFor(deviceId);
    const params = { deviceId };
    const headers = sessionHeaders;
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "forward", action: "allow", expiresIn: "always" },
      }),
      [204],
    );
    await accept(
      devices.approveConnection({
        ...approval,
        extraHeaders: { "X-Client-Type": "App" },
      }),
      [400],
    );
    await accept(
      devices.approveConnection({
        ...approval,
        params: { threadId: randomUUID() },
      }),
      [404],
    );
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "exec", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const start = nowDate().getTime() + 60_000;
    mockNow(start);
    const expiresAt = new Date(start + 3_600_000).toISOString();
    const result = await accept(devices.approveConnection(approval), [200]);
    expect(result.body).toMatchObject({
      id: deviceId,
      accessAllowed: true,
      accessExpiresAt: expiresAt,
    });
    const list = async () => {
      return (await accept(devices.list({ headers }), [200])).body.devices.find(
        (item) => {
          return item.id === deviceId;
        },
      );
    };
    await expect(list()).resolves.toMatchObject({
      services: expect.arrayContaining([
        { service: "exec", action: "allow", expiresAt },
        { service: "fs", action: "deny", expiresAt: null },
        { service: "forward", action: "allow", expiresAt: null },
      ]),
      resourcePolicy: { action: "allow", expiresAt },
    });
    mockNow(start + 3_600_001);
    await expect(list()).resolves.toMatchObject({
      services: expect.arrayContaining([
        { service: "exec", action: "ask", expiresAt: null },
      ]),
    });
  });

  it("applies an installed iOS approval to the recipient's own shared Node grants only", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const deviceId = await registerShareableNode(oauthHeaders);
    const recipient = {
      ...createBddApi(context).user({ orgRole: "org:member" }),
      orgId: owner.orgId,
    };
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    signInDesktop(recipient);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers: sessionHeaders,
        params: { deviceId },
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    signInDesktop(recipient);
    const approval = await approvalFor(deviceId);
    await accept(devices.approveConnection(approval), [200]);
    const read = async () => {
      return (
        await accept(devices.list({ headers: sessionHeaders }), [200])
      ).body.devices.find((item) => {
        return item.id === deviceId;
      });
    };
    await expect(read()).resolves.toMatchObject({
      sharedWithMe: true,
      services: expect.arrayContaining([
        expect.objectContaining({ service: "exec", action: "allow" }),
      ]),
    });
    signInDesktop(owner);
    await expect(read()).resolves.toMatchObject({ accessAllowed: false });
  });

  it("protects custom Mac permissions from device-wide approvals on installed iOS", async () => {
    const owner = createBddApi(context).user({ orgRole: "org:admin" });
    signInDesktop(owner);
    const registered = await accept(
      sessionHosts().register({ headers: sessionHeaders, body: runtimeBody() }),
      [200],
    );
    const deviceId = registered.body.hostId;
    const approval = await approvalFor(deviceId);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    await accept(devices.approveConnection(approval), [200]);
    await accept(
      devices.setServiceAccess({
        headers: sessionHeaders,
        params: { deviceId },
        body: { service: "fs", action: "ask" },
      }),
      [204],
    );
    await accept(devices.approveConnection(approval), [404]);
    const ios = await accept(
      devices.list({ headers: sessionHeaders, extraHeaders: installedIOS }),
      [200],
    );
    expect(ios.body.devices).not.toContainEqual(
      expect.objectContaining({ id: deviceId }),
    );
    const current = await accept(
      devices.list({ headers: sessionHeaders }),
      [200],
    );
    expect(current.body.devices).toContainEqual(
      expect.objectContaining({
        id: deviceId,
        services: expect.arrayContaining([
          expect.objectContaining({ service: "fs", action: "ask" }),
          expect.objectContaining({ service: "exec", action: "allow" }),
        ]),
      }),
    );
    await accept(
      devices.setServiceAccess({
        headers: sessionHeaders,
        params: { deviceId },
        body: { service: "mac", action: "deny" },
      }),
      [204],
    );
    await accept(devices.approveConnection(approval), [404]);
    const list = await accept(devices.list({ headers: sessionHeaders }), [200]);
    expect(
      list.body.devices.find((item) => {
        return item.id === deviceId;
      }),
    ).toMatchObject({ accessAllowed: false, batchAccess: true });
  });

  it("binds a folder to a private project only while the node is shared with the member", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const connectionId = await registerShareableNode(oauthHeaders);
    const recipient = createBddApi(context).user({
      orgId: owner.orgId,
      orgRole: "org:member",
    });
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const projects = setupApp({ context, routes: projectRoutes })(
      projectsContract,
    );
    const bind = (path: string) => {
      const id = v7({ msecs: nowDate().getTime() });
      return projects.create({
        headers: sessionHeaders,
        body: { id, eventId: id, name: "Dev", path, connectionId },
      });
    };
    signInDesktop(recipient);
    await accept(bind("/dev"), [404]);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers: sessionHeaders,
        params: { deviceId: connectionId },
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    signInDesktop(recipient);
    expect((await accept(bind("/dev"), [201])).body).toMatchObject({
      connectionId,
      path: "/dev",
    });
    signInDesktop(owner);
    await accept(
      devices.setSharing({
        headers: sessionHeaders,
        params: { deviceId: connectionId },
        body: { scope: "private" },
      }),
      [204],
    );
    signInDesktop(recipient);
    await accept(bind("/another"), [404]);
  });

  it("issues only fully approved service tickets across mixed legacy grants and independent revocation", async () => {
    const { owner } = standaloneOwner();
    const chat = await publicChatActor(context, {
      actor: owner,
      tier: "team",
      skipPersonalModel: true,
    });
    await chat.requestSendEvent(
      owner,
      {
        prompt: "Review system load",
        model: null,
        clientEventId: randomUUID(),
      },
      [201],
    );
    const execution = await createRunsApi(context).nextReceivedExecution(
      chat.runnerGroup,
    );
    chat.rememberExecution(execution.runId, execution.sandboxToken);
    const agentHeaders = {
      authorization: "Bearer " + okouTokenFromExecution(execution),
    };
    const { connection } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      rendezvous: true,
      supportedCapabilities: [
        "node.tunnel.v2",
        "node.service.v1",
        "node.resources.v1",
        "node.screen.v2",
      ],
    });
    const connectionId = connection.hostId;
    const prefix =
      "/v1/nodes/" + connectionId + "/" + connection.connectionGeneration + "/";
    server.use(
      http.get("*" + prefix + "presence", () => {
        return new HttpResponse(null, { status: 204 });
      }),
      http.post("*" + prefix + "event", () => {
        return new HttpResponse(null, { status: 204 });
      }),
    );
    signInDesktop(owner);
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const grant = (
      service: "control" | "forward" | "exec" | "fs",
      expiresIn: "1h" | "24h" | "always",
    ) => {
      return devices.setServiceAccess({
        headers: sessionHeaders,
        params: { deviceId: connectionId },
        body: { service, action: "allow", expiresIn },
      });
    };
    const control = () => {
      return node.createTicket({
        headers: agentHeaders,
        query: { service: "control" },
        body: {
          connectionId,
          services: ["svc:exec", "svc:fs", "svc:resources"],
        },
      });
    };
    const network = () => {
      return node.createTicket({
        headers: agentHeaders,
        query: { service: "network" },
        body: { connectionId, services: ["tcp"] },
      });
    };
    await accept(grant("exec", "1h"), [204]);
    await accept(control(), [403]);
    await accept(grant("control", "24h"), [204]);
    await accept(grant("fs", "1h"), [204]);
    const ticket = await accept(control(), [200]);
    const claims: unknown = JSON.parse(
      Buffer.from(
        ticket.body.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(claims).toMatchObject({
      scope: ["svc:control"],
      operations: ["exec", "fs", "resources"],
    });
    await accept(network(), [403]);
    await accept(grant("forward", "24h"), [204]);
    await accept(grant("fs", "24h"), [204]);
    const app = setupApp({
      context,
      routes: orgReadRoutes,
    });
    const start = nowDate().getTime();
    mockNow(start);
    await accept(
      app(orgContract).setComputerAccessLimit({
        headers: sessionHeaders,
        body: { limit: "1h" },
      }),
      [204],
    );
    await accept(grant("control", "24h"), [403]);
    await accept(grant("forward", "always"), [403]);
    for (const issue of [control, network]) {
      const limited = await accept(issue(), [200]);
      const payload = limited.body.ticket.split(".")[1] ?? "";
      expect(
        JSON.parse(Buffer.from(payload, "base64url").toString()),
      ).toMatchObject({
        access_exp: Math.floor(start / 1000) + 3600,
      });
    }
    await accept(
      devices.setServiceAccess({
        headers: sessionHeaders,
        params: { deviceId: connectionId },
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );
    await accept(control(), [403]);
    const forwarded = await accept(network(), [200]);
    expect(
      JSON.parse(
        Buffer.from(
          forwarded.body.ticket.split(".")[1] ?? "",
          "base64url",
        ).toString(),
      ),
    ).toMatchObject({ scope: ["svc:network"], operations: ["tcp"] });
  });

  it("shares an enrolled node without inheriting grants and waits for per-service relay revocation", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = {
      ...createBddApi(context).user({ orgRole: "org:member" }),
      orgId: owner.orgId,
    };
    const connectionId = await registerShareableNode(oauthHeaders);
    const chat = await publicChatActor(context, {
      actor: recipient,
      tier: "team",
      skipPersonalModel: true,
    });
    await chat.requestSendEvent(
      recipient,
      { prompt: "Browse files", model: null, clientEventId: randomUUID() },
      [201],
    );
    const execution = await createRunsApi(context).nextReceivedExecution(
      chat.runnerGroup,
    );
    chat.rememberExecution(execution.runId, execution.sandboxToken);
    const agentHeaders = {
      authorization: "Bearer " + okouTokenFromExecution(execution),
    };
    const headers = sessionHeaders;
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: "node" }],
    });
    const params = { deviceId: connectionId };
    const list = async () => {
      return (await accept(devices.list({ headers }), [200])).body.devices.find(
        (device) => {
          return device.id === connectionId;
        },
      );
    };
    const allow = () => {
      return accept(
        devices.setServiceAccess({
          headers,
          params,
          body: { service: "fs", action: "allow", expiresIn: "1h" },
        }),
        [204],
      );
    };
    const ticket = (auth: { authorization: string } = headers) => {
      return node.createTicket({
        headers: auth,
        body: { connectionId, services: ["svc:fs"] },
      });
    };
    signInDesktop(owner);
    expect((await list())?.sharing).toStrictEqual({ scope: "private" });
    await allow();
    signInDesktop(recipient);
    await expect(list()).resolves.toBeUndefined();
    const terminal = () => {
      return node.openTerminal({ headers, body: { connectionId } });
    };
    const desktop = () => {
      return node.openDesktop({
        query: { screen: "native" },
        headers,
        body: { connectionId },
      });
    };
    await accept(terminal(), [404]);
    await accept(desktop(), [404]);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers,
        params,
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    signInDesktop(recipient);
    await expect(list()).resolves.toMatchObject({
      sharedWithMe: true,
      software: {
        product: "node",
        version: supportedNodeVersion,
        supportsRemoteUpdate: false,
      },
      ownerAccess: true,
      supportsResources: true,
      accessAllowed: false,
      connections: [
        expect.objectContaining({
          supportsTerminal: true,
          supportsRemoteDesktop: true,
        }),
      ],
      services: expect.arrayContaining([
        { service: "fs", action: "ask", expiresAt: null },
      ]),
    });
    await accept(
      devices.update({
        headers,
        params,
        body: { currentVersion: supportedNodeVersion },
      }),
      [404],
    );
    await accept(
      devices.rename({ headers, params, body: { displayName: "Hijacked" } }),
      [404],
    );
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [404],
    );
    await accept(devices.delete({ headers, params, body: undefined }), [404]);
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "desktop", action: "allow", expiresIn: "always" },
      }),
      [404],
    );
    const view = (await accept(terminal(), [200])).body;
    expect(view.authorization.localPort).toBeNull();
    expect(view.grant.sub).toBe(owner.orgId + ":" + recipient.userId);
    const terminalClaims: unknown = JSON.parse(
      Buffer.from(
        view.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(terminalClaims).toMatchObject({
      owner: true,
      aud: connectionId,
      scope: ["svc:terminal"],
      link: `relay:${view.grant.sub}:${view.grant.port}`,
    });
    await accept(
      node.createTicket({
        headers,
        body: { connectionId, services: ["svc:exec"] },
      }),
      [403],
    );
    await accept(ticket(agentHeaders), [403]);
    await accept(ticket(), [200]);
    await accept(
      node.createTicket({
        headers,
        body: { connectionId, services: ["svc:resources"] },
      }),
      [200],
    );
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "resources", action: "allow", expiresIn: "1h" },
      }),
      [404],
    );
    const screen = (await accept(desktop(), [200])).body;
    expect(screen.screen).toBe("native");
    expect(screen.grant.sub).toBe(owner.orgId + ":" + recipient.userId);
    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const history = await accept(
      audit.list({
        headers,
        query: { deviceId: connectionId, action: "connection.accessed" },
      }),
      [200],
    );
    expect(
      history.body.events.map(({ actorUserId, outcome, details }) => {
        return { actorUserId, outcome, details };
      }),
    ).toStrictEqual([
      {
        actorUserId: recipient.userId,
        outcome: "success",
        details: { operation: "remote_desktop", status: 200 },
      },
      {
        actorUserId: recipient.userId,
        outcome: "success",
        details: { operation: "terminal", status: 200 },
      },
      {
        actorUserId: recipient.userId,
        outcome: "denied",
        details: { operation: "remote_desktop", status: 404 },
      },
      {
        actorUserId: recipient.userId,
        outcome: "denied",
        details: { operation: "terminal", status: 404 },
      },
    ]);
    const desktopClaims: unknown = JSON.parse(
      Buffer.from(
        screen.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(desktopClaims).toMatchObject({
      owner: true,
      aud: connectionId,
      scope: ["svc:screen"],
      link: `relay:${screen.grant.sub}:${screen.grant.port}`,
    });
    await accept(
      node.openDesktop({
        query: { screen: "native" },
        headers: agentHeaders,
        body: { connectionId },
      }),
      [403],
    );
    const browserPipe = await accept(
      node.createPipe({
        headers,
        body: { connectionId, services: ["svc:fs"] },
      }),
      [200],
    );
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "control", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await expect(list()).resolves.toMatchObject({
      services: [
        { service: "exec", action: "allow" },
        { service: "fs", action: "allow" },
        { service: "forward", action: "ask" },
      ],
    });
    await accept(
      node.openDesktop({
        query: { screen: "native" },
        headers: agentHeaders,
        body: { connectionId },
      }),
      [403],
    );
    expect((await accept(ticket(agentHeaders), [200])).body).toMatchObject({
      managed: true,
      localPort: null,
    });
    const pipe = await accept(
      node.createPipe({
        headers: agentHeaders,
        body: { connectionId, services: ["svc:fs"] },
      }),
      [200],
    );
    expect(pipe.body.sub).toBe(owner.orgId + ":" + recipient.userId);
    let available = false;
    const closed: string[] = [];
    server.use(
      http.delete("*/v1/pipes/:pipeId", ({ params: pipeParams, request }) => {
        expect(request.headers.get("X-Pipe-Revocation")).toBeTruthy();
        closed.push(String(pipeParams.pipeId));
        return new HttpResponse(null, { status: available ? 204 : 503 });
      }),
    );
    const revoke = () => {
      return devices.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "deny" },
      });
    };
    await accept(revoke(), [503]);
    await accept(ticket(agentHeaders), [403]);
    await accept(ticket(), [200]);
    available = true;
    await accept(revoke(), [204]);
    expect(closed).toStrictEqual([pipe.body.pipeId, pipe.body.pipeId]);
    await allow();
    const another = await accept(
      node.createPipe({ headers, body: { connectionId } }),
      [200],
    );
    signInDesktop(owner);
    await accept(ticket(), [200]);
    const ownerPipe = await accept(
      node.createPipe({ headers, body: { connectionId } }),
      [200],
    );
    await accept(revoke(), [204]);
    expect(closed).not.toContain(ownerPipe.body.pipeId);
    const snapshot = await accept(
      node.createTicket({
        headers,
        body: { connectionId, services: ["svc:resources"] },
      }),
      [200],
    );
    const snapshotPipe = await accept(
      node.createPipe({
        headers,
        body: { connectionId, services: ["svc:resources"] },
      }),
      [200],
    );
    const claims: unknown = JSON.parse(
      Buffer.from(
        snapshot.body.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(claims).toMatchObject({
      owner: true,
      link: `relay:${snapshotPipe.body.sub}:${snapshotPipe.body.port}`,
    });
    await accept(
      devices.setSharing({ headers, params, body: { scope: "private" } }),
      [204],
    );
    expect(closed).toContain(browserPipe.body.pipeId);
    expect(closed).toContain(another.body.pipeId);
    expect(closed).toContain(view.grant.pipeId);
    expect(closed).toContain(screen.grant.pipeId);
    expect(closed).not.toContain(ownerPipe.body.pipeId);
    signInDesktop(recipient);
    await accept(ticket(), [404]);
    await accept(terminal(), [404]);
    await accept(desktop(), [404]);
    signInDesktop(owner);
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [204],
    );
    signInDesktop(recipient);
    expect((await list())?.services).toContainEqual({
      service: "fs",
      action: "ask",
      expiresAt: null,
    });
    await allow();
    const other = {
      ...createBddApi(context).user({ orgRole: "org:member" }),
      orgId: owner.orgId,
    };
    setProviderAuthority(other, "sess_" + other.userId);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers,
        params,
        body: { scope: "members", userIds: [other.userId] },
      }),
      [204],
    );
    signInDesktop(recipient);
    await accept(ticket(), [404]);
    signInDesktop(owner);
    await accept(
      devices.setSharing({ headers, params, body: { scope: "organization" } }),
      [204],
    );
    signInDesktop(recipient);
    await accept(ticket(agentHeaders), [403]);
    await accept(ticket(), [200]);
    expect((await list())?.services).toContainEqual({
      service: "fs",
      action: "ask",
      expiresAt: null,
    });
    signInDesktop(owner);
    available = false;
    const remove = () => {
      return devices.delete({ headers, params, body: undefined });
    };
    const pending = await accept(remove(), [409]);
    expect(pending.body.error.code).toBe("REVOCATION_PENDING");
    available = true;
    await accept(remove(), [204]);
    for (const id of [ownerPipe.body.pipeId, snapshotPipe.body.pipeId]) {
      expect(
        closed.filter((pipeId) => {
          return pipeId === id;
        }),
      ).toHaveLength(2);
    }
  });

  it("enrolls okou-node via Clerk OAuth okou:gateway:host scope, isolates per-host credentials, and prevents revoked host resurrection", async () => {
    const { owner, oauthHeaders, mintOAuthHeaders } = standaloneOwner();
    // Both hosts enroll before the minimum version changes.
    nodeCompatibility.minimumSupportedVersion = "1.7.1";
    await publicPlanLifecycle(context, owner).update("active");
    // Node OAuth tokens must not authenticate ordinary user routes without matching oauthScope.
    const authMe = setupApp({ context, routes: authMeRoutes })(authContract);
    await accept(authMe.me({ headers: oauthHeaders }), [401]);

    // OAuth tokens lacking okou:gateway:host are rejected on /enroll with 403.
    const chatOnlyHeaders = mintOAuthHeaders("user:org:read okou:chat:read");
    const installationIdA = randomUUID();
    const registerBodyA = {
      installationId: installationIdA,
      livenessMode: "presence" as const,
      presenceOnly: true,
      hostName: "Linux Dev Box A",
      appVersion: "1.7.1",
      osVersion: "Linux 6.8.0 (x86_64)",
      supportedCapabilities: ["node.tunnel.v2"],
      permissions: { accessibility: false, screenRecording: false },
    };
    await accept(
      sessionHosts().enroll({
        headers: chatOnlyHeaders,
        body: {
          installationId: installationIdA,
          hostName: "Linux Dev Box A",
          appVersion: "1.7.1",
          osVersion: "Linux 6.8.0 (x86_64)",
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [403],
    );

    // OAuth tokens are rejected directly on /register (must exchange via /enroll for a per-host credential).
    await accept(
      sessionHosts().register({
        headers: oauthHeaders,
        body: registerBodyA,
      }),
      [401],
    );

    // Enroll Host A and Host B to verify strict per-host credential isolation.
    const enrolledA = await accept(
      sessionHosts().enroll({
        headers: oauthHeaders,
        body: {
          installationId: installationIdA,
          hostName: "Linux Dev Box A",
          appVersion: "1.7.1",
          osVersion: "Linux 6.8.0 (x86_64)",
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [200],
    );
    expect(enrolledA.body.hostCredential).toMatch(/^okou_gw_/u);
    const hostAHeaders = {
      authorization: `Bearer ${enrolledA.body.hostCredential}`,
    };

    const installationIdB = randomUUID();
    const enrolledB = await accept(
      sessionHosts().enroll({
        headers: oauthHeaders,
        body: {
          installationId: installationIdB,
          hostName: "Linux Dev Box B",
          appVersion: "1.7.1",
          osVersion: "Linux 6.8.0 (x86_64)",
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [200],
    );
    expect(enrolledB.body.hostId).not.toBe(enrolledA.body.hostId);
    expect(enrolledB.body.hostCredential).not.toBe(
      enrolledA.body.hostCredential,
    );
    const hostBHeaders = {
      authorization: `Bearer ${enrolledB.body.hostCredential}`,
    };

    // Host A registers with its own per-host credential.
    const registeredA = await accept(
      sessionHosts().register({
        headers: hostAHeaders,
        body: registerBodyA,
      }),
      [200],
    );
    expect(registeredA.body).toMatchObject({
      hostId: enrolledA.body.hostId,
      livenessMode: "presence",
      presenceOnly: true,
    });

    const registerBodyB = {
      ...registerBodyA,
      installationId: installationIdB,
      hostName: "Linux Dev Box B",
    };
    const registeredB = await accept(
      sessionHosts().register({
        headers: hostBHeaders,
        body: registerBodyB,
      }),
      [200],
    );
    expect(registeredB.body.hostId).toBe(enrolledB.body.hostId);

    // Host A's credential MUST NOT operate on Host B's routes (403).
    await accept(
      sessionHosts().realtimeToken({
        headers: hostAHeaders,
        params: { hostId: registeredB.body.hostId },
        body: { connectionGeneration: registeredB.body.connectionGeneration },
      }),
      [403],
    );
    await accept(
      sessionHosts().next({
        headers: hostAHeaders,
        params: { hostId: registeredB.body.hostId },
        body: {
          connectionGeneration: registeredB.body.connectionGeneration,
          supportedCapabilities: ["directories.list"],
        },
      }),
      [403],
    );
    await accept(
      sessionHosts().stop({
        headers: hostAHeaders,
        params: { hostId: registeredB.body.hostId },
        body: { connectionGeneration: registeredB.body.connectionGeneration },
      }),
      [403],
    );
    await accept(
      sessionHosts().revoke({
        headers: hostAHeaders,
        params: { hostId: registeredB.body.hostId },
        body: {},
      }),
      [403],
    );

    // Realtime token, next command claim, and stop all work on Host A with Host A's credential.
    context.mocks.ably.createTokenRequest.mockResolvedValueOnce({
      keyName: "test.key",
      ttl: 3_600_000,
      timestamp: nowDate().getTime(),
      capability: JSON.stringify({
        [registeredA.body.commandNotifications.channelName]: [
          "subscribe",
          "presence",
        ],
      }),
      clientId: owner.userId,
      nonce: "host-token-nonce",
      mac: "host-token-mac",
    });
    const rt = await accept(
      sessionHosts().realtimeToken({
        headers: hostAHeaders,
        params: { hostId: registeredA.body.hostId },
        body: { connectionGeneration: registeredA.body.connectionGeneration },
      }),
      [200],
    );
    expect(rt.body.clientId).toBe(owner.userId);

    const idle = await accept(
      sessionHosts().next({
        headers: hostAHeaders,
        params: { hostId: registeredA.body.hostId },
        body: {
          connectionGeneration: registeredA.body.connectionGeneration,
          supportedCapabilities: ["directories.list"],
        },
      }),
      [200],
    );
    expect(idle.body).toStrictEqual({ status: "idle" });

    const stopped = await accept(
      sessionHosts().stop({
        headers: hostAHeaders,
        params: { hostId: registeredA.body.hostId },
        body: { connectionGeneration: registeredA.body.connectionGeneration },
      }),
      [200],
    );
    expect(stopped.body).toMatchObject({ ok: true });

    // A stopped (non-revoked) node host can reconnect with its per-host credential.
    const reconnectedA = await accept(
      sessionHosts().register({
        headers: hostAHeaders,
        body: registerBodyA,
      }),
      [200],
    );
    expect(reconnectedA.body.hostId).toBe(registeredA.body.hostId);

    // Revoking an online Host A publishes accessRevoked to its active channel and permanently invalidates its credential (no resurrection).
    const revoked = await accept(
      sessionHosts().revoke({
        headers: hostAHeaders,
        params: { hostId: reconnectedA.body.hostId },
        body: {},
      }),
      [200],
    );
    expect(revoked.body).toMatchObject({ ok: true });
    expect(
      countPublishedTo(context.mocks, {
        channel: reconnectedA.body.commandNotifications.channelName,
        topic: computerUseAccessRevokedEvent,
      }),
    ).toBeGreaterThanOrEqual(1);

    await accept(
      sessionHosts().register({
        headers: hostAHeaders,
        body: registerBodyA,
      }),
      [401],
    );

    // Older standalone hosts support the tunnel but lack paired screen sharing.
    setAuthToken(owner, `sess_${randomUUID()}`);
    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const directory = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    const deviceB = directory.body.devices.find((device) => {
      return device.connections.some((channel) => {
        return channel.id === registeredB.body.hostId;
      });
    });
    expect(deviceB).toBeDefined();
    if (!deviceB) {
      throw new Error("Expected Host B device in remote devices directory");
    }
    expect(deviceB.connections).toContainEqual(
      expect.objectContaining({
        id: registeredB.body.hostId,
        supportsRemoteDesktop: false,
      }),
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: "node" }],
    });
    const tunnel = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const unsupported = await accept(
      tunnel.openDesktop({
        query: { screen: "native" },
        headers: sessionHeaders,
        body: { connectionId: registeredB.body.hostId },
      }),
      [409],
    );
    expect(unsupported.body.error.code).toBe("HOST_UNSUPPORTED");

    const desktopPolicy = {
      headers: sessionHeaders,
      params: { deviceId: deviceB.id },
      body: { service: "desktop", action: "deny" },
    } as const;
    await accept(remoteDevices.setServiceAccess(desktopPolicy), [404]);

    // An in-place Node upgrade keeps the same device and its approval.
    nodeCompatibility.minimumSupportedVersion = shippedNodeMinimumVersion;
    const upgraded = await accept(
      sessionHosts().register({
        headers: hostBHeaders,
        body: {
          ...registerBodyB,
          appVersion: supportedNodeVersion,
          supportedCapabilities: [
            ...registerBodyB.supportedCapabilities,
            "node.screen.v2",
          ],
        },
      }),
      [200],
    );
    const updated = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    expect(
      updated.body.devices.find((device) => {
        return device.id === deviceB.id;
      })?.connections,
    ).toContainEqual(
      expect.objectContaining({
        id: registeredB.body.hostId,
        supportsRemoteDesktop: true,
      }),
    );
    const desktop = await accept(
      tunnel.openDesktop({
        query: { screen: "native" },
        headers: sessionHeaders,
        body: { connectionId: registeredB.body.hostId },
      }),
      [200],
    );
    expect(desktop.body.authorization.nodeId).toBe(registeredB.body.hostId);

    expect(
      updated.body.devices.find((device) => {
        return device.id === deviceB.id;
      })?.services,
    ).toContainEqual({ service: "desktop", action: "ask", expiresAt: null });
    await accept(remoteDevices.setServiceAccess(desktopPolicy), [204]);
    await accept(
      tunnel.openDesktop({
        query: { screen: "native" },
        headers: sessionHeaders,
        body: { connectionId: registeredB.body.hostId },
      }),
      [200],
    );

    // Deleting Host B permanently invalidates its credential.
    await accept(
      remoteDevices.delete({
        headers: sessionHeaders,
        params: { deviceId: deviceB.id },
      }),
      [204],
    );
    expect(
      countPublishedTo(context.mocks, {
        channel: upgraded.body.commandNotifications.channelName,
        topic: computerUseAccessRevokedEvent,
      }),
    ).toBeGreaterThanOrEqual(1);
    await accept(
      sessionHosts().register({
        headers: hostBHeaders,
        body: registerBodyB,
      }),
      [401],
    );

    // Expired OAuth access tokens are rejected on /enroll with 401.
    const expiredHeaders = mintOAuthHeaders("okou:gateway:host", -60);
    await accept(
      sessionHosts().enroll({
        headers: expiredHeaders,
        body: {
          installationId: randomUUID(),
          hostName: "Expired Box",
          appVersion: "1.7.1",
          osVersion: "Linux 6.8.0 (x86_64)",
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [401],
    );
  });

  it("publishes accessChanged to online desktop hosts when remote device access changes", async () => {
    const api = createBddApi(context);
    const owner = api.user({
      orgId: `org_${randomUUID()}`,
      orgRole: "org:admin",
    });
    const sessionId = `sess_${randomUUID()}`;
    setAuthToken(owner, sessionId);
    setProviderAuthority(owner, sessionId);

    const registered = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({
          appVersion: shippedDesktopMinimumVersion ?? undefined,
        }),
      }),
      [200],
    );
    const channel = registered.body.commandNotifications.channelName;

    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const directory = await accept(
      remoteDevices.list({ headers: sessionHeaders }),
      [200],
    );
    const device = directory.body.devices.find((candidate) => {
      return candidate.connections.some((connection) => {
        return (
          connection.kind === "desktop" &&
          connection.id === registered.body.hostId
        );
      });
    });
    expect(device).toBeDefined();
    if (!device) {
      throw new Error("Expected desktop remote device in directory");
    }

    const update = (
      body:
        | {
            service: "mac";
            action: "allow";
            expiresIn: "1h" | "24h" | "always";
          }
        | { service: "mac"; action: "ask" | "deny" }
        | { service: "mac"; action: "approve"; threadId: string },
    ) => {
      return accept(
        remoteDevices.setServiceAccess({
          headers: sessionHeaders,
          params: { deviceId: device.id },
          body,
        }),
        [204],
      );
    };
    await update({ service: "mac", action: "allow", expiresIn: "1h" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(1);

    await update({ service: "mac", action: "allow", expiresIn: "24h" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(2);

    await update({ service: "mac", action: "allow", expiresIn: "always" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(3);

    await update({ service: "mac", action: "deny" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(4);
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessRevokedEvent,
      }),
    ).toBe(1);

    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const thread = await accept(
      threads.create({ headers: sessionHeaders, body: { model: null } }),
      [201],
    );
    await update({ service: "mac", action: "ask" });
    await update({
      service: "mac",
      action: "approve",
      threadId: thread.body.id,
    });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(6);
    // Shortening the approval must terminate sessions carrying a later deadline.
    await update({ service: "mac", action: "allow", expiresIn: "always" });
    await update({ service: "mac", action: "allow", expiresIn: "1h" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessRevokedEvent,
      }),
    ).toBe(2);
  });

  it("enforces macOS Desktop and Linux okou-node minimum supported versions independently", async () => {
    const oauthIssuer = "https://clerk.compat.example.test";
    const oauthResource = "https://api.compat.example.test/mcp";
    const issuerKeys = generateKeyPairSync("rsa", { modulusLength: 2048 });
    const issuerKeyId = randomUUID();
    mockEnv("MCP_RESOURCE_URL", oauthResource);
    mockEnv("MCP_OAUTH_ISSUER", oauthIssuer);
    server.use(
      http.get("https://api.clerk.com/v1/jwks", () => {
        return HttpResponse.json({
          keys: [
            {
              ...issuerKeys.publicKey.export({ format: "jwk" }),
              kid: issuerKeyId,
              alg: "RS256",
              use: "sig",
            },
          ],
        });
      }),
    );

    const api = createBddApi(context);
    const owner = api.user({
      orgId: `org_${randomUUID()}`,
      orgRole: "org:admin",
    });
    if (!owner.orgId) {
      throw new Error("Expected an org admin");
    }

    await publicPlanLifecycle(context, owner).update("active");
    const encode = (value: Record<string, unknown>) => {
      return Buffer.from(JSON.stringify(value)).toString("base64url");
    };
    const nowSec = Math.floor(nowDate().getTime() / 1000);
    const signingInput = `${encode({
      alg: "RS256",
      kid: issuerKeyId,
      typ: "at+jwt",
    })}.${encode({
      iss: oauthIssuer,
      aud: oauthResource,
      sub: owner.userId,
      org_id: owner.orgId,
      client_id: "RiFwZMIOtSyQVaC7",
      scope: "openid profile user:org:read okou:gateway:host",
      iat: nowSec,
      exp: nowSec + 300,
    })}`;
    const sigB64 = sign(
      "RSA-SHA256",
      Buffer.from(signingInput),
      issuerKeys.privateKey,
    ).toString("base64url");
    const nodeOAuthHeaders = {
      authorization: `Bearer ${signingInput}.${sigB64}`,
    };

    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [{ organization: { id: owner.orgId }, role: "org:admin" }],
      totalCount: 1,
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            organization: { id: owner.orgId },
            publicUserData: { userId: owner.userId },
            role: "org:admin",
          },
        ],
        totalCount: 1,
      },
    );

    // Apply the new Desktop policy while the previous Node release is still supported.
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;
    nodeCompatibility.minimumSupportedVersion = previousNodeVersion;

    signInDesktop(owner);
    const rejectedDesktop = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: previousDesktopVersion }),
      }),
      [426],
    );
    expect(rejectedDesktop.body.error.code).toBe("DESKTOP_UPDATE_REQUIRED");

    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
      toAuth: () => {
        return { userId: null };
      },
    });
    const nodeHost = {
      installationId: randomUUID(),
      hostName: "Linux Node",
      appVersion: previousNodeVersion,
      osVersion: "Linux 6.8.0 (x86_64)",
      permissions: { accessibility: false, screenRecording: false },
    };
    const enrolledNode = await accept(
      sessionHosts().enroll({
        headers: nodeOAuthHeaders,
        body: nodeHost,
      }),
      [200],
    );
    const nodeHeaders = {
      authorization: `Bearer ${enrolledNode.body.hostCredential}`,
    };
    const registeredNode = await accept(
      sessionHosts().register({
        headers: nodeHeaders,
        body: {
          ...nodeHost,
          supportedCapabilities: ["directories.list", "directories.pipe"],
        },
      }),
      [200],
    );
    await accept(
      sessionHosts().next({
        headers: nodeHeaders,
        params: { hostId: registeredNode.body.hostId },
        body: {
          connectionGeneration: registeredNode.body.connectionGeneration,
          supportedCapabilities: ["directories.list", "directories.pipe"],
        },
      }),
      [200],
    );

    const nodeState = {
      headers: nodeHeaders,
      params: { hostId: registeredNode.body.hostId },
      body: {
        ...nodeHost,
        connectionGeneration: registeredNode.body.connectionGeneration,
        supportedCapabilities: ["directories.list", "directories.pipe"],
      },
    };
    await accept(sessionHosts().state(nodeState), [200]);

    // Apply the new Node policy while the previous Desktop release is still supported.
    desktopCompatibility.minimumSupportedVersion = previousDesktopVersion;
    nodeCompatibility.minimumSupportedVersion = shippedNodeMinimumVersion;

    const rejectedState = await accept(sessionHosts().state(nodeState), [426]);
    expect(rejectedState.body.minimumSupportedVersion).toBe(
      supportedNodeVersion,
    );

    const rejectedEnrollment = await accept(
      sessionHosts().enroll({ headers: nodeOAuthHeaders, body: nodeHost }),
      [426],
    );
    expect(rejectedEnrollment.body.minimumSupportedVersion).toBe(
      supportedNodeVersion,
    );
    const rejectedNode = await accept(
      sessionHosts().register({
        headers: nodeHeaders,
        body: {
          ...nodeHost,
          supportedCapabilities: ["directories.list"],
        },
      }),
      [426],
    );
    expect(rejectedNode.body).toMatchObject({
      error: { code: "DESKTOP_UPDATE_REQUIRED" },
      minimumSupportedVersion: supportedNodeVersion,
    });

    signInDesktop(owner);
    await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: previousDesktopVersion }),
      }),
      [200],
    );
  });
});
