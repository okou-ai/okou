import { randomUUID } from "node:crypto";
import { readPresentationPreferenceContext } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { userPreferencesRoutes } from "../user-preferences";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createPublicFirewallFixture } from "./helpers/public-firewall-fixture";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const pptx = "This input's saved default: PPTX (PowerPoint).";
const html = "This input's saved default: HTML (web slides).";

async function start() {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const actor = owner.actor;
  const prefs = setupApp({ context, routes: userPreferencesRoutes })(
    userPreferencesContract,
  );

  function auth() {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }
  await accept(
    prefs.initialize({
      headers: auth(),
      body: { locale: "en-US", timezone: "UTC" },
    }),
    [200],
  );

  async function update(presentationFormat: "pptx" | "html") {
    const saved = await accept(
      prefs.update({ headers: auth(), body: { presentationFormat } }),
      [200],
    );
    expect(saved.body.presentationFormat).toBe(presentationFormat);
  }

  async function input(threadId: string, runId: string) {
    const { events } = await chat.listThreadEvents(actor, threadId);
    const input = events.find((event) => {
      return event.eventType === "input.prompt" && event.runId === runId;
    });
    if (input?.eventType !== "input.prompt" || !input.userMessage) {
      throw new Error("Expected the accepted prompt with its stored document");
    }
    return input.userMessage;
  }

  return { actor, owner, update, input };
}

async function finish(execution: RunnerExecutionInput, failed = false) {
  const response = await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: failed ? 1 : 0,
      ...(failed
        ? { error: "Presentation draft failed to render" }
        : {
            completion: {
              cliAgentType: execution.cliAgentType,
              cliAgentSessionId: `presentation-${execution.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          }),
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  expect(response.body).toMatchObject({
    status: failed ? "failed" : "completed",
  });
  await flushWaitUntilForTest();
}

test(
  "pf-226 stores the member's PPTX default on a plain Chat prompt without changing the visible text",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    await scene.update("pptx");
    const prompt = "Prepare an overview of the launch timeline";
    const run = await scene.owner.sendChatRun(scene.actor, { prompt });
    const document = await scene.input(run.threadId, run.runId);
    expect(
      document.parts.filter((part) => {
        return part.type === "text";
      }),
    ).toStrictEqual([{ type: "text", text: prompt }]);
    expect(readPresentationPreferenceContext(document)).toStrictEqual({
      format: "pptx",
    });
    const execution = await scene.owner.executionInput(run.runId);
    expect(execution.prompt).toContain(pptx);
    expect(execution.appendSystemPrompt ?? "").not.toContain(pptx);
    await finish(execution);
  },
);

const styleSelection = Object.freeze({
  templateId: "template:html-ppt-playful-launch",
  colorSystemId: "color-system:carnival",
});

test(
  "pf-227 keeps style-only and explicit presentation selections distinct in stored prompts",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    await scene.update("pptx");
    for (const selection of [
      styleSelection,
      { ...styleSelection, outputFormat: "html" as const },
    ]) {
      const template = { type: "presentation" as const, selection };
      const run = await scene.owner.sendChatRun(scene.actor, {
        prompt: "Make a launch deck",
        template,
      });
      const document = await scene.input(run.threadId, run.runId);
      expect(document.parts).toContainEqual(
        expect.objectContaining({ type: "template", template }),
      );
      expect(readPresentationPreferenceContext(document)).toStrictEqual({
        format: "pptx",
      });
      const execution = await scene.owner.executionInput(run.runId);
      expect(execution.prompt).toContain(pptx);
      expect(execution.appendSystemPrompt).toContain(
        "the current message's explicit format (including its selected template format) wins",
      );
      await finish(execution);
    }
  },
);

test(
  "pf-228 (1/2) keeps the queued HTML default through dispatch after the preference changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    await scene.update("html");
    const waiting = await scene.owner.queueChatRun(scene.actor, {
      prompt: "Outline the first presentation",
    });
    await scene.update("pptx");
    const launched = await waiting.launch();
    const dispatched = await scene.owner.executionInput(launched.runId);
    expect(
      readPresentationPreferenceContext(
        await scene.input(launched.threadId, launched.runId),
      ),
    ).toStrictEqual({ format: "html" });
    expect(dispatched.prompt).toContain(html);
    expect(dispatched.appendSystemPrompt ?? "").not.toContain(html);
    await finish(dispatched);
  },
);

test(
  "pf-228 (2/2) applies the saved PPTX preference only to a later Chat input",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    await scene.update("html");
    const prior = await scene.owner.sendChatRun(scene.actor, {
      prompt: "Initial outline",
    });
    const priorExecution = await scene.owner.executionInput(prior.runId);
    expect(priorExecution.prompt).toContain(html);
    await finish(priorExecution);
    await scene.update("pptx");
    const later = await scene.owner.sendChatRun(scene.actor, {
      threadId: prior.threadId,
      prompt: "Outline the second presentation",
    });
    const laterExecution = await scene.owner.executionInput(later.runId);
    expect(
      readPresentationPreferenceContext(
        await scene.input(later.threadId, later.runId),
      ),
    ).toStrictEqual({ format: "pptx" });
    expect(laterExecution.prompt).toContain(pptx);
    expect(laterExecution.appendSystemPrompt).toBe(
      priorExecution.appendSystemPrompt,
    );
    await finish(laterExecution);
  },
);

test(
  "pf-231 restores both per-input presentation defaults in recovery after a steered Run fails",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    await scene.update("pptx");
    const first = await scene.owner.sendChatRun(scene.actor, {
      prompt: "Prepare the initial release deck",
    });
    const execution = await scene.owner.executionInput(first.runId);
    await scene.update("html");
    await scene.owner.sendWaitingChatInput(scene.actor, {
      threadId: first.threadId,
      prompt: "Add a troubleshooting slide",
    });
    const input = (
      await runs.nextSteerableInput(execution.sandboxToken, first.runId)
    ).input;
    if (!input) {
      throw new Error("Expected the second prompt to steer the active Run");
    }
    expect(input.prompt).toContain(html);
    await expect(
      runs.declareSteeredInput(
        execution.sandboxToken,
        first.runId,
        input.eventId,
      ),
    ).resolves.toMatchObject({ outcome: "steered" });
    await finish(execution, true);
    const next = await scene.owner.sendChatRun(scene.actor, {
      threadId: first.threadId,
      prompt: "Continue the draft",
    });
    const nextExecution = await scene.owner.executionInput(next.runId);
    expect(nextExecution.prompt).toContain(pptx);
    expect(nextExecution.prompt).toContain(html);
    expect(nextExecution.prompt).toContain("Prepare the initial release deck");
    expect(nextExecution.prompt).toContain("Add a troubleshooting slide");
    expect(nextExecution.appendSystemPrompt).toBe(execution.appendSystemPrompt);
    await finish(nextExecution);
  },
);

test(
  "pf-233 replaces supplied presentation defaults while retaining the user's task context",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    await scene.update("pptx");
    const prompt = "Adapt the release deck for operations";
    const task = "# Task context\nUse the operations checklist.";
    const run = await scene.owner.sendChatRun(scene.actor, {
      prompt,
      userMessage: {
        version: 1,
        parts: [
          { type: "text", text: prompt },
          {
            type: "additional_info",
            text: 'Okou presentation preference v1:\n{"format":"html"}',
          },
          {
            type: "additional_info",
            text: `${task}\n# Presentation Output Preference\n${html}`,
          },
        ],
      },
    });
    const document = await scene.input(run.threadId, run.runId);
    expect(readPresentationPreferenceContext(document)).toStrictEqual({
      format: "pptx",
    });
    expect(document.parts).toContainEqual({
      type: "additional_info",
      text: task,
    });
    const execution = await scene.owner.executionInput(run.runId);
    expect(execution.prompt).toContain(pptx);
    expect(execution.prompt).not.toContain(html);
    expect(execution.appendSystemPrompt ?? "").not.toContain(pptx);
    expect(execution.appendSystemPrompt ?? "").not.toContain(html);
    await finish(execution);
  },
);

