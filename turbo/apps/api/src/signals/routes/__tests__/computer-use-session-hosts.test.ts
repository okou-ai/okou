import type { RemoteBatchItem } from "@okouai/api-contracts/validators/remote-device-approval";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/contracts/remote-device-sync";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { orgReadRoutes } from "../org-read";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { projectRoutes } from "../projects";
import { chatEventsRoutes } from "../chat-events";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { v7 } from "uuid";
import { number, object, uuid } from "zod";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { auditEventsRoutes } from "../audit-events";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { generateKeyPairSync, randomUUID, sign } from "node:crypto";

import {
  computerUseSessionHostsContract,
  deviceNodeContract,
} from "@okouai/api-contracts/contracts/computer-use";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import {
  computerUseAccessChangedEvent,
  computerUseWorkspacesChangedEvent,
  platformRealtimeTokenContract,
} from "@okouai/api-contracts/contracts/realtime";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  remoteDevicesContract,
  type RemoteServiceChange,
} from "@okouai/api-contracts/contracts/remote-devices";
import { http, HttpResponse } from "msw";
import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  accept,
  androidClientCompatibility,
  desktopCompatibility,
  nodeCompatibility,
  shippedDesktopMinimumVersion,
  shippedNodeMinimumVersion,
  testContext,
} from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import webClientCompatibility from "../../../lib/web-client-compatibility.json";
import androidCompatibility from "../../../lib/android-client-compatibility.json";
import { env, mockEnv } from "../../../lib/env";
import { mockNow, now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { authMeRoutes } from "../auth-me";
import { computerUseRoutes } from "../computer-use";
import { nodeTunnelRoutes } from "../node-tunnel";
import { realtimeTokenRoutes } from "../realtime-token";
import { remoteDevicesRoutes } from "../remote-devices";
import { serveAblyPresence } from "./helpers/ably-publications";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import {
  countPublishedTo,
  publishedChannelMessages,
} from "./helpers/realtime-publications";

const context = testContext();
const previousDesktopVersion = "1.65.0";
const supportedDesktopVersion = "1.66.0";
const previousNodeVersion = "1.55.0";
const supportedNodeVersion = "1.56.0";
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });
const previousDesktopHeaders = Object.freeze({
  ...sessionHeaders,
  "Content-Type": "application/json",
  "X-Client-Type": "Desktop",
  "X-Client-Version": previousDesktopVersion,
});

function tokenPayload(token: string): unknown {
  return JSON.parse(
    Buffer.from(token.split(".")[1] ?? "", "base64url").toString(),
  );
}

function sessionHosts() {
  return setupApp({ context, routes: computerUseRoutes })(
    computerUseSessionHostsContract,
  );
}

function deviceHost() {
  return setupApp({ context, routes: nodeTunnelRoutes })(deviceNodeContract);
}

