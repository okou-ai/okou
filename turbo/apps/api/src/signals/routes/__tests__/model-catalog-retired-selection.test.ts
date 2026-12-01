import { expect, test } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunReadsApi } from "./helpers/api-bdd-run-reads";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();

test(
  "model-catalog-007 canonicalizes a retired Fable selection on Web, MCP and the dispatched Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const mcp = createMcpWebApi(context);
    const token = mcp.authorize(actor)();
    const chat = createChatFilesBddApi(context);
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
    await owner.executionInput(sent.runId);
    await Promise.all([
      expectMcpSelection(),
      expect(chat.readThreadMetadata(actor, thread.id)).resolves.toMatchObject({
        selectedModel: "claude-fable-5-1",
      }),
      expect(
        createRunReadsApi(context).requestReadLogById(actor, sent.runId, [200]),
      ).resolves.toMatchObject({
        body: {
          selectedModel: "claude-fable-5-1",
          modelProvider: "claude-code-oauth-token",
        },
      }),
    ]);
  },
);
