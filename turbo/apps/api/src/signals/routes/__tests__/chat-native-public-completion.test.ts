import { personalModelProvidersByTypeContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);

async function scene(framework: "claude-code" | "codex") {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const actor = owner.actor;
  const model =
    framework === "claude-code" ? "claude-fable-5-1" : "gpt-6-astra";
  if (framework === "codex") {
    await createBddIntegrationApi(context).configureNativeSubscriptionModels(
      actor,
    );
  }
  async function start(prompt: string, threadId?: string) {
    const run = await owner.sendChatRun(actor, {
      model,
      prompt,
      ...(threadId ? { threadId } : {}),
    });
    const execution = await owner.executionInput(run.runId);
    expect(execution.cliAgentType).toBe(framework);
    return { ...run, execution };
  }

  return { actor, owner, start, framework };
}

function complete(
  execution: RunnerExecutionInput,
  sessionId: string,
  options: {
    readonly exitCode?: 0 | 1;
    readonly reportProviderFailure?: boolean;
    readonly status?: 200 | 400;
  } = {},
) {
  return callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: options.exitCode ?? 0,
      ...(options.reportProviderFailure
        ? { failureReason: "provider_overloaded" }
        : {}),
      completion: {
        cliAgentType: execution.cliAgentType,
        cliAgentSessionId: sessionId,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [options.status ?? 200],
  );
}

const completed = Object.freeze({ success: true, status: "completed" });

async function verifyAcceptedCompletion(framework: "claude-code" | "codex") {
  const { actor, start } = await scene(framework);
  const first = await start("Create the incident notes");
  const sessionId = `original-${first.runId}`;
  expect(
    (
      await complete(first.execution, sessionId, {
        reportProviderFailure: true,
      })
    ).body,
  ).toStrictEqual(completed);
  await flushWaitUntilForTest();
  const persisted = await runs.readThreadRunOutcome(
    actor,
    first.threadId,
    first.runId,
  );
  expect(persisted).toMatchObject({
    status: "completed",
  });
  expect(persisted.failureReason).toBeUndefined();
  expect((await complete(first.execution, sessionId)).body).toStrictEqual(
    completed,
  );
  expect(
    (await complete(first.execution, sessionId, { exitCode: 1 })).body,
  ).toStrictEqual(completed);
  expect(
    (await complete(first.execution, "different-session", { status: 400 }))
      .body,
  ).toMatchObject({
    error: {
      message: expect.stringContaining("Final output does not exactly match"),
    },
  });
  const late = await callbacks.requestAgentComplete(
    {
      runId: first.runId,
      exitCode: 1,
      failureReason: "provider_overloaded",
      error: "late provider error",
    },
    { authorization: `Bearer ${first.execution.sandboxToken}` },
    [200],
  );
  expect(late.body).toStrictEqual(completed);
  expect((await complete(first.execution, sessionId)).body).toStrictEqual(
    completed,
  );
  const final = await runs.readThreadRunOutcome(
    actor,
    first.threadId,
    first.runId,
  );
  expect(final.failureReason).toBeUndefined();
  return final;
}

async function verifySuccessor(framework: "claude-code" | "codex") {
  const { actor, start } = await scene(framework);
  const first = await start("Start the engineering notes");
  const original = `original-${first.runId}`;
  const successor = `successor-${first.runId}`;
  expect((await complete(first.execution, original)).body).toStrictEqual(
    completed,
  );
  await flushWaitUntilForTest();
  const second = await start("Add the deployment steps", first.threadId);
  expect(second.execution.nativeContinuation).toMatchObject({
    sessionId: original,
    generationRunId: first.runId,
  });
  expect((await complete(second.execution, successor)).body).toStrictEqual(
    completed,
  );
  await flushWaitUntilForTest();
  expect(
    (await runs.readThreadRunOutcome(actor, first.threadId, second.runId))
      .status,
  ).toBe("completed");
  expect((await complete(first.execution, original)).body).toStrictEqual(
    completed,
  );
  const next = await start("List the owners", first.threadId);
  await complete(next.execution, `final-${next.runId}`);
  await flushWaitUntilForTest();
  return {
    continuation: next.execution.nativeContinuation,
    successor,
    generationRunId: second.runId,
  };
}

test(
  "run-lifecycle-completion.bdd-034 (1/2) preserves accepted Claude completion and rejects conflicting output",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      verifyAcceptedCompletion("claude-code"),
    ).resolves.toMatchObject({
      status: "completed",
    });
  },
);

