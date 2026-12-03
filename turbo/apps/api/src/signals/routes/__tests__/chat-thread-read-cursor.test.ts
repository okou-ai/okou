import { randomUUID } from "node:crypto";

import { MsgPack } from "ably/modular";
import { http, HttpResponse } from "msw";
import { beforeEach, describe, expect, it } from "vitest";
import { array, literal, object, string } from "zod";
import {
  chatThreadMarkReadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { createProjectOperationId } from "@okouai/core/project-operation-id";

import { testContext, accept } from "../../../__tests__/test-context";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise, joinAll } from "../../utils";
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

beforeEach(() => {
  // The REST client can cache this key during a case's setup traffic.
  mockEnv("ABLY_API_KEY", "readcursor.key:fixture-secret");
});

interface CursorFixture {
  readonly actor: ApiTestUser;
  readonly threadId: string;
  readonly orgId: string;
}

interface AblyPublishRequest {
  readonly channel: string;
  readonly request: Request;
}

const ablyCursorMessages = array(
  object({
    name: string(),
    encoding: literal("json"),
    data: string().transform((data): unknown => {
      return JSON.parse(data);
    }),
  }),
);

function captureAblyPublishes(): AblyPublishRequest[] {
  const requests: AblyPublishRequest[] = [];
  server.use(
    http.post(
      "https://main.realtime.ably.net/channels/:channelName/messages",
      ({ request, params }) => {
        requests.push({ channel: String(params.channelName), request });
        return HttpResponse.json({ serials: [null] }, { status: 201 });
      },
    ),
  );
  context.mocks.ably.useRealPublish.mockReturnValue(true);
  return requests;
}

async function expectReadCursorPublish(
  requests: AblyPublishRequest[],
  { actor, orgId, threadId }: CursorFixture,
  lastReadAt: string | null,
): Promise<void> {
  await flushWaitUntilForTest();
  if (
    typeof MsgPack !== "object" ||
    MsgPack === null ||
    !("decode" in MsgPack) ||
    typeof MsgPack.decode !== "function"
  ) {
    throw new Error("Expected the Ably MessagePack codec");
  }
  const { decode } = MsgPack;
  const publications = await joinAll(
    requests.splice(0).map(async ({ channel, request }) => {
      const body = await request.arrayBuffer();
      return { channel, messages: ablyCursorMessages.parse(decode(body)) };
    }),
  );
  expect(publications).toStrictEqual([
    {
      channel: `user-org:${actor.userId}:${orgId}`,
      messages: [
        {
          name: "chatThreadReadCursorUpdated",
          encoding: "json",
          data: { threadId, lastReadAt },
        },
      ],
    },
  ]);
}

