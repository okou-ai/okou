import { randomUUID } from "node:crypto";

import { describe, expect, it } from "vitest";
import {
  chatThreadMarkReadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { createProjectOperationId } from "@okouai/core/project-operation-id";

import { testContext, accept } from "../../../__tests__/test-context";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatThreadMarkReadRoutes } from "../chat-threads-mark-read";
import { createChatIndicatorsRoute } from "../chat-threads";
import { projectRoutes } from "../projects";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const chatCallbacks = createChatCallbacksApi(context);
const webhooks = createWebhookCallbackApi(context);

interface CursorFixture {
  readonly actor: ApiTestUser;
  readonly threadId: string;
  readonly orgId: string;
}

function actorOrgId(actor: ApiTestUser): string {
  const { orgId } = actor;
  if (orgId === null) {
    throw new Error("Expected the seeded actor to belong to an org");
  }
  return orgId;
}

/**
 * An owned thread whose creation cursor is already set and which carries no
 * terminal Run event. Mark-read on it is an accepted 200 that advances
 * nothing, which is the success a denial must not be confused with.
 */
async function createCursorFixture(): Promise<CursorFixture> {
  const actor = bdd.user();
  const thread = await chat.createThread(actor, {
    title: `Read cursor ${randomUUID()}`,
  });
  return {
    actor,
    threadId: thread.id,
    orgId: actorOrgId(actor),
  };
}

async function prepareChatRuntime(): Promise<void> {
  await runs.configureRunnerGroup();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  chatCallbacks.acceptChatObjectStorage();
  chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
}

/**
 * An owned thread carrying one terminal Run event newer than its creation
 * cursor, so an admitted mark-read actually advances the persisted cursor and
 * clears the thread's unread indicator.
 */
async function createUnreadCursorFixture(): Promise<CursorFixture> {
  await prepareChatRuntime();
  const actor = bdd.user();
  await runs.grantProEntitlement(actor);
  // The Run must still be active when it is cancelled, so it uses Fable,
  // whose personal subscription route queues it for the native Runner, not Pi.
  await runs.ensurePersonalSubscriptionModel(actor, {
    model: "claude-fable-5-1",
  });
  const { runId, threadId } = await chat.sendAndLaunch(actor, {
    prompt: `read cursor ${randomUUID()}`,
  });
  await runs.requestCancelRun(actor, runId, [200]);
  await flushWaitUntilForTest();

  await flushWaitUntilForTest();
  await expect(
    (async () => {
      return await chat.listUnreadChatThreadIds(actor);
    })(),
  ).resolves.toContain(threadId);
  return { actor, threadId, orgId: actorOrgId(actor) };
}

/** The persisted cursor a production thread reader returns. */
async function readCursor(fixture: CursorFixture): Promise<string | null> {
  const detail = await chat.readThread(fixture.actor, fixture.threadId);
  return detail.lastReadAt;
}

/** The thread ids the sidebar currently shows as unread for this owner. */
async function unreadThreadIds(
  fixture: CursorFixture,
): Promise<readonly string[]> {
  return await chat.listUnreadChatThreadIds(fixture.actor);
}

