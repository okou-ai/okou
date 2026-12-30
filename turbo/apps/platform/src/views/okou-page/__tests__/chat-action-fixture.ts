import {
  chatActionsContract,
  type ChatAction,
} from "@okouai/api-contracts/contracts/chat-actions";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
export const reviewId = "135b1ef7-ceaa-41a7-b8bc-508a7644f5e1";

export function mockReview(
  context: TestContext,
  request: ChatAction | null,
  actionId = reviewId,
) {
  context.mocks.api(chatActionsContract.get, ({ params, respond }) => {
    if (!request || params.actionId !== actionId) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Approval unavailable" },
      });
    }
    return respond(200, {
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
    });
  });
  return "/actions/" + actionId;
}

export function mockAuthorization(context: TestContext, attemptId: string) {
  return mockReview(context, {
    actionType: "connector.authorize",
    arguments: { attemptId },
  });
}
