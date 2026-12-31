import { state } from "ccstate";
import {
  chatActionsContract,
  type ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
export const reviewId = "135b1ef7-ceaa-41a7-b8bc-508a7644f5e1";

const requests$ = state<ReadonlyMap<string, ChatActionView | null>>(new Map());

export function reviewView(
  request: ChatActionView["request"],
  actionId = reviewId,
  overrides: Partial<
    Omit<ChatActionView, "request" | "actionId" | "schemaVersion">
  > = {},
): ChatActionView {
  return {
    actionId,
    schemaVersion: 1,
    threadId: null,
    request,
    status: "pending",
    continued: false,
    expiresAt: "2031-02-01T12:00:00.000Z",
    dialog: {
      title: "Review requested",
      description: "Check details",
      details: [],
      actions: [],
      reviewRequired: true,
    },
    ...overrides,
  };
}

export function mockReview(
  context: TestContext,
  request: ChatActionView["request"] | null,
  actionId = reviewId,
  overrides?: Parameters<typeof reviewView>[2],
) {
  context.store.set(requests$, (previous) => {
    return new Map(previous).set(
      actionId,
      request ? reviewView(request, actionId, overrides) : null,
    );
  });
  context.mocks.api(chatActionsContract.get, ({ params, respond }) => {
    const issued = context.store.get(requests$).get(params.actionId);
    if (!issued) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Approval unavailable" },
      });
    }
    return respond(200, issued);
  });
  return "/actions/" + actionId;
}

export function mockAuthorization(context: TestContext, attemptId: string) {
  return mockReview(context, {
    actionType: "connector.authorize",
    arguments: { attemptId },
  });
}
