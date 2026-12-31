import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { createDesktopUpdatePublicApi } from "./helpers/desktop-update-public";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  updateFeatureSwitchesForUser,
  deleteFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import {
  countPublishedTo,
  publishedChannelMessages,
} from "./helpers/realtime-publications";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { randomUUID } from "node:crypto";

import {
  remoteDevicesContract,
  type ComputerUpdateTarget,
} from "@okouai/api-contracts/contracts/remote-devices";
import { describe, expect, it, onTestFinished } from "vitest";

import {
  accept,
  testContext,
  type TestContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, nowDate } from "../../../lib/time";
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

describe("standalone Computer Use host directory", () => {
  it("returns the published Node release from static.okou.io and keeps Desktop available when the Node manifest is invalid", async () => {
    const desktop = createDesktopUpdatePublicApi(context);
    desktop.mockDesktopUpdateManifest(
      desktop.stableManifest("1.27.0", {
        "1.27.0": desktop.darwinArm64Release(
          "1.27.0",
          desktop.okouZipUrl("1.27.0"),
        ),
      }),
    );
    const client = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const headers = sessionHeaders(context, createBddApi(context).user());

    server.use(
      http.get("https://static.okou.io/node-updates/okou/manifest.json", () => {
        return HttpResponse.json({
          schemaVersion: 1,
          version: "1.28.0",
          pubDate: "2026-12-18T00:00:00.000Z",
        });
      }),
    );
    const valid = await accept(client.releases({ headers }), [200]);
    expect(valid.body).toStrictEqual({ desktop: "1.27.0", node: "1.28.0" });

    server.use(
      http.get("https://static.okou.io/node-updates/okou/manifest.json", () => {
        return HttpResponse.json({
          schemaVersion: 1,
          version: "1.28.0-beta.1",
          pubDate: "2026-12-18T00:00:00.000Z",
        });
      }),
    );
    const invalid = await accept(client.releases({ headers }), [200]);
    expect(invalid.body).toStrictEqual({ desktop: "1.27.0", node: null });
  });

  it("sends an update only to the owner's current, online, update-capable installation", async () => {
    const bdd = createBddApi(context);
    const api = createComputerUseBddApi(context);
    const owner = bdd.user({ orgRole: "org:member" });
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    await publicPlanLifecycle(context, owner).update("active");
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    const host = await api.startComputerUseHost(owner, {
      appVersion: "1.27.0",
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
        "node.update.v1",
      ],
    });
    const withoutUpdater = await api.startComputerUseHost(owner, {
      appVersion: "1.27.0",
    });
    expect(
      (await findDesktopDevice(context, owner, host.hostId)).software,
    ).toStrictEqual({
      product: "desktop",
      version: "1.27.0",
      supportsRemoteUpdate: true,
    });
    const client = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const request = (
      actor: ApiTestUser,
      deviceId: string,
      currentVersion = "1.27.0",
    ) => {
      return client.update({
        headers: sessionHeaders(context, actor),
        params: { deviceId },
        body: { currentVersion },
      });
    };
    await accept(request(peer, host.hostId), [404]);
    await accept(request(owner, withoutUpdater.hostId), [409]);
    await accept(request(owner, host.hostId, "1.26.0"), [409]);
    await accept(request(owner, host.hostId), [202]);
    await api.stopComputerUseHost(host.connection);
    await accept(request(owner, host.hostId), [409]);
    expect(
      countPublishedTo(context.mocks, {
        channel: host.v3Channel,
        topic: "updateRequested",
      }),
    ).toBe(1);
  });

  it("sends one update per eligible owned device and reports only confirmed publications", async () => {
    const bdd = createBddApi(context);
    const api = createComputerUseBddApi(context);
    const owner = {
      ...bdd.user({ orgRole: "org:member" }),
      orgId: `org_${randomUUID()}`,
    };
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    await publicPlanLifecycle(context, owner).update("active");
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: owner.userId }],
    });
    const options = {
      appVersion: "1.27.0",
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
        "node.update.v1",
      ],
    };
    const first = await api.startComputerUseHost(owner, options);
    const second = await api.startComputerUseHost(owner, {
      ...options,
      appVersion: "1.28.0",
    });
    const stale = await api.startComputerUseHost(owner, options);
    const offline = await api.startComputerUseHost(owner, options);
    await api.stopComputerUseHost(offline.connection);
    const manual = await api.startComputerUseHost(owner, {
      appVersion: "1.27.0",
    });
    const other = await api.startComputerUseHost(peer, options);
    const client = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const request = (devices: ComputerUpdateTarget[]) => {
      return client.updateMany({
        headers: sessionHeaders(context, owner),
        body: { devices },
      });
    };
    const target = { deviceId: first.hostId, currentVersion: "1.27.0" };
    await accept(request([target]), [404]);
    onTestFinished(async () => {
      await deleteFeatureSwitchesForUser(context, owner);
    });
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.WorkspaceMode]: true,
    });
    await accept(request([]), [400]);
    await accept(
      request([target, { ...target, deviceId: first.hostId.toUpperCase() }]),
      [400],
    );
    const result = await accept(
      request([
        target,
        { deviceId: second.hostId, currentVersion: "1.28.0" },
        { deviceId: stale.hostId, currentVersion: "1.26.0" },
        { ...target, deviceId: offline.hostId },
        { ...target, deviceId: manual.hostId },
        { ...target, deviceId: other.hostId },
      ]),
      [200],
    );
    expect([...result.body.sent].sort()).toStrictEqual(
      [first.hostId, second.hostId].sort(),
    );
    expect(
      publishedChannelMessages(context.mocks, "updateRequested")
        .map(({ channel }) => {
          return channel;
        })
        .sort(),
    ).toStrictEqual([first.v3Channel, second.v3Channel].sort());
    context.mocks.ably.publish.mockRejectedValueOnce(
      new Error("Delivery unavailable"),
    );
    const unconfirmed = await accept(
      request([{ ...target, deviceId: stale.hostId }]),
      [200],
    );
    expect(unconfirmed.body.sent).toStrictEqual([]);
  });

  it("computer-use-host-directory-002 returns the complete ordered active, unsupported and stopped-installation directory without foreign hosts", async () => {
    const start = Date.parse("2026-02-01T12:00:00.000Z");
    mockNow(start);
    const bdd = createBddApi(context);
    const api = createComputerUseBddApi(context);
    const member = bdd.user({ orgRole: "org:member" });
    const peer = bdd.user({ orgId: member.orgId, orgRole: "org:member" });
    const foreign = bdd.user({ orgRole: "org:member" });

    await publicPlanLifecycle(context, member).update("active");
    const unsupported = await api.startComputerUseHost(member, {
      hostName: "Unsupported Desktop",
      supportedCapabilities: [],
    });

    mockNow(start + 1000);
    const stopped = await api.startComputerUseHost(member, {
      hostName: "Stopped Desktop",
    });
    await api.stopComputerUseHost(stopped.connection);

    mockNow(start + 2000);
    const currentCreatedAt = nowDate().toISOString();
    const currentOptions = {
      hostName: "Current Desktop",
      appVersion: "1.9.1",
      osVersion: "macOS 15",
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
      ],
      permissions: { accessibility: true, screenRecording: false },
    };
    const current = await api.startComputerUseHost(member, {
      ...currentOptions,
      hostName: "Original Desktop",
    });

    await api.startComputerUseHost(peer, { hostName: "Peer Desktop" });
    await api.startComputerUseHost(foreign, { hostName: "Foreign Desktop" });

    mockNow(start + 120_000);
    const currentLastSeenAt = nowDate().toISOString();
    await api.syncComputerUseHostState(current.connection, currentOptions);

    const publishedBeforeRead = context.mocks.ably.publish.mock.calls.length;
    const controlBeforeRead = context.mocks.runnerControl.mock.calls.length;

    const directory = await api.listComputerUseHosts(member);

    expect(
      directory.hosts.map((host) => {
        return { id: host.id, status: host.status };
      }),
    ).toStrictEqual([
      { id: current.hostId, status: "online" },
      { id: stopped.hostId, status: "offline" },
      { id: unsupported.hostId, status: "offline" },
    ]);
    expect(directory.hosts[0]).toStrictEqual({
      id: current.hostId,
      hostName: "Current Desktop",
      displayName: "Current Desktop",
      appVersion: "1.9.1",
      osVersion: "macOS 15",
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.v3.presence.v1",
        "node.service.v1",
      ],
      permissions: {
        accessibility: true,
        screenRecording: false,
        automation: {
          chrome: { status: "unknown", updatedAt: null, reason: null },
          safari: { status: "unknown", updatedAt: null, reason: null },
        },
      },
      status: "online",
      lastSeenAt: currentLastSeenAt,
      createdAt: currentCreatedAt,
    });
    expect(
      context.mocks.ably.publish.mock.calls.slice(publishedBeforeRead),
    ).toStrictEqual([]);
    expect(
      context.mocks.runnerControl.mock.calls.slice(controlBeforeRead),
    ).toStrictEqual([]);
  });

  it(
    "computer-use-host-directory-003 enforces Remote Devices policy for claimed Agent host discovery after a host stops",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bdd = createBddApi(context);
      const runs = createRunsApi(context);
      const chat = createChatFilesBddApi(context);
      const api = createComputerUseBddApi(context);
      const member = bdd.user({ orgRole: "org:member" });

      bdd.acceptStorageWrites();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-issued-credential-key");
      const [, runnerGroup] = await Promise.all([
        deliverOrganizationCreated(context, member),
        runs.configureRunnerGroup(),
      ]);

      await publicPlanLifecycle(context, member).update("active");
      await api.startComputerUseHost(member, {
        hostName: "Other Online Desktop",
      });
      const boundHost = await api.startComputerUseHost(member, {
        hostName: "Bound Offline Desktop",
      });

      const sent = await chat.requestSendEvent(
        member,
        {
          prompt: "Discover my authorized desktop",
          model: null,
          clientEventId: randomUUID(),
        },
        [201],
      );
      if (sent.status !== 201) {
        throw new Error("Expected an accepted chat send");
      }
      const dispatch = runs.receivedDispatches(runnerGroup).at(-1);
      const agentToken =
        dispatch?.executionContext.platformEnvironment.OKOU_TOKEN;
      if (!dispatch || !agentToken) {
        throw new Error("Expected a dispatched Run with OKOU_TOKEN");
      }
      const runId = dispatch.executionContext.runId;
      const sandboxToken = dispatch.executionContext.sandboxToken;
      onTestFinished(async () => {
        await runs.requestCancelRun(member, runId, [200, 404]);
        await createWebhookCallbackApi(context).requestAgentComplete(
          { runId, exitCode: 1, error: "Run cancelled" },
          { authorization: `Bearer ${sandboxToken}` },
          [200, 400],
        );
      });

      await api.stopComputerUseHost(boundHost.connection);

      mockClerkMembership(context, member, "org:member");
      await expect(
        api.listComputerUseHosts({ bearer: agentToken }),
      ).resolves.toStrictEqual({ hosts: [] });

      const device = await findDesktopDevice(context, member, boundHost.hostId);
      expect(device).toMatchObject({ accessAllowed: false });
      const client = setupApp({ context, routes: remoteDevicesRoutes })(
        remoteDevicesContract,
      );
      await accept(
        client.setServiceAccess({
          headers: sessionHeaders(context, member),
          params: { deviceId: boundHost.hostId },
          body: {
            service: "mac",
            action: "approve",
            threadId: sent.body.threadId,
          },
        }),
        [204],
      );

      mockClerkMembership(context, member, "org:member");
      const allowedDirectory = await api.listComputerUseHosts({
        bearer: agentToken,
      });
      expect(allowedDirectory.hosts).toStrictEqual([
        expect.objectContaining({
          id: boundHost.hostId,
          displayName: "Bound Offline Desktop",
          status: "offline",
        }),
      ]);
      expect(JSON.stringify(allowedDirectory)).not.toContain(
        "Other Online Desktop",
      );
    },
  );
  it("isolates Node grants and keeps a custom name across automatic registration", async () => {
    const owner = createBddApi(context).user({ orgRole: "org:member" });
    const api = createComputerUseBddApi(context);
    const installationId = randomUUID();
    await publicPlanLifecycle(context, owner).update("active");
    const first = await api.startComputerUseHost(owner, {
      installationId,
      hostName: "Studio",
    });
    const second = await api.startComputerUseHost(owner, {
      installationId: randomUUID(),
      hostName: "Studio",
    });
    const client = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const headers = sessionHeaders(context, owner);
    const params = { deviceId: first.hostId };
    await expect(
      findDesktopDevice(context, owner, first.hostId),
    ).resolves.toMatchObject({
      id: first.hostId,
      accessAllowed: false,
      accessExpiresAt: null,
    });
    await accept(
      client.rename({
        headers,
        params,
        body: { displayName: "Recording room" },
      }),
      [200],
    );
    await setDeviceAccess(context, owner, first.hostId);
    const again = await api.startComputerUseHost(owner, {
      installationId,
      hostName: "Studio",
    });
    expect(again.hostId).toBe(first.hostId);
    await expect(
      findDesktopDevice(context, owner, again.hostId),
    ).resolves.toMatchObject({
      id: first.hostId,
      displayName: "Recording room",
      services: expect.arrayContaining([
        expect.objectContaining({ service: "fs", action: "allow" }),
      ]),
    });
    await expect(
      findDesktopDevice(context, owner, second.hostId),
    ).resolves.toMatchObject({ id: second.hostId, accessAllowed: false });
  });
});
