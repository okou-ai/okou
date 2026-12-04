import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createImageIoTestApp, tokenRequest } from "./helpers/public-image-run";

const context = testContext();
const {
  api,
  chat,
  entitledNativeChatActor,
  sendChatRun,
  sendWaitingChatInput,
  cancelChatRun: cancelAndAcknowledge,
} = createChatEventsFixture(context);

async function cancelChatRun(actor: ApiTestUser, runId: string) {
  const input = await api.executionInput(runId);
  await cancelAndAcknowledge(actor, runId, {
    authorization: `Bearer ${input.sandboxToken}`,
  });
}

async function expectImageGuidance(
  runId: string,
  model: string,
): Promise<void> {
  const run = await api.executionInput(runId);
  expect(run.appendSystemPrompt).toContain(
    `Built-in image generation uses \`${model}\` for this run.`,
  );
}

describe("CHAT-02: run image model through public prompts", () => {
  it("keeps a run's image guidance stable and applies member changes to subsequent turns", async () => {
    const { actor } = await entitledNativeChatActor();
    const first = await sendChatRun(actor, {
      prompt: "image model comes from the global default",
    });
    await expectImageGuidance(first.runId, "gpt-image-2");
    await cancelChatRun(actor, first.runId);

    await chat.updateUserModelPreference(
      actor,
      "claude-fable-5-1",
      "fal-ai/flux-pro/v1.1",
    );
    const second = await sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "existing thread follows the member image model",
    });
    await expectImageGuidance(second.runId, "flux-pro-1.1");
    await chat.updateUserModelPreference(
      actor,
      "claude-fable-5-1",
      "fal-ai/nano-banana-2",
    );
    await expectImageGuidance(second.runId, "flux-pro-1.1");
    const prompt = (await api.executionInput(second.runId)).appendSystemPrompt;
    expect(prompt).toContain(
      "This model is fixed for the run. Do not pass `--model` to image generation commands.",
    );
    expect(prompt).toContain(
      "Image generation through a connected third-party service chooses its model separately; this setting does not apply to that path.",
    );
    expect(prompt).toContain("# Restricted Explicit Content");
    await cancelChatRun(actor, second.runId);

    const third = await sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "next run sees the new image model",
    });
    await expectImageGuidance(third.runId, "nano-banana-2");
    await cancelChatRun(actor, third.runId);
  }, 90_000);

  it("uses the member image model when an organization slot releases", async () => {
    const { actor } = await entitledNativeChatActor();
    await chat.updateUserModelPreference(
      actor,
      "claude-fable-5-1",
      "fal-ai/flux-pro/v1.1",
    );
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", "1");
    const blocker = await sendChatRun(actor, {
      prompt: "occupy the organization slot",
    });
    const waiting = await sendWaitingChatInput(actor, {
      prompt: "queued image model guidance",
    });
    await cancelChatRun(actor, blocker.runId);
    await flushWaitUntilForTest();
    const picked = await waiting.launchedRun();
    expect(
      (await api.executionInput(picked.runId)).appendSystemPrompt,
    ).toContain("Built-in image generation uses `flux-pro-1.1` for this run.");
    await cancelChatRun(actor, picked.runId);
  }, 90_000);

  it("uses a queued image model choice in the run prompt and provider request", async () => {
    const { actor } = await entitledNativeChatActor();
    if (!actor.orgId) {
      throw new Error("An image model selection requires a workspace");
    }
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId: actor.orgId },
      { [FeatureSwitchKey.ComposerImageModelPicker]: true },
    );
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", "1");
    const blocker = await sendChatRun(actor, { prompt: "Occupy the run slot" });
    const text = "Illustrate a lighthouse under a violet sky.";
    const waiting = await sendWaitingChatInput(actor, {
      prompt: text,
      userMessage: {
        version: 1,
        parts: [{ type: "text", text }, imageModelContextPart("ideogram/v4")],
      },
    });
    await chat.updateUserModelPreference(
      actor,
      "claude-fable-5-1",
      "google/nano-banana-2-lite",
    );
    await cancelChatRun(actor, blocker.runId);
    await flushWaitUntilForTest();
    const picked = await waiting.launchedRun();
    const execution = await api.executionInput(picked.runId);
    expect(execution.appendSystemPrompt).toContain(
      "Built-in image generation uses `ideogram-4` for this run.",
    );
    let ideogramCalls = 0;
    server.use(
      http.post("https://queue.fal.run/ideogram/v4", () => {
        ideogramCalls += 1;
        return new HttpResponse(null, { status: 429 });
      }),
    );
    context.mocks.ably.createTokenRequest.mockResolvedValue(tokenRequest);
    const response = await createImageIoTestApp(context).request(
      "/api/image-io/generate",
      {
        method: "POST",
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
        body: JSON.stringify({ prompt: text }),
      },
    );
    expect(response.status).toBe(502);
    expect(ideogramCalls).toBe(1);
    await cancelChatRun(actor, picked.runId);
  }, 90_000);
});
