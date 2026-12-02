import { randomUUID } from "node:crypto";
import {
  chatThreadMarkReadContract,
  chatThreadMarkUnreadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadMarkReadRoutes } from "../chat-threads-mark-read";
import { chatThreadMarkUnreadRoutes } from "../chat-threads-mark-unread";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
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

  it(
    "pf-338 refuses to confirm an earlier terminal that shares its timestamp with a later one",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(now());
      const owner = await publicChatActor(context);
      const { actor } = owner;
      const chat = createChatFilesBddApi(context);
      const callbacks = createWebhookCallbackApi(context);
      async function reply(prompt: string, threadId?: string) {
        const sent = await owner.sendChatRun(actor, {
          prompt,
          ...(threadId === undefined ? {} : { threadId }),
        });
        const execution = await owner.executionInput(sent.runId);
        await owner.run(async () => {
          await callbacks.requestAgentComplete(
            {
              runId: sent.runId,
              exitCode: 0,
              completion: {
                cliAgentType: execution.cliAgentType ?? "claude-code",
                cliAgentSessionId:
                  execution.cliAgentType === "pi"
                    ? sent.threadId
                    : `read-cursor-${sent.runId}`,
                cliAgentSessionHistoryDisposition: "native_only",
              },
            },
            { authorization: `Bearer ${execution.sandboxToken}` },
            [200],
          );
          await flushWaitUntilForTest();
        });
        return sent;
      }
      const first = await reply("Draft the first summary");
      const second = await reply("Draft the second summary", first.threadId);
      const threadId = first.threadId;
      const terminals = (
        await chat.listThreadEventRows(actor, threadId)
      ).filter(({ eventType }) => {
        return eventType === "run.completed";
      });
      const earlier = terminals.find(({ runId }) => {
        return runId === first.runId;
      });
      const later = terminals.find(({ runId }) => {
        return runId === second.runId;
      });
      if (!earlier || !later) {
        throw new Error("Expected both completed Run terminals");
      }
      await chat.markThreadUnread(actor, threadId);
      function confirm(throughEventId: string) {
        createRouteMocks(context).clerk.session(
          actor.userId,
          actor.orgId,
          actor.orgRole,
        );
        return setupApp({ context, routes: chatThreadMarkReadRoutes })(
          chatThreadMarkReadContract,
        ).markRead({
          headers: sessionHeaders,
          params: { id: threadId },
          query: { throughEventId },
        });
      }
      async function unreadAt() {
        return (await chat.listThreadUnreads(actor)).find((entry) => {
          return entry.threadId === threadId;
        })?.unreadAt;
      }

      const rejected = await accept(confirm(earlier.id), [400]);
      const [unreadAfterRejection, afterRejection] = await Promise.all([
        unreadAt(),
        chat.readThread(actor, threadId),
      ]);
      const confirmed = await accept(confirm(later.id), [200]);
      const unreadAfterConfirmation = await unreadAt();

      expect(later.createdAt).toBe(earlier.createdAt);
      expect(later.seqId).toBeGreaterThan(earlier.seqId);
      expect(rejected.body).toMatchObject({
        error: { message: "Read boundary overlaps a later terminal event" },
      });
      expect(unreadAfterRejection).toBe(later.createdAt);
      expect(afterRejection.lastReadAt).toBeNull();
      expect(confirmed.body).toMatchObject({ lastReadAt: later.createdAt });
      expect(unreadAfterConfirmation).toBeUndefined();
    },
  );
});
