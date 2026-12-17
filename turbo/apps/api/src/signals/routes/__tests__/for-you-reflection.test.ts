import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { feedRoutes } from "../feed";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createHash, randomUUID } from "node:crypto";
import { cronProactiveContract } from "@okouai/api-contracts/contracts/cron";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronProactiveRoutes } from "../cron-proactive";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";

const context = testContext();

test(
  "keeps completed reflections private to the opted-in workspace member",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const app = setupApp({
      context,
      routes: [
        ...cronProactiveRoutes,
        ...feedRoutes,
        ...proactiveSuggestionsRoutes,
      ],
    });
    const headers = { authorization: "Bearer clerk-session" } as const;
    function dispatch() {
      return accept(
        app(cronProactiveContract).dispatch({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
    }
    async function readNote() {
      return (await accept(app(feedContract).reflection({ headers }), [200]))
        .body;
    }

    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const callbacks = createWebhookCallbackApi(context);
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-proactive-openrouter-key");
    const owner = {
      userId: `user_${randomUUID()}`,
      orgId: `org_${randomUUID()}`,
    };
    // Straddle only this owner's hourly reflection slot, outside the nightly window.
    const minute =
      (createHash("sha256")
        .update(`${owner.orgId}/${owner.userId}`)
        .digest()
        .readUInt32BE(0) +
        30) %
      60;
    const slot = Date.UTC(2019, 0, 1, 12, minute);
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
