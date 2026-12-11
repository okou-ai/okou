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
  entitledChatActor,
  connectSubscriptionPiModel,
  sendChatRun,
  sendWaitingChatInput,
  completeChatRunOk,
  cancelChatRun: cancelAndAcknowledge,
} = createChatEventsFixture(context);

async function cancelChatRun(actor: ApiTestUser, runId: string) {
  const input = await api.executionInput(runId);
  await cancelAndAcknowledge(actor, runId, {
    authorization: `Bearer ${input.sandboxToken}`,
  });
}

describe("CHAT-02: composer image model", () => {
  it("uses a queued image model choice in the run prompt and provider request", async () => {
    const { actor } = await entitledChatActor();
    await connectSubscriptionPiModel(actor);
    await api.updateUserModelPreference(actor, "gpt-6-astra");
    if (!actor.orgId) {
      throw new Error("An image model selection requires a workspace");
    }
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId: actor.orgId },
      { [FeatureSwitchKey.ComposerImageModelPicker]: true },
    );
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", "1");
    const first = await sendChatRun(actor, { prompt: "Occupy the run slot" });
    const firstExecution = await api.executionInput(first.runId);
    const text = "Illustrate a lighthouse under a violet sky.";
    const waiting = await sendWaitingChatInput(actor, {
      threadId: first.threadId,
      prompt: text,
      userMessage: {
        version: 1,
        parts: [{ type: "text", text }, imageModelContextPart("ideogram/v4")],
      },
    });
    await chat.updateUserModelPreference(
      actor,
      "gpt-6-astra",
      "google/nano-banana-2-lite",
    );
    await completeChatRunOk(
      first.runId,
      { authorization: `Bearer ${firstExecution.sandboxToken}` },
      {
        cliAgentType: "codex",
        cliAgentSessionId: "0193abcd-ef01-7234-89ab-cdef01234567",
      },
    );
    await flushWaitUntilForTest();
    const picked = await waiting.launchedRun();
    const execution = await api.executionInput(picked.runId);
    expect(execution.nativeContinuation.generationRunId).toBe(first.runId);
    expect(execution.appendSystemPrompt).toContain(
      "printenv OKOU_RUN_IMAGE_MODEL",
    );
    expect(execution.cliAgentType).toBe("codex");
    expect(execution.platformEnvironment.OKOU_RUN_IMAGE_MODEL).toBe(
      "ideogram-4",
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
