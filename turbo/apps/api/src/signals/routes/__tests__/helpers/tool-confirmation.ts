import { v5 as uuidv5 } from "uuid";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import type { TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { chatActionsRoutes } from "../../chat-actions";

export function toolConfirmation(
  context: TestContext,
  headers: { authorization: string },
  requestId: string,
) {
  return setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  ).toolConfirmation({
    headers,
    params: { actionId: uuidv5("mcp.elicitation", requestId) },
  });
}
