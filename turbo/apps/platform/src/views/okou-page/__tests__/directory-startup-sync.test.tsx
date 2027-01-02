import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { connectorSyncContract } from "@okouai/api-contracts/contracts/connector-sync";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/contracts/remote-device-sync";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { syncFrontierContract } from "@okouai/api-contracts/contracts/sync-frontier";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import { artifactSnapshot } from "../../../mocks/artifact-snapshot.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

function registerSyncCounters(
  runtime: ReturnType<typeof testContext>,
  options: { readonly upToDate?: boolean } = {},
) {
  const counts = {
    frontier: 0,
    agentHosts: 0,
    artifacts: 0,
    connectors: 0,
    devices: 0,
    chatThreadEvents: 0,
    projectEvents: 0,
  };
  let lastFrontierQuery: Record<string, number | undefined> = {};

  runtime.mocks.api(syncFrontierContract.read, ({ query, respond }) => {
    counts.frontier += 1;
    lastFrontierQuery = { ...query };
    const stream = (since: number | undefined) => {
      if (options.upToDate && since !== undefined) {
        return { action: "upToDate" as const, headSeq: since };
      }
      if (since === undefined) {
        return {
          action: "snapshot" as const,
          headSeq: 1,
          url: null,
          hasTail: true,
        };
      }
      return { action: "delta" as const, headSeq: since + 1 };
    };
    const base = artifactSnapshot([]);
    return respond(200, {
      userId: base.userId,
      orgId: base.orgId,
      chatThreads: stream(query.chatThreads),
      projects: stream(query.projects),
      artifacts: stream(query.artifacts),
      artifactFavorites: stream(query.artifactFavorites),
      connectorAccounts: stream(query.connectorAccounts),
      connectorPermissions: stream(query.connectorPermissions),
      devices: stream(query.devices),
    });
  });

  runtime.mocks.api(remoteDevicesContract.agentHosts, ({ respond }) => {
    counts.agentHosts += 1;
    return respond(200, {
      throughSeq: 1,
      reset: true,
      more: false,
      upserts: [],
      deletes: [],
    });
  });
  runtime.mocks.api(remoteDeviceSyncContract.read, ({ query, respond }) => {
    counts.devices += 1;
    const base = artifactSnapshot([]);
    return respond(200, {
      userId: base.userId,
      orgId: base.orgId,
      reset: query.since === undefined,
      throughSeq: 1,
      more: false,
      upserts: [],
      deletes: [],
      live: { owned: [], shared: [] },
    });
  });
  runtime.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    counts.artifacts += 1;
    const base = artifactSnapshot([]);
    return respond(200, {
      ...base,
      reset: query.since === undefined,
      throughSeq: 1,
      favorites: {
        reset: query.favoritesSince === undefined || query.favoritesSince < 0,
        throughSeq: 1,
        more: false,
        upserts: [],
        deletes: [],
      },
    });
  });
  runtime.mocks.api(connectorSyncContract.read, ({ query, respond }) => {
    counts.connectors += 1;
    const base = artifactSnapshot([]);
    return respond(200, {
      userId: base.userId,
      orgId: base.orgId,
      accounts: {
        reset: query.accountsSince === undefined,
        throughSeq: 1,
        upserts: [],
        deletes: [],
      },
      permissions: {
        reset: query.permissionsSince === undefined,
        throughSeq: 1,
        upserts: [],
        deletes: [],
      },
    });
  });
  runtime.mocks.api(chatThreadsContract.events, ({ respond }) => {
    counts.chatThreadEvents += 1;
    return respond(200, { events: [], hasMore: false });
  });
  runtime.mocks.api(projectsContract.events, ({ respond }) => {
    counts.projectEvents += 1;
    return respond(200, { events: [], hasMore: false });
  });
  return {
    counts,
    lastFrontierQuery: () => {
      return lastFrontierQuery;
    },
  };
}

async function primeWarmDirectoryCaches() {
  const firstTab = createTestRuntime(context, {
    preserveStorageOnDispose: true,
  });
  const warm = registerSyncCounters(firstTab);
  await setupPage({ context: firstTab, path: "/" });
  await waitFor(() => {
    expect(warm.counts.frontier).toBeGreaterThanOrEqual(1);
    expect(warm.counts.agentHosts).toBeGreaterThanOrEqual(1);
    expect(warm.counts.artifacts).toBeGreaterThanOrEqual(1);
    expect(warm.counts.connectors).toBeGreaterThanOrEqual(1);
    expect(warm.counts.devices).toBeGreaterThanOrEqual(1);
  });
  firstTab.dispose();
  cleanup();
}