async function countAblyPublishes(
  requests: readonly AblyPublishRequest[],
): Promise<number> {
  await flushWaitUntilForTest();
  return requests.length;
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
  throughEventId: string,
) {
  return readClient().markRead({
    headers: headers(actor),
    params: { id: threadId },
    query: { throughEventId },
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
  return await joinAll([response, concurrent]);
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
    const publications = captureAblyPublishes();

    const first = await chat.markThreadRead(fixture.actor, fixture.threadId);
    expect(first.lastReadAt).not.toBe(before);
    await expectReadCursorPublish(publications, fixture, first.lastReadAt);

    // The repeat advances nothing, so it reports the stored cursor and
    // publishes no second invalidation.
    const repeated = await chat.markThreadRead(fixture.actor, fixture.threadId);
    expect(repeated.lastReadAt).toBe(first.lastReadAt);
    await expect(countAblyPublishes(publications)).resolves.toBe(0);
    await expect(readCursor(fixture)).resolves.toBe(first.lastReadAt);
  });

  it("accepts competing marks and publishes only the committed cursor advance", async () => {
    const fixture = await createUnreadCursorFixture();
    const before = await readCursor(fixture);
    const publications = captureAblyPublishes();

    const responses = await joinAll([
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
    await expectReadCursorPublish(publications, fixture, stored);
    await expect(unreadThreadIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );
  });

  it("requires the thread's organization for read cursor writes", async () => {
    const fixture = await createUnreadCursorFixture();
    const before = await readCursor(fixture);
    const orgless = bdd.user({ userId: fixture.actor.userId, orgId: null });
    const otherOrg = bdd.user({ userId: fixture.actor.userId });
    const publications = captureAblyPublishes();

    await chat.requestMarkThreadRead(orgless, fixture.threadId, [400]);
    await chat.requestMarkThreadUnread(orgless, fixture.threadId, [400]);
    await chat.requestMarkThreadRead(otherOrg, fixture.threadId, [404]);
    await chat.requestMarkThreadUnread(otherOrg, fixture.threadId, [404]);
    await expect(countAblyPublishes(publications)).resolves.toBe(0);
    await expect(readCursor(fixture)).resolves.toBe(before);
  });

  it("returns 404 for another user's thread and for a missing thread", async () => {
    const fixture = await createCursorFixture();
    const foreign = bdd.user({ orgId: fixture.orgId });
    const publications = captureAblyPublishes();

    await chat.requestMarkThreadRead(foreign, fixture.threadId, [404]);
    await chat.requestMarkThreadUnread(foreign, fixture.threadId, [404]);
    await chat.requestMarkThreadRead(fixture.actor, randomUUID(), [404]);
    await chat.requestMarkThreadUnread(fixture.actor, randomUUID(), [404]);

    await expect(countAblyPublishes(publications)).resolves.toBe(0);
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
    const fixture = { actor, threadId, orgId: actorOrgId(actor) };
    const replyA = await startReply(actor, threadId, "A");
    const displayedA = await finishReply(actor, replyA, "A");
    const replyB = await startReply(actor, threadId, "B");
    await chat.markThreadUnread(actor, threadId);
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(
      displayedA.createdAt,
    );

    const [response, { completedB, publications }] = await duringAuthentication(
      () => {
        return confirmDisplayed(actor, threadId, displayedA.id);
      },
      async () => {
        const completedB = await finishReply(actor, replyB, "B");
        return { completedB, publications: captureAblyPublishes() };
      },
    );
    expect(completedB.seqId).toBeGreaterThan(displayedA.seqId);
    expect(response).toMatchObject({
      status: 200,
      body: { lastReadAt: displayedA.createdAt },
    });
    await expectReadCursorPublish(publications, fixture, displayedA.createdAt);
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

    const repeat = await accept(
      confirmDisplayed(actor, threadId, displayedA.id),
      [200],
    );
    expect(repeat.body).toStrictEqual({ lastReadAt: displayedA.createdAt });
    await expect(countAblyPublishes(publications)).resolves.toBe(0);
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
        query: { throughEventId: completedB.id },
      }),
      [200],
    );
    expect(confirmedB.body).toStrictEqual({ lastReadAt: completedB.createdAt });
    await expectReadCursorPublish(publications, fixture, completedB.createdAt);

    const lateA = await accept(
      confirmDisplayed(actor, threadId, displayedA.id),
      [200],
    );
    expect(lateA.body).toStrictEqual({ lastReadAt: displayedA.createdAt });
    await expect(countAblyPublishes(publications)).resolves.toBe(0);
    await expect(chat.readThread(actor, threadId)).resolves.toMatchObject({
      lastReadAt: completedB.createdAt,
    });
    expect((await readIndicators(actor)).unreadAt[threadId]).toBeUndefined();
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
    const rejected = await accept(
      confirmDisplayed(actor, threadId, a.id),
      [400],
    );
    expect(rejected.body.error.message).toBe(
      "Read boundary overlaps a later terminal event",
    );
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(b.createdAt);
    expect((await chat.readThread(actor, threadId)).lastReadAt).toBeNull();
    const accepted = await accept(
      confirmDisplayed(actor, threadId, b.id),
      [200],
    );
    expect(accepted.body.lastReadAt).toBe(b.createdAt);
    expect((await readIndicators(actor)).unreadAt[threadId]).toBeUndefined();
  });

  it("rejects malformed, unavailable, nonterminal and unowned event IDs without an advance", async () => {
    const { actor, threadId, orgId } = await createUnreadCursorFixture();
    const history = await chat.listThreadEventRows(actor, threadId);
    const terminal = history.find((row) => {
      return row.eventType === "run.cancelled";
    })!;
    const input = history.find((row) => {
      return row.eventType === "input.prompt";
    })!;
    const detail = await chat.readThread(actor, threadId);
    const otherThread = await chat.createThread(actor, {
      title: "Another chat",
    });
    const otherOwner = bdd.user({ orgId });
    const otherWorkspace = bdd.user({ userId: actor.userId });
    const publications = captureAblyPublishes();

    await accept(confirmDisplayed(actor, threadId, "not-a-uuid"), [400]);
    await accept(confirmDisplayed(actor, threadId, randomUUID()), [404]);
    await accept(confirmDisplayed(actor, threadId, input.id), [404]);
    await accept(confirmDisplayed(actor, otherThread.id, terminal.id), [404]);
    await accept(confirmDisplayed(otherOwner, threadId, terminal.id), [404]);
    await accept(
      confirmDisplayed(otherWorkspace, threadId, terminal.id),
      [404],
    );
    await expect(countAblyPublishes(publications)).resolves.toBe(0);
    await expect(chat.readThread(actor, threadId)).resolves.toStrictEqual(
      detail,
    );
    expect((await readIndicators(actor)).unreadAt[threadId]).toBe(
      terminal.createdAt,
    );
  });
});
