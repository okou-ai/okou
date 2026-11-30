import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  installS3Fixture,
  uploadTemplateFile,
} from "./helpers/template-publish-fixture";

const context = testContext();
const fixture = createChatEventsFixture(context);
const runs = createRunsApi(context);
const webhooks = createWebhookCallbackApi(context);

type ChatOwner = Awaited<ReturnType<typeof publicChatActor>>;

async function launch(owner: ChatOwner, prompt: string) {
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      { model: owner.model, prompt, clientEventId: randomUUID() },
      [201],
    ),
    [201],
  );
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  return {
    runId: execution.runId,
    threadId: sent.body.threadId,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

describe("CHAT-02: auto-send after failures", () => {
  it(
    "chat-callbacks.bdd-064 keeps a failed request and its attachment in the direct Run context",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const s3 = installS3Fixture(context);
      const anchor = await launch(owner, "Anchor the conversation");
      await fixture.completeChatRunOk(anchor.runId, anchor.headers);
      await flushWaitUntilForTest();
      const filename = "request-notes.txt";
      const fileId = await uploadTemplateFile(
        context,
        owner.actor,
        s3,
        { filename, contentType: "text/plain" },
        Buffer.from("Attachment the failed request relied on"),
      );
      const failedText = "preserve this request and its attachment";
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId: anchor.threadId,
            clientEventId: randomUUID(),
            prompt: failedText,
            hasTextContent: true,
            userMessage: {
              version: 1,
              parts: [
                {
                  type: "file",
                  fileId,
                  filenameSnapshot: filename,
                  contentType: "text/plain",
                },
                { type: "text", text: failedText },
              ],
            },
          },
          [201],
        ),
        [201],
      );
      const failed = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(failed.runId, failed.sandboxToken);
      await webhooks.requestAgentComplete(
        { runId: failed.runId, exitCode: 1, error: "Sandbox crashed" },
        { authorization: `Bearer ${failed.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      const probeText = "What happened to my last request?";
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId: anchor.threadId,
            prompt: probeText,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        [201],
      );
      const probe = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(probe.runId, probe.sandboxToken);
      const runContext = probe.appendSystemPrompt ?? "";
      expect(probe.prompt).toBe(probeText);
      expect(probe.nativeContinuation.sessionId).toBeNull();
      expect(runContext).toContain("# Incomplete Rounds Context");
      expect(runContext.match(/RUN_STATUS: failed/gu)).toHaveLength(1);
      expect(runContext).toContain(failedText);
      expect(runContext).toContain(`[Web file] ${filename} (text/plain)`);
      expect(runContext).toContain(fileId);
    },
  );
});