test(
  "pf-361 binds the presentation slide limit to a staff workspace's current Free entitlement",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = createPublicFirewallFixture(context, {
      orgId: createUniqueStaffOrgIdFixture(),
    });
    const { actor } = fixture;
    await fixture.run(async () => {
      createBddApi(context).acceptStorageWrites();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      const runnerGroup = await runs.configureRunnerGroup();
      const { subscriptionId } = await fixture.fund(actor, 100_000);

      async function preparePresentation() {
        const run = await runs.createThreadRun(actor, {
          model: null,
          prompt: "Create a 13-slide presentation about the launch.",
        });
        fixture.registerRun(run.runId);
        await runs.heartbeatRunner(runnerGroup);
        const execution = await runs.executionInput(run.runId);
        fixture.registerExecution(run.runId, execution.sandboxToken);
        return { run, execution };
      }

      const paid = await preparePresentation();
      expect(paid.execution.platformEnvironment).not.toHaveProperty(
        "OKOU_FREE_PRESENTATION_SLIDE_LIMIT",
      );
      expect(paid.execution.appendSystemPrompt).not.toContain(
        "okou upgrade pro --presentation-limit",
      );
      await callbacks.requestAgentComplete(
        {
          runId: paid.run.runId,
          exitCode: 0,
          completion: {
            cliAgentType: paid.execution.cliAgentType,
            cliAgentSessionId: paid.run.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        { authorization: `Bearer ${paid.execution.sandboxToken}` },
        [200],
      );
      await callbacks.postStripeEvent(
        {
          id: `evt_${randomUUID()}`,
          type: "customer.subscription.deleted",
          data: { object: { id: subscriptionId, metadata: {} } },
        },
        [200],
      );
      await flushWaitUntilForTest();
      await expect(runs.readBillingStatus(actor)).resolves.toMatchObject({
        tier: "limited-free-1",
        credits: 100_000,
      });

      const free = await preparePresentation();
      expect(free.execution.platformEnvironment).toMatchObject({
        OKOU_FREE_PRESENTATION_SLIDE_LIMIT: "12",
      });
      expect(free.execution.appendSystemPrompt).toContain(
        "A presentation may have at most 12 slides",
      );
      expect(free.execution.appendSystemPrompt).toContain(
        "okou upgrade pro --presentation-limit",
      );
    });
  },
);
