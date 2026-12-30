import { cronChatActionReceiptsContract } from "@okouai/api-contracts/contracts/cron";
import { cronChatActionReceiptsRoutes } from "../cron-chat-action-receipts";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { randomUUID } from "node:crypto";
import { slackEventsContract } from "@okouai/api-contracts/contracts/slack-events";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { slackEventsRoutes } from "../slack-events";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { mockEnv } from "../../../lib/env";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";

const context = testContext();

test.each([true, false])(
  "approval requires the original Slack thread to remain routable (disconnected = %s)",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (disconnected) => {
    mockEnv("CHAT_ACTIONS_ENABLED", "true");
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
    context.mocks.slack.chat.postMessage.mockResolvedValue({
      ok: true,
      ts: "1710000000.000013",
    });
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
    const client = setupApp({ context, routes: chatActionsRoutes })(
      chatActionsContract,
    );
    const resumePrompt = "Continue in the research thread.";
    const created = await accept(
      client.create({
        headers: { authorization: "Bearer " + okouTokenFromExecution(input) },
        body: {
          schemaVersion: 1,
          request: { actionType: "browser.authorize", arguments: {} },
          resumePrompt,
        },
      }),
      [201],
    );
    const webhooks = createWebhookCallbackApi(context);
    await webhooks.requestAgentComplete(
      { runId: input.runId, exitCode: 0, completion: {} },
      { authorization: "Bearer " + input.sandboxToken },
      [200],
    );
    if (disconnected) {
      await slack.uninstallWorkspace(installed.slackWorkspaceId);
      installedIds.delete(installed.slackWorkspaceId);
    }
    const { actor } = owner;
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const headers = { authorization: "Bearer clerk-session" };
    const params = { actionId: created.body.actionId };
    const decide = () => {
      return accept(
        client.decide({ headers, params, body: { choice: "approve" } }),
        disconnected ? [409] : [200],
      );
    };
    await Promise.all([decide(), decide()]);
    if (disconnected) {
      // A denial never resumes this request. It still needs the original installation.
      await accept(
        client.decide({ headers, params, body: { choice: "deny" } }),
        [409],
      );
    }
    const history = await readProjectedChatEvents(context, {
      threadId,
      headers,
    });
    const inputs = history.filter((event) => {
      return (
        JSON.stringify(event).includes(resumePrompt) &&
        !history.some((next) => {
          return next.revokesEventId === event.id;
        })
      );
    });
    expect(inputs).toHaveLength(disconnected ? 0 : 1);
    if (!disconnected) {
      const next = await createRunsApi(context).nextReceivedExecution(
        owner.runnerGroup,
      );
      owner.rememberExecution(next.runId, next.sandboxToken);
      expect(next.platformEnvironment.OKOU_CHAT_THREAD_ID).toBe(threadId);
      context.mocks.slack.chat.postMessage.mockResolvedValue({
        ok: true,
        ts: "1710000000.000014",
        channel,
      });
      context.mocks.slack.chat.postMessage.mockClear();
      await webhooks.requestAgentComplete(
        {
          runId: next.runId,
          exitCode: 1,
          error: "insufficient_credits",
          failureReason: "insufficient_credits",
        },
        { authorization: "Bearer " + next.sandboxToken },
        [200],
      );
      expect(
        context.mocks.slack.chat.postMessage.mock.calls.map((call) => {
          return call[0];
        }),
      ).toContainEqual(
        expect.objectContaining({ channel, thread_ts: timestamp + ".000001" }),
      );
    }
  },
);

test(
  "an explicit settings handoff requires an actual channel link and closes once after the tab is gone",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const slack = createPublicSlackOrgApi(context);
    const installedIds = new Set<string>();
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      optionalEnvironmentNames: ["SLACK_SIGNING_SECRET", "CRON_SECRET"],
      beforeWorkspaceCleanup: async () => {
        for (const id of installedIds) {
          await slack.uninstallWorkspace(id);
        }
      },
    });
    const { actor } = owner;
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const headers = { authorization: "Bearer clerk-session" };
    const actions = setupApp({ context, routes: chatActionsRoutes })(
      chatActionsContract,
    );
    const cron = setupApp({ context, routes: cronChatActionReceiptsRoutes })(
      cronChatActionReceiptsContract,
    );
    mockEnv("CRON_SECRET", "receipts-operator-test");
    const reconcile = async () => {
      return (
        await accept(
          cron.reconcile({
            headers: { authorization: "Bearer receipts-operator-test" },
          }),
          [200],
        )
      ).body.completed;
    };
    const created = await accept(
      actions.create({
        headers,
        body: {
          schemaVersion: 1,
          request: {
            actionType: "channel.connect",
            arguments: { channel: "slack" },
          },
        },
      }),
      [201],
    );
    const params = { actionId: created.body.actionId };
    await accept(cron.reconcile({ headers }), [401]);
    await expect(reconcile()).resolves.toBe(0);
    const target = await accept(
      actions.decide({ headers, params, body: { choice: "open" } }),
      [202],
    );
    expect(new URL(target.body.url).pathname).toBe("/settings/slack");
    await expect(reconcile()).resolves.toBe(0);
    const installed = await owner.run(() => {
      return slack.installOrg({ actor, withConnection: true });
    });
    installedIds.add(installed.slackWorkspaceId);
    await expect(reconcile()).resolves.toBe(1);
    await expect(reconcile()).resolves.toBe(0);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    expect(
      (await accept(actions.get({ params, headers }), [200])).body.status,
    ).toBe("completed");
  },
);
