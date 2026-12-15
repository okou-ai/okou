import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { chatThreadRoutes } from "../../chat-threads";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import { createRouteMocks } from "./route-test";

export function createChatEventSnapshotFixture(context: TestContext) {
  const bdd = createBddApi(context);
  const chat = createChatFilesBddApi(context);
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });

  function events(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return setupApp({ context, routes: chatThreadRoutes })(
      chatThreadEventsContract,
    );
  }

  async function sendAuto(
    actor: ApiTestUser,
    body: Parameters<typeof chat.requestSendEvent>[1],
  ): Promise<string> {
    const sent = await chat.requestSendEvent(actor, body, [201]);
    if (sent.status !== 201) {
      throw new Error("Expected the prompt to be accepted");
    }
    return sent.body.threadId;
  }

  async function coldStartRows(owner: ApiTestUser, threadId: string) {
    const cold = await accept(
      events(owner).rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: 0 },
      }),
      [200],
    );
    const rows = cold.body.rows;
    const [first, second] = rows;
    if (!first || !second) {
      throw new Error("Expected at least two raw rows");
    }
    return { rows, first, second };
  }

  return { bdd, chat, headers, events, sendAuto, coldStartRows };
}
