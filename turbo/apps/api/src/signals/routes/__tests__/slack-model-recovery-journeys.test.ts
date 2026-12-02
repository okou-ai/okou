import { randomUUID } from "node:crypto";
import { slackEventsContract } from "@okouai/api-contracts/contracts/slack-events";
import { slackInteractiveContract } from "@okouai/api-contracts/contracts/slack-interactive";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { array, object, string, unknown as zUnknown } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { slackEventsRoutes } from "../slack-events";
import { slackInteractiveRoutes } from "../slack-interactive";
import { userModelPreferenceRoutes } from "../user-model-preference";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockClaudeCodeTokenEndpoint,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createBddIntegrationApi,
  mockSlackIdentityLookup,
} from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const slack = createBddIntegrationApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const auth = createAuthDeviceApiActions(context);
const chat = createChatFilesBddApi(context);
const channel = "D_BDD_MODEL_RECOVERY";

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function threadOf(execution: RunnerExecutionInput): string {
  const id = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!id) {
    throw new Error("Expected the Slack conversation's thread");
  }
  return id;
}

function slackStatuses() {
  return context.mocks.slack.apiCall.mock.calls
    .filter(([method]) => {
      return method === "agents.sessions.setStatus";
    })
    .map(([, body]) => {
      return body;
    });
}

