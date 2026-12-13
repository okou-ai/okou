import { randomUUID } from "node:crypto";

import {
  remoteDevicesContract,
  type RemoteDeviceAccess,
} from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it, onTestFinished } from "vitest";

import {
  accept,
  testContext,
  type TestContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { mockClerkMembership } from "./helpers/api-bdd-clerk";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

function requireOrgId(actor: ApiTestUser): string {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  return actor.orgId;
}

async function disableRemoteDevices(
  testCtx: TestContext,
  actor: ApiTestUser,
): Promise<void> {
  await updateFeatureSwitchesForUser(
    testCtx,
    {
      userId: actor.userId,
      orgId: requireOrgId(actor),
      orgRole: actor.orgRole,
    },
    { [FeatureSwitchKey.RemoteDevices]: false },
  );
}

function extractAuthorizationToken(
  authorizationUrl: string,
  expectedOrigin?: string,
): string {
  const parsed = new URL(authorizationUrl);
  if (expectedOrigin !== undefined) {
    expect(parsed.origin).toBe(expectedOrigin);
  }
  const prefix = "/computer-use/authorize/";
  expect(parsed.pathname.startsWith(prefix)).toBeTruthy();
  const token = decodeURIComponent(parsed.pathname.slice(prefix.length));
  expect(token.length).toBeGreaterThan(0);
  return token;
}

function sessionHeaders(testCtx: TestContext, actor: ApiTestUser) {
  createRouteMocks(testCtx).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function findDesktopDevice(
  testCtx: TestContext,
  actor: ApiTestUser,
  hostId: string,
) {
  const client = setupApp({ context: testCtx, routes: remoteDevicesRoutes })(
    remoteDevicesContract,
  );
  const response = await accept(
    client.list({ headers: sessionHeaders(testCtx, actor) }),
    [200],
  );
  const device = response.body.devices.find((candidate) => {
    return candidate.connections.some((channel) => {
      return channel.kind === "desktop" && channel.id === hostId;
    });
  });
  if (!device) {
    throw new Error(`Expected remote device for desktop host ${hostId}`);
  }
  return device;
}

async function setDeviceAccess(
  testCtx: TestContext,
  actor: ApiTestUser,
  deviceId: string,
  body: RemoteDeviceAccess,
) {
  const client = setupApp({ context: testCtx, routes: remoteDevicesRoutes })(
    remoteDevicesContract,
  );
  await accept(
    client.setAccess({
      headers: sessionHeaders(testCtx, actor),
      params: { deviceId },
      body,
    }),
    [200],
  );
}

async function createRunLauncher(testCtx: TestContext, actor: ApiTestUser) {
  const bdd = createBddApi(testCtx);
  const runs = createRunsApi(testCtx);
  const chat = createChatFilesBddApi(testCtx);
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-issued-credential-key");

  const [, runnerGroup] = await Promise.all([
    deliverOrganizationCreated(testCtx, actor),
    runs.configureRunnerGroup(),
  ]);

  let activeRun:
    | {
        readonly runId: string;
        readonly sandboxToken: string;
        readonly issuedAt: number;
      }
    | undefined;

  async function cancelActiveRun(restoreRealClock = false): Promise<void> {
    if (!activeRun) {
      if (restoreRealClock) {
        clearMockNow();
      }
      return;
    }
    const toCancel = activeRun;
    activeRun = undefined;
    const savedNow = now();
    mockNow(toCancel.issuedAt);
    await runs.requestCancelRun(actor, toCancel.runId, [200, 404]);
    await createWebhookCallbackApi(testCtx).requestAgentComplete(
      { runId: toCancel.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${toCancel.sandboxToken}` },
      [200, 400],
    );
    await flushWaitUntilForTest();
    if (restoreRealClock) {
      clearMockNow();
    } else {
      mockNow(savedNow);
    }
  }

  onTestFinished(async () => {
    await cancelActiveRun(true);
  });

  return {
    async launch(hostId?: string) {
      await cancelActiveRun();
      const before = runs.receivedDispatches(runnerGroup).length;
      const sent = await chat.requestSendEvent(
        actor,
        {
          prompt: "Use my desktop",
          model: null,
          clientEventId: randomUUID(),
          computerUseHostId: hostId ?? null,
        },
        [201],
      );
      if (sent.status !== 201) {
        throw new Error("Expected an accepted chat send");
      }
      await flushWaitUntilForTest();
      const dispatches = runs.receivedDispatches(runnerGroup);
      const dispatch = dispatches.at(-1);
      const token = dispatch?.executionContext.platformEnvironment.OKOU_TOKEN;
      if (dispatches.length <= before || !dispatch || !token) {
        throw new Error("Expected a dispatched Run with OKOU_TOKEN");
      }
      activeRun = {
        runId: dispatch.executionContext.runId,
        sandboxToken: dispatch.executionContext.sandboxToken,
        issuedAt: now(),
      };
      return {
        token,
        runId: dispatch.executionContext.runId,
        threadId: sent.body.threadId,
        sandboxToken: dispatch.executionContext.sandboxToken,
      };
    },
  };
}

describe("desktop computer-use runtime", () => {
  it("computer-use.bdd-017 keeps an installation's host stable across stop and restart", async () => {
    const api = createComputerUseBddApi(context);
    const member = createBddApi(context).user({ orgRole: "org:member" });
    const installationId = randomUUID();
    const host = await api.startComputerUseHost(member, {
      installationId,
      hostName: "Studio Mac",
    });

    await api.stopComputerUseHost(host.connection);
    const heartbeat = await api.requestComputerUseHeartbeat(
      host.connection,
      [409],
    );
    const stopped = await api.listComputerUseHosts(member);
    const restarted = await api.startComputerUseHost(member, {
      installationId,
      hostName: "Renamed Studio Mac",
    });
    const relisted = await api.listComputerUseHosts(member);

    expect(heartbeat.body).toMatchObject({
      error: {
        message: "Computer-use host connection is no longer authorized",
      },
    });
    expect(stopped.hosts).toStrictEqual([
      expect.objectContaining({ id: host.hostId, status: "offline" }),
    ]);
    expect(restarted.hostId).toBe(host.hostId);
    expect(restarted.connectionGeneration).toBeGreaterThan(
      host.connectionGeneration,
    );
    expect(relisted.hosts).toStrictEqual([
      expect.objectContaining({
        id: host.hostId,
        status: "online",
        displayName: "Renamed Studio Mac",
      }),
    ]);
  });

  it("computer-use.bdd-016 keeps multiple active hosts and lets a stale heartbeat recover", async () => {
    const api = createComputerUseBddApi(context);
    const member = createBddApi(context).user({ orgRole: "org:member" });
    const startedAt = now();
    mockNow(startedAt);
    const office = await api.startComputerUseHost(member, {
      hostName: "Office Mac",
    });
    const firstHeartbeat = await api.heartbeatComputerUseHost(
      office.connection,
      { hostName: "Office Mac" },
    );
    mockNow(startedAt + 120_000);
    const studio = await api.startComputerUseHost(member, {
      hostName: "Studio Mac",
    });

    const recoveredHeartbeat = await api.heartbeatComputerUseHost(
      office.connection,
      { hostName: "Office Mac" },
    );
    const listing = await api.listComputerUseHosts(member);
    const stopped = await api.stopComputerUseHost(studio.connection);
    const recovered = await api.startComputerUseHost(member, {
      hostName: "Recovered Desktop",
    });

    expect(firstHeartbeat).toStrictEqual({
      ok: true,
      hostId: office.hostId,
      hasPendingCommands: false,
    });
    expect(recoveredHeartbeat).toStrictEqual({
      ok: true,
      hostId: office.hostId,
      hasPendingCommands: false,
    });
    expect(studio.hostId).not.toBe(office.hostId);
    expect(listing.hosts).toHaveLength(2);
    expect(listing.hosts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: office.hostId,
          status: "online",
          displayName: "Office Mac",
        }),
        expect.objectContaining({
          id: studio.hostId,
          status: "online",
          displayName: "Studio Mac",
        }),
      ]),
    );
    expect(stopped).toStrictEqual({ ok: true, hostId: studio.hostId });
    expect(recovered.hostId).not.toBe(studio.hostId);
  });

  it(
    "computer-use.bdd-001 creates a delegated authorization link, keeps its host directory fresh across heartbeat and stop, and hides legacy links under remoteDevices",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("APP_URL", "https://app.okou.ai");
      const bdd = createBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      const memberOrgId = requireOrgId(member);
      await disableRemoteDevices(context, member);

      const host = await api.startComputerUseHost(member, {
        hostName: "Studio Mac",
      });
      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      const created = await api.createComputerUseAuthorizationRequest({
        bearer: run.token,
      });
      expect(created.source).toBe("chat");
      const requestToken = extractAuthorizationToken(
        created.authorizationUrl,
        "https://app.okou.ai",
      );

      const initialDirectory = await api.listComputerUseHosts(member);
      const beforeApply = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(beforeApply).toMatchObject({
        source: "chat",
        chatThreadId: run.threadId,
        completedAt: null,
        computerUseHostId: null,
        hosts: initialDirectory.hosts,
      });

      const applied = await api.applyComputerUseAuthorizationRequest(
        member,
        requestToken,
        host.hostId,
      );
      expect(applied).toStrictEqual({
        ok: true,
        source: "chat",
        computerUseHostId: host.hostId,
      });

      const afterApply = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(afterApply.completedAt).not.toBeNull();
      expect(afterApply.computerUseHostId).toBeNull();

      await api.heartbeatComputerUseHost(host.connection, {
        hostName: "Renamed Studio Mac",
        supportedCapabilities: ["apps.list"],
        permissions: { accessibility: false, screenRecording: true },
      });
      const refreshedDirectory = await api.listComputerUseHosts(member);
      const afterHeartbeat = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(afterHeartbeat.completedAt).toBe(afterApply.completedAt);
      expect(afterHeartbeat.hosts).toStrictEqual(refreshedDirectory.hosts);
      expect(afterHeartbeat.hosts).toStrictEqual([
        expect.objectContaining({
          id: host.hostId,
          displayName: "Renamed Studio Mac",
          supportedCapabilities: ["apps.list"],
          permissions: expect.objectContaining({ accessibility: false }),
          status: "online",
        }),
      ]);

      await api.stopComputerUseHost(host.connection);
      const stoppedDirectory = await api.listComputerUseHosts(member);
      expect(stoppedDirectory.hosts).toStrictEqual([
        expect.objectContaining({ id: host.hostId, status: "offline" }),
      ]);
      const afterStop = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(afterStop).toStrictEqual({ ...afterHeartbeat, hosts: [] });

      await updateFeatureSwitchesForUser(
        context,
        { userId: member.userId, orgId: memberOrgId, orgRole: member.orgRole },
        { [FeatureSwitchKey.RemoteDevices]: true },
      );
      mockClerkMembership(context, member, "org:member");
      // #51984: device mode guides the Run to Remote Devices instead.
      const createDisabled =
        await api.requestCreateComputerUseAuthorizationRequest(
          { bearer: run.token },
          [409],
        );
      expect(createDisabled.body).toStrictEqual({
        error: {
          message:
            "Find the Desktop connection with okou remote list --json. If access is needed, use okou remote request-access <connection-id> --reason <purpose>. Pass the Desktop connection ID as --connection-id to okou remote commands. If the current Run lacks computer-use:write, start a new Run.",
          code: "REMOTE_DEVICE_ACCESS_REQUIRED",
        },
      });
      const applyDisabled =
        await api.requestApplyComputerUseAuthorizationRequest(
          member,
          requestToken,
          host.hostId,
          [404],
        );
      expect(applyDisabled.body).toStrictEqual({
        error: {
          message: "Computer Use authorization request not found",
          code: "NOT_FOUND",
        },
      });
    },
  );

  it(
    "computer-use.bdd-002 denies authorization tokens to another user in the same org without changing their owner's state",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const chat = createChatFilesBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      const peer = bdd.user({ orgId: member.orgId, orgRole: "org:member" });
      await disableRemoteDevices(context, member);
      await disableRemoteDevices(context, peer);

      const host = await api.startComputerUseHost(member, {
        hostName: "Owner Desktop",
      });
      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      const created = await api.createComputerUseAuthorizationRequest({
        bearer: run.token,
      });
      const requestToken = extractAuthorizationToken(created.authorizationUrl);

      const requestBefore = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      const metadataBefore = await chat.readThreadMetadata(
        member,
        run.threadId,
      );
      const eventsBefore = await chat.requestThreadEvents(member, {}, [200]);

      const peerRead = await api.requestReadComputerUseAuthorizationRequest(
        peer,
        requestToken,
        [404],
      );
      expect(peerRead.body).toStrictEqual({
        error: {
          message: "Computer Use authorization request not found",
          code: "NOT_FOUND",
        },
      });

      const peerApply = await api.requestApplyComputerUseAuthorizationRequest(
        peer,
        requestToken,
        host.hostId,
        [404],
      );
      expect(peerApply.body).toStrictEqual({
        error: {
          message: "Computer Use authorization request not found",
          code: "NOT_FOUND",
        },
      });

      await expect(
        api.readComputerUseAuthorizationRequest(member, requestToken),
      ).resolves.toStrictEqual(requestBefore);
      await expect(
        chat.readThreadMetadata(member, run.threadId),
      ).resolves.toStrictEqual(metadataBefore);
      const eventsAfter = await chat.requestThreadEvents(member, {}, [200]);
      expect(eventsAfter.body).toStrictEqual(eventsBefore.body);
    },
  );

  it(
    "computer-use.bdd-003 denies authorization tokens to the same user in another org without changing their owner's state",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const chat = createChatFilesBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      const sameUserOtherOrg = bdd.user({
        userId: member.userId,
        orgRole: "org:member",
      });
      await disableRemoteDevices(context, member);
      await disableRemoteDevices(context, sameUserOtherOrg);

      const host = await api.startComputerUseHost(member, {
        hostName: "Owner Org Desktop",
      });
      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      const created = await api.createComputerUseAuthorizationRequest({
        bearer: run.token,
      });
      const requestToken = extractAuthorizationToken(created.authorizationUrl);

      const requestBefore = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      const metadataBefore = await chat.readThreadMetadata(
        member,
        run.threadId,
      );
      const eventsBefore = await chat.requestThreadEvents(member, {}, [200]);

      const foreignRead = await api.requestReadComputerUseAuthorizationRequest(
        sameUserOtherOrg,
        requestToken,
        [404],
      );
      expect(foreignRead.body).toStrictEqual({
        error: {
          message: "Computer Use authorization request not found",
          code: "NOT_FOUND",
        },
      });

      const foreignApply =
        await api.requestApplyComputerUseAuthorizationRequest(
          sameUserOtherOrg,
          requestToken,
          host.hostId,
          [404],
        );
      expect(foreignApply.body).toStrictEqual({
        error: {
          message: "Computer Use authorization request not found",
          code: "NOT_FOUND",
        },
      });

      await expect(
        api.readComputerUseAuthorizationRequest(member, requestToken),
      ).resolves.toStrictEqual(requestBefore);
      await expect(
        chat.readThreadMetadata(member, run.threadId),
      ).resolves.toStrictEqual(metadataBefore);
      const eventsAfter = await chat.requestThreadEvents(member, {}, [200]);
      expect(eventsAfter.body).toStrictEqual(eventsBefore.body);
    },
  );

  it(
    "computer-use.bdd-004 rejects an online host owned by another user in the same org without completing authorization",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const chat = createChatFilesBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      const peer = bdd.user({ orgId: member.orgId, orgRole: "org:member" });
      await disableRemoteDevices(context, member);

      const peerHost = await api.startComputerUseHost(peer, {
        hostName: "Peer Online Desktop",
      });
      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      const created = await api.createComputerUseAuthorizationRequest({
        bearer: run.token,
      });
      const requestToken = extractAuthorizationToken(created.authorizationUrl);

      const requestBefore = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(requestBefore).toMatchObject({
        completedAt: null,
        computerUseHostId: null,
        hosts: [],
      });
      const metadataBefore = await chat.readThreadMetadata(
        member,
        run.threadId,
      );
      const eventsBefore = await chat.requestThreadEvents(member, {}, [200]);

      const rejected = await api.requestApplyComputerUseAuthorizationRequest(
        member,
        requestToken,
        peerHost.hostId,
        [404],
      );
      expect(rejected.body).toStrictEqual({
        error: {
          message: "Computer-use host not found",
          code: "NOT_FOUND",
        },
      });

      await expect(
        api.readComputerUseAuthorizationRequest(member, requestToken),
      ).resolves.toStrictEqual(requestBefore);
      await expect(
        chat.readThreadMetadata(member, run.threadId),
      ).resolves.toStrictEqual(metadataBefore);
      const eventsAfter = await chat.requestThreadEvents(member, {}, [200]);
      expect(eventsAfter.body).toStrictEqual(eventsBefore.body);
    },
  );

  it(
    "computer-use.bdd-006 expires a pending authorization at the inclusive one-hour boundary",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.parse("2026-02-01T12:00:00.000Z");
      mockNow(start);
      const bdd = createBddApi(context);
      const chat = createChatFilesBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      await disableRemoteDevices(context, member);

      const host = await api.startComputerUseHost(member, {
        hostName: "Expiry Desktop",
      });
      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      const createdAtMs = start + 1000;
      const expiryMs = createdAtMs + 60 * 60 * 1000;
      mockNow(createdAtMs);
      mockClerkMembership(context, member, "org:member");
      const created = await api.createComputerUseAuthorizationRequest({
        bearer: run.token,
      });
      expect(created.expiresAt).toBe(new Date(expiryMs).toISOString());
      const requestToken = extractAuthorizationToken(created.authorizationUrl);

      const metadataBefore = await chat.readThreadMetadata(
        member,
        run.threadId,
      );
      const eventsBefore = await chat.requestThreadEvents(member, {}, [200]);

      mockNow(expiryMs - 1);
      await api.heartbeatComputerUseHost(host.connection, {
        hostName: "Expiry Desktop",
      });
      const beforeExpiry = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(beforeExpiry).toMatchObject({
        completedAt: null,
        computerUseHostId: null,
        hosts: [expect.objectContaining({ id: host.hostId })],
      });

      mockNow(expiryMs);
      const expiredRead = await api.requestReadComputerUseAuthorizationRequest(
        member,
        requestToken,
        [410],
      );
      expect(expiredRead.body).toMatchObject({ error: { code: "GONE" } });

      const expiredApply =
        await api.requestApplyComputerUseAuthorizationRequest(
          member,
          requestToken,
          host.hostId,
          [410],
        );
      expect(expiredApply.body).toMatchObject({ error: { code: "GONE" } });

      await expect(
        chat.readThreadMetadata(member, run.threadId),
      ).resolves.toStrictEqual(metadataBefore);
      const eventsAfter = await chat.requestThreadEvents(member, {}, [200]);
      expect(eventsAfter.body).toStrictEqual(eventsBefore.body);
    },
  );

  it(
    "computer-use.bdd-010 only exposes online hosts for delegated authorization requests",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.parse("2026-02-01T12:00:00.000Z");
      mockNow(start);
      const bdd = createBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      const memberOrgId = requireOrgId(member);
      await disableRemoteDevices(context, member);

      const staleHost = await api.startComputerUseHost(member, {
        hostName: "Stale Desktop",
      });

      mockNow(start + 1000);
      const stoppedHost = await api.startComputerUseHost(member, {
        hostName: "Stopped Desktop",
      });
      await api.stopComputerUseHost(stoppedHost.connection);

      mockNow(start + 120_000);
      const onlineHost = await api.startComputerUseHost(member, {
        hostName: "Online Desktop",
      });

      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      const created = await api.createComputerUseAuthorizationRequest({
        bearer: run.token,
      });
      const requestToken = extractAuthorizationToken(created.authorizationUrl);

      const readable = await api.readComputerUseAuthorizationRequest(
        member,
        requestToken,
      );
      expect(readable.hosts).toStrictEqual([
        expect.objectContaining({ id: onlineHost.hostId, status: "online" }),
      ]);

      const staleApply = await api.requestApplyComputerUseAuthorizationRequest(
        member,
        requestToken,
        staleHost.hostId,
        [404],
      );
      expect(staleApply.body).toStrictEqual({
        error: { message: "Computer-use host not found", code: "NOT_FOUND" },
      });

      const stoppedApply =
        await api.requestApplyComputerUseAuthorizationRequest(
          member,
          requestToken,
          stoppedHost.hostId,
          [404],
        );
      expect(stoppedApply.body).toStrictEqual({
        error: { message: "Computer-use host not found", code: "NOT_FOUND" },
      });

      const onlineApply = await api.applyComputerUseAuthorizationRequest(
        member,
        requestToken,
        onlineHost.hostId,
      );
      expect(onlineApply).toStrictEqual({
        ok: true,
        source: "chat",
        computerUseHostId: onlineHost.hostId,
      });

      await updateFeatureSwitchesForUser(
        context,
        { userId: member.userId, orgId: memberOrgId, orgRole: member.orgRole },
        { [FeatureSwitchKey.RemoteDevices]: true },
      );
      mockClerkMembership(context, member, "org:member");
      // #51984: device mode guides the Run to Remote Devices instead.
      const createDisabled =
        await api.requestCreateComputerUseAuthorizationRequest(
          { bearer: run.token },
          [409],
        );
      expect(createDisabled.body).toStrictEqual({
        error: {
          message:
            "Find the Desktop connection with okou remote list --json. If access is needed, use okou remote request-access <connection-id> --reason <purpose>. Pass the Desktop connection ID as --connection-id to okou remote commands. If the current Run lacks computer-use:write, start a new Run.",
          code: "REMOTE_DEVICE_ACCESS_REQUIRED",
        },
      });
    },
  );

  it(
    "computer-use.bdd-018 enforces Remote Devices policy for agent run token host discovery",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });
      const memberOrgId = requireOrgId(member);
      await updateFeatureSwitchesForUser(
        context,
        { userId: member.userId, orgId: memberOrgId, orgRole: member.orgRole },
        { [FeatureSwitchKey.RemoteDevices]: true },
      );

      await api.startComputerUseHost(member, {
        hostName: "Other Desktop",
        supportedCapabilities: ["apps.list"],
      });
      const notesHost = await api.startComputerUseHost(member, {
        hostName: "Apple Notes Desktop",
        supportedCapabilities: ["app.state"],
      });

      const launcher = await createRunLauncher(context, member);
      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      await expect(
        api.listComputerUseHosts({ bearer: run.token }),
      ).resolves.toStrictEqual({ hosts: [] });

      const device = await findDesktopDevice(context, member, notesHost.hostId);
      expect(device).toMatchObject({ accessAllowed: false });
      await setDeviceAccess(context, member, device.id, { mode: "always" });

      mockClerkMembership(context, member, "org:member");
      const allowedHosts = await api.listComputerUseHosts({
        bearer: run.token,
      });
      expect(allowedHosts.hosts).toStrictEqual([
        expect.objectContaining({
          id: notesHost.hostId,
          displayName: "Apple Notes Desktop",
          supportedCapabilities: ["app.state"],
        }),
      ]);
    },
  );
});
