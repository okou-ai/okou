import { randomUUID } from "node:crypto";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { runnerBrowserContract } from "@okouai/api-contracts/contracts/runner-browser";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";
import { beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { browserRoutes } from "../browser";
import { runnerBrowserRoutes } from "../runner-browser";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { MINUTE, START } from "./helpers/browser-fixture";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { holdDownloadSigning } from "./helpers/hold-download-signing";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createBrowserInvalidationFixture } from "./helpers/browser-invalidation-fixture";

const context = testContext();
const { fixtures, topic, activeInstance, invalidation, invalidations } =
  createBrowserInvalidationFixture(context);
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chats = createChatFilesBddApi(context);

beforeEach(() => {
  mockNow(START);
});

async function launchControlRun(actor: ApiTestUser) {
  const owner = publicRunOwner(context, actor);
  const { model } = await runs.ensurePersonalSubscriptionModel(actor, {
    model: "claude-sonnet-5-5",
  });
  const { runId } = await chats.sendAndLaunch(actor, {
    model,
    prompt: "Prepare an unrelated Run",
  });
  const execution = await runs.executionInput(runId);
  owner.rememberExecution(runId, execution.sandboxToken);
  return runId;
}

test(
  "invalidates sibling Runs before stopping a shared Browser and tolerates a rejected notice",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owned, start, provider, featureActor } = await fixtures.fixture(
      undefined,
      {
        maxConcurrent: 4,
      },
    );
    const first = await start();
    const sibling = await start();
    const instanceId = activeInstance(await fixtures.open(first));
    expect(activeInstance(await fixtures.open(sibling))).toBe(instanceId);

    const peer = bdd.user({ orgId: featureActor.orgId, orgRole: "org:member" });
    await bdd.completeOnboarding(peer);
    await launchControlRun(peer);
    const otherOrg = bdd.user({ userId: owned.actor.userId });
    await runs.grantProEntitlement(otherOrg);
    await launchControlRun(otherOrg);

    const runner = setupApp({ context, routes: runnerBrowserRoutes })(
      runnerBrowserContract,
    );
    const restart = (id: string) => {
      return runner.restart({
        headers: {
          authorization: `Bearer ${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`,
        },
        params: { runId: first.runId },
        body: { instanceId: id, runnerIdentity: first.runnerIdentity },
      });
    };
    const missing = await accept(restart(randomUUID()), [409]);
    expect(missing.body.error.code).toBe("BROWSER_RECLAIMING");
    expect(invalidations()).toStrictEqual([]);

    const activeProvidersAtPublish: number[] = [];
    context.mocks.ably.publish.mockImplementation((name) => {
      if (name === topic) {
        activeProvidersAtPublish.push(provider.sessionIds.size);
        return Promise.reject(new Error("Realtime provider is unavailable"));
      }
      return Promise.resolve(undefined);
    });
    const result = await accept(restart(instanceId), [200]);
    expect(result.body).toStrictEqual({ ok: true });
    expect(provider.sessionIds.size).toBe(0);
    expect(activeProvidersAtPublish).toStrictEqual([1, 1]);
    expect(invalidations()).toHaveLength(2);
    expect(invalidations()).toStrictEqual(
      expect.arrayContaining([
        invalidation(owned.runnerGroup, first.runId, instanceId),
        invalidation(owned.runnerGroup, sibling.runId, instanceId),
      ]),
    );
  },
);

test(
  "invalidates a disappeared provider instance once per live Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owned, start, provider } = await fixtures.fixture();
    const first = await start();
    const sibling = await start();
    const instanceId = activeInstance(await fixtures.open(first));
    expect(activeInstance(await fixtures.open(sibling))).toBe(instanceId);
    for (const sessionId of provider.sessionIds) {
      provider.sessionIds.delete(sessionId);
      provider.stoppedSessionIds.add(sessionId);
    }
    provider.native.targets.clear();

    const browser = setupApp({ context, routes: browserRoutes })(
      browserContract,
    );
    const lease = await accept(
      browser.lease({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(first.execution)}`,
        },
        body: {},
      }),
      [409],
    );

    expect(lease.body.error.code).toBe("BROWSER_RECLAIMING");
    expect(invalidations()).toHaveLength(2);
    expect(invalidations()).toStrictEqual(
      expect.arrayContaining([
        invalidation(owned.runnerGroup, first.runId, instanceId),
        invalidation(owned.runnerGroup, sibling.runId, instanceId),
      ]),
    );
    expect((await fixtures.view(sibling)).status).toBe("suspended");
  },
);

test(
  "notifies a sibling Run without an open window when the empty instance stops",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owned, start, provider } = await fixtures.fixture();
    const first = await start();
    const sibling = await start();
    const instanceId = activeInstance(await fixtures.open(first));

    mockNow(START + 11 * MINUTE);
    const replacement = activeInstance(await fixtures.open(first));
    expect(replacement).not.toBe(instanceId);

    expect(provider.stoppedSessionIds.size).toBe(1);
    const emitted = invalidations();
    expect(emitted).toContainEqual(
      invalidation(owned.runnerGroup, sibling.runId, instanceId),
    );
    expect(emitted).toContainEqual(
      invalidation(owned.runnerGroup, first.runId, instanceId),
    );
    for (const message of emitted) {
      expect(message.payload).toMatchObject({ instanceId });
    }
  },
);

test(
  "invalidates the deleted chat's Run even if delivery fails and preserves a sibling window",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owned, start } = await fixtures.fixture();
    const first = await start();
    const sibling = await start();
    const instanceId = activeInstance(await fixtures.open(first));
    expect(activeInstance(await fixtures.open(sibling))).toBe(instanceId);
    context.mocks.ably.publish.mockImplementation((name) => {
      return name === topic
        ? Promise.reject(new Error("Realtime provider is unavailable"))
        : Promise.resolve(undefined);
    });

    const deleted = await chats.requestDeleteThread(
      owned.actor,
      first.threadId,
      [204],
    );

    expect(deleted.status).toBe(204);
    expect(invalidations()).toStrictEqual([
      invalidation(owned.runnerGroup, first.runId, null),
    ]);
    expect(activeInstance(await fixtures.view(sibling))).toBe(instanceId);
  },
);

test(
  "skips Browser invalidation when deleting a chat whose Run never started",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owned } = await fixtures.fixture();
    await bdd.updatePersonalInstructions(
      owned.actor,
      `Pending Browser hold ${randomUUID()}`,
    );
    const pendingHold = holdDownloadSigning(context);
    const clientEventId = randomUUID();
    const sent = await chats.requestSendEvent(
      owned.actor,
      {
        prompt: "Stay pending before Runner dispatch",
        clientEventId,
        model: owned.model,
      },
      [201],
    );
    if (sent.status !== 201) {
      throw new Error("Expected the chat send to be accepted");
    }
    await pendingHold.waitForPending();
    const { events } = await chats.listThreadEvents(
      owned.actor,
      sent.body.threadId,
    );
    const runId = events.find((event) => {
      return event.revokesEventId === clientEventId;
    })?.runId;
    if (!runId) {
      throw new Error("Expected a committed pending Run id");
    }
    await expect(
      runs.readThreadRunOutcome(owned.actor, sent.body.threadId, runId),
    ).resolves.toMatchObject({ status: "pending" });

    const deleted = await chats.requestDeleteThread(
      owned.actor,
      sent.body.threadId,
      [204],
    );
    pendingHold.release();
    await flushWaitUntilForTest();

    expect(deleted.status).toBe(204);
    expect(invalidations()).toStrictEqual([]);
  },
);