function headers(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function readClient() {
  return setupApp({ context, routes: chatThreadMarkReadRoutes })(
    chatThreadMarkReadContract,
  );
}

function confirmDisplayed(
  actor: ApiTestUser,
  threadId: string,
  query: { readonly throughEventId?: string; readonly unreadRevision?: string },
) {
  return readClient().markRead({
    headers: headers(actor),
    params: { id: threadId },
    query,
  });
}

/** Let another public operation finish while the request awaits Clerk. */
async function duringAuthentication<T, R>(
  request: () => Promise<T>,
  action: () => Promise<R>,
) {
  const authenticate = context.mocks.clerk.authenticateRequest;
  const currentSession = authenticate.getMockImplementation();
  const entered = createDeferredPromise<void>(context.signal);
  const resumed = createDeferredPromise<void>(context.signal);
  authenticate.mockImplementationOnce(async (...args) => {
    entered.resolve(undefined);
    await resumed.promise;
    return currentSession?.(...args);
  });
  const response = request();
  const concurrent = (async () => {
    await Promise.race([
      entered.promise,
      response.then(() => {
        throw new Error("Expected the read confirmation to wait for Clerk");
      }),
    ]);
    return await action();
  })().finally(() => {
    if (!resumed.settled()) {
      resumed.resolve(undefined);
    }
  });
  return await Promise.all([response, concurrent]);
}

async function createReplyThread(args: { readonly inProject?: boolean } = {}) {
  await prepareChatRuntime();
  const actor = bdd.user();
  await runs.grantProEntitlement(actor);
  await runs.ensurePersonalSubscriptionModel(actor, {
    model: "claude-fable-5-1",
  });
  const projectId = args.inProject
    ? createProjectOperationId(now(), randomUUID())
    : undefined;
  if (projectId !== undefined) {
    await accept(
      setupApp({ context, routes: projectRoutes })(projectsContract).create({
        headers: headers(actor),
        body: { id: projectId, eventId: projectId, name: "Research" },
      }),
      [201],
    );
  }
  const { id: threadId } = await chat.createThread(actor, {
    title: "Displayed replies",
    model: "claude-fable-5-1",
    projectId,
  });
  return { actor, threadId, projectId };
}

async function startReply(actor: ApiTestUser, threadId: string, reply: string) {
  return await chat.sendAndLaunch(actor, {
    threadId,
    prompt: `Draft reply ${reply}`,
    model: "claude-fable-5-1",
  });
}

async function finishReply(
  actor: ApiTestUser,
  run: { readonly runId: string; readonly threadId: string },
  reply: string,
) {
  const { sandboxToken } = await runs.executionInput(run.runId);
  const sandboxHeaders = { authorization: `Bearer ${sandboxToken}` };
  await webhooks.requestAgentEvents(
    {
      runId: run.runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: { content: [{ type: "text", text: reply }] },
        },
      ],
    },
    sandboxHeaders,
    [200],
  );
  await webhooks.requestAgentComplete(
    {
      runId: run.runId,
      exitCode: 0,
      lastEventSequence: 0,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `bdd-cli-${run.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    sandboxHeaders,
    [200],
  );
  await flushWaitUntilForTest();
  const history = await chat.listThreadEventRows(actor, run.threadId);
  expect(history).toContainEqual(
    expect.objectContaining({
      eventType: "output.message",
      runId: run.runId,
      payload: { content: reply },
    }),
  );
  const terminal = history.find((row) => {
    return row.eventType === "run.completed" && row.runId === run.runId;
  });
  if (!terminal) {
    throw new Error(
      "Expected the completed reply's terminal in private history",
    );
  }
  return terminal;
}

async function readIndicators(actor: ApiTestUser) {
  const { body } = await accept(
    setupApp({ context, routes: [createChatIndicatorsRoute(50)] })(
      chatThreadsContract,
    ).indicators({
      headers: headers(actor),
      query: { includeActiveUnread: "true" },
    }),
    [200],
  );
  return body;
}

describe("chat thread read cursor", () => {
  it("advances the native read watermark with OAuth chat read scope", async () => {
    const fixture = await createUnreadCursorFixture();
    const before = await readCursor(fixture);
    const token = createMcpWebApi(context).authorize(fixture.actor)({
      scope: "user:org:read okou:chat:read",
    });
    const marked = await accept(
      setupApp({ context, routes: chatThreadMarkReadRoutes })(
        chatThreadMarkReadContract,
      ).markRead({
        headers: { authorization: `Bearer ${token}` },
        params: { id: fixture.threadId },
      }),
      [200],
    );
    expect(marked.body.lastReadAt).not.toBe(before);
    await expect(readCursor(fixture)).resolves.toBe(marked.body.lastReadAt);
    await expect(unreadThreadIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );
  });

  it("advances a read to the latest terminal marker and repeats without a second invalidation", async () => {
    const fixture = await createUnreadCursorFixture();
    const before = await readCursor(fixture);
    context.mocks.ably.channelGet.mockClear();
    context.mocks.ably.publish.mockClear();

    const first = await chat.markThreadRead(fixture.actor, fixture.threadId);
    expect(first.lastReadAt).not.toBe(before);
    expect(context.mocks.ably.channelGet.mock.calls).toStrictEqual([
      [`user-org:${fixture.actor.userId}:${fixture.orgId}`],
    ]);
    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      "chatThreadReadCursorUpdated",
      {
        threadId: fixture.threadId,
        lastReadAt: first.lastReadAt,
      },
    );

    // The repeat advances nothing, so it reports the stored cursor and
    // publishes no second invalidation.
    context.mocks.ably.publish.mockClear();
    const repeated = await chat.markThreadRead(fixture.actor, fixture.threadId);
    expect(repeated.lastReadAt).toBe(first.lastReadAt);
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    await expect(readCursor(fixture)).resolves.toBe(first.lastReadAt);
  });

  it("accepts competing marks and publishes only the committed cursor advance", async () => {
    const fixture = await createUnreadCursorFixture();
    const before = await readCursor(fixture);
    context.mocks.ably.publish.mockClear();

    const responses = await Promise.all([
      chat.markThreadRead(fixture.actor, fixture.threadId),
      chat.markThreadRead(fixture.actor, fixture.threadId),
    ]);
    const stored = await readCursor(fixture);
    expect(stored).not.toBe(before);
    expect(responses).toContainEqual({ lastReadAt: stored });
    // A loser may return its pre-read cursor; do not require a race refresh.
    for (const response of responses) {
      expect([before, stored]).toContain(response.lastReadAt);
    }
    expect(context.mocks.ably.publish.mock.calls).toStrictEqual([
      [
        "chatThreadReadCursorUpdated",
        {
          threadId: fixture.threadId,
          lastReadAt: stored,
        },
      ],
    ]);
    await expect(unreadThreadIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );
  });

  it("requires the thread's organization for read cursor writes", async () => {
    const fixture = await createUnreadCursorFixture();
    const before = await readCursor(fixture);
    const orgless = bdd.user({ userId: fixture.actor.userId, orgId: null });
    const otherOrg = bdd.user({ userId: fixture.actor.userId });
    context.mocks.ably.publish.mockClear();

    await chat.requestMarkThreadRead(orgless, fixture.threadId, [400]);
    await chat.requestMarkThreadUnread(orgless, fixture.threadId, [400]);
    await chat.requestMarkThreadRead(otherOrg, fixture.threadId, [404]);
    await chat.requestMarkThreadUnread(otherOrg, fixture.threadId, [404]);
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    await expect(readCursor(fixture)).resolves.toBe(before);
  });

  it("returns 404 for another user's thread and for a missing thread", async () => {
    const fixture = await createCursorFixture();
    const foreign = bdd.user({ orgId: fixture.orgId });
    context.mocks.ably.publish.mockClear();

    await chat.requestMarkThreadRead(foreign, fixture.threadId, [404]);
    await chat.requestMarkThreadUnread(foreign, fixture.threadId, [404]);
    await chat.requestMarkThreadRead(fixture.actor, randomUUID(), [404]);
    await chat.requestMarkThreadUnread(fixture.actor, randomUUID(), [404]);

    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
  });

  it("clears the cursor on mark-unread and shows the thread as unread again", async () => {
    const fixture = await createUnreadCursorFixture();
    await chat.markThreadRead(fixture.actor, fixture.threadId);
    await expect(unreadThreadIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );

    await chat.markThreadUnread(fixture.actor, fixture.threadId);

    await expect(readCursor(fixture)).resolves.toBeNull();
    await expect(unreadThreadIds(fixture)).resolves.toContain(fixture.threadId);
  });
});

describe("displayed chat read boundary", () => {
  it("leaves B unread across confirmation and realtime readback when B completes before A is processed", async () => {
    const { actor, threadId, projectId } = await createReplyThread({
      inProject: true,
    });
    const replyA = await startReply(actor, threadId, "A");
    const displayedA = await finishReply(actor, replyA, "A");
    const replyB = await startReply(actor, threadId, "B");
    await chat.markThreadUnread(actor, threadId);
    const detail = await chat.readThread(actor, threadId);
    const query = {
      throughEventId: displayedA.id,
      unreadRevision: detail.unreadRevision,
    };
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(
      displayedA.createdAt,
    );

    const [response, completedB] = await duringAuthentication(
      () => {
        return confirmDisplayed(actor, threadId, query);
      },
      async () => {
        const result = await finishReply(actor, replyB, "B");
        context.mocks.ably.channelGet.mockClear();
        context.mocks.ably.publish.mockClear();
        return result;
      },
    );
    expect(completedB.seqId).toBeGreaterThan(displayedA.seqId);
    expect(response).toMatchObject({
      status: 200,
      body: { lastReadAt: displayedA.createdAt },
    });
    expect(context.mocks.ably.channelGet.mock.calls).toStrictEqual([
      [`user-org:${actor.userId}:${actorOrgId(actor)}`],
    ]);
    expect(context.mocks.ably.publish.mock.calls).toStrictEqual([
      [
        "chatThreadReadCursorUpdated",
        { threadId, lastReadAt: displayedA.createdAt },
      ],
    ]);
    await expect(chat.readThread(actor, threadId)).resolves.toMatchObject({
      lastReadAt: displayedA.createdAt,
    });
    const afterA = await readIndicators(actor);
    expect(afterA.threads[threadId]).toBe("unread");
    expect(afterA.unreadAt[threadId]).toBe(completedB.createdAt);
    const list = await accept(
      chat.requestThreadEvents(actor, {}, [200]),
      [200],
    );
    expect(list.body.events).toContainEqual(
      expect.objectContaining({
        kind: "created",
        chatThreadId: threadId,
        projectId,
      }),
    );

    context.mocks.ably.publish.mockClear();
    const repeat = await accept(
      confirmDisplayed(actor, threadId, query),
      [200],
    );
    expect(repeat.body).toStrictEqual({ lastReadAt: displayedA.createdAt });
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(
      completedB.createdAt,
    );

    const token = createMcpWebApi(context).authorize(actor)({
      scope: "user:org:read okou:chat:read",
    });
    const confirmedB = await accept(
      readClient().markRead({
        headers: { authorization: `Bearer ${token}` },
        params: { id: threadId },
        query: { ...query, throughEventId: completedB.id },
      }),
      [200],
    );
    expect(confirmedB.body).toStrictEqual({ lastReadAt: completedB.createdAt });
    expect(context.mocks.ably.publish).toHaveBeenCalledExactlyOnceWith(
      "chatThreadReadCursorUpdated",
      { threadId, lastReadAt: completedB.createdAt },
    );

    context.mocks.ably.publish.mockClear();
    const lateA = await accept(confirmDisplayed(actor, threadId, query), [200]);
    expect(lateA.body).toStrictEqual({ lastReadAt: displayedA.createdAt });
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    await expect(chat.readThread(actor, threadId)).resolves.toMatchObject({
      lastReadAt: completedB.createdAt,
    });
    expect((await readIndicators(actor)).unreadAt[threadId]).toBeUndefined();
  });

  it("rejects a delayed confirmation after a newer mark-unread on an already-unread thread", async () => {
    const { actor, threadId } = await createUnreadCursorFixture();
    const history = await chat.listThreadEventRows(actor, threadId);
    const terminal = history.find((row) => {
      return row.eventType === "run.cancelled";
    })!;
    await chat.markThreadUnread(actor, threadId);
    const before = await chat.readThread(actor, threadId);
    const query = {
      throughEventId: terminal.id,
      unreadRevision: before.unreadRevision,
    };
    expect(before.lastReadAt).toBeNull();
    const [response, detail] = await duringAuthentication(
      () => {
        return confirmDisplayed(actor, threadId, query);
      },
      async () => {
        await chat.markThreadUnread(actor, threadId);
        context.mocks.ably.publish.mockClear();
        return await chat.readThread(actor, threadId);
      },
    );
    expect(detail.unreadRevision).not.toBe(before.unreadRevision);
    expect(response.status).toBe(400);
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    const retry = await accept(confirmDisplayed(actor, threadId, query), [400]);
    expect(retry.body.error.message).toBe(
      "The thread was marked unread after this confirmation",
    );
    await expect(chat.readThread(actor, threadId)).resolves.toMatchObject({
      lastReadAt: null,
      unreadRevision: detail.unreadRevision,
    });
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(
      terminal.createdAt,
    );

    const fresh = await accept(
      confirmDisplayed(actor, threadId, {
        ...query,
        unreadRevision: detail.unreadRevision,
      }),
      [200],
    );
    expect(fresh.body.lastReadAt).toBe(terminal.createdAt);
  });

  it("rejects an older displayed terminal when its timestamp also covers a later terminal", async () => {
    mockNow(now());
    const { actor, threadId } = await createReplyThread();
    const a = await finishReply(
      actor,
      await startReply(actor, threadId, "A"),
      "A",
    );
    const b = await finishReply(
      actor,
      await startReply(actor, threadId, "B"),
      "B",
    );
    expect(b.createdAt).toBe(a.createdAt);
    expect(b.seqId).toBeGreaterThan(a.seqId);
    await chat.markThreadUnread(actor, threadId);
    const { unreadRevision } = await chat.readThread(actor, threadId);

    const rejected = await accept(
      confirmDisplayed(actor, threadId, {
        throughEventId: a.id,
        unreadRevision,
      }),
      [400],
    );
    expect(rejected.body.error.message).toBe(
      "Read boundary overlaps a later terminal event",
    );
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(b.createdAt);
    expect((await chat.readThread(actor, threadId)).lastReadAt).toBeNull();
    const accepted = await accept(
      confirmDisplayed(actor, threadId, {
        throughEventId: b.id,
        unreadRevision,
      }),
      [200],
    );
    expect(accepted.body.lastReadAt).toBe(b.createdAt);
    expect((await readIndicators(actor)).unreadAt[threadId]).toBeUndefined();
  });

  it("validates both parameters and rejects unavailable, nonterminal and unowned events without an advance", async () => {
    const { actor, threadId, orgId } = await createUnreadCursorFixture();
    const history = await chat.listThreadEventRows(actor, threadId);
    const terminal = history.find((row) => {
      return row.eventType === "run.cancelled";
    })!;
    const input = history.find((row) => {
      return row.eventType === "input.prompt";
    })!;
    const detail = await chat.readThread(actor, threadId);
    const query = {
      throughEventId: terminal.id,
      unreadRevision: detail.unreadRevision,
    };
    const otherThread = await chat.createThread(actor, {
      title: "Another chat",
    });
    const otherOwner = bdd.user({ orgId });
    const otherWorkspace = bdd.user({ userId: actor.userId });
    context.mocks.ably.publish.mockClear();

    await accept(
      confirmDisplayed(actor, threadId, { throughEventId: terminal.id }),
      [400],
    );
    await accept(
      confirmDisplayed(actor, threadId, {
        unreadRevision: detail.unreadRevision,
      }),
      [400],
    );
    await accept(
      confirmDisplayed(actor, threadId, {
        ...query,
        throughEventId: "not-a-uuid",
      }),
      [400],
    );
    await accept(
      confirmDisplayed(actor, threadId, {
        ...query,
        unreadRevision: "not-a-uuid",
      }),
      [400],
    );
    await accept(
      confirmDisplayed(actor, threadId, {
        ...query,
        throughEventId: randomUUID(),
      }),
      [404],
    );
    await accept(
      confirmDisplayed(actor, threadId, { ...query, throughEventId: input.id }),
      [404],
    );
    await accept(confirmDisplayed(actor, otherThread.id, query), [404]);
    await accept(confirmDisplayed(otherOwner, threadId, query), [404]);
    await accept(confirmDisplayed(otherWorkspace, threadId, query), [404]);
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    await expect(chat.readThread(actor, threadId)).resolves.toStrictEqual(
      detail,
    );
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(
      terminal.createdAt,
    );
  });
});
