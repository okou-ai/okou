import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import type { KnownRunFailureReason } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { afterEach, expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { chatThreadRoutes } from "../chat-threads";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { projectChatEventRows } from "./helpers/chat-event-test-reader";
import {
  createChatEventsFixture,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const fixture = createChatEventsFixture(context);
const events = setupApp({ context, routes: chatThreadRoutes })(
  chatThreadEventsContract,
);
type Owner = Awaited<ReturnType<typeof publicChatActor>>;

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function active(owner: Owner, prompt: string, actor = owner.actor) {
  const run = await owner.sendChatRun(actor, { prompt });
  const outcome = await owner.runExecution(run.runId);
  return { ...run, ...outcome };
}

async function finish(run: Awaited<ReturnType<typeof active>>) {
  await fixture.completeChatRunOk(run.runId, run.sandboxHeaders);
  await flushApiTasksForTest();
  return run.threadId;
}

const DAY_MS = 24 * 60 * 60 * 1000;

afterEach(() => {
  clearMockNow();
});

test(
  "chat-thread-mark-all-read-003 leaves unread threads older than the seven-day window untouched",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const base = now();
    mockNow(base);
    const owner = await publicChatActor(context, { clockTime: base });
    const { actor } = owner;

    const staleThreadId = await finish(
      await active(owner, "Summarize last quarter's risks"),
    );
    const staleOriginal = await chat.readThread(actor, staleThreadId);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      staleThreadId,
    ]);

    mockNow(base + 8 * DAY_MS);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual(
      [],
    );
    await chat.markAllThreadsRead(actor);
    await expect(chat.readThread(actor, staleThreadId)).resolves.toMatchObject({
      lastReadAt: staleOriginal.lastReadAt,
    });

    mockNow(base + 6 * DAY_MS);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      staleThreadId,
    ]);
    await chat.markAllThreadsRead(actor);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual(
      [],
    );
    await expect(
      chat.readThread(actor, staleThreadId),
    ).resolves.not.toMatchObject({
      lastReadAt: staleOriginal.lastReadAt,
    });
  },
);

test(
  "chat-thread-mark-all-read-004 scopes bulk marking to the signed-in member and workspace",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const threadId = await finish(
      await active(owner, "Prepare the team briefing"),
    );
    const original = await chat.readThread(actor, threadId);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      threadId,
    ]);
    const otherWorkspace = bdd.user();
    const peer = bdd.user({ orgId: actor.orgId, orgRole: "org:member" });
    context.mocks.ably.publish.mockClear();
    const missing = await chat.requestMarkAllThreadsRead(
      { ...actor, orgId: null },
      [401],
    );
    expect(missing.status).toBe(401);
    await chat.requestMarkAllThreadsRead(
      { ...actor, orgId: otherWorkspace.orgId },
      [204],
    );
    await chat.requestMarkAllThreadsRead(peer, [204]);
    await expect(chat.readThread(actor, threadId)).resolves.toMatchObject({
      lastReadAt: original.lastReadAt,
    });
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      threadId,
    ]);
    expect(context.mocks.ably.publish.mock.calls).toStrictEqual([]);
  },
);

test(
  "chat-thread-mark-all-read-005 allows explicit read of an unread muted thread",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const threadId = await finish(
      await active(owner, "Collect the meeting decisions"),
    );
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      threadId,
    ]);
    await chat.requestSetThreadMuted(actor, threadId, true, [204]);
    const original = await chat.readThread(actor, threadId);
    context.mocks.ably.publish.mockClear();
    await chat.markAllThreadsRead(actor);
    await expect(chat.readThread(actor, threadId)).resolves.toMatchObject({
      lastReadAt: original.lastReadAt,
    });
    expect(context.mocks.ably.publish.mock.calls).toStrictEqual([]);
    const read = await chat.markThreadRead(actor, threadId);
    expect(read.lastReadAt).toStrictEqual(expect.any(String));
    expect(read.lastReadAt).not.toBe(original.lastReadAt);
    await expect(
      chat.readThreadMetadata(actor, threadId),
    ).resolves.toMatchObject({
      muted: true,
    });
    await chat.requestSetThreadMuted(actor, threadId, false, [204]);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual(
      [],
    );
  },
);

test(
  "chat-thread-mark-all-read-006 leaves a peer's unread thread untouched",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const own = await finish(
      await active(owner, "Collect my team's open questions"),
    );
    const peer = bdd.user({
      orgId: requireOrgId(actor),
      orgRole: "org:member",
    });
    await runs.ensurePersonalSubscriptionModel(peer);
    const peersThread = await finish(
      await active(owner, "Collect my review items", peer),
    );
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      own,
    ]);
    await expect(chat.listUnreadChatThreadIds(peer)).resolves.toStrictEqual([
      peersThread,
    ]);
    await chat.markAllThreadsRead(actor);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual(
      [],
    );
    await expect(chat.listUnreadChatThreadIds(peer)).resolves.toStrictEqual([
      peersThread,
    ]);
  },
);

