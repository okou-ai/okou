import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { randomUUID } from "node:crypto";

import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockNow, nowDate } from "../../../lib/time";
import { createBddApi } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { channelsPublishedTo } from "./helpers/realtime-publications";

const context = testContext();

describe("Computer Use host START", () => {
  it("allows only one of two new computers racing for a free member's slot", async () => {
    const bdd = createBddApi(context);
    const owner = bdd.user();
    await bdd.provisionWorkspace(owner);
    const api = createComputerUseBddApi(context);
    const results = await Promise.all([
      api.requestStartComputerUseHost(owner, [200, 403]),
      api.requestStartComputerUseHost(owner, [200, 403]),
    ]);
    expect(
      results
        .map((result) => {
          return result.status;
        })
        .sort(),
    ).toStrictEqual([200, 403]);
    expect((await api.listComputerUseHosts(owner)).hosts).toHaveLength(1);
    await api.startComputerUseHost(bdd.user({ orgId: owner.orgId }));
    await api.startComputerUseHost(bdd.user({ userId: owner.userId }));
  });

  it.each([
    ["pro", 5],
    ["team", 10],
  ] as const)(
    "limits each %s member to %i computers, including offline ones",
    async (tier, limit) => {
      const owner = createBddApi(context).user();
      const api = createComputerUseBddApi(context);
      const plan = publicPlanLifecycle(context, owner, tier);
      await plan.update("active");
      const installationId = randomUUID();
      const first = await api.startComputerUseHost(owner, { installationId });
      await api.stopComputerUseHost(first.connection);
      for (let i = 1; i < limit; i++) {
        await api.startComputerUseHost(owner);
      }
      const denied = await api.requestStartComputerUseHost(owner, [403]);
      expect(denied.body).toMatchObject({
        error: {
          code: "COMPUTER_LIMIT_REACHED",
          message: expect.stringContaining(String(limit)),
        },
      });
      await plan.update("canceled");
      const restart = await api.startComputerUseHost(owner, { installationId });
      expect(restart.hostId).toBe(first.hostId);
      await api.requestStartComputerUseHost(owner, [403]);
      expect((await api.listComputerUseHosts(owner)).hosts).toHaveLength(limit);
    },
  );

  it("computer-use-host-start-002 (1/2) preserves identity on restart, updates metadata and notification, and retains identity after stop", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const createdAt = nowDate().toISOString();
    const bdd = createBddApi(context);
    const api = createComputerUseBddApi(context);
    const owner = bdd.user({ orgRole: "org:member" });
    const installationId = randomUUID();

    const first = await api.startComputerUseHost(owner, {
      installationId,
      hostName: "Initial Desktop",
      appVersion: "1.9.1",
      osVersion: "macOS 14",
      supportedCapabilities: ["apps.list"],
      permissions: { accessibility: false, screenRecording: false },
    });

    mockNow(start + 5000);
    const notificationsBeforeRestart = channelsPublishedTo(
      context.mocks,
      "computerUseHostsChanged",
    ).length;

    const restarted = await api.startComputerUseHost(owner, {
      installationId,
      hostName: "Updated Desktop",
      appVersion: "1.9.2",
      osVersion: "macOS 15",
      supportedCapabilities: ["apps.list", "app.state"],
      permissions: { accessibility: true, screenRecording: false },
    });

    const restartNotifications = channelsPublishedTo(
      context.mocks,
      "computerUseHostsChanged",
    ).slice(notificationsBeforeRestart);

    const listedAfterRestart = await api.listComputerUseHosts(owner);
    const oldHeartbeat = await api.requestComputerUseHeartbeat(
      first.connection,
      [409],
    );
    const newHeartbeat = await api.requestComputerUseHeartbeat(
      restarted.connection,
      [200],
    );

    expect(restarted.hostId).toBe(first.hostId);
    expect(restarted.connectionGeneration).toBeGreaterThan(
      first.connectionGeneration,
    );
    expect(restartNotifications).toStrictEqual([`user:${owner.userId}`]);
    expect(listedAfterRestart.hosts).toHaveLength(1);
    expect(listedAfterRestart.hosts[0]).toMatchObject({
      id: first.hostId,
      hostName: "Updated Desktop",
      displayName: "Updated Desktop",
      appVersion: "1.9.2",
      osVersion: "macOS 15",
      supportedCapabilities: ["apps.list", "app.state"],
      permissions: { accessibility: true, screenRecording: false },
      createdAt,
    });
    expect(oldHeartbeat.status).toBe(409);
    expect(newHeartbeat.status).toBe(200);

    await api.stopComputerUseHost(restarted.connection);

    mockNow(start + 10_000);
    const afterStop = await api.startComputerUseHost(owner, {
      installationId,
      hostName: "Resumed Desktop",
      appVersion: "1.9.3",
      osVersion: "macOS 15.1",
      supportedCapabilities: ["apps.list"],
      permissions: { accessibility: true, screenRecording: true },
    });
    const listedAfterStopRestart = await api.listComputerUseHosts(owner);

    expect(afterStop.hostId).toBe(first.hostId);
    expect(afterStop.connectionGeneration).toBeGreaterThan(
      restarted.connectionGeneration,
    );
    expect(listedAfterStopRestart.hosts[0]).toMatchObject({
      id: first.hostId,
      createdAt,
    });
  });

  it("computer-use-host-start-002 (2/2) isolates installation ownership across users and resolves concurrent starts to one host", async () => {
    const bdd = createBddApi(context);
    const api = createComputerUseBddApi(context);
    const owner = bdd.user({ orgRole: "org:member" });
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const foreign = bdd.user({ orgRole: "org:member" });
    const installationId = randomUUID();

    await publicPlanLifecycle(context, owner).update("active");
    const ownerHost = await api.startComputerUseHost(owner, { installationId });
    const peerHost = await api.startComputerUseHost(peer, { installationId });
    const foreignHost = await api.startComputerUseHost(foreign, {
      installationId,
    });

    expect(peerHost.hostId).not.toBe(ownerHost.hostId);
    expect(foreignHost.hostId).not.toBe(ownerHost.hostId);
    expect(foreignHost.hostId).not.toBe(peerHost.hostId);

    const freshInstallationId = randomUUID();
    const [concurrentA, concurrentB] = await Promise.all([
      api.startComputerUseHost(owner, {
        installationId: freshInstallationId,
        hostName: "Concurrent Desktop A",
      }),
      api.startComputerUseHost(owner, {
        installationId: freshInstallationId,
        hostName: "Concurrent Desktop B",
      }),
    ]);

    expect(concurrentA.hostId).toBe(concurrentB.hostId);

    const heartbeatA = await api.requestComputerUseHeartbeat(
      concurrentA.connection,
      [200, 409],
    );
    const heartbeatB = await api.requestComputerUseHeartbeat(
      concurrentB.connection,
      [200, 409],
    );

    expect([heartbeatA.status, heartbeatB.status].sort()).toStrictEqual([
      200, 409,
    ]);
  });

  it(
    "computer-use-host-start-001 registers normalized metadata only with an organization session",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const api = createComputerUseBddApi(context);
      const prepared = await publicChatActor(context);
      const { actor } = prepared;
      const runs = createRunsApi(context);
      const input = {
        installationId: randomUUID(),
        hostName: "  Release Desktop  ",
        appVersion: "  1.9.3 ",
        osVersion: " macOS 15.1  ",
        supportedCapabilities: [" apps.list ", "apps.list", " app.state "],
        permissions: { accessibility: true, screenRecording: false },
      };

      await api.requestStartComputerUseHost(null, [401], input);
      await api.requestStartComputerUseHost(
        { ...actor, orgId: null },
        [401],
        input,
      );
      const host = await api.startComputerUseHost(actor, input);
      const directory = await api.listComputerUseHosts(actor);
      expect(directory.hosts).toStrictEqual([
        expect.objectContaining({
          id: host.hostId,
          hostName: "Release Desktop",
          appVersion: "1.9.3",
          osVersion: "macOS 15.1",
          supportedCapabilities: ["apps.list", "app.state"],
          permissions: expect.objectContaining(input.permissions),
        }),
      ]);
      await api.stopComputerUseHost(host.connection);

      const { token: pat } = await runs.createCliToken(actor);
      await api.requestStartComputerUseHost({ bearer: pat }, [403], input);

      const sent = await prepared.sendChatRun(actor, {
        model: prepared.model,
        prompt: "Check the host registration rules",
      });
      const execution = await prepared.executionInput(sent.runId);
      const sandbox = await api.requestStartComputerUseHost(
        { bearer: okouTokenFromExecution(execution) },
        [403],
        input,
      );
      expect(sandbox.body).toMatchObject({
        error: {
          code: "FORBIDDEN",
          message: "This endpoint is not available for sandbox tokens",
        },
      });
    },
  );
});
