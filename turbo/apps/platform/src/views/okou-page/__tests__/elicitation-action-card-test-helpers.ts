import {
  chatActionsContract,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
import { mockReview, reviewView } from "./chat-action-fixture.ts";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import type { ToolConfirmation } from "@okouai/api-contracts/contracts/mcp-connectors";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect } from "vitest";

import { setupPage } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";

export const ORIGIN = "https://app.okou.ai";

export type CallbackReceipt = {
  threadId?: string;
  prompt?: string;
  clientEventId?: string;
};

export function grantTarget() {
  return { slug: "gmail", toolName: "create_filter" };
}

export function grantPayload(): ToolConfirmation["payload"] {
  return {
    v: 1,
    grant: grantTarget(),
    message: "Allow this tool?",
    requestedSchema: {
      type: "object",
      properties: {
        duration: {
          type: "string",
          enum: ["1h", "24h", "7d", "always"],
          default: "1h",
        },
      },
      required: ["duration"],
    },
  };
}

export function createElicitationActionCardHelpers(context: TestContext) {
  function mockElicitationReceipt(
    requestId: string,
    result: boolean | Promise<boolean> = false,
  ) {
    context.mocks.api(
      chatInputStatusContract.get,
      async ({ params, respond }) => {
        expect(params.threadId).toBe(RUN_THREAD_ID);
        expect(params.eventId).toBe(requestId);
        const answered = await result;
        return respond(200, {
          threadId: params.threadId,
          eventId: params.eventId,
          status: answered ? "queued" : "unavailable",
          input: answered
            ? {
                eventId: requestId,
                seqId: 3,
                createdAt: new Date(0).toISOString(),
              }
            : null,
          replacement: null,
          runId: null,
          terminal: null,
        });
      },
    );
  }

  async function openChatWithAssistantText(
    text: string,
    onSendRequest?: (body: CallbackReceipt) => void,
    chatForms = true,
    remediation = false,
  ) {
    const runId = crypto.randomUUID();
    const events = [
      assistantEvent({ id: "elicitation-msg", runId, seqId: 1, text }),
      completedEvent({ id: "elicitation-done", runId, seqId: 2 }),
    ];
    const lifecycle = createChatRunFixtures(context).installRunChat({
      threadId: RUN_THREAD_ID,
      chatEvents: events,
      ...(onSendRequest ? { onSendRequest } : {}),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: {
        [FeatureSwitchKey.ChatForms]: chatForms,
        [FeatureSwitchKey.GoogleOAuthRemediation]: remediation,
      },
    });
    return lifecycle;
  }

  return { mockElicitationReceipt, openChatWithAssistantText };
}

export function toolReview(
  context: TestContext,
  requestId: string,
  threadId: string,
  grant?: ReturnType<typeof grantTarget>,
) {
  const actionId = crypto.randomUUID();
  const view = reviewView(
    {
      actionType: "mcp.elicitation",
      arguments: {
        elicitationId: requestId,
        payload: { v: 1, confirmation: "member", grant },
      },
    },
    actionId,
    { threadId },
  );
  const path = mockReview(context, view.request, actionId, view);
  const answers: Extract<ChatActionDecision, { choice: "respond" }>[] = [];
  context.mocks.api(chatActionsContract.decide, ({ params, body, respond }) => {
    if (params.actionId !== actionId || body.choice !== "respond") {
      throw new Error("Unexpected tool decision");
    }
    answers.push(body);
    const refused =
      body.answer.action !== "accept" ||
      body.answer.content?.approval_choice === "DENY_ONCE";
    return respond(200, {
      ...view,
      status: refused ? "denied" : "approved",
      continued: true,
    });
  });
  return { path, answers, view };
}