async function failedInConversation(
  failureReason: KnownRunFailureReason,
  error?: string,
) {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const { runId, threadId, sandboxHeaders, execution } = await active(
    owner,
    "Summarize the latest status",
  );
  const receipt = await callbacks.requestAgentComplete(
    {
      runId,
      exitCode: 1,
      failureReason,
      ...(error === undefined ? {} : { error }),
    },
    sandboxHeaders,
    [200],
  );
  expect(receipt.body).toStrictEqual({ success: true, status: "failed" });
  await flushApiTasksForTest();
  const page = await accept(
    events.rows({
      headers: session(actor),
      params: { threadId },
      query: { sinceSeqId: 0, limit: 50 },
    }),
    [200],
  );
  expect(page.body.hasMore).toBeFalsy();
  const terminal = {
    eventType: "run.failed",
    runId,
    failureReason,
  };
  expect(
    page.body.rows.filter((event) => {
      return event.eventType === "run.failed" && event.runId === runId;
    }),
  ).toStrictEqual([expect.objectContaining(terminal)]);
  expect(
    projectChatEventRows(page.body.rows).filter((event) => {
      return event.eventType === "run.failed" && event.runId === runId;
    }),
  ).toStrictEqual([expect.objectContaining(terminal)]);
  const outcome = await runs.readThreadRunOutcome(actor, threadId, runId);
  return {
    ...outcome,
    modelProvider: execution.secretConnectorMap?.CLAUDE_CODE_OAUTH_TOKEN,
    selectedModel: execution.environment?.ANTHROPIC_MODEL,
  };
}

function failedRun(failureReason: KnownRunFailureReason) {
  return {
    status: "failed",
    failureReason,
    modelProvider: "claude-code-oauth-token",
    selectedModel: "claude-fable-5-1",
  };
}

test(
  "run-lifecycle-completion.bdd-013 publishes exhausted credits in the finished conversation",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      failedInConversation("insufficient_credits", "Credits are exhausted"),
    ).resolves.toMatchObject(failedRun("insufficient_credits"));
  },
);

test(
  "run-lifecycle-completion.bdd-015 keeps a credential failure visible in the finished conversation",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      failedInConversation(
        "invalid_credentials",
        "The Claude account needs valid credentials",
      ),
    ).resolves.toMatchObject(failedRun("invalid_credentials"));
  },
);

test(
  "run-lifecycle-completion.bdd-018 reports a full context window for the failed run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      failedInConversation(
        "context_window_exceeded",
        "The context window is full",
      ),
    ).resolves.toMatchObject(failedRun("context_window_exceeded"));
  },
);

test(
  "run-lifecycle-completion.bdd-027 presents the provider refusal as the terminal reason",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      failedInConversation(
        "safety_policy_refusal",
        "Provider declined the input",
      ),
    ).resolves.toMatchObject(failedRun("safety_policy_refusal"));
  },
);

test(
  "run-lifecycle-completion.bdd-028 preserves the reconnect reason in the finished conversation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      failedInConversation("reconnect_required", "Reconnect the subscription"),
    ).resolves.toMatchObject(failedRun("reconnect_required"));
  },
);

test(
  "run-lifecycle-completion.bdd-029 shows that the subscribed model reached its usage limit",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      failedInConversation("usage_limit", "Subscription limit reached"),
    ).resolves.toMatchObject(failedRun("usage_limit"));
  },
);

test(
  "run-reads.bdd-006 cancels an active run idempotently using its upper-case ID",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const run = await active(owner, "Draft an agenda for tomorrow");
    const first = await runs.requestCancelRun(
      actor,
      run.runId.toUpperCase(),
      [200],
    );
    expect(first.body).toStrictEqual({
      id: run.runId,
      status: "cancelled",
      message: "Run cancelled successfully",
    });
    await flushApiTasksForTest();
    await expect(
      runs.readThreadRunOutcome(actor, run.threadId, run.runId),
    ).resolves.toMatchObject({
      status: "cancelled",
    });
    const duplicate = await runs.requestCancelRun(
      actor,
      run.runId.toUpperCase(),
      [200],
    );
    expect(duplicate.body).toMatchObject({
      id: run.runId,
      status: "cancelled",
    });
  },
);

test(
  "run-reads.bdd-009 hides a completed run from a cancellation in another workspace",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const run = await active(owner, "Finish my release brief");
    await finish(run);
    const stranger = bdd.user();
    const denied = await runs.requestCancelRun(
      stranger,
      run.runId.toUpperCase(),
      [404],
    );
    expect(denied.body).toMatchObject({ error: { code: "NOT_FOUND" } });
    await expect(
      runs.readThreadRunOutcome(owner.actor, run.threadId, run.runId),
    ).resolves.toMatchObject({
      status: "completed",
    });
  },
);