test("warm startup sends one sync frontier request with zero follow-up reads when upToDate and refreshes on realtime updates", async () => {
  await primeWarmDirectoryCaches();

  const { counts, lastFrontierQuery } = registerSyncCounters(context, {
    upToDate: true,
  });
  await setupPage({ context, path: "/" });
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("localAgentHostsChanged"),
    ).toBeTruthy();
    expect(
      context.mocks.ably.hasSubscription(artifactChangedTopic),
    ).toBeTruthy();
    expect(
      context.mocks.ably.hasSubscription("connector:changed"),
    ).toBeTruthy();
    expect(counts).toStrictEqual({
      frontier: 1,
      agentHosts: 1,
      artifacts: 0,
      connectors: 0,
      devices: 0,
      chatThreadEvents: 0,
      projectEvents: 0,
    });
  });
  expect(lastFrontierQuery()).toMatchObject({
    artifacts: 1,
    artifactFavorites: 1,
    connectorAccounts: 1,
    connectorPermissions: 1,
    devices: 1,
  });

  window.dispatchEvent(new Event("online"));
  context.mocks.ably.trigger("localAgentHostsChanged");
  context.mocks.ably.trigger(artifactChangedTopic);
  context.mocks.ably.trigger("connector:changed");

  await waitFor(() => {
    expect(counts).toMatchObject({
      frontier: 1,
      agentHosts: 2,
      artifacts: 1,
      connectors: 1,
    });
  });
});

test("warm startup still syncs via unified frontier when realtime fails to connect", async () => {
  await primeWarmDirectoryCaches();

  const sentry = context.mocks.sentry();
  setupSentryLogger();
  const { counts } = registerSyncCounters(context);
  context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
    return respond(500, {
      error: { code: "INTERNAL_ERROR", message: "Realtime unavailable" },
    });
  });

  const page = await startPage({ context, path: "/" });
  await expect(page.ready).rejects.toThrow("Ably connection failed");
  await screen.findByText("Live updates paused");
  await waitFor(() => {
    expect(counts).toMatchObject({
      frontier: 1,
      agentHosts: 1,
      artifacts: 1,
      connectors: 1,
    });
  });
  expect(sentry.reports.length).toBeGreaterThan(0);
});

test("startup downloads artifact R2 snapshot directly from sync frontier url", async () => {
  let r2Downloads = 0;
  let artifactSyncCalls = 0;
  const snapshotUrl = "https://r2.example.test/artifact-snapshot-1.json";

  context.mocks.http.get(snapshotUrl, () => {
    r2Downloads += 1;
    const base = artifactSnapshot([]);
    return HttpResponse.json({
      userId: base.userId,
      orgId: base.orgId,
      throughSeq: 5,
      rows: [],
    });
  });
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    artifactSyncCalls += 1;
    const base = artifactSnapshot([]);
    return respond(200, {
      ...base,
      reset: false,
      throughSeq: 5,
      favorites: {
        reset: true,
        throughSeq: 0,
        more: false,
        upserts: [],
        deletes: [],
      },
    });
  });
  context.mocks.api(syncFrontierContract.read, ({ respond }) => {
    const base = artifactSnapshot([]);
    return respond(200, {
      userId: base.userId,
      orgId: base.orgId,
      chatThreads: {
        action: "snapshot",
        headSeq: 0,
        url: null,
        hasTail: false,
      },
      projects: { action: "snapshot", headSeq: 0, url: null, hasTail: false },
      artifacts: {
        action: "snapshot",
        headSeq: 5,
        url: snapshotUrl,
        throughSeq: 5,
        hasTail: false,
      },
      artifactFavorites: { action: "snapshot", headSeq: 0 },
      connectorAccounts: { action: "snapshot", headSeq: 0 },
      connectorPermissions: { action: "snapshot", headSeq: 0 },
      devices: { action: "snapshot", headSeq: 0 },
    });
  });

  await setupPage({ context, path: "/" });
  await waitFor(() => {
    expect(r2Downloads).toBe(1);
    expect(artifactSyncCalls).toBe(1);
  });
});