function runtimeBody(
  options: {
    readonly installationId?: string;
    readonly appVersion?: string;
    readonly supportedCapabilities?: readonly string[];
  } = {},
) {
  const installationId = options.installationId ?? randomUUID();
  return {
    installationId,
    irohTransport: makeIrohTransport(installationId).transport,
    hostName: "Session Desktop",
    appVersion: options.appVersion ?? supportedDesktopVersion,
    osVersion: "macOS 15",
    supportedCapabilities: [
      ...(options.supportedCapabilities ?? [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
      ]),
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
    deviceHost().register({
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
    endpointId: registered.body.endpointId,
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
  it("rejects malformed Clerk cookies without changing device service access", async () => {
    const owner = createBddApi(context).user({ orgRole: "org:admin" });
    const { hostId } = await registerDesktopHost(owner);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const params = { deviceId: hostId };
    await accept(
      devices.setServiceAccess({
        headers: sessionHeaders,
        params,
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );

    const { createClerkClient } =
      await vi.importActual<typeof import("@clerk/backend")>("@clerk/backend");
    const clerk = createClerkClient({
      secretKey: env("CLERK_SECRET_KEY"),
      publishableKey: `pk_test_${Buffer.from("clerk.example.test$").toString("base64")}`,
      telemetry: { disabled: true },
    });
    // Exercise Clerk's own JSON and base64url decoders on the route's request.
    for (const token of ["e30.bm90LWpzb24.AA", "e30.e30.A"]) {
      context.mocks.clerk.authenticateRequest.mockImplementationOnce(
        (...args) => {
          return Reflect.apply(clerk.authenticateRequest, clerk, args);
        },
      );
      const response = await accept(
        devices.setServiceAccess({
          extraHeaders: { cookie: `__session=${token}` },
          params,
          body: { service: "fs", action: "ask" },
        }),
        [401],
      );
      expect(response.body.error.code).toBe("UNAUTHORIZED");
    }

    const directory = await accept(
      devices.list({ headers: sessionHeaders }),
      [200],
    );
    const device = directory.body.devices.find((item) => {
      return item.id === hostId;
    });
    expect(device?.services).toContainEqual({
      service: "fs",
      action: "deny",
      expiresAt: null,
    });
  });

  it("computer-use-session-hosts-018 denies a missing session and an inactive provider session at registration", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    setAuthToken(admin, undefined);

    const missingSession = await accept(
      deviceHost().register({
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
      deviceHost().register({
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
      deviceHost().register({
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
      deviceHost().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: supportedDesktopVersion }),
      }),
      [200],
    );

    expect(accepted.body.endpointId).toHaveLength(64);
  });

  it.each(["state", "realtimeToken"] as const)(
    "requires a Desktop upgrade before validating a generation-based %s request",
    async (operation) => {
      desktopCompatibility.minimumSupportedVersion =
        shippedDesktopMinimumVersion;
      const request = setupRawAppRequest({ context, routes: nodeTunnelRoutes });
      const route = deviceNodeContract[operation];
      const response = await request(route.path, {
        method: route.method,
        headers: previousDesktopHeaders,
        body: JSON.stringify({
          hostId: randomUUID(),
          connectionGeneration: 1,
          ...(operation === "state"
            ? runtimeBody({ appVersion: previousDesktopVersion })
            : {}),
        }),
      });

      expect(response.status).toBe(426);
      expect(response.headers.get("cache-control")).toBe("no-store");
      expect(response.body).toMatchObject({
        error: { code: "DESKTOP_UPDATE_REQUIRED" },
        minimumSupportedVersion: supportedDesktopVersion,
      });
    },
  );

  it.each(["state", "realtimeToken", "unregister"] as const)(
    "gives an old Desktop a terminal response when %s omits its endpoint ID",
    async (operation) => {
      desktopCompatibility.minimumSupportedVersion =
        shippedDesktopMinimumVersion;
      const owner = createBddApi(context).user({ orgRole: "org:admin" });
      signInDesktop(owner);
      const request = setupRawAppRequest({ context, routes: nodeTunnelRoutes });
      const route = deviceNodeContract[operation];
      const body = JSON.stringify({
        hostId: randomUUID(),
        ...(operation === "state"
          ? runtimeBody({ appVersion: previousDesktopVersion })
          : {}),
      });
      const response = await request(route.path, {
        method: route.method,
        // Exercise body validation when the state request only reports its
        // version in the body.
        headers:
          operation === "state"
            ? { ...sessionHeaders, "Content-Type": "application/json" }
            : previousDesktopHeaders,
        body,
      });

      expect(response.status, JSON.stringify(response.body)).not.toBe(400);
      if (operation === "realtimeToken") {
        expect(response.status).toBe(426);
        expect(response.body).toMatchObject({
          error: { code: "DESKTOP_UPDATE_REQUIRED" },
          minimumSupportedVersion: supportedDesktopVersion,
        });
      } else {
        expect(response.status).toBe(409);
        expect(response.body).toMatchObject({
          error: { code: "HOST_CONNECTION_INVALID" },
        });
      }
    },
  );

  it("acknowledges a signed-in Desktop's pre-upgrade stop without disconnecting its replacement", async () => {
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;
    const owner = createBddApi(context).user({ orgRole: "org:admin" });
    const { hostId, endpointId, installationId, sessionId } =
      await registerDesktopHost(owner);
    const request = setupRawAppRequest({ context, routes: nodeTunnelRoutes });
    const stop = (version: string, endpoint?: string) => {
      return request(deviceNodeContract.unregister.path, {
        method: "POST",
        headers: { ...previousDesktopHeaders, "X-Client-Version": version },
        body: JSON.stringify({
          hostId,
          connectionGeneration: 1,
          endpointId: endpoint,
        }),
      });
    };

    setAuthToken(owner, undefined);
    expect((await stop(previousDesktopVersion)).status).toBe(401);
    setAuthToken(owner, sessionId);
    expect((await stop(supportedDesktopVersion)).status).toBe(400);
    expect((await stop(previousDesktopVersion, endpointId)).status).toBe(400);
    const stopped = await stop(previousDesktopVersion);
    expect(stopped.status).toBe(200);
    expect(stopped.body).toStrictEqual({ ok: true, hostId });

    const current = await accept(
      deviceHost().state({
        headers: sessionHeaders,
        extraHeaders: {
          "X-Client-Type": "Desktop",
          "X-Client-Version": supportedDesktopVersion,
        },
        body: {
          ...runtimeBody({ installationId }),
          irohTransport: undefined,
          hostId,
          endpointId,
        },
      }),
      [200],
    );
    expect(current.body.hostId).toBe(hostId);
  });

  it("computer-use-session-hosts-002 allows an old host to stop after state sync requires an upgrade", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin, {
      appVersion: previousDesktopVersion,
    });
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");

    setAuthToken(admin, setup.sessionId);
    const state = await accept(
      deviceHost().state({
        headers: sessionHeaders,
        body: {
          hostId: setup.hostId,
          ...runtimeBody({
            installationId: setup.installationId,
            appVersion: previousDesktopVersion,
          }),
          irohTransport: undefined,
          endpointId: setup.endpointId,
        },
      }),
      [426],
    );
    expect(state.body.error.code).toBe("DESKTOP_UPDATE_REQUIRED");

    setAuthToken(admin, setup.sessionId);
    const stopped = await accept(
      deviceHost().unregister({
        headers: sessionHeaders,
        body: {
          hostId: setup.hostId,
          endpointId: setup.endpointId,
        },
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
      body: {
        hostId: host.hostId,
        ...runtimeBody({
          installationId: host.installationId,
          appVersion: previousDesktopVersion,
        }),
        irohTransport: undefined,
        endpointId: host.endpointId,
      },
    };
    const stale = await accept(
      deviceHost().state({
        ...state,
        body: {
          ...state.body,
          endpointId: "f".repeat(64),
        },
      }),
      [409],
    );
    expect(stale.body.error.code).toBe("HOST_CONNECTION_INVALID");

    const rejected = await accept(deviceHost().state(state), [426]);
    expect(rejected.body).toMatchObject({
      error: { code: "DESKTOP_UPDATE_REQUIRED" },
      minimumSupportedVersion: supportedDesktopVersion,
    });

    const updated = await accept(
      deviceHost().state({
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

    const original = await accept(
      deviceHost().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId }),
      }),
      [200],
    );

    signInDesktop(otherUser);
    await accept(
      sessionHosts().v3Access({
        headers: sessionHeaders,
        params: { hostId: original.body.hostId },
        body: { endpointId: original.body.endpointId },
      }),
      [409],
    );

    signInDesktop(otherOrg, ownerSessionId);
    await accept(
      sessionHosts().v3Access({
        headers: sessionHeaders,
        params: { hostId: original.body.hostId },
        body: { endpointId: original.body.endpointId },
      }),
      [409],
    );

    signInDesktop(admin, `sess_other_${randomUUID()}`);
    await accept(
      sessionHosts().v3Access({
        headers: sessionHeaders,
        params: { hostId: original.body.hostId },
        body: { endpointId: original.body.endpointId },
      }),
      [409],
    );

    signInDesktop(admin, ownerSessionId);
    const replacement = await accept(
      deviceHost().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId }),
      }),
      [200],
    );

    expect(replacement.body).toMatchObject({
      hostId: original.body.hostId,
      endpointId: replacement.body.endpointId,
      v3Channel: `computer-use-host:${admin.userId}:${admin.orgId ?? ""}:${original.body.hostId}:${replacement.body.endpointId}`,
    });

    await accept(
      deviceHost().unregister({
        headers: sessionHeaders,
        body: {
          hostId: original.body.hostId,
          endpointId: original.body.endpointId,
        },
      }),
      [409],
    );

    await accept(
      deviceHost().state({
        headers: sessionHeaders,
        body: {
          hostId: original.body.hostId,
          ...runtimeBody({ installationId }),
          irohTransport: undefined,
          endpointId: replacement.body.endpointId,
        },
      }),
      [200],
    );
  });

  it("computer-use-session-hosts-010 expires cached authority before state sync after session revocation", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerDesktopHost(admin);

    setProviderAuthority(admin, setup.sessionId, { sessionStatus: "revoked" });

    mockNow(start + 29_999);
    setAuthToken(admin, setup.sessionId);
    await accept(
      deviceHost().state({
        headers: sessionHeaders,
        body: {
          hostId: setup.hostId,
          ...runtimeBody({ installationId: setup.installationId }),
          irohTransport: undefined,
          endpointId: setup.endpointId,
        },
      }),
      [200],
    );

    mockNow(start + 30_000);
    setAuthToken(admin, setup.sessionId);
    await accept(
      deviceHost().state({
        headers: sessionHeaders,
        body: {
          hostId: setup.hostId,
          ...runtimeBody({ installationId: setup.installationId }),
          irohTransport: undefined,
          endpointId: setup.endpointId,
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
      deviceHost().state({
        headers: sessionHeaders,
        body: {
          hostId: setup.hostId,
          ...runtimeBody({ installationId: setup.installationId }),
          irohTransport: undefined,
          endpointId: setup.endpointId,
        },
      }),
      [200],
    );

    mockNow(start + 30_000);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().v3Access({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: { endpointId: setup.endpointId },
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
      deviceHost().state({
        headers: sessionHeaders,
        body: {
          hostId: setup.hostId,
          ...runtimeBody({ installationId: setup.installationId }),
          irohTransport: undefined,
          endpointId: setup.endpointId,
        },
      }),
      [200],
    );

    mockNow(start + 30_000);
    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().v3Access({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: { endpointId: setup.endpointId },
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
      deviceHost().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId: setup.installationId }),
      }),
      [200],
    );
    expect(reconnected.body.hostId).not.toBe(setup.hostId);
    expect(reconnected.body.endpointId).not.toBe(setup.endpointId);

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
      deviceHost().register({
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

  it("keeps the current endpoint online when a replaced host syncs or withdraws late", async () => {
    const owner = createBddApi(context).user();
    signInDesktop(owner);
    const v3 = deviceHost();
    const installed = sessionHosts();
    const headers = sessionHeaders;
    const body = runtimeBody();
    const first = makeIrohTransport(body.installationId);
    const next = makeIrohTransport(body.installationId);
    const register = (irohTransport: typeof first.transport) => {
      return accept(
        v3.register({
          headers,
          body: {
            ...body,
            irohTransport: { ...irohTransport, endpointRegistration: true },
          },
        }),
        [200],
      );
    };
    const original = await register(first.transport);
    const { hostId } = original.body;
    const params = { hostId };
    const old = { hostId, endpointId: first.endpointId };
    const current = { hostId, endpointId: next.endpointId };
    expect(original.body).toMatchObject(old);
    const request = setupRawAppRequest({ context, routes: computerUseRoutes });
    const obsolete = await request(
      computerUseSessionHostsContract.v3Access.path.replace(":hostId", hostId),
      {
        method: "POST",
        headers: { ...headers, "Content-Type": "application/json" },
        body: JSON.stringify({ connectionGeneration: 1 }),
      },
    );
    expect(obsolete.status).toBe(409);
    expect(obsolete.body).toMatchObject({
      error: { code: "HOST_CONNECTION_INVALID" },
    });
    await accept(
      v3.state({
        headers,
        body: {
          ...body,
          ...old,
          irohTransport: {
            ...first.transport,
            directAddrs: ["127.0.0.1:51334"],
          },
        },
      }),
      [200],
    );
    await accept(
      v3.state({
        headers,
        body: {
          ...body,
          ...old,
          irohTransport: next.transport,
        },
      }),
      [403],
    );
    const replacement = await register(next.transport);
    expect(replacement.body).toMatchObject(current);
    expect(replacement.body.v3Channel).toBe(
      `computer-use-host:${owner.userId}:${owner.orgId}:${hostId}:${next.endpointId}`,
    );
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "test.key",
      timestamp: nowDate().getTime(),
      capability: "{}",
      clientId: owner.userId,
      nonce: "nonce",
      mac: "mac",
    });
    await accept(v3.realtimeToken({ headers, body: current }), [200]);
    expect(context.mocks.ably.createTokenRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        capability: { [replacement.body.v3Channel]: ["subscribe", "presence"] },
      }),
    );
    await accept(
      v3.state({
        headers,
        body: { ...body, ...old, irohTransport: first.transport },
      }),
      [409],
    );
    await accept(v3.realtimeToken({ headers, body: old }), [409]);
    await accept(v3.unregister({ headers, body: old }), [409]);
    await accept(
      installed.v3Access({
        headers,
        params,
        body: { endpointId: first.endpointId },
      }),
      [409],
    );
    const active = await accept(
      installed.v3Access({
        headers,
        params,
        body: { endpointId: next.endpointId },
      }),
      [200],
    );
    expect(active.body.endpointId).toBe(next.endpointId);
    await accept(v3.unregister({ headers, body: current }), [200]);
    await accept(
      installed.v3Access({
        headers,
        params,
        body: { endpointId: next.endpointId },
      }),
      [409],
    );
  });

  it("accepts personal and project skills only from the current Desktop endpoint", async () => {
    signInDesktop(createBddApi(context).user());
    const headers = sessionHeaders;
    const v3 = deviceHost();
    const host = sessionHosts();
    const body = runtimeBody();
    const register = async () => {
      const { transport } = makeIrohTransport(body.installationId);
      const registration = await accept(
        v3.register({
          headers,
          body: {
            ...body,
            irohTransport: { ...transport, endpointRegistration: true },
          },
        }),
        [200],
      );
      return registration.body;
    };
    const previous = await register();
    const { hostId } = previous;
    const projects = setupApp({ context, routes: projectRoutes })(
      projectsContract,
    );
    const workspaceId = v7({ msecs: nowDate().getTime() });
    await accept(
      projects.create({
        headers,
        body: {
          id: workspaceId,
          eventId: workspaceId,
          name: "Dev",
          path: "/dev",
          deviceId: hostId,
        },
      }),
      [201],
    );
    const current = await register();
    const params = { hostId };
    for (const [endpointId, skillsHash, status] of [
      [current.endpointId, "current", 200],
      [previous.endpointId, "stale", 409],
    ] as const) {
      const skills = { endpointId, skillsHash, skills: [] };
      await accept(host.syncPersonalSkills({ headers, params, body: skills }), [
        status,
      ]);
      await accept(
        host.syncWorkspaceSkills({
          headers,
          params: { hostId, workspaceId },
          body: skills,
        }),
        [status],
      );
    }
    const listed = await accept(host.workspaces({ headers, params }), [200]);
    expect(listed.body).toMatchObject({
      personalSkillsHash: "current",
      workspaces: [{ id: workspaceId, skillsHash: "current" }],
    });
  });

  it("uses one host endpoint across v3 and installed Desktop routes", async () => {
    const desktop = createBddApi(context).user();
    signInDesktop(desktop);
    const v3 = deviceHost();
    const headers = sessionHeaders;
    const body = runtimeBody();
    const first = await accept(v3.register({ headers, body }), [200]);
    const { hostId, endpointId } = first.body;
    expect(first.body).toMatchObject({ rendezvous: false });
    await accept(
      sessionHosts().state({
        headers,
        params: { hostId },
        body: { ...body, endpointId },
      }),
      [200],
    );
    const nextBody = runtimeBody({ installationId: body.installationId });
    const next = await accept(
      sessionHosts().register({ headers, body: nextBody }),
      [200],
    );
    expect(next.body).toMatchObject({ hostId, rendezvous: false });
    await accept(
      v3.unregister({ headers, body: { hostId, endpointId } }),
      [409],
    );
    await accept(
      v3.state({
        headers,
        body: {
          ...nextBody,
          hostId,
          endpointId: next.body.endpointId,
        },
      }),
      [200],
    );
    const current = { endpointId: next.body.endpointId };
    await accept(
      sessionHosts().stop({
        headers,
        params: { hostId },
        body: { endpointId },
      }),
      [409],
    );
    await accept(
      sessionHosts().stop({ headers, params: { hostId }, body: current }),
      [200],
    );
    await accept(
      v3.realtimeToken({ headers, body: { hostId, ...current } }),
      [409],
    );
  });

  it("scopes Agent presence grants to the current member's active standalone endpoints", async () => {
    setupOkouRelayEnv();
    const { owner, oauthHeaders } = standaloneOwner();
    const body = {
      ...runtimeBody({ appVersion: supportedNodeVersion }),
      hasLocalAgentSession: true,
    };
    const enrolled = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [200],
    );
    const headers = { authorization: "Bearer " + enrolled.body.hostCredential };
    const started = await accept(
      deviceHost().register({ headers, body }),
      [200],
    );
    const { hostId, endpointId, v3Channel } = started.body;
    const realtime = setupApp({ context, routes: realtimeTokenRoutes })(
      platformRealtimeTokenContract,
    );
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const grants = async (actor: ApiTestUser) => {
      signInDesktop(actor);
      const jwt = await accept(
        realtime.get({ headers: sessionHeaders }),
        [200],
      );
      const payload = tokenPayload(jwt.body.token);
      if (
        !payload ||
        typeof payload !== "object" ||
        !("x-ably-capability" in payload)
      ) {
        throw new Error("Missing Ably capabilities");
      }
      return Object.entries(
        JSON.parse(String(payload["x-ably-capability"])),
      ).filter(([name]) => {
        return name.startsWith("computer-use-node:");
      });
    };
    await expect(grants(owner)).resolves.toStrictEqual([
      [`computer-use-node:${hostId}:*`, ["subscribe"]],
    ]);
    const hosts = await accept(
      devices.agentHosts({ headers: sessionHeaders, query: {} }),
      [200],
    );
    expect(hosts.body.upserts).toMatchObject([
      { id: hostId, presence: { channelName: v3Channel, clientId: hostId } },
    ]);
    const bdd = createBddApi(context);
    await expect(
      grants(bdd.user({ orgId: owner.orgId })),
    ).resolves.toStrictEqual([]);
    await expect(
      grants(bdd.user({ userId: owner.userId })),
    ).resolves.toStrictEqual([]);
    await accept(
      deviceHost().state({
        headers,
        body: { ...body, hostId, endpointId, hasLocalAgentSession: false },
      }),
      [200],
    );
    signInDesktop(owner);
    const updatedHosts = await accept(
      devices.agentHosts({ headers: sessionHeaders, query: {} }),
      [200],
    );
    expect(updatedHosts.body.upserts).toStrictEqual([]);
    await accept(
      devices.delete({ headers: sessionHeaders, params: { deviceId: hostId } }),
      [204],
    );
    await expect(grants(owner)).resolves.toStrictEqual([]);
  });

  it("binds both host route families to the enrolled Node", async () => {
    setupOkouRelayEnv();
    const { oauthHeaders } = standaloneOwner();
    const v3 = deviceHost();
    const body = runtimeBody({ appVersion: supportedNodeVersion });
    const enrolled = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [200],
    );
    const headers = { authorization: "Bearer " + enrolled.body.hostCredential };
    const started = await accept(v3.register({ headers, body }), [200]);
    const { hostId, endpointId, v3Channel } = started.body;
    const grant = { hostId, endpointId };
    await accept(
      v3.state({ headers, body: { ...body, ...grant, hostId: randomUUID() } }),
      [403],
    );
    const synced = await accept(
      v3.state({ headers, body: { ...body, ...grant } }),
      [200],
    );
    expect(v3Channel).toBe(`computer-use-node:${hostId}:${endpointId}`);
    for (const response of [started.body, synced.body]) {
      expect(tokenPayload(response.irohRelayToken ?? "")).toMatchObject({
        userId: `connection:${hostId}`,
        orgId: `connection:${hostId}`,
        scopes: ["standard"],
      });
    }
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "test.key",
      timestamp: nowDate().getTime(),
      capability: "{}",
      clientId: hostId,
      nonce: randomUUID(),
      mac: randomUUID(),
    });
    await accept(v3.realtimeToken({ headers, body: grant }), [200]);
    expect(context.mocks.ably.createTokenRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        capability: { [v3Channel]: ["subscribe", "presence"] },
        clientId: hostId,
      }),
    );
    const installed = sessionHosts();
    await accept(
      installed.realtimeToken({
        headers,
        params: { hostId },
        body: { endpointId },
      }),
      [200],
    );
    await accept(
      installed.state({
        headers,
        params: { hostId: randomUUID() },
        body: { ...body, endpointId },
      }),
      [403],
    );
    await accept(
      installed.realtimeToken({
        headers,
        params: { hostId: randomUUID() },
        body: { endpointId },
      }),
      [403],
    );
    await accept(
      installed.stop({
        headers,
        params: { hostId: randomUUID() },
        body: { endpointId },
      }),
      [403],
    );
    await accept(v3.unregister({ headers, body: grant }), [200]);
    await accept(v3.realtimeToken({ headers, body: grant }), [409]);
  });

  it("keeps assigned paths and skills sync behind a user session", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const host = sessionHosts();
    const registration = runtimeBody({ appVersion: supportedNodeVersion });
    const enrolled = await accept(
      host.enroll({ headers: oauthHeaders, body: registration }),
      [200],
    );
    const headers = { authorization: "Bearer " + enrolled.body.hostCredential };
    const {
      body: { hostId, endpointId },
    } = await accept(
      deviceHost().register({ headers, body: registration }),
      [200],
    );
    signInDesktop(owner);
    const projects = setupApp({ context, routes: projectRoutes })(
      projectsContract,
    );
    const workspaceId = v7({ msecs: nowDate().getTime() });
    const path = "/private/build";
    await accept(
      projects.create({
        headers: sessionHeaders,
        body: {
          id: workspaceId,
          eventId: workspaceId,
          name: "Build",
          path,
          deviceId: hostId,
        },
      }),
      [201],
    );
    const params = { hostId };
    const listed = await accept(
      host.workspaces({ headers: sessionHeaders, params }),
      [200],
    );
    expect(listed.body.workspaces).toMatchObject([{ id: workspaceId, path }]);
    const denied = await accept(host.workspaces({ headers, params }), [403]);
    expect(JSON.stringify(denied.body)).not.toContain(path);
    const body = { endpointId, skillsHash: "test", skills: [] };
    await accept(host.syncPersonalSkills({ headers, params, body }), [403]);
    await accept(
      host.syncWorkspaceSkills({
        headers,
        params: { hostId, workspaceId },
        body,
      }),
      [403],
    );
  });

  function androidBody(installationId = randomUUID()) {
    return {
      installationId,
      hostKind: "android" as const,
      hostName: "Pixel",
      appVersion: androidCompatibility.minimumSupportedVersion,
      osVersion: "Android 17",
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
      ],
      permissions: { accessibility: false, screenRecording: false },
      irohTransport: {
        ...makeIrohTransport(installationId).transport,
        directAddrs: [],
      },
    };
  }

  function signInAndroid(owner: ApiTestUser) {
    signInDesktop(owner);
  }

  it("requires a signed-in session, Android version, restricted capabilities and signed endpoint for a phone", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    signInAndroid(owner);
    const host = sessionHosts();
    const body = androidBody();
    const headers = sessionHeaders;
    await accept(host.enroll({ headers: oauthHeaders, body }), [403]);
    await accept(
      host.enroll({
        headers: oauthHeaders,
        body: {
          ...runtimeBody({ appVersion: supportedNodeVersion }),
          hostKind: "desktop",
        },
      }),
      [403],
    );
    await accept(
      deviceHost().register({ headers, body: { ...body, appVersion: "bad" } }),
      [403],
    );
    const old = await accept(
      deviceHost().register({
        headers,
        body: { ...body, appVersion: "0.234.9" },
      }),
      [426],
    );
    expect(old.body).toMatchObject({
      error: { code: "ANDROID_UPDATE_REQUIRED" },
      minimumSupportedVersion: body.appVersion,
    });
    await accept(
      deviceHost().register({
        headers,
        body: { ...body, hostKind: "standalone" },
      }),
      [403],
    );
    for (const supportedCapabilities of [
      [],
      ["node.tunnel.v3"],
      [...body.supportedCapabilities, "node.resources.v1"],
      [...body.supportedCapabilities, "node.team.v1"],
    ]) {
      await accept(
        deviceHost().register({
          headers,
          body: { ...body, supportedCapabilities },
        }),
        [403],
      );
    }
    await accept(
      deviceHost().register({
        headers,
        body: {
          ...body,
          permissions: { accessibility: true, screenRecording: true },
        },
      }),
      [403],
    );
    for (const irohTransport of [
      undefined,
      makeIrohTransport(randomUUID()).transport,
    ]) {
      const invalid = await accept(
        deviceHost().register({ headers, body: { ...body, irohTransport } }),
        [403],
      );
      expect(invalid.body.error.code).toBe("INVALID_IROH_TRANSPORT");
    }
    const standalone = runtimeBody({ appVersion: supportedNodeVersion });
    const node = await accept(
      host.enroll({
        headers: oauthHeaders,
        body: {
          ...standalone,
          hostKind: "standalone",
        },
      }),
      [200],
    );
    const nodeHeaders = {
      authorization: "Bearer " + node.body.hostCredential,
    };
    for (const hostKind of ["android", "desktop"] as const) {
      await accept(
        deviceHost().register({
          headers: nodeHeaders,
          body: { ...body, hostKind },
        }),
        [403],
      );
    }
    const startedNode = await accept(
      deviceHost().register({
        headers: nodeHeaders,
        body: {
          ...standalone,
          hostKind: "standalone",
        },
      }),
      [200],
    );
    await accept(
      deviceHost().state({
        headers: nodeHeaders,
        body: {
          hostId: startedNode.body.hostId,
          endpointId: startedNode.body.endpointId,
          ...standalone,
          hostKind: "standalone",
        },
      }),
      [200],
    );
    for (const hostKind of ["android", "desktop"] as const) {
      await accept(
        deviceHost().state({
          headers: nodeHeaders,
          body: {
            hostId: startedNode.body.hostId,
            endpointId: startedNode.body.endpointId,
            ...standalone,
            hostKind,
          },
        }),
        [403],
      );
    }
  });

  it("preserves phone identity across reconnects until unlink", async () => {
    androidClientCompatibility.minimumSupportedVersion = "0.237.0";
    setupOkouRelayEnv();
    const { owner, oauthHeaders } = standaloneOwner();
    signInAndroid(owner);
    const host = sessionHosts();
    const v3 = deviceHost();
    const api = createComputerUseBddApi(context);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const headers = sessionHeaders;
    const body = androidBody();
    const desktop = runtimeBody({ installationId: body.installationId });
    const first = await accept(
      v3.register({ headers, body: androidBody(body.installationId) }),
      [200],
    );
    const { hostId } = first.body;
    const params = { hostId };
    for (const result of [
      await accept(v3.register({ headers, body: desktop }), [403]),
      await accept(
        host.enroll({ headers: oauthHeaders, body: desktop }),
        [403],
      ),
    ]) {
      expect(result.body.error.code).toBe("INVALID_HOST_PROFILE");
    }
    const other = await accept(
      v3.register({ headers, body: runtimeBody() }),
      [200],
    );
    expect(other.body.hostId).not.toBe(hostId);
    const second = await accept(v3.register({ headers, body }), [200]);
    expect(second.body).toMatchObject({
      hostId,
      endpointId: body.irohTransport.endpointId,
    });
    const registration = {
      endpointId: second.body.endpointId,
    };
    await accept(
      v3.state({
        headers,
        body: {
          hostId,
          ...body,
          endpointId: first.body.endpointId,
        },
      }),
      [409],
    );
    await accept(
      v3.state({ headers, body: { hostId, ...desktop, ...registration } }),
      [403],
    );
    await accept(
      v3.state({
        headers,
        body: { hostId, ...androidBody(), ...registration },
      }),
      [403],
    );
    await accept(
      v3.state({
        headers,
        body: { hostId, ...body, ...registration, irohTransport: null },
      }),
      [403],
    );
    await accept(
      v3.state({ headers, body: { hostId, ...body, ...registration } }),
      [200],
    );
    expect((await readListedHost(api, owner, hostId)).status).toBe("online");
    const upgradedAndroidVersion = "0.238.0";
    androidClientCompatibility.minimumSupportedVersion = upgradedAndroidVersion;
    expect((await readListedHost(api, owner, hostId)).status).toBe("offline");
    signInDesktop(owner);
    const v3State = { ...body, hostId, ...registration };
    const oldV3 = await accept(v3.state({ headers, body: v3State }), [426]);
    expect(oldV3.body.error.code).toBe("ANDROID_UPDATE_REQUIRED");
    await accept(
      v3.state({
        headers,
        body: { ...v3State, appVersion: upgradedAndroidVersion },
      }),
      [200],
    );
    const updated = await api.readComputerUseHost(owner, hostId);
    expect(updated).toMatchObject({
      id: hostId,
      appVersion: upgradedAndroidVersion,
    });
    signInDesktop(owner);
    const access = await accept(
      host.v3Access({ headers, params, body: registration }),
      [200],
    );
    expect(access.body.endpointId).toBe(registration.endpointId);
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "test.key",
      timestamp: nowDate().getTime(),
      capability: "{}",
      clientId: owner.userId,
      nonce: randomUUID(),
      mac: randomUUID(),
    });
    await accept(
      v3.realtimeToken({ headers, body: { hostId, ...registration } }),
      [200],
    );
    await accept(
      v3.unregister({ headers, body: { hostId, ...registration } }),
      [200],
    );
    await accept(host.v3Access({ headers, params, body: registration }), [409]);
    await accept(
      devices.delete({ headers, params: { deviceId: hostId } }),
      [204],
    );
    const desktopReg = await accept(
      v3.register({ headers, body: desktop }),
      [200],
    );
    for (const rejected of [
      await accept(
        v3.register({
          headers,
          body: { ...body, appVersion: upgradedAndroidVersion },
        }),
        [403],
      ),
      await accept(
        host.enroll({
          headers: oauthHeaders,
          body: { ...desktop, appVersion: supportedNodeVersion },
        }),
        [403],
      ),
    ]) {
      expect(rejected.body.error.code).toBe("INVALID_HOST_PROFILE");
    }
    for (const rejectedState of [
      await accept(
        v3.state({
          headers,
          body: {
            hostId: desktopReg.body.hostId,
            endpointId: desktopReg.body.endpointId,
            ...body,
            appVersion: upgradedAndroidVersion,
          },
        }),
        [403],
      ),
      await accept(
        v3.state({
          headers,
          body: {
            hostId: desktopReg.body.hostId,
            endpointId: desktopReg.body.endpointId,
            ...desktop,
            hostKind: "standalone",
          },
        }),
        [403],
      ),
    ]) {
      expect(rejectedState.body.error.code).toBe("INVALID_HOST_PROFILE");
    }
  });

  it("rejects a phone as a local project folder target even by device ID", async () => {
    setupOkouRelayEnv();
    signInAndroid(createBddApi(context).user({ orgRole: "org:admin" }));
    const headers = sessionHeaders;
    const host = sessionHosts();
    const phone = await accept(
      deviceHost().register({ headers, body: androidBody() }),
      [200],
    );
    const { hostId: deviceId } = phone.body;
    await accept(
      host.workspaces({ headers, params: { hostId: deviceId } }),
      [404],
    );

    const projects = setupApp({ context, routes: projectRoutes })(
      projectsContract,
    );
    const id = v7({ msecs: nowDate().getTime() });
    await accept(
      projects.create({
        headers,
        body: { id, eventId: id, name: "Dev", path: "/dev", deviceId },
      }),
      [404],
    );
    const list = await accept(projects.list({ headers }), [200]);
    expect(list.body.projects).toStrictEqual([]);
  });

  it("authorizes Android hosts through standard Control and Network grants and Run tickets", async () => {
    setupOkouRelayEnv();
    const { owner } = standaloneOwner();
    const chat = await publicChatActor(context, {
      actor: owner,
      tier: "team",
      skipPersonalModel: true,
    });
    await chat.requestSendEvent(
      owner,
      { prompt: "List devices", model: null, clientEventId: randomUUID() },
      [201],
    );
    const execution = await createRunsApi(context).nextReceivedExecution(
      chat.runnerGroup,
    );
    chat.rememberExecution(execution.runId, execution.sandboxToken);
    const agentHeaders = {
      authorization: "Bearer " + okouTokenFromExecution(execution),
    };
    signInAndroid(owner);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });

    const headers = sessionHeaders;
    const host = sessionHosts();
    const v3 = deviceHost();
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const desktop = await accept(
      v3.register({ headers, body: runtimeBody() }),
      [200],
    );
    const phone = androidBody();
    const {
      body: { hostId: deviceId, endpointId },
    } = await accept(v3.register({ headers, body: phone }), [200]);
    const params = { deviceId };
    const defaultServices = [
      { service: "exec", action: "ask", expiresAt: null },
      { service: "fs", action: "ask", expiresAt: null },
      { service: "forward", action: "ask", expiresAt: null },
    ];
    for (const directory of [
      (await accept(devices.list({ headers }), [200])).body,
      (
        await accept(
          devices.listForRun({ headers: agentHeaders, query: {} }),
          [200],
        )
      ).body,
    ]) {
      expect(directory.devices).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            id: desktop.body.hostId,
            connections: [expect.objectContaining({ kind: "desktop" })],
          }),
          expect.objectContaining({
            id: deviceId,
            accessAllowed: false,
            accessExpiresAt: null,
            supportsTunnelV3: true,
            serviceSessions: true,
            services: defaultServices,
            connections: [
              expect.objectContaining({
                id: deviceId,
                kind: "android",
              }),
            ],
          }),
        ]),
      );
      const android = directory.devices.find((device) => {
        return device.id === deviceId;
      });
      expect(android?.batchAccess).toBeUndefined();
      expect(android?.unifiedAccess).toBeUndefined();
      expect(android?.software).toBeUndefined();
      expect(android?.ownerAccess).toBeUndefined();
      expect(android?.sharing).toBeUndefined();
    }

    const endpoint = phone.irohTransport.endpointId;
    const control = (
      services: ("svc:exec" | "svc:fs" | "svc:resources")[] = [
        "svc:exec",
        "svc:fs",
      ],
      renewEndpoint?: string,
    ) => {
      return node.connectV3({
        headers: agentHeaders,
        query: { service: "control", renewEndpoint },
        body: { deviceId, services },
      });
    };
    const network = (renewEndpoint?: string) => {
      return node.connectV3({
        headers: agentHeaders,
        query: { service: "network", renewEndpoint },
        body: { deviceId, services: ["tcp"] },
      });
    };

    // Interactive owner sessions, unapproved dials, and unsupported targets are rejected.
    await accept(
      node.connectV3({
        headers,
        query: { service: "control" },
        body: { deviceId, services: ["svc:fs"] },
      }),
      [404],
    );
    await accept(control(), [403]);
    await accept(network(), [403]);
    for (const service of ["desktop", "resources", "all", "mac"] as const) {
      await accept(
        devices.setServiceAccess({
          headers,
          params,
          body: { service, action: "allow", expiresIn: "1h" },
        }),
        [404],
      );
    }

    // Granting Control admits exec+fs Run tickets and renewal while keeping Network and resources rejected.
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "control", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await accept(network(), [403]);
    const unsupported = await accept(control(["svc:resources"]), [409]);
    expect(unsupported.body.error.code).toBe("HOST_UNSUPPORTED");

    const first = await accept(control(), [200]);
    const directory = await accept(
      devices.listForRun({ headers: agentHeaders, query: {} }),
      [200],
    );
    const phoneEntry = directory.body.devices.find((device) => {
      return device.id === deviceId;
    });
    expect(phoneEntry?.services).toStrictEqual([
      { service: "exec", action: "allow", expiresAt: expect.any(String) },
      { service: "fs", action: "allow", expiresAt: expect.any(String) },
      { service: "forward", action: "ask", expiresAt: null },
    ]);
    const deadline = Math.floor(
      Date.parse(phoneEntry?.services?.[0]?.expiresAt ?? "") / 1000,
    );
    const expectedControl = {
      sub: `${owner.orgId}:${owner.userId}:${deadline}`,
      aud: deviceId,
      eid: endpoint,
      access_exp: deadline,
      operations: ["exec", "fs"],
      scope: ["svc:control"],
      access_version: {
        control: 0,
        network: 0,
      },
    };
    expect(tokenPayload(first.body.ticket)).toMatchObject(expectedControl);
    const renewed = await accept(
      control(["svc:exec", "svc:fs"], endpoint),
      [200],
    );
    expect(tokenPayload(renewed.body.ticket)).toMatchObject(expectedControl);
    await accept(control(["svc:fs"]), [200]);

    // Network grants and revocation counters remain independent of Control.
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "forward", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const tcp = await accept(network(), [200]);
    expect(tokenPayload(tcp.body.ticket)).toMatchObject({
      operations: ["tcp"],
      scope: ["svc:network"],
      access_version: {
        control: 0,
        network: 0,
      },
    });
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "control", action: "deny" },
      }),
      [204],
    );
    await accept(control(["svc:exec", "svc:fs"], endpoint), [403]);
    const independentNetwork = await accept(network(endpoint), [200]);
    expect(tokenPayload(independentNetwork.body.ticket)).toMatchObject({
      access_version: { control: 1, network: 0 },
    });
    const versions = await accept(
      host.v3Access({
        headers,
        params: { hostId: deviceId },
        body: { endpointId },
      }),
      [200],
    );
    expect(versions.body).toStrictEqual({
      endpointId,
      control: 1,
      network: 0,
    });
  });

  it("lets a Free member connect Desktop and Node together and re-enroll a revoked Node", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const api = createComputerUseBddApi(context);
    const body = runtimeBody({ appVersion: supportedNodeVersion });
    const node = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [200],
    );
    const desktop = await api.startComputerUseHost(owner);
    expect(desktop.hostId).not.toBe(node.body.hostId);
    await accept(
      sessionHosts().revoke({
        headers: { authorization: "Bearer " + node.body.hostCredential },
        params: { hostId: node.body.hostId },
        body: {},
      }),
      [200],
    );
    const replacement = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [200],
    );
    signInDesktop(owner);
    const directory = await accept(
      setupApp({ context, routes: remoteDevicesRoutes })(
        remoteDeviceSyncContract,
      ).read({
        headers: sessionHeaders,
        query: { since: 0 },
      }),
      [200],
    );
    expect(directory.body.deletes).toStrictEqual([node.body.hostId]);
    expect(
      directory.body.upserts.map((row) => {
        return row.id;
      }),
    ).toStrictEqual([desktop.hostId, replacement.body.hostId]);
    expect(replacement.body.hostId).not.toBe(node.body.hostId);
    expect((await readListedHost(api, owner, desktop.hostId)).id).toBe(
      desktop.hostId,
    );
  });

  async function registerShareableConnection(oauthHeaders: {
    authorization: string;
  }) {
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
      deviceHost().register({
        headers: { authorization: "Bearer " + enrolled.body.hostCredential },
        body: {
          ...host,
          irohTransport: makeIrohTransport(installationId).transport,
          supportedCapabilities: [
            "node.tunnel.v3",
            "node.v3.presence.v1",
            "node.service.v1",
            "node.team.v1",
            "node.update.v1",
            "node.resources.v1",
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

  async function registerShareableNode(oauthHeaders: {
    authorization: string;
  }) {
    return (await registerShareableConnection(oauthHeaders)).hostId;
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
    const connection = await registerShareableConnection(oauthHeaders);
    const params = { deviceId: connection.hostId };
    const read = async () => {
      const result = await accept(
        sessionHosts().v3Access({
          headers: connection.headers,
          params: { hostId: connection.hostId },
          body: { endpointId: connection.endpointId },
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
      channel: connection.v3Channel,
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

  it("projects owned sharing changes into event sourcing and separates /shared from sync?live=owned", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = createBddApi(context).user({
      orgId: owner.orgId,
      orgRole: "org:member",
    });
    const headers = sessionHeaders;
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const sync = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDeviceSyncContract,
    );
    signInDesktop(owner);
    const deviceId = await registerShareableNode(oauthHeaders);

    const initial = await accept(
      sync.read({ headers, query: { live: "owned" } }),
      [200],
    );
    expect(initial.body.upserts).toMatchObject([
      {
        id: deviceId,
        displayName: "Shared Linux",
        sharing: { scope: "private" },
      },
    ]);

    await accept(
      devices.setSharing({
        headers,
        params: { deviceId },
        body: { scope: "organization" },
      }),
      [204],
    );
    const afterShare = await accept(
      sync.read({
        headers,
        query: { since: initial.body.throughSeq, live: "owned" },
      }),
      [200],
    );
    expect(afterShare.body).toMatchObject({
      reset: false,
      throughSeq: initial.body.throughSeq + 1,
      upserts: [{ id: deviceId, sharing: { scope: "organization" } }],
      deletes: [],
      live: { shared: [] },
    });

    signInDesktop(recipient);
    const recipientOwned = await accept(
      sync.read({ headers, query: { live: "owned" } }),
      [200],
    );
    expect(recipientOwned.body.live).toStrictEqual({ owned: [], shared: [] });
    const recipientShared = await accept(devices.shared({ headers }), [200]);
    expect(recipientShared.body.devices).toMatchObject([
      { id: deviceId, displayName: "Shared Linux", sharedWithMe: true },
    ]);

    signInDesktop(owner);
    await accept(
      devices.setSharing({
        headers,
        params: { deviceId },
        body: { scope: "private" },
      }),
      [204],
    );
    const afterRevoke = await accept(
      sync.read({
        headers,
        query: { since: afterShare.body.throughSeq, live: "owned" },
      }),
      [200],
    );
    expect(afterRevoke.body).toMatchObject({
      reset: false,
      throughSeq: afterShare.body.throughSeq + 1,
      upserts: [{ id: deviceId, sharing: { scope: "private" } }],
      deletes: [],
    });
  });

  it("checks live presence for both owners and recipients of a shared Node", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = createBddApi(context).user({
      orgId: owner.orgId,
      orgRole: "org:member",
    });
    const headers = sessionHeaders;
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    signInDesktop(owner);
    const deviceId = await registerShareableNode(oauthHeaders);
    setupOkouRelayEnv();
    const dial = () => {
      return node.connectV3({
        headers,
        query: { service: "control" },
        body: { deviceId, services: ["svc:resources"] },
      });
    };
    signInDesktop(recipient);
    setAuthToken(owner, "sess_" + owner.userId);
    await accept(
      devices.setSharing({
        headers,
        params: { deviceId },
        body: { scope: "members", userIds: [recipient.userId] },
      }),
      [204],
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    signInDesktop(recipient);
    await accept(dial(), [200]);
    signInDesktop(owner);
    context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
    const offline = await accept(dial(), [409]);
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

  it("keeps personal computers available when the owner removes a shared Node", async () => {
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
    const personal = await api.startComputerUseHost(recipient);
    signInDesktop(recipient);
    const sync = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDeviceSyncContract,
    );
    const before = await accept(
      sync.read({
        headers: sessionHeaders,
        query: { live: "1" },
      }),
      [200],
    );
    expect(before.body).toMatchObject({
      upserts: [{ id: personal.hostId }],
      live: {
        owned: [{ id: personal.hostId }],
        shared: [{ id: deviceId, sharedWithMe: true }],
      },
    });
    const desktop = await api.startComputerUseHost(owner);
    signInDesktop(owner);
    await accept(
      devices.delete({
        headers: sessionHeaders,
        params: { deviceId },
        body: undefined,
      }),
      [204],
    );
    expect((await readListedHost(api, owner, desktop.hostId)).id).toBe(
      desktop.hostId,
    );
    expect((await readListedHost(api, recipient, personal.hostId)).id).toBe(
      personal.hostId,
    );
    signInDesktop(recipient);
    const after = await accept(
      sync.read({
        headers: sessionHeaders,
        query: { live: "1", since: before.body.throughSeq },
      }),
      [200],
    );
    expect(after.body).toMatchObject({
      throughSeq: before.body.throughSeq,
      reset: false,
      upserts: [],
      deletes: [],
      live: { owned: [{ id: personal.hostId }], shared: [] },
    });
  });

  it("records the kind of each host in a member's audit history", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    await purchaseUsagePacks(
      context,
      owner,
      [{ userId: owner.userId, usd: 20 }],
      { tier: "team" },
    );
    const nodeId = await registerShareableNode(oauthHeaders);
    signInAndroid(owner);
    const headers = sessionHeaders;
    const app = setupApp({
      context,
      routes: [...remoteDevicesRoutes, ...auditEventsRoutes],
    });
    const devices = app(remoteDevicesContract);
    const desktop = await accept(
      deviceHost().register({ headers, body: runtimeBody() }),
      [200],
    );
    const phone = await accept(
      deviceHost().register({ headers, body: androidBody() }),
      [200],
    );
    for (const deviceId of [desktop.body.hostId, phone.body.hostId]) {
      await accept(
        devices.setServiceAccess({
          headers,
          params: { deviceId },
          body: { service: "exec", action: "allow", expiresIn: "1h" },
        }),
        [204],
      );
    }
    const history = await accept(
      app(auditEventsContract).list({
        headers,
        query: { type: "remote_device" },
      }),
      [200],
    );
    expect(history.body.events).toMatchObject([
      {
        action: "device.access_changed",
        deviceId: phone.body.hostId,
        connectionKind: "android",
        deviceName: "Pixel",
      },
      {
        action: "device.access_changed",
        deviceId: desktop.body.hostId,
        connectionKind: "desktop",
        deviceName: "Session Desktop",
      },
      {
        action: "connection.node_added",
        deviceId: nodeId,
        connectionKind: "standalone",
        deviceName: "Shared Linux",
      },
    ]);
  });

  it("resolves an audited Node name only in its owning workspace while linked", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const { hostId: deviceId, headers: nodeHeaders } =
      await registerShareableConnection(oauthHeaders);
    const app = setupApp({
      context,
      routes: [...nodeTunnelRoutes, ...auditEventsRoutes],
    });
    const headers = sessionHeaders;
    const history = async () => {
      const result = await accept(
        app(auditEventsContract).list({ headers, query: { deviceId } }),
        [200],
      );
      return result.body.events;
    };
    signInDesktop(owner);
    await expect(history()).resolves.toMatchObject([
      { action: "connection.node_added", deviceName: "Shared Linux" },
    ]);

    signInDesktop(createBddApi(context).user({ userId: owner.userId }));
    await accept(
      app(nodeTunnelContract).authorizeStream({
        headers,
        body: { deviceId, operation: "terminal", sessionId: randomUUID() },
      }),
      [404],
    );
    await expect(history()).resolves.toMatchObject([
      {
        action: "connection.accessed",
        outcome: "denied",
        connectionKind: null,
        deviceName: null,
      },
    ]);

    signInDesktop(owner);
    await accept(
      sessionHosts().revoke({
        headers: nodeHeaders,
        params: { hostId: deviceId },
        body: {},
      }),
      [200],
    );
    await expect(history()).resolves.toMatchObject([
      {
        action: "connection.node_removed",
        connectionKind: "standalone",
        deviceName: null,
        details: { displayName: "Shared Linux" },
      },
      {
        action: "connection.node_added",
        connectionKind: "standalone",
        deviceName: null,
        details: { displayName: "Shared Linux" },
      },
    ]);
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
        return [event.action, event.connectionKind, event.details.displayName];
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
      ["connection.node_removed", "standalone", "Shared Linux"],
      ["connection.node_shared", "standalone", "Shared Linux"],
      ["connection.node_added", "standalone", "Shared Linux"],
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
        connections: [{ id, kind: "standalone" }],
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
    "X-Client-Version": "0.153.0",
    "X-Client-Distribution": "testflight",
  };

  it("requires an upgrade before serving the directory to pre-migration Web and Android clients", async () => {
    const request = setupRawAppRequest({
      context,
      routes: remoteDevicesRoutes,
    });
    for (const [client, version] of [
      ["App", "0.1347.2"],
      ["Android", "0.202.1"],
    ] as const) {
      const response = await request(remoteDevicesContract.list.path, {
        headers: { "X-Client-Type": client, "X-Client-Version": version },
      });
      expect(response.status).toBe(426);
      expect(response.headers.get("cache-control")).toBe("no-store");
    }
  });

  it("requires an already-open Desktop to upgrade before refreshing the directory", async () => {
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;
    const request = setupRawAppRequest({
      context,
      routes: remoteDevicesRoutes,
    });
    const response = await request(remoteDevicesContract.list.path, {
      headers: {
        "X-Client-Type": "Desktop",
        "X-Client-Version": previousDesktopVersion,
      },
    });
    expect(response.status).toBe(426);
    expect(response.headers.get("cache-control")).toBe("no-store");
    expect(response.body).toMatchObject({
      error: { code: "DESKTOP_UPDATE_REQUIRED" },
      minimumSupportedVersion: supportedDesktopVersion,
    });
  });

  it("serves the Node kind to supported Desktop, Web and Android clients and preserves the installed iOS format", async () => {
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;
    const { owner, oauthHeaders } = standaloneOwner();
    const id = await registerShareableNode(oauthHeaders);
    signInDesktop(owner);
    // The typed client strips fields that only installed readers receive.
    const request = setupRawAppRequest({
      context,
      routes: remoteDevicesRoutes,
    });
    const list = async (headers: Record<string, string>) => {
      const response = await request(remoteDevicesContract.list.path, {
        headers: { ...sessionHeaders, ...headers },
      });
      expect(response.status).toBe(200);
      return response.body;
    };
    const web = await list({
      "X-Client-Type": "App",
      "X-Client-Version": webClientCompatibility.minimumSupportedVersion,
    });
    const current = remoteDevicesContract.list.responses[200].parse(web);
    expect(web).toStrictEqual(current);
    expect(current.devices[0]).toMatchObject({
      connections: [{ id, kind: "standalone" }],
      accessAllowed: false,
      resourcePolicy: { action: "ask", expiresAt: null },
    });
    await expect(
      list({
        "X-Client-Type": "Android",
        "X-Client-Version": androidCompatibility.minimumSupportedVersion,
      }),
    ).resolves.toStrictEqual(current);
    await expect(
      list({
        "X-Client-Type": "Desktop",
        "X-Client-Version": supportedDesktopVersion,
      }),
    ).resolves.toStrictEqual(current);
    await expect(list(installedIOS)).resolves.toStrictEqual({
      devices: [
        {
          ...current.devices[0],
          connections: [
            {
              ...current.devices[0]?.connections[0],
              kind: "desktop",
              hostKind: "standalone",
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });

  describe("Remote batch approval", () => {
    async function startBatchRun(tier: "team" | "pro") {
      const { owner, oauthHeaders } = standaloneOwner();
      const runOwner = publicRunOwner(context, owner);
      const { chat, chatCallbacks } = createChatEventsFixture(context);
      const runs = createRunsApi(context);
      chatCallbacks.acceptChatObjectStorage();
      chatCallbacks.disableVapid();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      // The paid invoice supplies Run credits.
      const [runnerGroup] = await Promise.all([
        runs.configureRunnerGroup(),
        postSubscriptionInvoicePaid(context.signal, {
          orgId: owner.orgId,
          userId: owner.userId,
          tier,
          customerId: apiTestStripeCustomerId(owner.orgId),
          subscriptionId: generatedStripeSubscriptionId(),
          currentPeriodEnd: new Date(now() + 30 * 86_400_000),
        }),
      ]);
      return runOwner.run(async () => {
        const sent = await chat.requestSendEvent(
          owner,
          {
            prompt: "Check the devices",
            model: null,
            clientEventId: randomUUID(),
          },
          [201],
        );
        if (sent.status !== 201) {
          throw new Error("Expected an accepted chat send");
        }
        const execution = await runs.nextReceivedExecution(runnerGroup);
        runOwner.rememberExecution(execution.runId, execution.sandboxToken);
        return {
          owner,
          oauthHeaders,
          threadId: sent.body.threadId,
          execution,
          runOwner,
          runs,
          runnerGroup,
          headers: {
            authorization: "Bearer " + okouTokenFromExecution(execution),
          },
        };
      });
    }

    let batch: Awaited<ReturnType<typeof startBatchRun>>;
    describe("Team workspace", () => {
      beforeEach(async () => {
        batch = await startBatchRun("team");
      });
      it.each([0, 1])(
        "accepts a chat decision with %i online devices and resumes with the actual grants",
        async (online) => {
          const {
            owner,
            oauthHeaders,
            headers,
            execution,
            runs,
            runnerGroup,
            runOwner,
            threadId,
          } = batch;
          const first = await registerShareableNode(oauthHeaders);
          const second = await registerShareableNode(oauthHeaders);
          const presence = [
            {
              clientId: owner.userId,
              timestamp: nowDate().getTime(),
              data: { ablyLatencyMs: 37 },
            },
          ];
          context.mocks.ably.presenceGet.mockResolvedValue({ items: presence });
          const client = setupApp({ context, routes: chatActionsRoutes })(
            chatActionsContract,
          );
          const request = await accept(
            client.create({
              headers,
              body: {
                schemaVersion: 1,
                request: {
                  actionType: "remote.access",
                  arguments: {
                    items: [
                      ...[first, second].map<RemoteBatchItem>((deviceId) => {
                        return {
                          deviceId,
                          service: "control",
                          operations: ["exec", "fs", "desktop", "resources"],
                          reason: "Check system usage",
                        };
                      }),
                      {
                        deviceId: second,
                        service: "network",
                        operations: ["forward"],
                        reason: "Check system usage",
                      },
                    ],
                  },
                },
                presentation: {
                  title: "Check system usage",
                  description: "Find the slow build",
                  details: ["Check system usage", "Compare CPU and memory"],
                },
                resumePrompt: online ? "Continue the system check" : undefined,
              },
            }),
            [201],
          );
          const params = { actionId: request.body.actionId };
          await createWebhookCallbackApi(context).requestAgentComplete(
            { runId: execution.runId, exitCode: 0, completion: {} },
            { authorization: "Bearer " + execution.sandboxToken },
            [200],
          );
          setAuthToken(owner, "sess_" + owner.userId);
          const review = await accept(
            client.get({
              headers: sessionHeaders,
              params,
              query: { details: "grouped" },
            }),
            [200],
          );
          expect(review.body.dialog).toMatchObject({
            title: "Allow control and network forwarding on 2 devices?",
            description: "Check system usage",
            details: ["Across chats"],
            reviewRequired: true,
            groups: [
              {
                type: "group",
                title: "All 2 devices",
                previewCount: 4,
                items: [
                  { label: "Shared Linux", description: first.slice(0, 8) },
                  { label: "Shared Linux", description: second.slice(0, 8) },
                ],
              },
              {
                type: "group",
                icon: "network",
                description: "Forward network traffic",
                previewCount: 0,
                items: [
                  { label: "Shared Linux", description: second.slice(0, 8) },
                ],
              },
              {
                title: "Agent · Task context",
                items: [
                  { label: "Find the slow build" },
                  { label: "Compare CPU and memory" },
                ],
              },
            ],
          });
          context.mocks.ably.presenceGet.mockImplementation(
            (channel: unknown) => {
              return Promise.resolve({
                items:
                  online &&
                  typeof channel === "string" &&
                  channel.includes(first)
                    ? presence
                    : [],
              });
            },
          );
          const approve = () => {
            return client.decide({
              headers: sessionHeaders,
              params,
              body: { choice: "approve", duration: "1h" },
            });
          };
          const accepted = await accept(approve(), [200]);
          expect(accepted.body).toMatchObject({
            status: "approved",
            continued: true,
          });
          expect(accepted.body.dialog.title).toBe(
            online
              ? "1 of 2 devices granted access"
              : "All devices offline · No access granted",
          );
          expect(accepted.body.dialog.details[0]).toContain("1h");
          const history = await accept(
            client.get({
              headers: sessionHeaders,
              params,
              query: { details: "grouped" },
            }),
            [200],
          );
          expect(history.body.dialog).toStrictEqual(accepted.body.dialog);
          await accept(approve(), [200]);
          const audit = setupApp({ context, routes: auditEventsRoutes })(
            auditEventsContract,
          );
          const log = await accept(
            audit.list({
              headers: sessionHeaders,
              query: { action: "device.access_changed" },
            }),
            [200],
          );
          expect(log.body.events).toHaveLength(online);
          const next = await runs.nextReceivedExecution(runnerGroup);
          runOwner.rememberExecution(next.runId, next.sandboxToken);
          expect(next.platformEnvironment.OKOU_CHAT_THREAD_ID).toBe(threadId);
          if (online) {
            expect(next.prompt).toContain("Continue the system check");
          }
          const events = await createChatFilesBddApi(
            context,
          ).listThreadEventRows(owner, threadId);
          // Admission replaces the queued prompt with a run-linked prompt.
          const receipts = events.filter((event) => {
            return (
              event.eventType === "input.prompt" &&
              JSON.stringify(event.payload).includes("Device access results")
            );
          });
          expect(receipts).toMatchObject([
            {
              runId: null,
              payload: {
                userMessage: { parts: [{ type: "additional_info" }] },
              },
            },
            { runId: next.runId, revokesEventId: receipts[0]?.id },
          ]);
          expect(next.prompt).toContain(
            JSON.stringify({
              deviceId: first,
              service: "control",
              status: online ? "granted" : "offline",
            }),
          );
          expect(next.prompt).toContain(
            JSON.stringify({
              deviceId: second,
              service: "control",
              status: "offline",
            }),
          );
        },
      );
      it("requires fresh review when the Team limit narrows after a chat request", async () => {
        mockEnv("ENV", "development");
        const { owner, oauthHeaders, headers, threadId } = batch;
        context.mocks.ably.presenceGet.mockResolvedValue({
          items: [
            {
              clientId: owner.userId,
              timestamp: nowDate().getTime(),
              data: { ablyLatencyMs: 37 },
            },
          ],
        });
        const deviceId = await registerShareableNode(oauthHeaders);
        const client = setupApp({ context, routes: chatActionsRoutes })(
          chatActionsContract,
        );
        const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
        const audit = setupApp({ context, routes: auditEventsRoutes })(
          auditEventsContract,
        );
        const request = await accept(
          client.create({
            headers,
            body: {
              schemaVersion: 1,
              request: {
                actionType: "remote.access",
                arguments: {
                  items: [
                    {
                      deviceId,
                      service: "network",
                      operations: ["forward"],
                      reason: "Transfer files",
                    },
                  ],
                },
              },
              resumePrompt: "Continue the transfer",
            },
          }),
          [201],
        );
        const params = { actionId: request.body.actionId };
        const { execution, runs, runnerGroup, runOwner } = batch;
        await createWebhookCallbackApi(context).requestAgentComplete(
          { runId: execution.runId, exitCode: 0, completion: {} },
          { authorization: "Bearer " + execution.sandboxToken },
          [200],
        );

        setAuthToken(owner, "sess_" + owner.userId);
        const read = async () => {
          return (
            await accept(client.get({ headers: sessionHeaders, params }), [200])
          ).body;
        };
        const initial = await read();
        expect(initial.threadId).toBe(threadId);
        const offered = initial.dialog.actions.find((option) => {
          return option.id === "approve";
        })?.durations;
        expect(offered).toContain("24h");
        await accept(
          org.setComputerAccessLimit({
            headers: sessionHeaders,
            body: { limit: "1h" },
          }),
          [204],
        );
        const approve = (duration: "24h" | "1h", reviewedPolicy?: string) => {
          return client.decide({
            headers: sessionHeaders,
            params,
            body: { choice: "approve", duration, reviewedPolicy },
          });
        };
        await accept(approve("24h"), [409]);
        await accept(approve("1h", offered?.join(",")), [409]);
        const narrower = await read();
        expect(narrower.status).toBe("pending");
        expect(narrower.dialog.reviewRequired).toBeTruthy();
        const revised = narrower.dialog.actions.find((option) => {
          return option.id === "approve";
        })?.durations;
        expect(revised).toStrictEqual(["1h"]);
        const approval = await accept(approve("1h", revised?.join(",")), [200]);
        expect(approval.body).toMatchObject({
          status: "approved",
          continued: true,
        });
        await accept(approve("1h", revised?.join(",")), [200]);
        const log = await accept(
          audit.list({
            headers: sessionHeaders,
            query: { action: "device.access_changed" },
          }),
          [200],
        );
        expect(log.body.events).toHaveLength(1);
        const next = await runs.nextReceivedExecution(runnerGroup);
        runOwner.rememberExecution(next.runId, next.sandboxToken);
        expect(next.platformEnvironment.OKOU_CHAT_THREAD_ID).toBe(threadId);
      });
    });
    describe("Pro workspace", () => {
      beforeEach(async () => {
        batch = await startBatchRun("pro");
      }, TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE);

      it(
        "approves one remote batch atomically across devices without replaying or overriding policy",
        { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
        async () => {
          const { owner, oauthHeaders, headers } = batch;
          const first = await registerShareableNode(oauthHeaders);
          const second = await registerShareableNode(oauthHeaders);
          signInAndroid(owner);
          const phone = await accept(
            deviceHost().register({
              headers: sessionHeaders,
              body: androidBody(),
            }),
            [200],
          );
          signInDesktop(owner);
          const client = setupApp({ context, routes: remoteDevicesRoutes })(
            remoteDevicesContract,
          );
          context.mocks.ably.presenceGet.mockResolvedValue({
            items: [
              {
                clientId: owner.userId,
                timestamp: nowDate().getTime(),
                data: { ablyLatencyMs: 37 },
              },
            ],
          });
          const actions = setupApp({ context, routes: chatActionsRoutes })(
            chatActionsContract,
          );
          const created = await accept(
            actions.create({
              headers,
              body: {
                schemaVersion: 1,
                resumePrompt: "Check the devices",
                request: {
                  actionType: "remote.access",
                  arguments: {
                    items: [
                      {
                        deviceId: first,
                        service: "control",
                        operations: ["exec", "fs", "desktop", "resources"],
                        reason: "Check build",
                      },
                      ...[first, second, phone.body.hostId].map((deviceId) => {
                        return {
                          deviceId,
                          service: "network" as const,
                          operations: ["forward" as const],
                          reason: "Transfer",
                        };
                      }),
                    ],
                  },
                },
              },
            }),
            [201],
          );
          const { execution } = batch;
          await createWebhookCallbackApi(context).requestAgentComplete(
            { runId: execution.runId, exitCode: 0, completion: {} },
            { authorization: "Bearer " + execution.sandboxToken },
            [200],
          );
          setAuthToken(owner, "sess_" + owner.userId);
          const params = { actionId: created.body.actionId };
          const approve = () => {
            return actions.decide({
              headers: sessionHeaders,
              params,
              body: { choice: "approve", duration: "24h" },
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
            return (
              await accept(client.list({ headers: sessionHeaders }), [200])
            ).body.devices;
          };
          await accept(change("deny"), [204]);
          await accept(approve(), [404]);
          expect(
            (await read()).find((d) => {
              return d.id === first;
            }),
          ).toMatchObject({ accessAllowed: false });
          await accept(change("ask"), [204]);
          await accept(approve(), [200]);
          const audit = setupApp({ context, routes: auditEventsRoutes })(
            auditEventsContract,
          );
          const history = await accept(
            audit.list({
              headers: sessionHeaders,
              query: { action: "device.access_changed" },
            }),
            [200],
          );
          expect(history.body.events).toHaveLength(3);
          expect(
            history.body.events.map(({ deviceId, connectionKind }) => {
              return [deviceId, connectionKind];
            }),
          ).toStrictEqual(
            expect.arrayContaining([
              [first, "standalone"],
              [second, "standalone"],
              [phone.body.hostId, "android"],
            ]),
          );
          const devices = await read();
          const deadline = devices.find((d) => {
            return d.id === first;
          })?.resourcePolicy?.expiresAt;
          expect(
            Date.parse(deadline ?? "") - nowDate().getTime(),
          ).toBeGreaterThan(23 * 3_600_000);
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
          await accept(approve(), [200]);
          expect(
            (await read()).find((d) => {
              return d.id === second;
            }),
          ).toMatchObject({ accessAllowed: false });
        },
      );
      it("grants only requested Control access and audits only new permissions in the owning chat", async () => {
        const { owner, oauthHeaders, headers, execution, threadId } = batch;
        const deviceId = await registerShareableNode(oauthHeaders);
        context.mocks.ably.presenceGet.mockResolvedValue({
          items: [
            {
              clientId: owner.userId,
              timestamp: nowDate().getTime(),
              data: { ablyLatencyMs: 37 },
            },
          ],
        });
        const actions = setupApp({ context, routes: chatActionsRoutes })(
          chatActionsContract,
        );
        const created = await accept(
          actions.create({
            headers,
            body: {
              schemaVersion: 1,
              request: {
                actionType: "remote.access",
                arguments: {
                  items: [
                    {
                      deviceId,
                      service: "control",
                      operations: ["exec", "fs", "desktop", "resources"],
                      reason: "Check build",
                    },
                  ],
                },
              },
              resumePrompt: "Check build",
            },
          }),
          [201],
        );
        await createWebhookCallbackApi(context).requestAgentComplete(
          { runId: execution.runId, exitCode: 0, completion: {} },
          { authorization: "Bearer " + execution.sandboxToken },
          [200],
        );
        setAuthToken(owner, "sess_" + owner.userId);
        const devices = setupApp({ context, routes: remoteDevicesRoutes })(
          remoteDevicesContract,
        );
        const request = { headers: sessionHeaders, params: { deviceId } };
        const approve = () => {
          return actions.decide({
            headers: sessionHeaders,
            params: { actionId: created.body.actionId },
            body: { choice: "approve", duration: "1h" },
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
        await expect(read()).resolves.toMatchObject({
          accessAllowed: false,
          services: expect.arrayContaining([
            { service: "fs", action: "deny", expiresAt: null },
          ]),
        });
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
        await accept(approve(), [200]);
        await accept(approve(), [200]);
        const device = await read();
        const expiresAt = device?.resourcePolicy?.expiresAt;
        expect(expiresAt).toStrictEqual(expect.any(String));
        expect(device?.services).toStrictEqual([
          { service: "exec", action: "allow", expiresAt },
          { service: "fs", action: "allow", expiresAt: null },
          { service: "forward", action: "deny", expiresAt: null },
          { service: "desktop", action: "allow", expiresAt },
        ]);
        const audit = setupApp({ context, routes: auditEventsRoutes })(
          auditEventsContract,
        );
        const log = await accept(
          audit.list({
            headers: sessionHeaders,
            query: { deviceId, threadId },
          }),
          [200],
        );
        expect(log.body.events).toMatchObject([
          {
            action: "device.access_changed",
            threadId,
            details: {
              allowed: true,
              expiresAt,
              permissions: [
                { permission: "desktop" },
                { permission: "exec" },
                { permission: "resources" },
              ],
            },
          },
        ]);
      });
    });
  });

  it("binds a folder to a private project only while the node is shared with the member", async () => {
    const { owner, oauthHeaders } = standaloneOwner();
    const deviceId = await registerShareableNode(oauthHeaders);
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
        body: { id, eventId: id, name: "Dev", path, deviceId },
      });
    };
    signInDesktop(recipient);
    await accept(bind("/dev"), [404]);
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
    expect((await accept(bind("/dev"), [201])).body).toMatchObject({
      deviceId,
      path: "/dev",
    });
    const chats = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const send = () => {
      return chats.send({
        headers: sessionHeaders,
        body: {
          clientThreadId: v7({ msecs: nowDate().getTime() }),
          clientEventId: randomUUID(),
          chatThreadEventId: randomUUID(),
          destination: {
            kind: "new_project",
            projectId: v7({ msecs: nowDate().getTime() }),
            name: "Shared folder",
            deviceId,
            path: "/shared",
          },
          prompt: "Read notes",
          hasTextContent: true,
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: "Read notes" }],
          },
        },
      });
    };
    await accept(send(), [201]);
    expect(
      publishedChannelMessages(
        context.mocks,
        computerUseWorkspacesChangedEvent,
      ),
    ).toHaveLength(0);
    signInDesktop(owner);
    await accept(
      devices.setSharing({
        headers: sessionHeaders,
        params: { deviceId },
        body: { scope: "private" },
      }),
      [204],
    );
    signInDesktop(recipient);
    await accept(bind("/another"), [404]);
    const denied = await accept(send(), [404]);
    expect(denied.body.error.code).toBe("PROJECT_DESTINATION_UNAVAILABLE");
  });

  it("keeps approved exec available when a standalone Mac cannot serve Chrome profiles", async () => {
    setupOkouRelayEnv();
    const { owner, oauthHeaders } = standaloneOwner();
    const chat = await publicChatActor(context, {
      actor: owner,
      stripeTransport: "http",
      skipPersonalModel: true,
    });
    chat.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.OkouChromeExtension]: true,
    });
    const body = runtimeBody({ appVersion: supportedNodeVersion });
    const enrolled = await accept(
      sessionHosts().enroll({ headers: oauthHeaders, body }),
      [200],
    );
    const registered = await accept(
      deviceHost().register({
        headers: { authorization: "Bearer " + enrolled.body.hostCredential },
        body: {
          ...body,
          supportedCapabilities: [
            ...body.supportedCapabilities,
            "node.resources.v1",
            "node.screen.v2",
          ],
          irohTransport: makeIrohTransport(body.installationId).transport,
        },
      }),
      [200],
    );
    const deviceId = registered.body.hostId;
    signInDesktop(owner);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    await accept(
      devices.setServiceAccess({
        headers: sessionHeaders,
        params: { deviceId },
        body: { service: "control", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const { runId } = await chat.sendChatRun(owner, {
      prompt: "Sign in on my Mac using Computer Use",
      model: null,
    });
    const execution = await chat.executionInput(runId);
    expect(execution.appendSystemPrompt).toContain(
      "use agent-desktop directly without Chrome profile discovery",
    );
    const lookups = serveAblyPresence(
      context,
      registered.body.v3Channel,
      deviceId,
    );
    const node = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const connect = (operation: "svc:chrome-profiles" | "svc:exec") => {
      return node.connectV3({
        headers: {
          authorization: "Bearer " + okouTokenFromExecution(execution),
        },
        query: { service: "control" },
        body: { deviceId, services: [operation] },
      });
    };
    const profiles = await accept(connect("svc:chrome-profiles"), [409]);
    expect(profiles.body.error.code).toBe("HOST_UNSUPPORTED");
    const exec = await accept(connect("svc:exec"), [200]);
    expect(exec.body.target.nodeId).toBe(deviceId);
    expect(lookups).toStrictEqual([deviceId, deviceId]);
    const claims = tokenPayload(exec.body.ticket);
    const { access_exp: deadline } = object({ access_exp: number() }).parse(
      claims,
    );
    expect(claims).toMatchObject({ sub: `${deviceId}:${deadline}` });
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
    setupOkouRelayEnv();
    const installationId = randomUUID();
    const { connection } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, {
      installationId,
      irohTransport: makeIrohTransport(installationId).transport,
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
        "node.resources.v1",
        "node.screen.v2",
        "node.chrome.v2",
      ],
    });
    const deviceId = connection.hostId;
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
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
        params: { deviceId },
        body: { service, action: "allow", expiresIn },
      });
    };
    const control = () => {
      return node.connectV3({
        headers: agentHeaders,
        query: { service: "control" },
        body: {
          deviceId,
          services: ["svc:exec", "svc:fs", "svc:resources"],
        },
      });
    };
    const chrome = (renewEndpoint?: string) => {
      return node.connectV3({
        headers: agentHeaders,
        query: { service: "control", renewEndpoint },
        body: { deviceId, services: ["svc:chrome"] },
      });
    };
    const network = () => {
      return node.connectV3({
        headers: agentHeaders,
        query: { service: "network" },
        body: { deviceId, services: ["tcp"] },
      });
    };
    await accept(chrome(), [409]);
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.OkouChromeExtension]: true,
    });
    signInDesktop(owner);
    await accept(grant("exec", "1h"), [204]);
    await accept(chrome(), [403]);
    await accept(control(), [403]);
    await accept(grant("control", "24h"), [204]);
    await accept(grant("fs", "1h"), [204]);
    const browser = await accept(chrome(), [200]);
    const browserClaims = tokenPayload(browser.body.ticket);
    expect(browserClaims).toMatchObject({
      scope: ["svc:control"],
      operations: ["chrome"],
      access_exp: expect.any(Number),
    });
    const session = object({ chrome_run: uuid() }).parse(browserClaims);
    expect(session.chrome_run).not.toBe(execution.runId);
    const renewed = await accept(chrome(browser.body.target.endpointId), [200]);
    expect(tokenPayload(renewed.body.ticket)).toMatchObject(session);
    const ticket = await accept(control(), [200]);
    expect(tokenPayload(ticket.body.ticket)).toMatchObject({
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
    for (const issue of [control, network, chrome]) {
      const limited = await accept(issue(), [200]);
      expect(tokenPayload(limited.body.ticket)).toMatchObject({
        access_exp: Math.floor(start / 1000) + 3600,
      });
    }
    await accept(
      devices.setServiceAccess({
        headers: sessionHeaders,
        params: { deviceId },
        body: { service: "fs", action: "deny" },
      }),
      [204],
    );
    await accept(control(), [403]);
    await accept(chrome(), [403]);
    const forwarded = await accept(network(), [200]);
    expect(tokenPayload(forwarded.body.ticket)).toMatchObject({
      scope: ["svc:network"],
      operations: ["tcp"],
    });
  });

  it("shares an enrolled node without inheriting grants and enforces per-service revocation", async () => {
    setupOkouRelayEnv();
    const { owner, oauthHeaders } = standaloneOwner();
    const recipient = {
      ...createBddApi(context).user({ orgRole: "org:member" }),
      orgId: owner.orgId,
    };
    const connection = await registerShareableConnection(oauthHeaders);
    const deviceId = connection.hostId;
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
    const params = { deviceId };
    const list = async () => {
      return (await accept(devices.list({ headers }), [200])).body.devices.find(
        (device) => {
          return device.id === deviceId;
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
      return node.connectV3({
        headers: auth,
        query: { service: "control" },
        body: { deviceId, services: ["svc:fs"] },
      });
    };
    signInDesktop(owner);
    expect((await list())?.sharing).toStrictEqual({ scope: "private" });
    await allow();
    signInDesktop(recipient);
    await expect(list()).resolves.toBeUndefined();
    const sessionId = randomUUID();
    const authorize = (
      operation: "desktop" | "terminal",
      auth: { authorization: string } = headers,
    ) => {
      return node.authorizeStream({
        headers: auth,
        body: { deviceId, operation, sessionId },
      });
    };
    const terminal = () => {
      return authorize("terminal");
    };
    const desktop = () => {
      return authorize("desktop");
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
          id: deviceId,
          kind: "standalone",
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
    // The recipient's earlier denials must not count as accesses.
    expect((await list())?.lastAccessedAt).toBeUndefined();
    const stream = await accept(terminal(), [200]);
    const streamClaims = tokenPayload(stream.body.ticket);
    const {
      access_version: { memberId },
    } = object({
      access_version: object({ memberId: uuid() }),
    }).parse(streamClaims);
    const memberSubject = `${deviceId}:member:${memberId}:owner`;
    expect(streamClaims).toMatchObject({ sub: memberSubject });
    const terminalAccess = (await list())?.lastAccessedAt;
    expect(terminalAccess).toStrictEqual(expect.any(String));
    await accept(
      node.connectV3({
        headers,
        query: { service: "control" },
        body: { deviceId, services: ["svc:exec"] },
      }),
      [403],
    );
    await accept(ticket(agentHeaders), [403]);
    const memberTicket = await accept(ticket(), [200]);
    expect(tokenPayload(memberTicket.body.ticket)).toMatchObject({
      sub: memberSubject,
    });
    await accept(
      node.connectV3({
        headers,
        query: { service: "control" },
        body: { deviceId, services: ["svc:resources"] },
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
    const screen = await accept(desktop(), [200]);
    expect(screen.body.ticket).toBeTruthy();
    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const history = await accept(
      audit.list({
        headers,
        query: { deviceId, action: "connection.accessed" },
      }),
      [200],
    );
    for (const event of history.body.events) {
      expect(event.deviceName).toBeNull();
    }
    expect(
      history.body.events.map(
        ({ actorUserId, connectionKind, outcome, details }) => {
          return { actorUserId, connectionKind, outcome, details };
        },
      ),
    ).toStrictEqual([
      {
        actorUserId: recipient.userId,
        connectionKind: "standalone",
        outcome: "success",
        details: { operation: "remote_desktop", status: 200 },
      },
      {
        actorUserId: recipient.userId,
        connectionKind: "standalone",
        outcome: "success",
        details: { operation: "terminal", status: 200 },
      },
      {
        actorUserId: recipient.userId,
        connectionKind: null,
        outcome: "denied",
        details: { operation: "remote_desktop", status: 404 },
      },
      {
        actorUserId: recipient.userId,
        connectionKind: null,
        outcome: "denied",
        details: { operation: "terminal", status: 404 },
      },
    ]);
    expect(terminalAccess).toBe(history.body.events[1]?.occurredAt);
    expect((await list())?.lastAccessedAt).toBe(
      history.body.events[0]?.occurredAt,
    );
    await accept(authorize("desktop", agentHeaders), [403]);
    await accept(
      devices.setServiceAccess({
        headers,
        params,
        body: { service: "control", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const grants = await accept(
      audit.list({
        headers,
        query: { deviceId, action: "device.access_changed" },
      }),
      [200],
    );
    expect(grants.body.events).toMatchObject([
      {
        actorUserId: recipient.userId,
        connectionKind: "standalone",
        deviceName: null,
      },
    ]);
    await expect(list()).resolves.toMatchObject({
      services: [
        { service: "exec", action: "allow" },
        { service: "fs", action: "allow" },
        { service: "forward", action: "ask" },
      ],
    });
    await accept(authorize("desktop", agentHeaders), [403]);
    expect((await accept(ticket(agentHeaders), [200])).body).toMatchObject({
      managed: true,
    });
    const revoke = () => {
      return devices.setServiceAccess({
        headers,
        params,
        body: { service: "fs", action: "deny" },
      });
    };
    await accept(revoke(), [204]);
    await accept(ticket(agentHeaders), [403]);
    await accept(ticket(), [200]);
    await allow();
    signInDesktop(owner);
    // The same host has a different history for its owner.
    expect((await list())?.lastAccessedAt).toBeUndefined();
    await accept(desktop(), [200]);
    expect((await list())?.lastAccessedAt).toStrictEqual(expect.any(String));
    await accept(ticket(), [200]);
    await accept(revoke(), [204]);
    const snapshot = await accept(
      node.connectV3({
        headers,
        query: { service: "control" },
        body: { deviceId, services: ["svc:resources"] },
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
      eid: snapshot.body.target.endpointId,
    });
    await accept(
      devices.setSharing({ headers, params, body: { scope: "private" } }),
      [204],
    );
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
    const remove = () => {
      return devices.delete({ headers, params, body: undefined });
    };
    await accept(remove(), [204]);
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
      irohTransport: makeIrohTransport(installationIdA).transport,
      installationId: installationIdA,
      hostName: "Linux Dev Box A",
      appVersion: "1.7.1",
      osVersion: "Linux 6.8.0 (x86_64)",
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
      ],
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
      deviceHost().register({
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
      deviceHost().register({
        headers: hostAHeaders,
        body: registerBodyA,
      }),
      [200],
    );
    expect(registeredA.body).toMatchObject({
      hostId: enrolledA.body.hostId,
    });

    const registerBodyB = {
      ...registerBodyA,
      irohTransport: makeIrohTransport(installationIdB).transport,
      installationId: installationIdB,
      hostName: "Linux Dev Box B",
    };
    const registeredB = await accept(
      deviceHost().register({
        headers: hostBHeaders,
        body: registerBodyB,
      }),
      [200],
    );
    expect(registeredB.body.hostId).toBe(enrolledB.body.hostId);

    // Host A's credential MUST NOT operate on Host B's routes (403).
    await accept(
      deviceHost().realtimeToken({
        headers: hostAHeaders,
        body: {
          hostId: registeredB.body.hostId,
          endpointId: registeredB.body.endpointId,
        },
      }),
      [403],
    );
    await accept(
      deviceHost().unregister({
        headers: hostAHeaders,
        body: {
          hostId: registeredB.body.hostId,
          endpointId: registeredB.body.endpointId,
        },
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

    // Realtime token and stop all work on Host A with Host A's credential.
    context.mocks.ably.createTokenRequest.mockResolvedValueOnce({
      keyName: "test.key",
      ttl: 3_600_000,
      timestamp: nowDate().getTime(),
      capability: JSON.stringify({
        [registeredA.body.v3Channel]: ["subscribe", "presence"],
      }),
      clientId: registeredA.body.hostId,
      nonce: "host-token-nonce",
      mac: "host-token-mac",
    });
    const rt = await accept(
      deviceHost().realtimeToken({
        headers: hostAHeaders,
        body: {
          hostId: registeredA.body.hostId,
          endpointId: registeredA.body.endpointId,
        },
      }),
      [200],
    );
    expect(rt.body.clientId).toBe(registeredA.body.hostId);

    const stopped = await accept(
      deviceHost().unregister({
        headers: hostAHeaders,
        body: {
          hostId: registeredA.body.hostId,
          endpointId: registeredA.body.endpointId,
        },
      }),
      [200],
    );
    expect(stopped.body).toMatchObject({ ok: true });

    // A stopped (non-revoked) node host can reconnect with its per-host credential.
    const replacement = makeIrohTransport(installationIdA);
    const reconnectedA = await accept(
      deviceHost().register({
        headers: hostAHeaders,
        body: {
          ...registerBodyA,
          irohTransport: {
            ...replacement.transport,
          },
        },
      }),
      [200],
    );
    expect(reconnectedA.body.hostId).toBe(registeredA.body.hostId);
    expect(reconnectedA.body.v3Channel).toBe(
      `computer-use-node:${registeredA.body.hostId}:${replacement.endpointId}`,
    );

    // Revoking an online Host A publishes accessChanged to its active channel and permanently invalidates its credential (no resurrection).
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
        channel: reconnectedA.body.v3Channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBeGreaterThanOrEqual(1);

    await accept(
      deviceHost().register({
        headers: hostAHeaders,
        body: registerBodyA,
      }),
      [401],
    );

    // Older standalone hosts support the tunnel but lack screen sharing.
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
      tunnel.authorizeStream({
        headers: sessionHeaders,
        body: {
          deviceId: registeredB.body.hostId,
          operation: "desktop",
          sessionId: randomUUID(),
        },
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
      deviceHost().register({
        headers: hostBHeaders,
        body: {
          ...registerBodyB,
          irohTransport: makeIrohTransport(installationIdB).transport,
          appVersion: supportedNodeVersion,
          supportedCapabilities: [
            ...registerBodyB.supportedCapabilities,
            "node.resources.v1",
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
      tunnel.authorizeStream({
        headers: sessionHeaders,
        body: {
          deviceId: registeredB.body.hostId,
          operation: "desktop",
          sessionId: randomUUID(),
        },
      }),
      [200],
    );
    expect(desktop.body.ticket).toBeTruthy();

    expect(
      updated.body.devices.find((device) => {
        return device.id === deviceB.id;
      })?.services,
    ).toContainEqual({ service: "desktop", action: "ask", expiresAt: null });
    await accept(remoteDevices.setServiceAccess(desktopPolicy), [204]);
    await accept(
      tunnel.authorizeStream({
        headers: sessionHeaders,
        body: {
          deviceId: registeredB.body.hostId,
          operation: "desktop",
          sessionId: randomUUID(),
        },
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
        channel: upgraded.body.v3Channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBeGreaterThanOrEqual(1);
    await accept(
      deviceHost().register({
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
      deviceHost().register({
        headers: sessionHeaders,
        body: runtimeBody(),
      }),
      [200],
    );
    const channel = registered.body.v3Channel;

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

    const update = (body: RemoteServiceChange) => {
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

    await update({ service: "mac", action: "ask" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(5);
    // Shortening a grant must terminate sessions carrying a later deadline.
    await update({ service: "mac", action: "allow", expiresIn: "always" });
    await update({ service: "mac", action: "allow", expiresIn: "1h" });
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(7);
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
      deviceHost().register({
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
    const nodeInstallationId = randomUUID();
    const nodeHost = {
      installationId: nodeInstallationId,
      irohTransport: makeIrohTransport(nodeInstallationId).transport,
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
      deviceHost().register({
        headers: nodeHeaders,
        body: {
          ...nodeHost,
          supportedCapabilities: [
            "node.tunnel.v3",
            "node.v3.presence.v1",
            "node.update.v1",
          ],
        },
      }),
      [200],
    );
    expect(registeredNode.body.hostId).toBe(enrolledNode.body.hostId);

    const nodeState = {
      headers: nodeHeaders,
      body: {
        hostId: registeredNode.body.hostId,
        ...nodeHost,
        endpointId: registeredNode.body.endpointId,
        supportedCapabilities: [
          "node.tunnel.v3",
          "node.v3.presence.v1",
          "node.update.v1",
        ],
      },
    };
    await accept(deviceHost().state(nodeState), [200]);

    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "test.key",
      ttl: 3_600_000,
      timestamp: nowDate().getTime(),
      capability: JSON.stringify({
        [registeredNode.body.v3Channel]: ["subscribe", "presence"],
      }),
      clientId: registeredNode.body.hostId,
      nonce: "host-token-nonce",
      mac: "host-token-mac",
    });
    const renewPresence = (endpointId: string) => {
      return deviceHost().realtimeToken({
        headers: nodeHeaders,
        body: { hostId: registeredNode.body.hostId, endpointId },
      });
    };
    const updateTarget = {
      channel: registeredNode.body.v3Channel,
      topic: "updateRequested",
    };
    const activeEndpoint = registeredNode.body.endpointId;
    const checkAccess = () => {
      return sessionHosts().v3Access({
        headers: nodeHeaders,
        params: { hostId: registeredNode.body.hostId },
        body: { endpointId: activeEndpoint },
      });
    };
    await accept(checkAccess(), [200]);
    await accept(renewPresence(activeEndpoint), [200]);
    expect(countPublishedTo(context.mocks, updateTarget)).toBe(0);

    // Apply the new Node policy while the previous Desktop release is still supported.
    desktopCompatibility.minimumSupportedVersion = previousDesktopVersion;
    nodeCompatibility.minimumSupportedVersion = shippedNodeMinimumVersion;

    await accept(checkAccess(), [409]);
    await accept(renewPresence("f".repeat(64)), [409]);
    expect(countPublishedTo(context.mocks, updateTarget)).toBe(0);
    await accept(renewPresence(activeEndpoint), [200]);
    expect(countPublishedTo(context.mocks, updateTarget)).toBe(1);

    const rejectedState = await accept(deviceHost().state(nodeState), [426]);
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
      deviceHost().register({
        headers: nodeHeaders,
        body: {
          ...nodeHost,
          supportedCapabilities: [
            "node.tunnel.v3",
            "node.v3.presence.v1",
            "node.update.v1",
          ],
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
      deviceHost().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: previousDesktopVersion }),
      }),
      [200],
    );
  });
});
