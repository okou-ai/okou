import { randomUUID } from "node:crypto";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { runnerBrowserContract } from "@okouai/api-contracts/contracts/runner-browser";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";
import { HttpResponse } from "msw";
import { beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { browserRoutes } from "../browser";
import { runnerBrowserRoutes } from "../runner-browser";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createDeferredPromise } from "../../utils";
import { MINUTE, START, runnerBrowserRequest } from "./helpers/browser-fixture";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { holdDownloadSigning } from "./helpers/hold-download-signing";
import { publicRunOwner } from "./helpers/public-run-owner";
import {
  createBrowserInvalidationFixture,
  recordBrowserInvalidations,
} from "./helpers/browser-invalidation-fixture";

const context = testContext();
const { fixtures, activeInstance, activeWindow } =
  createBrowserInvalidationFixture(context);
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chats = createChatFilesBddApi(context);

beforeEach(() => {
  mockNow(START);
});

async function launchControlRun(actor: ApiTestUser) {
  const owner = publicRunOwner(context, actor);
  await owner.run(async () => {
    const { runId } = await chats.sendAndLaunch(actor, {
      model: null,
      prompt: "Prepare an unrelated Run",
    });
    await owner.executionInput(runId);
  });
}

test(
  "invalidates sibling Runs before stopping a shared Browser and tolerates a rejected notice",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const activeProvidersAtInvalidation: number[] = [];
    const { batches, browserInvalidationReply } = recordBrowserInvalidations(
      () => {
        activeProvidersAtInvalidation.push(provider.sessionIds.size);
        return new HttpResponse(null, { status: 503 });
      },
    );
    const { owned, start, provider, featureActor } = await fixtures.fixture(
      undefined,
      {
        browserInvalidationReply,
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
    expect(batches).toStrictEqual([]);
    const result = await accept(restart(instanceId), [200]);
    expect(result.body).toStrictEqual({ ok: true });
    expect(provider.sessionIds.size).toBe(0);
    expect(activeProvidersAtInvalidation).toStrictEqual([1, 1]);
    const batch = {
      runIds: expect.arrayContaining([first.runId, sibling.runId]),
      instanceId,
    };
    expect(batches).toStrictEqual([batch, batch]);
    for (const sent of batches) {
      expect(sent.runIds).toHaveLength(2);
    }
  },
);

test(
  "batches browser invalidations by Runner and retries only the unresolved Run on its original process",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const hostname = `runner-${randomUUID()}.okou.app`;
    const { batches, browserInvalidationReply } = recordBrowserInvalidations(
      () => {
        return HttpResponse.json({
          unresolvedRunIds: batches.length === 1 ? [sibling.runId] : [],
        });
      },
    );
    const { owned, start, provider, runnerIdentity } = await fixtures.fixture(
      undefined,
      { hostname, browserInvalidationReply },
    );
    const first = await start();
    const sibling = await start();
    const instanceId = activeInstance(await fixtures.open(first));
    expect(activeInstance(await fixtures.open(sibling))).toBe(instanceId);

    // The original process keeps its two Runs while the new one takes the next chat.
    await runs.requestHeartbeatRunner(true, [200], {
      group: owned.runnerGroup,
      runnerId: runnerIdentity.runnerId,
      runnerHostname: hostname,
      snapshotGeneration: runnerIdentity.heartbeatGeneration,
      snapshotSequence: 2,
      runningCount: 2,
      mode: "draining",
      ingressServiceActive: true,
    });
    const nextNotices = recordBrowserInvalidations();
    const nextRunner = await runs.registerDirectRunner(owned.runnerGroup, {
      hostname,
      browserInvalidationReply: nextNotices.browserInvalidationReply,
    });
    const third = await start();
    const opened = await fixtures.open({
      runId: third.runId,
      runnerIdentity: nextRunner,
    });
    expect(activeInstance(opened)).toBe(instanceId);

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
    expect(batches).toStrictEqual([
      {
        runIds: expect.arrayContaining([first.runId, sibling.runId]),
        instanceId,
      },
      { runIds: [sibling.runId], instanceId },
    ]);
    expect(batches[0]?.runIds).toHaveLength(2);
    expect(nextNotices.batches).toStrictEqual([
      { runIds: [third.runId], instanceId },
    ]);
    expect((await fixtures.view(sibling)).status).toBe("suspended");
  },
);

