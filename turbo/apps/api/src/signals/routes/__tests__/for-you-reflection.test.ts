import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { feedRoutes } from "../feed";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { userPreferencesRoutes } from "../user-preferences";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createHash, randomUUID } from "node:crypto";
import {
  cronCleanupSandboxesContract,
  cronProactiveContract,
} from "@okouai/api-contracts/contracts/cron";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronCleanupSandboxesRoutes } from "../cron-cleanup-sandboxes";
import { cronProactiveRoutes } from "../cron-proactive";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";

const context = testContext();
const headers = { authorization: "Bearer clerk-session" } as const;

function createReflectionTestHarness() {
  const app = setupApp({
    context,
    routes: [
      ...cronCleanupSandboxesRoutes,
      ...cronProactiveRoutes,
      ...feedRoutes,
      ...proactiveSuggestionsRoutes,
      ...userPreferencesRoutes,
    ],
  });
  const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const callbacks = createWebhookCallbackApi(context);
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-proactive-openrouter-key");

  return {
    app,
    bdd,
    runs,
    callbacks,
    dispatch() {
      return accept(
        app(cronProactiveContract).dispatch({ headers: cronHeaders }),
        [200],
      );
    },
    drainQueue() {
      return accept(
        app(cronCleanupSandboxesContract).cleanup({ headers: cronHeaders }),
        [200],
      );
    },
    async readNote() {
      return (await accept(app(feedContract).reflection({ headers }), [200]))
        .body;
    },
  };
}

function reflectionSlotFor(owner: {
  readonly orgId: string;
  readonly userId: string;
}) {
  // Straddle only this owner's hourly reflection slot, outside the nightly window.
  const minute =
    (createHash("sha256")
      .update(`${owner.orgId}/${owner.userId}`)
      .digest()
      .readUInt32BE(0) +
      30) %
    60;
  return Date.UTC(2019, 0, 1, 12, minute);
}

