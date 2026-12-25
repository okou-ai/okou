import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import type { ToolConfirmation } from "@okouai/api-contracts/contracts/mcp-connectors";
import { buildElicitationActionUrl } from "@okouai/api-contracts/validators/mcp-elicitation";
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

export function memberConfirmationUrl(
  requestId: string,
  threadId: string,
  target?: ReturnType<typeof grantTarget>,
) {
  return buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId,
    payload: { v: 1, confirmation: "member", grant: target },
  });
}

export function memberConfirmationPath(
  requestId: string,
  threadId: string,
  target?: ReturnType<typeof grantTarget>,
) {
  const url = new URL(memberConfirmationUrl(requestId, threadId, target));
  return url.pathname + url.search;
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
