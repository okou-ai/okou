import { generateKeyPairSync, randomUUID, sign } from "node:crypto";

import {
  computerUseCommandContract,
  computerUseSessionHostsContract,
} from "@okouai/api-contracts/contracts/computer-use";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  computerUseAccessChangedEvent,
  computerUseAccessRevokedEvent,
} from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import {
  accept,
  desktopCompatibility,
  gatewayCompatibility,
  shippedDesktopMinimumVersion,
  testContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { authMeRoutes } from "../auth-me";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { computerUseRoutes } from "../computer-use";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { countPublishedTo } from "./helpers/realtime-publications";

const context = testContext();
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
    appVersion: options.appVersion ?? "0.54.0",
    osVersion: "macOS 15",
    supportedCapabilities: [
      ...(options.supportedCapabilities ?? ["apps.list", "app.state"]),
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

async function registerAndClaimAppsList(
  admin: ApiTestUser,
  options: {
    readonly appVersion?: string;
    readonly installationId?: string;
    readonly timeoutMs?: number;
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
  const created = await api.createComputerUseReadCommand(admin, {
    kind: "apps.list",
    ...(options.timeoutMs !== undefined
      ? { timeoutMs: options.timeoutMs }
      : {}),
  });
  setAuthToken(admin, sessionId);
  const claimed = await accept(
    sessionHosts().next({
      headers: sessionHeaders,
      params: { hostId: registered.body.hostId },
      body: {
        connectionGeneration: registered.body.connectionGeneration,
        supportedCapabilities: ["apps.list", "app.state"],
      },
    }),
    [200],
  );
  expect(claimed.body).toMatchObject({
    status: "command",
    command: { id: created.commandId },
  });
  return {
    api,
    sessionId,
    installationId,
    hostId: registered.body.hostId,
    connectionGeneration: registered.body.connectionGeneration,
    commandId: created.commandId,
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
        body: runtimeBody({ appVersion: "0.60.0" }),
      }),
      [426],
    );

    expect(rejected.body).toMatchObject({
      error: { code: "DESKTOP_UPDATE_REQUIRED" },
      minimumSupportedVersion: "0.61.0",
    });

    const accepted = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: "0.61.0" }),
      }),
      [200],
    );

    expect(accepted.body.connectionGeneration).toBe(1);
  });

  it("computer-use-session-hosts-002 closes admission for existing old hosts but lets their claimed command finish and stop", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerAndClaimAppsList(admin, {
      appVersion: "0.60.0",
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
          supportedCapabilities: ["apps.list"],
        },
      }),
      [426],
    );
    expect(poll.body.error.code).toBe("DESKTOP_UPDATE_REQUIRED");

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");

    const blockedCreate = await setup.api.requestCreateComputerUseReadCommand(
      admin,
      { kind: "apps.list" },
      [409],
    );
    expect(blockedCreate.status).toBe(409);

    setAuthToken(admin, setup.sessionId);
    const heartbeat = await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        params: { hostId: setup.hostId },
        body: {
          ...runtimeBody({ appVersion: "0.60.0" }),
          connectionGeneration: setup.connectionGeneration,
        },
      }),
      [200],
    );
    expect(heartbeat.body.ok).toBeTruthy();

    const completed = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );
    expect(completed.body).toStrictEqual({ ok: true });

    const command = await setup.api.readComputerUseCommand(
      admin,
      setup.commandId,
    );
    expect(command).toMatchObject({
      status: "succeeded",
      result: { apps: [] },
    });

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

  it("computer-use-session-hosts-003 preserves the GUI claim lifecycle for a supported Desktop", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const api = createComputerUseBddApi(context);
    desktopCompatibility.minimumSupportedVersion = "0.54.0";
    const sessionId = signInDesktop(admin);
    const desktopHeaders = { "x-client-type": "Desktop" };

    const registered = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        extraHeaders: desktopHeaders,
        body: runtimeBody({ appVersion: "0.54.0" }),
      }),
      [200],
    );

    expect(registered.body).toStrictEqual({
      hostId: registered.body.hostId,
      connectionGeneration: 1,
      commandNotifications: {
        channelName: `computer-use-host:${admin.userId}:${admin.orgId ?? ""}:${registered.body.hostId}:1`,
        eventName: "commandsChanged",
      },
    });

    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        extraHeaders: desktopHeaders,
        params: { hostId: registered.body.hostId },
        body: {
          ...runtimeBody({ appVersion: "0.54.0" }),
          connectionGeneration: 1,
        },
      }),
      [200],
    );

    const created = await api.createComputerUseReadCommand(admin, {
      kind: "apps.list",
    });

    setAuthToken(admin, sessionId);
    const claimed = await accept(
      sessionHosts().next({
        headers: sessionHeaders,
        extraHeaders: desktopHeaders,
        params: { hostId: registered.body.hostId },
        body: {
          connectionGeneration: 1,
          supportedCapabilities: ["apps.list"],
        },
      }),
      [200],
    );
    expect(claimed.body).toMatchObject({
      status: "command",
      command: { id: created.commandId },
    });

    await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        extraHeaders: desktopHeaders,
        params: {
          hostId: registered.body.hostId,
          commandId: created.commandId,
        },
        body: {
          connectionGeneration: 1,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );

    const command = await api.readComputerUseCommand(admin, created.commandId);
    expect(command).toMatchObject({
      status: "succeeded",
      result: { apps: [] },
    });

    setAuthToken(admin, sessionId);
    await accept(
      sessionHosts().stop({
        headers: sessionHeaders,
        extraHeaders: desktopHeaders,
        params: { hostId: registered.body.hostId },
        body: { connectionGeneration: 1 },
      }),
      [200],
    );

    await accept(
      sessionHosts().heartbeat({
        headers: sessionHeaders,
        extraHeaders: desktopHeaders,
        params: { hostId: registered.body.hostId },
        body: {
          ...runtimeBody({ appVersion: "0.54.0" }),
          connectionGeneration: 1,
        },
      }),
      [409],
    );

    const listed = await readListedHost(api, admin, registered.body.hostId);
    expect(listed.status).toBe("offline");
  });

  it("computer-use-session-hosts-004 refreshes liveness for succeeded completion at 29999 ms and preserves the result through retries", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const registeredAt = nowDate().toISOString();
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerAndClaimAppsList(admin, { timeoutMs: 60_000 });

    mockNow(start + 29_999);
    const completedAt = nowDate().toISOString();
    setAuthToken(admin, setup.sessionId);
    const firstComplete = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );
    expect(firstComplete.body).toStrictEqual({ ok: true });

    const hostAt29999 = await readListedHost(setup.api, admin, setup.hostId);
    const commandAt29999 = await setup.api.readComputerUseCommand(
      admin,
      setup.commandId,
    );
    expect(hostAt29999).toMatchObject({
      status: "online",
      lastSeenAt: registeredAt,
    });
    expect(commandAt29999).toMatchObject({
      status: "succeeded",
      completedAt,
      result: { apps: [] },
    });

    mockNow(start + 30_000);
    const at30000 = nowDate().toISOString();
    setAuthToken(admin, setup.sessionId);
    const retry1 = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "failed",
          error: { code: "app_not_found", message: "Finder missing" },
        },
      }),
      [200],
    );
    expect(retry1.body).toStrictEqual({ ok: true });
    await expect(
      readListedHost(setup.api, admin, setup.hostId),
    ).resolves.toMatchObject({ lastSeenAt: at30000 });
    await expect(
      setup.api.readComputerUseCommand(admin, setup.commandId),
    ).resolves.toStrictEqual(commandAt29999);

    mockNow(start + 59_999);
    setAuthToken(admin, setup.sessionId);
    const retry2 = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "failed",
          error: { code: "app_not_found", message: "Finder missing" },
        },
      }),
      [200],
    );
    expect(retry2.body).toStrictEqual({ ok: true });
    await expect(
      readListedHost(setup.api, admin, setup.hostId),
    ).resolves.toMatchObject({ lastSeenAt: at30000 });
    await expect(
      setup.api.readComputerUseCommand(admin, setup.commandId),
    ).resolves.toStrictEqual(commandAt29999);

    mockNow(start + 60_000);
    const at60000 = nowDate().toISOString();
    setAuthToken(admin, setup.sessionId);
    const retry3 = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "failed",
          error: { code: "app_not_found", message: "Finder missing" },
        },
      }),
      [200],
    );
    expect(retry3.body).toStrictEqual({ ok: true });
    await expect(
      readListedHost(setup.api, admin, setup.hostId),
    ).resolves.toMatchObject({ lastSeenAt: at60000 });
    await expect(
      setup.api.readComputerUseCommand(admin, setup.commandId),
    ).resolves.toStrictEqual(commandAt29999);
  });

  it("computer-use-session-hosts-006 refreshes liveness for failed completion at 29999 ms and preserves the result through retries", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const registeredAt = nowDate().toISOString();
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerAndClaimAppsList(admin, { timeoutMs: 60_000 });

    mockNow(start + 29_999);
    const completedAt = nowDate().toISOString();
    setAuthToken(admin, setup.sessionId);
    const firstComplete = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "failed",
          error: { code: "app_not_found", message: "App missing" },
        },
      }),
      [200],
    );
    expect(firstComplete.body).toStrictEqual({ ok: true });

    const hostAt29999 = await readListedHost(setup.api, admin, setup.hostId);
    const commandAt29999 = await setup.api.readComputerUseCommand(
      admin,
      setup.commandId,
    );
    expect(hostAt29999).toMatchObject({
      status: "online",
      lastSeenAt: registeredAt,
    });
    expect(commandAt29999).toMatchObject({
      status: "failed",
      completedAt,
      error: { code: "app_not_found", message: "App missing" },
    });

    mockNow(start + 30_000);
    const at30000 = nowDate().toISOString();
    setAuthToken(admin, setup.sessionId);
    const retry1 = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );
    expect(retry1.body).toStrictEqual({ ok: true });
    await expect(
      readListedHost(setup.api, admin, setup.hostId),
    ).resolves.toMatchObject({ lastSeenAt: at30000 });
    await expect(
      setup.api.readComputerUseCommand(admin, setup.commandId),
    ).resolves.toStrictEqual(commandAt29999);

    mockNow(start + 59_999);
    setAuthToken(admin, setup.sessionId);
    const retry2 = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );
    expect(retry2.body).toStrictEqual({ ok: true });
    await expect(
      readListedHost(setup.api, admin, setup.hostId),
    ).resolves.toMatchObject({ lastSeenAt: at30000 });
    await expect(
      setup.api.readComputerUseCommand(admin, setup.commandId),
    ).resolves.toStrictEqual(commandAt29999);

    mockNow(start + 60_000);
    const at60000 = nowDate().toISOString();
    setAuthToken(admin, setup.sessionId);
    const retry3 = await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );
    expect(retry3.body).toStrictEqual({ ok: true });
    await expect(
      readListedHost(setup.api, admin, setup.hostId),
    ).resolves.toMatchObject({ lastSeenAt: at60000 });
    await expect(
      setup.api.readComputerUseCommand(admin, setup.commandId),
    ).resolves.toStrictEqual(commandAt29999);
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
    const setup = await registerAndClaimAppsList(admin);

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
    const setup = await registerAndClaimAppsList(admin);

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
          supportedCapabilities: ["apps.list"],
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
    const setup = await registerAndClaimAppsList(admin);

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
          supportedCapabilities: ["apps.list"],
        },
      }),
      [409],
    );

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");
  });

  it("computer-use-session-hosts-016 expires cached authority after remote membership revocation before complete", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerAndClaimAppsList(admin);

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
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [409],
    );

    const listed = await readListedHost(setup.api, admin, setup.hostId);
    expect(listed.status).toBe("offline");
  });

  it("computer-use-session-hosts-019 does not let a new connection report an older connection's action", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    const setup = await registerAndClaimAppsList(admin);

    setAuthToken(admin, setup.sessionId);
    const gen2 = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ installationId: setup.installationId }),
      }),
      [200],
    );
    expect(gen2.body.connectionGeneration).toBe(2);

    await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: 1,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [409],
    );

    await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: 2,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [404],
    );

    const command = await setup.api.readComputerUseCommand(
      admin,
      setup.commandId,
    );
    expect(command.status).toBe("running");
  });

  it("pf-149 deletes the Desktop and command history and registers a fresh device on reconnect", async () => {
    const admin = createBddApi(context).user({ orgRole: "org:admin" });
    if (!admin.orgId) {
      throw new Error("Expected an org admin");
    }
    await updateFeatureSwitchesForUser(
      context,
      { userId: admin.userId, orgId: admin.orgId, orgRole: admin.orgRole },
      { [FeatureSwitchKey.RemoteDevices]: true },
    );
    const setup = await registerAndClaimAppsList(admin);
    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const commands = setupApp({ context, routes: computerUseRoutes })(
      computerUseCommandContract,
    );

    setAuthToken(admin, setup.sessionId);
    await accept(
      sessionHosts().complete({
        headers: sessionHeaders,
        params: { hostId: setup.hostId, commandId: setup.commandId },
        body: {
          connectionGeneration: setup.connectionGeneration,
          status: "succeeded",
          result: { apps: [] },
        },
      }),
      [200],
    );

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

    const commandBefore = await setup.api.readComputerUseCommand(
      admin,
      setup.commandId,
    );
    expect(commandBefore.status).toBe("succeeded");

    setAuthToken(admin, setup.sessionId);
    await accept(
      remoteDevices.delete({
        headers: sessionHeaders,
        params: { deviceId: originalDevice.id },
      }),
      [204],
    );

    const [afterDirectory, hostsAfter, commandAfter, auditAfter] =
      await Promise.all([
        accept(remoteDevices.list({ headers: sessionHeaders }), [200]),
        setup.api.listComputerUseHosts(admin),
        accept(
          commands.get({
            headers: sessionHeaders,
            params: { commandId: setup.commandId },
          }),
          [404],
        ),
        setup.api.listComputerUseAuditEvents(admin, { hostId: setup.hostId }),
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
    expect(commandAfter.status).toBe(404);
    expect(auditAfter.auditEvents).toStrictEqual([]);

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
    await updateFeatureSwitchesForUser(
      context,
      { userId: owner.userId, orgId: owner.orgId, orgRole: owner.orgRole },
      { [FeatureSwitchKey.RemoteDevices]: true },
    );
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

  it("enrolls okou-gateway via Clerk OAuth okou:gateway:host scope, isolates per-host credentials, and prevents revoked host resurrection", async () => {
    const oauthIssuer = "https://clerk.gateway.example.test";
    const oauthResource = "https://api.gateway.example.test/mcp";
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

    // Gateway OAuth tokens must not authenticate ordinary user routes without matching oauthScope.
    const authMe = setupApp({ context, routes: authMeRoutes })(authContract);
    await accept(authMe.me({ headers: oauthHeaders }), [401]);

    // OAuth tokens lacking okou:gateway:host are rejected on /enroll with 403.
    const chatOnlyHeaders = mintOAuthHeaders("user:org:read okou:chat:read");
    const installationIdA = randomUUID();
    const shellPermissionId = randomUUID();
    const registerBodyA = {
      installationId: installationIdA,
      livenessMode: "presence" as const,
      presenceOnly: true,
      hostName: "Linux Dev Box A",
      appVersion: "0.62.0",
      osVersion: "Linux 6.8.0 (x86_64)",
      supportedCapabilities: [
        "directories.list",
        "shell.cmd",
        "shell.list",
        "shell.status",
        "shell.close",
        `shell.permission:${shellPermissionId}`,
      ],
      permissions: { accessibility: false, screenRecording: false },
    };
    await accept(
      sessionHosts().enroll({
        headers: chatOnlyHeaders,
        body: {
          installationId: installationIdA,
          hostName: "Linux Dev Box A",
          appVersion: "0.62.0",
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
          appVersion: "0.62.0",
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
          appVersion: "0.62.0",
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

    const registeredB = await accept(
      sessionHosts().register({
        headers: hostBHeaders,
        body: {
          ...registerBodyA,
          installationId: installationIdB,
          hostName: "Linux Dev Box B",
        },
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

    // A stopped (non-revoked) gateway host can reconnect with its per-host credential.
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

    // Deleting Host B via remoteDevices permanently invalidates Host B's credential as well.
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
    await accept(
      remoteDevices.delete({
        headers: sessionHeaders,
        params: { deviceId: deviceB.id },
      }),
      [204],
    );
    expect(
      countPublishedTo(context.mocks, {
        channel: registeredB.body.commandNotifications.channelName,
        topic: computerUseAccessRevokedEvent,
      }),
    ).toBeGreaterThanOrEqual(1);
    await accept(
      sessionHosts().register({
        headers: hostBHeaders,
        body: {
          ...registerBodyA,
          installationId: installationIdB,
          hostName: "Linux Dev Box B",
        },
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
          appVersion: "0.62.0",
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

    await accept(
      remoteDevices.setAccess({
        headers: sessionHeaders,
        params: { deviceId: device.id },
        body: { mode: "for", hours: 1 },
      }),
      [200],
    );
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(1);

    await accept(
      remoteDevices.setAccess({
        headers: sessionHeaders,
        params: { deviceId: device.id },
        body: {
          mode: "until",
          expiresAt: new Date(
            nowDate().getTime() + 2 * 3_600_000,
          ).toISOString(),
        },
      }),
      [200],
    );
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(2);

    await accept(
      remoteDevices.setAccess({
        headers: sessionHeaders,
        params: { deviceId: device.id },
        body: { mode: "always" },
      }),
      [200],
    );
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(3);

    await accept(
      remoteDevices.setAccess({
        headers: sessionHeaders,
        params: { deviceId: device.id },
        body: { mode: "denied" },
      }),
      [200],
    );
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
    await accept(
      remoteDevices.approve({
        headers: sessionHeaders,
        params: { threadId: thread.body.id },
        body: { deviceId: device.id },
      }),
      [200],
    );
    expect(
      countPublishedTo(context.mocks, {
        channel,
        topic: computerUseAccessChangedEvent,
      }),
    ).toBe(5);
  });

  it("enforces macOS Desktop and Linux okou-gateway minimum supported versions independently", async () => {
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
    const gatewayOAuthHeaders = {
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

    // Raising the Desktop floor to 1.6.0 rejects Desktop 1.5.0 while Linux okou-gateway 1.0.0 stays accepted.
    desktopCompatibility.minimumSupportedVersion = "1.6.0";
    gatewayCompatibility.minimumSupportedVersion = "0.61.0";

    signInDesktop(owner);
    const rejectedDesktop = await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: "1.5.0" }),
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
    const gatewayInstallId = randomUUID();
    const enrolledGateway = await accept(
      sessionHosts().enroll({
        headers: gatewayOAuthHeaders,
        body: {
          installationId: gatewayInstallId,
          hostName: "Linux Gateway 1.0",
          appVersion: "1.0.0",
          osVersion: "Linux 6.8.0 (x86_64)",
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [200],
    );
    const gatewayHeaders = {
      authorization: `Bearer ${enrolledGateway.body.hostCredential}`,
    };
    const registeredGateway = await accept(
      sessionHosts().register({
        headers: gatewayHeaders,
        body: {
          installationId: gatewayInstallId,
          hostName: "Linux Gateway 1.0",
          appVersion: "1.0.0",
          osVersion: "Linux 6.8.0 (x86_64)",
          supportedCapabilities: ["directories.list", "directories.pipe"],
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [200],
    );
    await accept(
      sessionHosts().next({
        headers: gatewayHeaders,
        params: { hostId: registeredGateway.body.hostId },
        body: {
          connectionGeneration: registeredGateway.body.connectionGeneration,
          supportedCapabilities: ["directories.list", "directories.pipe"],
        },
      }),
      [200],
    );

    // Conversely, raising only the gateway floor to 1.1.0 rejects Gateway 1.0.0 without blocking Desktop 1.5.0.
    desktopCompatibility.minimumSupportedVersion = "1.5.0";
    gatewayCompatibility.minimumSupportedVersion = "1.1.0";

    const rejectedGateway = await accept(
      sessionHosts().register({
        headers: gatewayHeaders,
        body: {
          installationId: gatewayInstallId,
          hostName: "Linux Gateway 1.0",
          appVersion: "1.0.0",
          osVersion: "Linux 6.8.0 (x86_64)",
          supportedCapabilities: ["directories.list"],
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [426],
    );
    expect(rejectedGateway.body.error.code).toBe("DESKTOP_UPDATE_REQUIRED");

    signInDesktop(owner);
    await accept(
      sessionHosts().register({
        headers: sessionHeaders,
        body: runtimeBody({ appVersion: "1.5.0" }),
      }),
      [200],
    );
  });
});