test(
  "keeps completed reflections private to the opted-in workspace member",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { app, bdd, runs, callbacks, dispatch, readNote } =
      createReflectionTestHarness();
    const owner = {
      userId: `user_${randomUUID()}`,
      orgId: `org_${randomUUID()}`,
    };
    const slot = reflectionSlotFor(owner);
    mockNow(slot - 5000);
    const actor = bdd.user(owner);
    await bdd.bootstrapLimitedFreeOnboarding(actor);
    await accept(
      app(userPreferencesContract).update({
        headers,
        body: { timezone: "UTC", locale: "zh-Hans" },
      }),
      [200],
    );
    const group = await runs.configureRunnerGroup();
    await createChatFilesBddApi(context).requestSendEvent(
      actor,
      {
        prompt: "Review my priorities",
        clientEventId: randomUUID(),
        model: null,
      },
      [201],
    );
    const activity = await runs.nextReceivedExecution(group);
    await accept(
      app(proactiveSuggestionsContract).update({
        headers,
        body: { enabled: true },
      }),
      [200],
    );
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.ForYouReflection]: true,
    });
    await dispatch();
    await expect(readNote()).resolves.toBeNull();
    mockNow(slot + 5000);
    await dispatch();
    await callbacks.requestAgentComplete(
      { runId: activity.runId, exitCode: 0, completion: {} },
      { authorization: `Bearer ${activity.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    const run = await runs.nextReceivedExecution(group);
    expect(run.prompt).toContain("notes/user-profile.md");
    expect(run.prompt).toContain("Simplified Chinese (zh-Hans)");
    expect(run.prompt).toContain("## Candidate lenses (choose one)");
    expect(run.prompt).toMatch(/\n1\. .+\n2\. .+\n3\. .+/);
    expect(run.prompt).not.toContain(
      "## Previous reflection (for novelty only)",
    );
    const auth = { authorization: `Bearer ${run.sandboxToken}` };
    const content =
      "You often ask who will read a report before choosing the format. I'll start there next time.";
    await callbacks.requestAgentEvents(
      {
        runId: run.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: {
              content: [{ type: "text", text: "Reading the profile" }],
            },
          },
          {
            type: "assistant",
            sequenceNumber: 2,
            message: {
              content: [
                { type: "text", text: `<reflection>${content}</reflection>` },
              ],
            },
          },
          {
            type: "result",
            sequenceNumber: 3,
            result: `<reflection>${content}</reflection>`,
          },
        ],
      },
      auth,
      [200],
    );
    await callbacks.requestAgentComplete(
      { runId: run.runId, exitCode: 0, lastEventSequence: 3, completion: {} },
      auth,
      [200],
    );
    await flushWaitUntilForTest();
    await dispatch();
    await expect(readNote()).resolves.toMatchObject({ content });
    for (const other of [
      { ...owner, orgId: `org_${randomUUID()}` },
      { ...owner, userId: `user_${randomUUID()}` },
    ]) {
      await updateFeatureSwitchesForUser(context, other, {
        [FeatureSwitchKey.ForYouReflection]: true,
      });
      await accept(
        app(proactiveSuggestionsContract).update({
          headers,
          body: { enabled: true },
        }),
        [200],
      );
      await expect(readNote()).resolves.toBeNull();
    }
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.ForYouReflection]: false,
    });
    await expect(readNote()).resolves.toBeNull();
    await accept(
      app(proactiveSuggestionsContract).update({
        headers,
        body: { enabled: false },
      }),
      [200],
    );
  },
);

test(
  "includes the previous reflection and updated preference locale on the next reflection run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { app, bdd, runs, callbacks, dispatch, drainQueue, readNote } =
      createReflectionTestHarness();
    const owner = {
      userId: `user_${randomUUID()}`,
      orgId: `org_${randomUUID()}`,
    };
    const slot = reflectionSlotFor(owner);
    mockNow(slot - 5000);
    const actor = bdd.user(owner);
    await bdd.bootstrapLimitedFreeOnboarding(actor, { timezone: "UTC" });
    const group = await runs.configureRunnerGroup();
    await createChatFilesBddApi(context).requestSendEvent(
      actor,
      {
        prompt: "Review my priorities",
        clientEventId: randomUUID(),
        model: null,
      },
      [201],
    );
    const activity = await runs.nextReceivedExecution(group);
    await accept(
      app(proactiveSuggestionsContract).update({
        headers,
        body: { enabled: true },
      }),
      [200],
    );
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.ForYouReflection]: true,
    });
    await dispatch();
    mockNow(slot + 5000);
    await dispatch();
    await callbacks.requestAgentComplete(
      { runId: activity.runId, exitCode: 0, completion: {} },
      { authorization: `Bearer ${activity.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    const firstRun = await runs.nextReceivedExecution(group);
    const firstAuth = { authorization: `Bearer ${firstRun.sandboxToken}` };
    const firstContent =
      "You often ask who will read a report before choosing the format. I'll start there next time.";
    await callbacks.requestAgentEvents(
      {
        runId: firstRun.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: {
              content: [
                {
                  type: "text",
                  text: `<reflection>${firstContent}</reflection>`,
                },
              ],
            },
          },
          {
            type: "result",
            sequenceNumber: 2,
            result: `<reflection>${firstContent}</reflection>`,
          },
        ],
      },
      firstAuth,
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: firstRun.runId,
        exitCode: 0,
        lastEventSequence: 2,
        completion: {},
      },
      firstAuth,
      [200],
    );
    await flushWaitUntilForTest();
    await dispatch();
    await expect(readNote()).resolves.toMatchObject({ content: firstContent });

    await accept(
      app(userPreferencesContract).update({
        headers,
        body: { locale: "ja-JP" },
      }),
      [200],
    );
    mockNow(slot + 60 * 60_000 + 5000);
    await runs.registerDirectRunner(group);
    await dispatch();
    await drainQueue();
    await flushWaitUntilForTest();
    let secondRun = await runs.nextReceivedExecution(group);
    if (!secondRun.prompt.includes("# How Okou sees you")) {
      await callbacks.requestAgentComplete(
        { runId: secondRun.runId, exitCode: 0, completion: {} },
        { authorization: `Bearer ${secondRun.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      secondRun = await runs.nextReceivedExecution(group);
    }
    expect(secondRun.prompt).toContain("# How Okou sees you");
    expect(secondRun.prompt).toContain("Japanese (ja-JP)");
    expect(secondRun.prompt).toContain("## Candidate lenses (choose one)");
    expect(secondRun.prompt).toContain(
      "## Previous reflection (for novelty only)",
    );
    expect(secondRun.prompt).toContain(`> ${firstContent}`);
    const secondAuth = { authorization: `Bearer ${secondRun.sandboxToken}` };
    const secondContent =
      "You cut extra steps before anyone else notices them, and prefer testing the real thing before calling it done.";
    await callbacks.requestAgentEvents(
      {
        runId: secondRun.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: {
              content: [
                {
                  type: "text",
                  text: `<reflection>${secondContent}</reflection>`,
                },
              ],
            },
          },
          {
            type: "result",
            sequenceNumber: 2,
            result: `<reflection>${secondContent}</reflection>`,
          },
        ],
      },
      secondAuth,
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: secondRun.runId,
        exitCode: 0,
        lastEventSequence: 2,
        completion: {},
      },
      secondAuth,
      [200],
    );
    await flushWaitUntilForTest();
    await dispatch();
    await expect(readNote()).resolves.toMatchObject({ content: secondContent });
  },
);
