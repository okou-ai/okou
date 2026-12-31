import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { http, HttpResponse } from "msw";
import { beforeEach } from "vitest";
import { server } from "../../mocks/server";
import { getPlatformOrigin } from "../../lib/platform-url";

export const actionId = "a72c2739-e57b-41bd-9f61-ac14b47eb612";
export const actionPath = "/actions/" + actionId;
type Created = ReturnType<typeof chatActionsContract.create.body.parse>;
export const issuedActions: Created[] = [];
export function stubChatActions() {
  beforeEach(() => {
    issuedActions.length = 0;
    server.use(
      http.post("*/api/chat/actions", async ({ request }) => {
        const body = chatActionsContract.create.body.parse(
          await request.json(),
        );
        issuedActions.push(body);
        return HttpResponse.json(
          { actionId, url: (await getPlatformOrigin()) + actionPath },
          { status: 201 },
        );
      }),
    );
  });
}
