import {
  chatActionsContract,
  type ChatAction,
  type ChatActionDecision,
  type ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within } from "@testing-library/react";
import { setupPage } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-capability-test-helpers.ts";
import { mockReview, reviewId, reviewView } from "./chat-action-fixture.ts";

export const actionLink = "https://app.okou.ai/actions/" + reviewId;
export function approval(
  request: ChatAction,
  dialog: Partial<ChatActionView["dialog"]>,
  id = reviewId,
) {
  return reviewView(request, id, {
    threadId: RUN_THREAD_ID,
    dialog: {
      title: "Review requested",
      description: "Check details",
      details: [],
      reviewRequired: true,
      actions: [{ id: "approve", durations: [] }, { id: "deny" }],
      ...dialog,
    },
  });
}

export async function chatWithActions(context: TestContext, text: string) {
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Check these requests.\n\n" + text),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  await screen.findByText("Check these requests.");
}

export function installApproval(context: TestContext, view: ChatActionView) {
  const path = mockReview(context, view.request, view.actionId, view);
  const writes: { id: string; decision: ChatActionDecision }[] = [];
  context.mocks.api(chatActionsContract.decide, ({ params, body, respond }) => {
    writes.push({ id: params.actionId, decision: body });
    return respond(200, {
      ...view,
      status: body.choice === "deny" ? "denied" : "approved",
      continued: body.choice === "approve",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  return { path, writes };
}

export async function standalone(context: TestContext, path: string) {
  await setupPage({ context, path, host: "app.okou.ai" });
}

export async function approvalCard(title: string) {
  await screen.findByText(title);
  return within(await screen.findByTestId("chat-action-card"));
}