async function complete(
  execution: RunnerExecutionInput,
  reason?: "invalid_credentials" | "usage_limit",
) {
  const cliAgentType = execution.cliAgentType;
  if (!cliAgentType) {
    throw new Error("Expected the dispatched Runner framework");
  }
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: reason ? 1 : 0,
      ...(reason
        ? { failureReason: reason }
        : {
            completion: {
              cliAgentType,
              cliAgentSessionId:
                cliAgentType === "pi"
                  ? threadOf(execution)
                  : `recovery-${execution.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          }),
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

async function authorizeClaude(
  actor: ApiTestUser,
  options: { readonly primary?: boolean; readonly reconnectId?: string } = {},
) {
  mockClaudeCodeTokenEndpoint({
    accountEmail: options.primary
      ? "primary-recovery@example.test"
      : "alternate-recovery@example.test",
  });
  const started = await auth.requestClaudeCodeStart(
    actor,
    "personal",
    [200],
    options.reconnectId
      ? { mode: "reconnect", modelProviderId: options.reconnectId }
      : { mode: "add" },
  );
  if (started.status !== 200) {
    throw new Error("Expected the member's Claude OAuth session");
  }
  const completed = await auth.requestClaudeCodeComplete(
    actor,
    started.body.sessionToken,
    "claude-recovery-authorization",
    [200],
  );
  if (completed.status !== 200) {
    throw new Error("Expected the member to grant Claude access");
  }
  await flushWaitUntilForTest();
  return completed.body.provider.id;
}

async function activate(actor: ApiTestUser, id: string) {
  await accept(
    setupApp({ context, routes: meModelProviderAccountRoutes })(
      personalModelProviderAccountsByIdContract,
    ).activate({ params: { id }, headers: session(actor), body: {} }),
    [200],
  );
  await flushWaitUntilForTest();
}

async function slackInbox(proveAccount = false) {
  const views = context.mocks.slack.views;
  function mockProvider() {
    context.mocks.slack.apiCall.mockResolvedValue({ ok: true });
    context.mocks.slack.chat.postMessage.mockResolvedValue({
      ok: true,
      ts: "1710000000.000001",
      channel,
    });
    context.mocks.slack.chat.getPermalink.mockResolvedValue({
      ok: true,
      permalink:
        "https://workspace.slack.com/archives/D_BDD_MODEL_RECOVERY/p1710000000000001",
    });
    views.open.mockResolvedValue({
      ok: true,
      view: { id: "V_MODEL_RECOVERY" },
    });
    views.update.mockResolvedValue({ ok: true });
  }
  const owner = await publicChatActor(context, {
    restoreEnvironment: mockProvider,
  });
  async function proveSubscription() {
    if (!proveAccount) {
      return owner.providerId;
    }
    const id = await authorizeClaude(owner.actor, { primary: true });
    await activate(owner.actor, id);
    return id;
  }
  slack.configureSlackAppMocks();
  const [primaryId, home] = await Promise.all([
    proveSubscription(),
    slack.installSlackWorkspace(owner.actor),
  ]);
  const user = home.installerSlackUserId;
  mockProvider();
  mockSlackIdentityLookup(context, {
    id: user,
    team_id: home.teamId,
    real_name: "Release planner",
    profile: { display_name: "Release planner", email: owner.actor.email },
  });
  server.use(
    http.get("https://slack.com/api/conversations.members", () => {
      return HttpResponse.json({ ok: true, members: [user, home.botUserId] });
    }),
    http.get("https://slack.com/api/conversations.info", () => {
      return HttpResponse.json({
        ok: true,
        channel: { id: channel, is_im: true, user },
      });
    }),
    http.get("https://slack.com/api/users.conversations", () => {
      return HttpResponse.json({ ok: true, channels: [] });
    }),
  );
  runs.acceptStorageDownloads();
  slack.acceptSlackSessionHistoryDownloads();
  await flushWaitUntilForTest();
  slack.clearSlackCallHistory();
  const stamp = Math.floor(now() / 1000);
  const root = `${stamp}.000001`;
  async function next() {
    const execution = await owner.run(() => {
      return runs.nextReceivedExecution(owner.runnerGroup);
    });
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return execution;
  }
  async function deliver(text: string, followup = false) {
    session(owner.actor);
    const body = JSON.stringify({
      type: "event_callback",
      team_id: home.teamId,
      event_id: `Ev${randomUUID().replaceAll("-", "")}`,
      event: {
        type: "message",
        channel_type: "im",
        channel,
        user,
        text,
        ts: followup ? `${stamp + 1}.000001` : root,
      },
    });
    await accept(
      setupApp({ context, routes: slackEventsRoutes })(
        slackEventsContract,
      ).post({
        body,
        extraHeaders: {
          "content-type": "application/json",
          ...slack.signedSlackIngressHeaders(body),
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
  }
  await deliver("Prepare the release checklist");
  const first = await next();
  const threadId = threadOf(first);
  function events() {
    return readProjectedChatEvents(context, {
      threadId,
      headers: session(owner.actor),
    });
  }
  async function runIds() {
    const rows = await events();
    return [
      ...new Set(
        rows.flatMap((row) => {
          return row.eventType === "input.prompt" && row.runId
            ? [row.runId]
            : [];
        }),
      ),
    ].sort();
  }
  function metadata() {
    return chat.requestReadThreadMetadata(owner.actor, threadId, [200]);
  }
  async function interaction(payload: object) {
    const body = new URLSearchParams({
      payload: JSON.stringify(payload),
    }).toString();
    return await accept(
      setupApp({ context, routes: slackInteractiveRoutes })(
        slackInteractiveContract,
      ).post({
        body,
        extraHeaders: {
          "content-type": "application/x-www-form-urlencoded",
          ...slack.signedSlackIngressHeaders(body),
        },
      }),
      [200],
    );
  }
  async function openSelector() {
    const buttons = array(object({ action_id: string(), value: string() }));
    const messageSchema = object({
      blocks: array(object({ elements: zUnknown().optional() })).optional(),
    });
    const blocks = context.mocks.slack.chat.postMessage.mock.calls.flatMap(
      ([message]) => {
        const parsed = messageSchema.safeParse(message);
        return parsed.success ? (parsed.data.blocks ?? []) : [];
      },
    );
    const action = blocks
      .flatMap((block) => {
        const parsed = buttons.safeParse(block.elements);
        return parsed.success ? parsed.data : [];
      })
      .find((button) => {
        return button.action_id === "switch_model";
      });
    if (!action) {
      throw new Error("Expected Slack to receive a model recovery button");
    }
    await interaction({
      type: "block_actions",
      trigger_id: "slack-model-recovery-trigger",
      team: { id: home.teamId },
      user: { id: user },
      channel: { id: channel },
      actions: [action],
    });
    await flushWaitUntilForTest();
    const updated = views.update.mock.lastCall?.[0];
    const view = object({
      view: object({
        callback_id: string(),
        private_metadata: string(),
        blocks: array(zUnknown()),
      }),
    }).parse(updated).view;
    return {
      view,
      submit(model: string, sender = user) {
        return interaction({
          type: "view_submission",
          team: { id: home.teamId },
          user: { id: sender },
          view: {
            callback_id: view.callback_id,
            private_metadata: view.private_metadata,
            state: {
              values: {
                model: { selection: { selected_option: { value: model } } },
              },
            },
          },
        });
      },
    };
  }
  return {
    owner,
    primaryId,
    first,
    threadId,
    root,
    next,
    deliver,
    events,
    runIds,
    metadata,
    openSelector,
  };
}

async function failedInbox(
  reason: "invalid_credentials" | "usage_limit" = "usage_limit",
  proveAccount = false,
) {
  const inbox = await slackInbox(proveAccount);
  await complete(inbox.first, reason);
  const failed = await runs.readRun(inbox.owner.actor, inbox.first.runId);
  expect(failed).toMatchObject({ status: "failed", failureReason: reason });
  return inbox;
}

test(
  "integration-model-recovery-slack-001 recovering with another Slack subscription continues exactly once",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await slackInbox();
    const { actor } = inbox.owner;
    const [replacement] = await Promise.all([
      authorizeClaude(actor),
      complete(inbox.first, "usage_limit"),
    ]);
    const [failed, before] = await Promise.all([
      runs.readRun(actor, inbox.first.runId),
      inbox.runIds(),
    ]);
    expect(failed).toMatchObject({
      status: "failed",
      failureReason: "usage_limit",
    });
    expect(before).toStrictEqual([inbox.first.runId]);
    await activate(actor, replacement);
    const continued = await inbox.next();
    expect(continued.prompt).toContain("continue");
    expect(threadOf(continued)).toBe(inbox.threadId);
    expect(slackStatuses()).toContainEqual(
      expect.objectContaining({
        channel_id: channel,
        thread_ts: inbox.root,
        status: "processing",
      }),
    );
    await activate(actor, replacement);
    await complete(continued);
    expect(slackStatuses().at(-1)).toMatchObject({
      channel_id: channel,
      thread_ts: inbox.root,
      status: "active",
    });
    await expect(inbox.runIds()).resolves.toStrictEqual(
      [inbox.first.runId, continued.runId].sort(),
    );
  },
);

test(
  "integration-model-recovery-slack-004 reauthorizing a Slack subscription leaves an exhausted account alone",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await failedInbox("usage_limit", true);
    await expect(
      authorizeClaude(inbox.owner.actor, {
        primary: true,
        reconnectId: inbox.primaryId,
      }),
    ).resolves.toBe(inbox.primaryId);
    await expect(inbox.runIds()).resolves.toStrictEqual([inbox.first.runId]);
  },
);

test(
  "integration-model-recovery-slack-003 reauthorizing the failed Slack subscription continues the Chat once",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await slackInbox(true);
    const { actor } = inbox.owner;
    mockClaudeCodeTokenEndpoint({
      accountEmail: "primary-recovery@example.test",
    });
    const [started] = await Promise.all([
      auth.requestClaudeCodeStart(actor, "personal", [200], {
        mode: "reconnect",
        modelProviderId: inbox.primaryId,
      }),
      complete(inbox.first, "invalid_credentials"),
    ]);
    if (started.status !== 200) {
      throw new Error("Expected the member's Claude reconnect session");
    }
    const authorized = await auth.requestClaudeCodeComplete(
      actor,
      started.body.sessionToken,
      "claude-recovery-authorization",
      [200],
    );
    if (authorized.status !== 200) {
      throw new Error("Expected the member to grant Claude access");
    }
    await flushWaitUntilForTest();
    const reconnected = authorized.body.provider.id;
    const continued = await inbox.next();
    const [runIds] = await Promise.all([inbox.runIds(), complete(continued)]);

    expect(reconnected).toBe(inbox.primaryId);
    expect(continued.prompt).toContain("continue");
    expect(threadOf(continued)).toBe(inbox.threadId);
    expect(runIds).toStrictEqual([inbox.first.runId, continued.runId].sort());
  },
);

test(
  "integration-model-recovery-slack-012 continues the failed DM on GPT Luna without changing the Astra default",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await slackInbox();
    const { actor } = inbox.owner;
    const preference = setupApp({ context, routes: userModelPreferenceRoutes })(
      userModelPreferenceContract,
    );
    async function linkGptDefault() {
      mockCodexDeviceAuthProvider();
      const started = await auth.requestCodexStart(actor, "personal", [200], {
        mode: "add",
      });
      if (started.status !== 200) {
        throw new Error("Expected the member's ChatGPT authorization");
      }
      await auth.requestCodexComplete(actor, started.body.sessionToken, [200]);
      await accept(
        preference.update({
          headers: session(actor),
          body: { selectedModel: "gpt-6-astra", serviceTier: null },
        }),
        [200],
      );
    }
    await Promise.all([
      complete(inbox.first, "usage_limit"),
      linkGptDefault(),
      chat.renameThread(actor, inbox.threadId, "Release checklist recovery"),
    ]);
    const statusesBefore = slackStatuses().length;

    const selector = await inbox.openSelector();
    const saved = await selector.submit("gpt-6-luna");
    const [continued, replayed] = await Promise.all([
      inbox.next(),
      selector.submit("gpt-6-luna"),
    ]);
    const [metadata, defaults, runIds] = await Promise.all([
      inbox.metadata(),
      accept(preference.get({ headers: session(actor) }), [200]),
      inbox.runIds(),
      complete(continued),
    ]);

    const view = JSON.stringify(selector.view.blocks);
    expect(view).toMatch(/ChatGPT/u);
    expect(view).toMatch(/credit/iu);
    expect(JSON.stringify(saved.body)).not.toContain("no longer current");
    expect(metadata.body).toMatchObject({ selectedModel: "gpt-6-luna" });
    expect(defaults.body).toMatchObject({ selectedModel: "gpt-6-astra" });
    expect(continued.prompt).toContain("continue");
    expect(threadOf(continued)).toBe(inbox.threadId);
    expect(slackStatuses().slice(statusesBefore)).toContainEqual(
      expect.objectContaining({ channel_id: channel, status: "processing" }),
    );
    expect(replayed.status).toBe(200);
    expect(runIds).toStrictEqual([inbox.first.runId, continued.runId].sort());
  },
);

test(
  "integration-model-recovery-slack-009 activating another subscription leaves an archived Slack conversation alone",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await failedInbox();
    const { actor } = inbox.owner;
    await chat.requestSetThreadArchived(actor, inbox.threadId, true, [204]);
    const replacement = await authorizeClaude(actor);
    await activate(actor, replacement);
    await expect(inbox.metadata()).resolves.toMatchObject({
      body: { archived: true },
    });
    await expect(inbox.runIds()).resolves.toStrictEqual([inbox.first.runId]);
  },
);

test(
  "integration-model-recovery-slack-013 a Slack selector rejects another sender and a stale submission",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await failedInbox();
    const { actor } = inbox.owner;
    const selector = await inbox.openSelector();
    const originalSelection = await inbox.metadata();
    await selector.submit("auto", "U_OTHER_MEMBER");
    await expect(inbox.metadata()).resolves.toMatchObject({
      body: originalSelection.body,
    });
    await chat.requestUpdateThreadModelSelection(
      actor,
      inbox.threadId,
      "claude-sonnet-5-5",
      [204],
    );
    const stale = await selector.submit("auto");
    expect(JSON.stringify(stale.body)).toContain("no longer current");
    await expect(inbox.metadata()).resolves.toMatchObject({
      body: { selectedModel: "claude-sonnet-5-5" },
    });
  },
);

test(
  "integration-model-recovery-slack-014 opens the model selector after the prior subscription was removed",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await slackInbox();
    const { actor } = inbox.owner;
    await complete(inbox.first);
    await chat.requestUpdateThreadModelSelection(
      actor,
      inbox.threadId,
      "claude-fable-5-1",
      [204],
    );
    await accept(
      setupApp({ context, routes: meModelProvidersDeleteRoutes })(
        personalModelProvidersByTypeContract,
      ).delete({
        params: { type: "claude-code-oauth-token" },
        headers: session(actor),
      }),
      [204],
    );
    await inbox.deliver("Continue the release checklist", true);
    const events = await inbox.events();
    expect(
      events.map((event) => {
        return event.eventType;
      }),
    ).toContain("output.error");
    const selector = await inbox.openSelector();
    await selector.submit("auto");
    await expect(inbox.metadata()).resolves.toMatchObject({
      body: { selectedModel: "auto" },
    });
  },
);

test(
  "chat-callbacks.bdd-049 keeps Slack recovery bound to the launched Codex subscription after a default change",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const channelId = "C123";
    function slackReply() {
      context.mocks.slack.chat.postMessage.mockResolvedValue({
        ok: true,
        channel: channelId,
        ts: "1753257600.000110",
      });
    }
    let installed = false;
    const owner = await publicChatActor(context, {
      restoreEnvironment: slackReply,
      beforeWorkspaceCleanup: async (actor) => {
        if (installed) {
          await slack.requestSlackDisconnect(actor, "uninstall", [200]);
        }
      },
    });
    const actor = owner.actor;
    slack.configureSlackAppMocks();
    slackReply();
    mockCodexDeviceAuthProvider();
    const [workspace, codex] = await owner.run(() => {
      return Promise.all([
        slack.installSlackWorkspace(actor),
        auth.requestCodexStart(actor, "personal", [200], { mode: "add" }),
      ]);
    });
    installed = true;
    if (codex.status !== 200) {
      throw new Error("Expected a started personal Codex authorization");
    }
    await auth.requestCodexComplete(actor, codex.body.sessionToken, [200]);
    await runs.updateUserModelPreference(actor, "gpt-6-astra");
    await owner.run(() => {
      return slack.postSlackEvent(workspace.teamId, {
        type: "app_mention",
        user: workspace.installerSlackUserId,
        channel: channelId,
        channel_type: "channel",
        ts: "1753257600.000100",
        text: `<@${workspace.botUserId}> Check the release checklist`,
      });
    });
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    expect(execution.cliAgentType).toBe("codex");
    await runs.updateUserModelPreference(actor, owner.model);

    const previouslySent =
      context.mocks.slack.chat.postMessage.mock.calls.length;
    const failure =
      "You've hit your usage limit. Upgrade to Pro or try again later.";
    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 1,
        failureReason: "usage_limit",
        error: failure,
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    const [events, saved] = await Promise.all([
      readProjectedChatEvents(context, {
        threadId: threadOf(execution),
        headers: session(actor),
      }),
      runs.readRun(actor, execution.runId),
    ]);
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "run.failed",
        runId: execution.runId,
        failureReason: "usage_limit",
        content: expect.stringContaining("usage allowance has been reached"),
      }),
    );
    expect(saved).toMatchObject({
      status: "failed",
      failureReason: "usage_limit",
      source: { providerType: "codex-oauth-token", model: "gpt-6-astra" },
    });
    const replies = context.mocks.slack.chat.postMessage.mock.calls
      .slice(previouslySent)
      .map(([message]) => {
        return object({ text: string().optional() }).parse(message).text ?? "";
      })
      .join("\n");
    expect(replies).toContain("Your ChatGPT (Codex) subscription");
    expect(replies).toContain("?settings=model");
    expect(replies).toContain('reply "continue"');
    expect(replies).not.toContain(failure);
  },
);

test(
  "integration-model-recovery-slack-010 leaves the manual Slack continuation alone when a member switches subscriptions",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await failedInbox();
    const prompt = "Continue manually with the rollout plan";
    await inbox.deliver(prompt, true);
    const manual = await inbox.next();
    expect(manual.prompt).toContain(prompt);
    expect(threadOf(manual)).toBe(inbox.threadId);
    await complete(manual);

    const { actor } = inbox.owner;
    const replacement = await authorizeClaude(actor);
    expect(replacement).not.toBe(inbox.primaryId);
    await activate(actor, replacement);
    await expect(inbox.runIds()).resolves.toStrictEqual(
      [inbox.first.runId, manual.runId].sort(),
    );
    expect(runs.unobservedDispatches(inbox.owner.runnerGroup)).toStrictEqual(
      [],
    );
  },
);
