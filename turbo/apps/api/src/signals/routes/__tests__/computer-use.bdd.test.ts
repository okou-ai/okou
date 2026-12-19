import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { randomUUID } from "node:crypto";

import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { describe, expect, it, onTestFinished } from "vitest";

import {
  accept,
  testContext,
  type TestContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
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
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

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
) {
  const client = setupApp({ context: testCtx, routes: remoteDevicesRoutes })(
    remoteDevicesContract,
  );
  await accept(
    client.setServiceAccess({
      headers: sessionHeaders(testCtx, actor),
      params: { deviceId },
      body: { service: "mac", action: "allow", expiresIn: "always" },
    }),
    [204],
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
    await publicPlanLifecycle(context, member).update("active");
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
    "computer-use.bdd-018 enforces Remote Devices policy for agent run token host discovery",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });

      const launcher = await createRunLauncher(context, member);
      await publicPlanLifecycle(context, member).update("active");
      await api.startComputerUseHost(member, {
        hostName: "Other Desktop",
        supportedCapabilities: ["apps.list"],
      });
      const notesHost = await api.startComputerUseHost(member, {
        hostName: "Apple Notes Desktop",
        supportedCapabilities: [
          "app.state",
          "node.tunnel.v3",
          "node.v3.presence.v1",
          "node.service.v1",
        ],
      });

      const run = await launcher.launch();

      mockClerkMembership(context, member, "org:member");
      await expect(
        api.listComputerUseHosts({ bearer: run.token }),
      ).resolves.toStrictEqual({ hosts: [] });

      const device = await findDesktopDevice(context, member, notesHost.hostId);
      expect(device).toMatchObject({ accessAllowed: false });
      await setDeviceAccess(context, member, device.id);

      mockClerkMembership(context, member, "org:member");
      const allowedHosts = await api.listComputerUseHosts({
        bearer: run.token,
      });
      expect(allowedHosts.hosts).toStrictEqual([
        expect.objectContaining({
          id: notesHost.hostId,
          displayName: "Apple Notes Desktop",
          supportedCapabilities: [
            "app.state",
            "node.tunnel.v3",
            "node.v3.presence.v1",
            "node.service.v1",
          ],
        }),
      ]);
    },
  );
});