test(
  "run-lifecycle-completion.bdd-034 (2/2) keeps the successor Claude session after an earlier replay",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const next = await verifySuccessor("claude-code");
    expect(next.continuation).toMatchObject({
      sessionId: next.successor,
      generationRunId: next.generationRunId,
    });
  },
);

test(
  "run-lifecycle-completion.bdd-035 (1/2) preserves accepted Codex completion and rejects conflicting output",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyAcceptedCompletion("codex")).resolves.toMatchObject({
      status: "completed",
    });
  },
);

test(
  "run-lifecycle-completion.bdd-035 (2/2) keeps the successor Codex session after an earlier replay",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const next = await verifySuccessor("codex");
    expect(next.continuation).toMatchObject({
      sessionId: next.successor,
      generationRunId: next.generationRunId,
    });
  },
);

test(
  "model-catalog-009 preserves the pinned model and requests reconnection after the subscription disappears",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, start } = await scene("claude-code");
    const running = await start("Keep the currently admitted task active");
    const target = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    await accept(
      setupApp({ context, routes: meModelProvidersDeleteRoutes })(
        personalModelProvidersByTypeContract,
      ).delete({
        headers: { authorization: "Bearer clerk-session" },
        params: { type: "claude-code-oauth-token" },
      }),
      [204],
    );
    const sent = await chat.requestSendEvent(
      actor,
      {
        threadId: target.id,
        prompt: "Continue on the pinned subscription",
      },
      [201],
    );
    expect(sent.status).toBe(201);
    await flushWaitUntilForTest();
    const metadata = await chat.requestReadThreadMetadata(
      actor,
      target.id,
      [200],
    );
    expect(metadata.body).toMatchObject({ selectedModel: "claude-fable-5-1" });
    const { events } = await chat.listThreadEvents(actor, target.id);
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "input.rejected",
        error: "conflict",
      }),
    );
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "output.error",
        error: "conflict",
        content:
          "The selected subscription account is unavailable. Reconnect it before starting another run.",
      }),
    );
    await runs.requestCancelRun(actor, running.runId, [200]);
    await callbacks.requestAgentComplete(
      { runId: running.runId, exitCode: 137, error: "Run cancelled" },
      { authorization: `Bearer ${running.execution.sandboxToken}` },
      [200],
    );
  },
);

test(
  "pf-209 recovers the original and steered input documents in the next Run after a failure",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, owner, start } = await scene("claude-code");
    const firstText = "Build the deployment checklist.";
    const firstInfo = "Use the service inventory from the release ticket.";
    const secondText = "Include the rollback decision.";
    const secondInfo =
      "The switch back requires a database compatibility check.";
    const first = await owner.sendChatRun(actor, {
      prompt: firstText,
      userMessage: {
        version: 1,
        parts: [
          { type: "text", text: firstText },
          { type: "additional_info", text: firstInfo },
        ],
      },
    });
    const execution = await owner.executionInput(first.runId);
    await owner.sendWaitingChatInput(actor, {
      threadId: first.threadId,
      prompt: secondText,
      userMessage: {
        version: 1,
        parts: [
          { type: "text", text: secondText },
          { type: "additional_info", text: secondInfo },
        ],
      },
    });
    const { input } = await runs.nextSteerableInput(
      execution.sandboxToken,
      first.runId,
    );
    if (!input) {
      throw new Error("Expected the follow-up to steer the running Chat");
    }
    await expect(
      runs.declareSteeredInput(
        execution.sandboxToken,
        first.runId,
        input.eventId,
      ),
    ).resolves.toMatchObject({
      outcome: "steered",
    });
    expect(
      (
        await callbacks.requestAgentComplete(
          {
            runId: first.runId,
            exitCode: 1,
            error: "Deployment draft could not be assembled",
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        )
      ).body,
    ).toMatchObject({ status: "failed" });
    await flushWaitUntilForTest();
    const next = await start("Finish the checklist", first.threadId);
    expect(next.execution.prompt).toContain("# Incomplete Rounds Context");
    expect(next.execution.prompt).toContain(firstText);
    expect(next.execution.prompt).toContain(firstInfo);
    expect(next.execution.prompt).toContain(secondText);
    expect(next.execution.prompt).toContain(secondInfo);
    expect(next.execution.appendSystemPrompt).toBe(
      execution.appendSystemPrompt,
    );
    expect(
      (await complete(next.execution, `recovered-${next.runId}`)).body,
    ).toStrictEqual(completed);
    await flushWaitUntilForTest();
  },
);
