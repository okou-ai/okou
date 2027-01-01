import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { connectorSyncContract } from "@okouai/api-contracts/contracts/connector-sync";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import { artifactSnapshot } from "../../../mocks/artifact-snapshot.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

function registerSyncCounters(runtime: ReturnType<typeof testContext>) {
  const counts = {
    agentHosts: 0,
    artifacts: 0,
    connectors: 0,
  };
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
  return counts;
}

async function primeWarmDirectoryCaches() {
  const firstTab = createTestRuntime(context, {
    preserveStorageOnDispose: true,
  });
  const warmCounts = registerSyncCounters(firstTab);
  await setupPage({ context: firstTab, path: "/" });
  await waitFor(() => {
    expect(warmCounts.agentHosts).toBeGreaterThanOrEqual(1);
    expect(warmCounts.artifacts).toBeGreaterThanOrEqual(1);
    expect(warmCounts.connectors).toBeGreaterThanOrEqual(1);
  });
  firstTab.dispose();
  cleanup();
}

test("warm startup syncs each member directory once on attach and refreshes on realtime updates", async () => {
  await primeWarmDirectoryCaches();

  const counts = registerSyncCounters(context);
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
      agentHosts: 1,
      artifacts: 1,
      connectors: 1,
    });
  });

  context.mocks.ably.trigger("localAgentHostsChanged");
  context.mocks.ably.trigger(artifactChangedTopic);
  context.mocks.ably.trigger("connector:changed");

  await waitFor(() => {
    expect(counts).toStrictEqual({
      agentHosts: 2,
      artifacts: 2,
      connectors: 2,
    });
  });
});

test("warm startup still syncs all three member directories once when realtime fails to connect", async () => {
  await primeWarmDirectoryCaches();

  const sentry = context.mocks.sentry();
  setupSentryLogger();
  const counts = registerSyncCounters(context);
  context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
    return respond(500, {
      error: { code: "INTERNAL_ERROR", message: "Realtime unavailable" },
    });
  });

  const page = await startPage({ context, path: "/" });
  await expect(page.ready).rejects.toThrow("Ably connection failed");
  await screen.findByText("Live updates paused");
  await waitFor(() => {
    expect(counts).toStrictEqual({
      agentHosts: 1,
      artifacts: 1,
      connectors: 1,
    });
  });
  expect(sentry.reports.length).toBeGreaterThan(0);
});
