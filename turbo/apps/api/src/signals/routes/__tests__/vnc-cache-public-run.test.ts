import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  createVncRuntimeApi,
  initializeVncRuntimeTest,
  vncConnectionBody,
  vncRunnerHeaders,
  vncSessionHeaders,
} from "./helpers/vnc-runtime";

const context = testContext();
const vnc = createVncRuntimeApi(context);
const runs = createRunsApi(context);
const chat = createChatEventsFixture(context);

async function desktop(first?: {
  owner: Awaited<ReturnType<typeof publicChatActor>>;
  scope: { orgId: string };
  runnerIdentity: { runnerId: string; heartbeatGeneration: number };
}) {
  const runnerIdentity = first?.runnerIdentity ?? {
    runnerId: randomUUID(),
    heartbeatGeneration: 5_000_000_000,
  };
  const owner =
    first?.owner ??
    (await publicChatActor(context, {
      stripeTransport: "http",
      runner: {
        runnerIdentity,
        heartbeatAuthorization: vncRunnerHeaders.authorization,
      },
    }));
  const actor = first
    ? chat.bdd.user({ orgId: first.scope.orgId, orgRole: "org:member" })
    : owner.actor;
  const peer = first ? publicRunOwner(context, actor) : undefined;
  if (peer) {
    await peer.run(async () => {
      await chat.bdd.completeOnboarding(actor);
      await runs.ensurePersonalSubscriptionModel(actor);
    });
  }
  if (!actor.orgId) {
    throw new Error("Expected the desktop owner's workspace");
  }
  const scope = { userId: actor.userId, orgId: actor.orgId };
  vnc.authenticate(scope);
  const host = (
    await accept(
      vnc.connections().create({
        headers: vncSessionHeaders,
        body: vncConnectionBody(),
      }),
      [201],
    )
  ).body;
  await vnc.enableDefault(scope, "vnc", host.id);
  const run = await owner.sendChatRun(actor, {
    prompt: "Use my saved desktop",
  });
  await owner.executionInput(run.runId);
  function check(
    override: {
      connectionId?: string;
      runId?: string;
      generation?: number;
      runnerIdentity?: typeof runnerIdentity;
    } = {},
  ) {
    return accept(
      vnc.runner().check({
        headers: vncRunnerHeaders,
        params: { runId: override.runId ?? run.runId },
        body: {
          connectionId: override.connectionId ?? host.id,
          runnerIdentity: override.runnerIdentity ?? runnerIdentity,
          expectedGeneration: override.generation ?? host.generation,
          expectedTransport: { type: "direct" },
        },
      }),
      [200],
    );
  }
  return { owner, actor, scope, host, run, runnerIdentity, check };
}

test(
  "vnc-authority-cache-001 (1/2) validates the current Runner identity and configuration",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    initializeVncRuntimeTest();
    const scene = await desktop();
    await expect(scene.check()).resolves.toMatchObject({
      body: { outcome: "valid" },
    });
    await expect(
      scene.check({ generation: scene.host.generation + 1 }),
    ).resolves.toMatchObject({ body: { outcome: "configuration_changed" } });
    for (const override of [
      { runnerIdentity: { ...scene.runnerIdentity, runnerId: randomUUID() } },
      {
        runnerIdentity: {
          ...scene.runnerIdentity,
          heartbeatGeneration: scene.runnerIdentity.heartbeatGeneration + 1,
        },
      },
      { runId: randomUUID() },
    ]) {
      await expect(scene.check(override)).resolves.toMatchObject({
        body: { outcome: "unavailable" },
      });
    }
  },
);

test(
  "vnc-authority-cache-001 (2/2) keeps another member's host unavailable to the current authorized Runner",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    initializeVncRuntimeTest();
    const first = await desktop();
    const second = await desktop(first);
    await expect(second.check()).resolves.toMatchObject({
      body: { outcome: "valid" },
    });
    await expect(
      second.check({ connectionId: first.host.id }),
    ).resolves.toMatchObject({
      body: { outcome: "unavailable" },
    });
  },
);

function invalidations() {
  return context.mocks.ably.publish.mock.calls.filter(([topic]) => {
    return (
      topic === "vnc-authority-invalidated" ||
      topic === "ssh-authority-invalidated"
    );
  });
}

test(
  "vnc-authority-cache-002 routes host invalidation only to its owner and keeps both Runs active",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    initializeVncRuntimeTest();
    const first = await desktop();
    const second = await desktop(first);
    await flushWaitUntilForTest();
    context.mocks.ably.publish.mockClear();
    const params = { connectionId: first.host.id };
    function expectedNotice() {
      return [
        "vnc-authority-invalidated",
        { runId: first.run.runId, connectionId: first.host.id },
      ];
    }
    vnc.authenticate(first.scope);
    const updated = await accept(
      vnc.connections().update({
        headers: vncSessionHeaders,
        params,
        body: {
          expectedGeneration: first.host.generation,
          displayName: "Renamed desktop",
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(invalidations()).toStrictEqual([expectedNotice()]);
    await expect(first.check()).resolves.toMatchObject({
      body: { outcome: "configuration_changed" },
    });
    context.mocks.ably.publish.mockClear();

    vnc.authenticate(first.scope);
    await accept(
      vnc.connections().update({
        headers: vncSessionHeaders,
        params,
        body: {
          expectedGeneration: first.host.generation,
          displayName: "Stale rename",
        },
      }),
      [409],
    );
    await flushWaitUntilForTest();
    expect(invalidations()).toStrictEqual([]);
    await accept(
      vnc.connections().delete({
        headers: vncSessionHeaders,
        params,
        body: { expectedGeneration: updated.body.generation },
      }),
      [204],
    );
    await flushWaitUntilForTest();
    expect(invalidations()).toStrictEqual([expectedNotice()]);
    await expect(
      first.check({ generation: updated.body.generation }),
    ).resolves.toMatchObject({ body: { outcome: "unavailable" } });
    await expect(second.check()).resolves.toMatchObject({
      body: { outcome: "valid" },
    });
    for (const scene of [first, second]) {
      await expect(
        runs.readThreadRunOutcome(
          scene.actor,
          scene.run.threadId,
          scene.run.runId,
        ),
      ).resolves.toMatchObject({ status: "running" });
    }
  },
);
