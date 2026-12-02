import { randomUUID } from "node:crypto";
import {
  chatThreadMarkReadContract,
  chatThreadMarkUnreadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadMarkReadRoutes } from "../chat-threads-mark-read";
import { chatThreadMarkUnreadRoutes } from "../chat-threads-mark-unread";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { publicChatActor } from "./helpers/public-chat-actor";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function newMember(orgId = `org_${randomUUID()}`): Member {
  return { userId: `user_${randomUUID()}`, orgId };
}

function signIn(member: Member): void {
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
}

async function createThread(member: Member): Promise<string> {
  signIn(member);
  const created = await accept(
    setupApp({ context, routes: chatThreadRoutes })(chatThreadsContract).create(
      { headers: sessionHeaders, body: {} },
    ),
    [201],
  );
  return created.body.id;
}

function markRead(member: Member, threadId: string) {
  signIn(member);
  return setupApp({ context, routes: chatThreadMarkReadRoutes })(
    chatThreadMarkReadContract,
  ).markRead({ headers: sessionHeaders, params: { id: threadId } });
}

function markUnread(member: Member, threadId: string) {
  signIn(member);
  return setupApp({ context, routes: chatThreadMarkUnreadRoutes })(
    chatThreadMarkUnreadContract,
  ).markUnread({ headers: sessionHeaders, params: { id: threadId } });
}

describe("chat thread read cursor", () => {
  it("chat-thread-read-cursor-005 hides another member's thread and an unknown thread from read state changes", async () => {
    const owner = newMember();
    const peer = newMember(owner.orgId);
    const threadId = await createThread(owner);

    await accept(markRead(peer, threadId), [404]);
    await accept(markUnread(peer, threadId), [404]);

    const unknownThreadId = randomUUID();
    await accept(markRead(owner, unknownThreadId), [404]);
    await accept(markUnread(owner, unknownThreadId), [404]);

    await flushWaitUntilForTest();
    expect(
      channelsPublishedTo(context.mocks, "chatThreadReadCursorUpdated"),
    ).toStrictEqual([]);
  });

  it(
    "pf-339 keeps the read cursor when the displayed event ID is malformed, unknown, nonterminal or not the caller's",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { actor } = owner;
      const chat = createChatFilesBddApi(context);
      const sent = await owner.sendChatRun(actor, {
        prompt: "Summarize the release blockers",
      });
      await owner.run(async () => {
        await createRunsApi(context).requestCancelRun(actor, sent.runId, [200]);
        await flushWaitUntilForTest();
      });
      const threadId = sent.threadId;
      const rows = await chat.listThreadEventRows(actor, threadId);
      const terminal = rows.find(({ eventType }) => {
        return eventType === "run.cancelled";
      });
      const input = rows.find(({ eventType }) => {
        return eventType === "input.prompt";
      });
      if (!terminal || !input) {
        throw new Error("Expected the cancelled Run's prompt and terminal");
      }
      const bdd = createBddApi(context);
      const peer = bdd.user({ orgId: actor.orgId });
      const elsewhere = bdd.user({ userId: actor.userId });
      const [before, unreadBefore, otherThread] = await Promise.all([
        chat.readThread(actor, threadId),
        chat.listUnreadChatThreadIds(actor),
        chat.createThread(actor, { title: "Another chat" }),
      ]);
      context.mocks.ably.publish.mockClear();
      function confirm(
        member: ApiTestUser,
        id: string,
        throughEventId: string,
      ) {
        createRouteMocks(context).clerk.session(
          member.userId,
          member.orgId,
          member.orgRole,
        );
        return setupApp({ context, routes: chatThreadMarkReadRoutes })(
          chatThreadMarkReadContract,
        ).markRead({
          headers: sessionHeaders,
          params: { id },
          query: { throughEventId },
        });
      }

      await accept(confirm(actor, threadId, "not-a-uuid"), [400]);
      for (const [member, id, eventId] of [
        [actor, threadId, randomUUID()],
        [actor, threadId, input.id],
        [actor, otherThread.id, terminal.id],
        [peer, threadId, terminal.id],
        [elsewhere, threadId, terminal.id],
      ] as const) {
        await accept(confirm(member, id, eventId), [404]);
      }
      await flushWaitUntilForTest();
      const [after, unreadAfter] = await Promise.all([
        chat.readThread(actor, threadId),
        chat.listUnreadChatThreadIds(actor),
      ]);

      expect(unreadBefore).toContain(threadId);
      expect(unreadAfter).toContain(threadId);
      expect(after.lastReadAt).toBe(before.lastReadAt);
      expect(
        channelsPublishedTo(context.mocks, "chatThreadReadCursorUpdated"),
      ).toStrictEqual([]);
    },
  );
});