test(
  "notifies a sibling Run without an open window when the empty instance stops",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { batches, browserInvalidationReply } = recordBrowserInvalidations();
    const { start, provider } = await fixtures.fixture(undefined, {
      browserInvalidationReply,
    });
    const first = await start();
    const sibling = await start();
    const { instanceId, primaryWindowId } = activeWindow(
      await fixtures.open(first),
    );

    mockNow(START + 11 * MINUTE);
    const replacement = activeInstance(await fixtures.open(first));
    expect(replacement).not.toBe(instanceId);

    expect(provider.stoppedSessionIds.size).toBe(1);
    expect(batches).toStrictEqual([
      { runIds: [first.runId], instanceId, primaryWindowId },
      {
        runIds: expect.arrayContaining([first.runId, sibling.runId]),
        instanceId,
      },
    ]);
    expect(batches[1]?.runIds).toHaveLength(2);
  },
);

test(
  "fences a delayed retry after a concurrent open reclaims the closing window",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sent = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    const { batches, browserInvalidationReply } = recordBrowserInvalidations(
      async (batch) => {
        if (batches.length === 1) {
          sent.resolve();
          await release.promise;
          return HttpResponse.json({ unresolvedRunIds: batch.runIds });
        }
        return HttpResponse.json({ unresolvedRunIds: [] });
      },
    );
    const { start } = await fixtures.fixture(undefined, {
      browserInvalidationReply,
    });
    const chat = await start();
    const sibling = await start();
    const { instanceId, primaryWindowId } = activeWindow(
      await fixtures.open(chat),
    );
    const kept = activeWindow(await fixtures.open(sibling));
    mockNow(START + 9 * MINUTE);
    await fixtures.renew(sibling);
    mockNow(START + 11 * MINUTE);
    const pending = accept(
      fixtures.runner.use(runnerBrowserRequest(chat)),
      [200, 409],
    );
    await sent.promise;
    const replacement = activeWindow(await fixtures.open(chat));
    release.resolve();
    await pending;
    const notice = { runIds: [chat.runId], instanceId, primaryWindowId };
    expect(batches).toStrictEqual([notice, notice, notice]);
    expect(replacement.instanceId).toBe(instanceId);
    expect(replacement.primaryWindowId).not.toBe(primaryWindowId);
    expect(activeWindow(await fixtures.view(chat)).primaryWindowId).toBe(
      replacement.primaryWindowId,
    );
    expect(activeWindow(await fixtures.view(sibling)).primaryWindowId).toBe(
      kept.primaryWindowId,
    );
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
    const browserStarted = createDeferredPromise<void>(context.signal);
    context.mocks.runnerControl.mockImplementation(async (action) => {
      if (action === "cancel") {
        await browserStarted.promise;
      }
      if (action === "browser/invalidate") {
        browserStarted.resolve();
        return new HttpResponse(null, { status: 409 });
      }
      return undefined;
    });

    const deleted = await chats.requestDeleteThread(
      owned.actor,
      first.threadId,
      [204],
    );

    expect(deleted.status).toBe(204);
    expect(context.mocks.runnerControl).toHaveBeenCalledWith(
      "browser/invalidate",
      {
        runIds: [first.runId],
        instanceId: null,
      },
    );
    expect(context.mocks.runnerControl).toHaveBeenCalledWith("cancel", {
      runIds: [first.runId],
      mode: "hard",
    });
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
    const threadId = randomUUID();
    const sending = chats.requestSendEvent(
      owned.actor,
      {
        prompt: "Stay pending before Runner dispatch",
        clientEventId,
        clientThreadId: threadId,
        model: null,
      },
      [201],
    );
    await pendingHold.waitForPending();
    const { events } = await chats.listThreadEvents(owned.actor, threadId);
    const runId = events.find((event) => {
      return event.revokesEventId === clientEventId;
    })?.runId;
    if (!runId) {
      throw new Error("Expected a committed pending Run id");
    }
    await expect(
      runs.readThreadRunOutcome(owned.actor, threadId, runId),
    ).resolves.toMatchObject({ status: "pending" });

    const deleted = await chats.requestDeleteThread(
      owned.actor,
      threadId,
      [204],
    );
    pendingHold.release();
    const sent = await sending;
    if (sent.status !== 201) {
      throw new Error("Expected the chat send to be accepted");
    }
    expect(sent.body.threadId).toBe(threadId);

    expect(deleted.status).toBe(204);
    expect(context.mocks.runnerControl).not.toHaveBeenCalled();
  },
);
