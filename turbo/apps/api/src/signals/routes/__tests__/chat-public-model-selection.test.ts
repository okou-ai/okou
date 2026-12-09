import { orgOpenrouterPresetContract } from "@okouai/api-contracts/contracts/org-openrouter-preset";
import { personalModelProvidersByTypeContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { orgOpenrouterPresetRoutes } from "../org-openrouter-preset";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function finish(input: RunnerExecutionInput, threadId: string) {
  await callbacks.requestAgentComplete(
    {
      runId: input.runId,
      exitCode: 0,
      completion: {
        cliAgentType: input.cliAgentType,
        cliAgentSessionId: input.piSessionId ?? threadId,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    { authorization: `Bearer ${input.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

test(
  "model-identity-writes-004 (1/2) preserves a pinned personal model when a renamed Chat sends without a model",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const actor = owner.actor;
    const model = "claude-sonnet-5-5";
    const thread = await chat.createThread(actor, { model });
    await chat.updateThreadModelSelection(actor, thread.id, model, {
      reasoningEffort: "extra",
    });
    await chat.renameThread(actor, thread.id, "Release runbook");
    const launched = await owner.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Complete the rollout notes",
    });
    const execution = await owner.executionInput(launched.runId);
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({
      title: "Release runbook",
      selectedModel: model,
      modelSettings: { [model]: { effort: "extra" } },
    });
    const history = await chat.listThreadEvents(actor, thread.id);
    expect(history.events).toContainEqual(
      expect.objectContaining({
        eventType: "input.prompt",
        runId: launched.runId,
        userMessage: expect.objectContaining({
          parts: expect.arrayContaining([
            expect.objectContaining({ type: "model", selectedModel: model }),
          ]),
        }),
      }),
    );
    expect(execution).toMatchObject({
      cliAgentType: "claude-code",
      environment: expect.objectContaining({
        ANTHROPIC_MODEL: expect.stringMatching(/\S/u),
      }),
      secretConnectorMap: expect.objectContaining({
        CLAUDE_CODE_OAUTH_TOKEN: "claude-code-oauth-token",
      }),
    });
    await finish(execution, thread.id);
  },
);

test(
  "model-identity-writes-004 (2/2) keeps the admitted Run identity after switching the Chat to Auto",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const actor = owner.actor;
    const model = "claude-sonnet-5-5";
    const thread = await chat.createThread(actor, { model });
    const launched = await owner.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Keep the model selected for the admitted Run",
    });
    const execution = await owner.executionInput(launched.runId);
    expect(execution).toMatchObject({
      cliAgentType: "claude-code",
      environment: expect.objectContaining({
        ANTHROPIC_MODEL: expect.stringMatching(/\S/u),
      }),
      secretConnectorMap: expect.objectContaining({
        CLAUDE_CODE_OAUTH_TOKEN: "claude-code-oauth-token",
      }),
    });
    await chat.updateThreadModelSelection(actor, thread.id, null);
    await runs.requestCancelRun(actor, launched.runId, [200]);
    await callbacks.requestAgentComplete(
      { runId: launched.runId, exitCode: 137, error: "Run cancelled" },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({ selectedModel: "auto" });
    await expect(
      runs.readThreadRunOutcome(actor, thread.id, launched.runId),
    ).resolves.toMatchObject({ status: "cancelled" });
    const history = await chat.listThreadEvents(actor, thread.id);
    expect(history.events).toContainEqual(
      expect.objectContaining({
        eventType: "input.prompt",
        runId: launched.runId,
        userMessage: expect.objectContaining({
          parts: expect.arrayContaining([
            expect.objectContaining({ type: "model", selectedModel: model }),
          ]),
        }),
      }),
    );
  },
);

test(
  "model-identity-writes-006 starts a managed Auto Run without a personal subscription",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const actor = owner.actor;
    const providers = setupApp({
      context,
      routes: meModelProvidersDeleteRoutes,
    })(personalModelProvidersByTypeContract);
    await accept(
      providers.delete({
        headers: session(actor),
        params: { type: "claude-code-oauth-token" },
      }),
      [204],
    );
    const prompt = "Use the platform model";
    const launched = await owner.sendChatRun(actor, { model: null, prompt });
    const execution = await owner.executionInput(launched.runId);
    expect(execution).toMatchObject({ cliAgentType: "pi" });
    await expect(
      chat.readThreadMetadata(actor, launched.threadId),
    ).resolves.toMatchObject({ selectedModel: "auto" });
    const history = await chat.listThreadEvents(actor, launched.threadId);
    expect(history.events).toContainEqual(
      expect.objectContaining({
        eventType: "input.prompt",
        runId: launched.runId,
        userMessage: expect.objectContaining({
          parts: expect.arrayContaining([
            expect.objectContaining({ type: "text", text: prompt }),
          ]),
        }),
      }),
    );
    await finish(execution, launched.threadId);
  },
);

test(
  "pf-269 admits an Auto Run using the fully priced workspace preset",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const actor = owner.actor;
    if (!actor.orgId) {
      throw new Error("Expected the administrator's workspace");
    }
    owner.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId: actor.orgId },
      { [FeatureSwitchKey.OkouDebug]: true },
    );
    const openrouterPreset = "@preset/okou-1-0-dsf";
    const config = setupApp({ context, routes: orgOpenrouterPresetRoutes })(
      orgOpenrouterPresetContract,
    );
    const saved = await accept(
      config.update({ headers: session(actor), body: { openrouterPreset } }),
      [200],
    );
    expect(saved.body).toStrictEqual({ openrouterPreset });
    const launched = await owner.sendChatRun(actor, {
      model: null,
      prompt: "Summarize the incident review",
    });
    const execution = await owner.executionInput(launched.runId);
    expect(execution).toMatchObject({
      cliAgentType: "pi",
      piModelConfig: { model: openrouterPreset },
      modelUsageProvider: openrouterPreset,
    });
    await finish(execution, launched.threadId);
  },
);

test(
  "model-catalog-007 canonicalizes a retired Fable selection on Web, MCP and the dispatched Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const mcp = createMcpWebApi(context);
    const token = mcp.authorize(actor)();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5",
    });
    const currentSelection = {
      threadId: thread.id,
      kind: "created",
      selectedModel: "claude-fable-5-1",
    };
    async function expectMcpSelection() {
      const list = await mcp.call(token, "get_chat_thread_list");
      expect(list.isError).toBeFalsy();
      expect(list.structuredContent).toMatchObject({
        events: expect.arrayContaining([
          expect.objectContaining(currentSelection),
        ]),
      });
    }
    await expectMcpSelection();
    const sent = await owner.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Review the current rollout plan",
    });
    const execution = await owner.executionInput(sent.runId);
    expect(execution).toMatchObject({
      cliAgentType: "claude-code",
      environment: expect.objectContaining({
        ANTHROPIC_MODEL: "claude-fable-5-1",
      }),
      secretConnectorMap: expect.objectContaining({
        CLAUDE_CODE_OAUTH_TOKEN: "claude-code-oauth-token",
      }),
    });
    await Promise.all([
      expectMcpSelection(),
      expect(chat.readThreadMetadata(actor, thread.id)).resolves.toMatchObject({
        selectedModel: "claude-fable-5-1",
      }),
    ]);
  },
);
