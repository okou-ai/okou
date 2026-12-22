import { randomUUID } from "node:crypto";
import { slackEventsContract } from "@okouai/api-contracts/contracts/slack-events";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { slackEventsRoutes } from "../slack-events";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";

const context = testContext();

test(
  "chat-callbacks.bdd-023 offers Slack billing recovery while preserving the public Run failure",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const slack = createPublicSlackOrgApi(context);
    const installedIds = new Set<string>();
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      optionalEnvironmentNames: ["SLACK_SIGNING_SECRET"],
      beforeWorkspaceCleanup: async () => {
        for (const workspaceId of installedIds) {
          await slack.uninstallWorkspace(workspaceId);
        }
      },
    });
    const installed = await owner.run(() => {
      return slack.installOrg({ actor: owner.actor, withConnection: true });
    });
    installedIds.add(installed.slackWorkspaceId);
    const channel = "C012RESEARCH";
    const timestamp = String(Math.floor(now() / 1000));
    const body = JSON.stringify({
      type: "event_callback",
      team_id: installed.slackWorkspaceId,
      event_id: `Ev${randomUUID().replaceAll("-", "")}`,
      event: {
        type: "app_mention",
        user: installed.slackUserId,
        channel,
        ts: `${timestamp}.000001`,
        text: "<@UBOT> Summarize the research notes",
      },
    });
    const events = setupApp({ context, routes: slackEventsRoutes })(
      slackEventsContract,
    );
    await accept(
      events.post({
        body,
        extraHeaders: {
          "content-type": "application/json",
          ...createBddIntegrationApi(context).signedSlackIngressHeaders(
            body,
            timestamp,
          ),
        },
      }),
      [200],
    );
    const input = await createRunsApi(context).nextReceivedExecution(
      owner.runnerGroup,
    );
    owner.rememberExecution(input.runId, input.sandboxToken);
    const threadId = input.platformEnvironment.OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected Slack's public Chat thread");
    }
    context.mocks.slack.chat.postMessage.mockClear();
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: input.runId,
        exitCode: 1,
        error: "insufficient_credits",
        failureReason: "insufficient_credits",
      },
      { authorization: `Bearer ${input.sandboxToken}` },
      [200],
    );
    await flushApiTasksForTest();
    const deliveries = context.mocks.slack.chat.postMessage.mock.calls.map(
      ([receipt]) => {
        return receipt;
      },
    );
    expect(deliveries).toContainEqual(
      expect.objectContaining({
        channel,
        text: expect.stringContaining("/?settings=billing"),
      }),
    );
    const { actor } = owner;
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const history = await readProjectedChatEvents(context, {
      threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(history).toContainEqual(
      expect.objectContaining({
        eventType: "run.failed",
        runId: input.runId,
        failureReason: "insufficient_credits",
        content: "insufficient_credits",
      }),
    );
  },
);
