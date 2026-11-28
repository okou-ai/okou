import { randomUUID } from "node:crypto";
import { mockOptionalEnv } from "../../../lib/env";
import { publicRunOwner } from "./helpers/public-run-owner";
import AdmZip from "adm-zip";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { connectorAccountRoutes } from "../connector-accounts";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { uploadsCompleteRoutes } from "../uploads-complete";
import {
  mockGoogleDriveArtifactUpload,
  mockGoogleDriveConnectorOAuth,
  mockGoogleWorkspaceReadback,
} from "./helpers/api-bdd-connectors";
import {
  hostedTextFile,
  installHostedUploadTransport,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import {
  chatThreadByIdContract,
  chatThreadConnectorSelectionContract,
  chatThreadComputerUseHostContract,
  chatThreadMetadataContract,
  chatThreadModelSelectionContract,
  chatThreadRenameContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { beforeAll, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatThreadRoutes } from "../chat-threads";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import {
  generatedStripeCustomerId,
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { mockNow, now } from "../../../lib/time";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { countPublishedTo } from "./helpers/realtime-publications";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function app(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId ?? null,
    actor.orgRole,
  );
  return setupApp({ context, routes: chatThreadRoutes });
}

function threads(actor: ApiTestUser) {
  return app(actor)(chatThreadsContract);
}

async function createThread(
  actor: ApiTestUser,
  body: NonNullable<
    Parameters<ReturnType<typeof threads>["create"]>[0]
  >["body"] = {},
) {
  const created = await accept(threads(actor).create({ headers, body }), [201]);
  return created.body;
}

async function events(actor: ApiTestUser, sinceSeqId?: number) {
  const response = await accept(
    threads(actor).events({
      headers,
      query: sinceSeqId === undefined ? {} : { sinceSeqId },
    }),
    [200],
  );
  return response.body;
}

async function metadata(actor: ApiTestUser, id: string) {
  const response = await accept(
    app(actor)(chatThreadMetadataContract).get({ headers, params: { id } }),
    [200],
  );
  return response.body;
}

function selectModel(actor: ApiTestUser, id: string, model: string | null) {
  return app(actor)(chatThreadModelSelectionContract).update({
    headers,
    params: { id },
    body: { model },
  });
}

describe("CHAT-01 thread detail, create, and delete cascades", () => {
  it("chat-threads.bdd-010 creates a thread without a model as Auto when the member has no preference", async () => {
    const member = createBddApi(context).user();
    const eventId = randomUUID();
    const created = await createThread(member, { eventId });
    expect(created.selectedModel).toBe("auto");
    await expect(metadata(member, created.id)).resolves.toMatchObject({
      selectedModel: "auto",
    });
    const page = await events(member);
    expect(page.events).toContainEqual(
      expect.objectContaining({
        id: eventId,
        kind: "created",
        chatThreadId: created.id,
        selectedModel: "auto",
      }),
    );
  });

  it("chat-threads.bdd-003 requires a signed-in organization member to create a thread", async () => {
    const bdd = createBddApi(context);
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const anonymous = await accept(
      setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      ).create({ headers, body: {} }),
      [401],
    );
    expect(anonymous.body.error.code).toBe("UNAUTHORIZED");

    const member = bdd.user();
    await accept(threads(member).create({ headers, body: {} }), [201]);

    const withoutOrg = bdd.user();
    createRouteMocks(context).clerk.session(withoutOrg.userId, null);
    const orgless = await accept(
      setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      ).create({ headers, body: {} }),
      [401],
    );
    expect(orgless.body.error.code).toBe("UNAUTHORIZED");

    const outsider = bdd.user();
    await expect(events(outsider)).resolves.toMatchObject({ events: [] });
  });

  it("chat-threads.bdd-004 returns the thread snapshot and lifecycle events with cursor expiry", async () => {
    const member = createBddApi(context).user();
    await createRunsApi(context).ensurePersonalSubscriptionModel(member, {
      model: "claude-fable-5-1",
    });
    const snapshot = await accept(threads(member).snapshot({ headers }), [200]);
    expect(snapshot.body).toStrictEqual({
      chatThreads: [],
      latestEventId: null,
      latestSeqId: null,
    });

    const created = await createThread(member, { eventId: randomUUID() });
    await accept(
      app(member)(chatThreadRenameContract).rename({
        headers,
        params: { id: created.id },
        body: { title: "Renamed lifecycle" },
      }),
      [204],
    );
    await accept(selectModel(member, created.id, "claude-sonnet-5-5"), [204]);

    const page = await events(member);
    expect(page.hasMore).toBeFalsy();
    expect(
      page.events.map((event) => {
        return [event.seqId, event.kind];
      }),
    ).toStrictEqual([
      [1, "created"],
      [2, "renamed"],
      [3, "model_selection_updated"],
      [4, "service_tier_updated"],
    ]);
    const selection = page.events[2];
    const tier = page.events[3];
    expect(selection?.selectedModel).toBe("claude-sonnet-5-5");
    expect(tier?.serviceTier).toBeNull();
    expect(tier?.createdAt).toBe(selection?.createdAt);

    await expect(events(member, 3)).resolves.toMatchObject({
      events: [{ seqId: 4, kind: "service_tier_updated" }],
    });
    const afterCreated = await events(member, 1);
    expect(
      afterCreated.events.map((event) => {
        return event.kind;
      }),
    ).toStrictEqual([
      "renamed",
      "model_selection_updated",
      "service_tier_updated",
    ]);
    const expired = await accept(
      threads(member).events({ headers, query: { sinceSeqId: 999_999 } }),
      [410],
    );
    expect(expired.body.error).toMatchObject({
      code: "CHAT_THREAD_EVENTS_EXPIRED",
      message: "Chat thread events cursor has expired",
    });
  });

  it("chat-threads.bdd-006 preserves member threads across sidebar event replay", async () => {
    const member = createBddApi(context).user();
    const ids: string[] = [];
    for (let index = 0; index < 3; index++) {
      ids.push((await createThread(member)).id);
    }
    const replay = await events(member);
    const sidebar = new Set<string>();
    for (const event of replay.events) {
      if (event.kind === "created") {
        sidebar.add(event.chatThreadId);
      }
    }
    const latest = replay.events.at(-1)?.seqId;
    if (latest === undefined) {
      throw new Error("Expected lifecycle events");
    }
    await expect(events(member, latest)).resolves.toStrictEqual({
      events: [],
      hasMore: false,
    });
    expect([...sidebar].sort()).toStrictEqual([...ids].sort());
    for (const id of ids.slice(0, 2)) {
      await accept(
        app(member)(chatThreadByIdContract).get({ headers, params: { id } }),
        [200],
      );
    }
  });

  it("chat-threads.bdd-008 rejects explicit thread models outside the member's subscription", async () => {
    const member = createBddApi(context).user();
    await createRunsApi(context).ensurePersonalSubscriptionModel(member, {
      model: "claude-opus-5-5",
    });
    const clientThreadId = randomUUID();
    const rejected = await accept(
      threads(member).create({
        headers,
        body: { clientThreadId, model: "gpt-6-astra" },
      }),
      [400],
    );
    expect(rejected.body.error.message).toContain(
      "Select Auto or a model from your connected personal subscription",
    );
    await accept(
      app(member)(chatThreadByIdContract).get({
        headers,
        params: { id: clientThreadId },
      }),
      [404],
    );
    const created = await createThread(member, { model: "claude-opus-5-5" });
    const update = await accept(
      selectModel(member, created.id, "gpt-6-astra"),
      [400],
    );
    expect(update.body.error.message).toContain(
      "Select Auto or a model from your connected personal subscription",
    );
  });

  it("chat-threads.bdd-009 rejects the internal Auto run model as a thread selection", async () => {
    const member = createBddApi(context).user();
    await createRunsApi(context).ensurePersonalSubscriptionModel(member, {
      model: "claude-fable-5-1",
    });
    const clientThreadId = randomUUID();
    await accept(
      threads(member).create({
        headers,
        body: { clientThreadId, model: "okou-1.0" },
      }),
      [400],
    );
    await accept(
      app(member)(chatThreadByIdContract).get({
        headers,
        params: { id: clientThreadId },
      }),
      [404],
    );
    const created = await createThread(member, { model: "claude-fable-5-1" });
    await accept(selectModel(member, created.id, "okou-1.0"), [400]);
    await expect(metadata(member, created.id)).resolves.toMatchObject({
      selectedModel: "claude-fable-5-1",
    });
  });

  it("chat-threads.bdd-013 updates the Computer Use host binding on a chat thread", async () => {
    const bdd = createBddApi(context);
    const member = bdd.user();
    const peer = bdd.user({ orgId: member.orgId, orgRole: "org:member" });
    const created = await createThread(member);
    const host =
      await createComputerUseBddApi(context).startComputerUseHost(member);
    function bind(actor: ApiTestUser, id: string, hostId: string | null) {
      return app(actor)(chatThreadComputerUseHostContract).update({
        headers,
        params: { id },
        body: { computerUseHostId: hostId },
      });
    }
    await accept(bind(member, created.id, host.hostId), [204]);
    const unknownHost = await accept(
      bind(member, created.id, randomUUID()),
      [404],
    );
    expect(unknownHost.body.error.message).toBe("Computer-use host not found");
    const byPeer = await accept(bind(peer, created.id, host.hostId), [404]);
    expect(byPeer.body.error.message).toBe("Chat thread not found");
    await accept(bind(member, created.id, null), [204]);
    const unknownThread = await accept(bind(member, randomUUID(), null), [404]);
    expect(unknownThread.body.error.message).toBe("Chat thread not found");

    const page = await events(member);
    expect(
      page.events
        .filter((event) => {
          return event.kind === "computer_use_host_updated";
        })
        .map((event) => {
          return event.computerUseHostId;
        }),
    ).toStrictEqual([host.hostId, null]);
  });
  it("chat-threads.bdd-011 stores canonical Auto intent for limited-free-1 workspaces", async () => {
    const member = createBddApi(context).user();
    const orgId = member.orgId ?? "";
    const customerId = generatedStripeCustomerId();
    const subscriptionId = generatedStripeSubscriptionId();
    await postSubscriptionInvoicePaid(context.signal, {
      orgId,
      userId: member.userId,
      tier: "pro",
      customerId,
      subscriptionId,
      currentPeriodEnd: new Date(now() + 30 * 86_400_000),
    });
    await flushWaitUntilForTest();
    const runs = createRunsApi(context);
    const funded = await runs.readBillingStatus(member);
    if (funded.tier !== "pro" || funded.credits <= 0) {
      throw new Error("Expected a funded Pro workspace");
    }
    const webhooks = createWebhookCallbackApi(context);
    webhooks.configureStripeBillingEnv();
    await webhooks.postStripeEvent(
      {
        id: `evt_${randomUUID()}`,
        type: "customer.subscription.deleted",
        created: Math.floor(now() / 1000),
        data: {
          object: {
            id: subscriptionId,
            customer: customerId,
            status: "canceled",
            metadata: {},
          },
        },
      },
      [200],
    );
    await flushWaitUntilForTest();
    const status = await runs.readBillingStatus(member);
    expect(status).toMatchObject({ tier: "limited-free-1", status: "active" });
    expect(status.credits).toStrictEqual(funded.credits);

    const created = await createThread(member, {
      title: "Free tier thread",
      model: null,
    });
    await accept(selectModel(member, created.id, null), [204]);
    await expect(metadata(member, created.id)).resolves.toMatchObject({
      title: "Free tier thread",
      selectedModel: "auto",
    });
  });
});

const fixture = createChatEventsFixture(context);
const runs = createRunsApi(context);
type ChatOwner = Awaited<ReturnType<typeof publicChatActor>>;

async function launch(owner: ChatOwner, prompt: string) {
  const { actor, model } = owner;
  const sent = await accept(
    owner.requestSendEvent(
      actor,
      { model, prompt, clientEventId: randomUUID() },
      [201],
    ),
    [201],
  );
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  return {
    runId: execution.runId,
    threadId: sent.body.threadId,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
    sandboxToken: execution.sandboxToken,
  };
}

async function complete(run: {
  readonly runId: string;
  readonly headers: { readonly authorization: string };
}) {
  await fixture.completeChatRunOk(run.runId, run.headers);
  await flushWaitUntilForTest();
}

function memberChannel(actor: ApiTestUser) {
  return `user-org:${actor.userId}:${actor.orgId}`;
}

describe("CHAT-01 run state and thread read cursors", () => {
  it(
    "chat-threads.bdd-014 cancels only the deleted thread's active Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context, {
        runner: { maxConcurrent: 4 },
      });
      const sibling = await launch(owner, "Complete a sibling thread");
      await complete(sibling);
      const target = await launch(
        owner,
        "Keep this thread active until deletion",
      );
      const other = await launch(owner, "Keep another thread active");
      const member = owner.actor;
      const peer = fixture.bdd.user({
        orgId: member.orgId,
        orgRole: "org:member",
      });

      expect(
        [...(await fixture.chat.listActiveChatThreadIds(member))].sort(),
      ).toStrictEqual([target.threadId, other.threadId].sort());
      const anonymous = await accept(
        fixture.chat.requestDeleteThread(null, target.threadId, [401]),
        [401],
      );
      expect(anonymous.body.error.code).toBe("UNAUTHORIZED");
      for (const [actor, id] of [
        [member, randomUUID()],
        [peer, target.threadId],
      ] as const) {
        const missing = await accept(
          fixture.chat.requestDeleteThread(actor, id, [404]),
          [404],
        );
        expect(missing.body.error).toMatchObject({
          code: "NOT_FOUND",
          message: "Chat thread not found",
        });
      }

      const deleted = await accept(
        fixture.chat.requestDeleteThread(member, target.threadId, [204]),
        [204],
      );
      expect(deleted.body).toBeUndefined();
      await flushWaitUntilForTest();
      const [
        targetRun,
        siblingRun,
        otherRun,
        cancellation,
        missing,
        lifecycle,
      ] = await Promise.all([
        runs.readRun(member, target.runId),
        runs.readRun(member, sibling.runId),
        runs.readRun(member, other.runId),
        runs.readRunnerCancellation(
          target.sandboxToken,
          target.runId,
          owner.runnerGroup,
        ),
        fixture.chat.requestReadThread(member, target.threadId, [404]),
        events(member),
      ]);
      expect([
        targetRun.status,
        siblingRun.status,
        otherRun.status,
      ]).toStrictEqual(["cancelled", "completed", "running"]);
      expect(cancellation).toMatchObject({ mode: "hard" });
      expect(missing.status).toBe(404);
      expect(lifecycle.events).toContainEqual(
        expect.objectContaining({
          kind: "deleted",
          chatThreadId: target.threadId,
        }),
      );
    },
  );

  it(
    "chat-threads.bdd-015 exposes unread state after completion and advances the member read cursor once",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const member = owner.actor;
      const active = await launch(
        owner,
        "Resolve the member's unread indicator",
      );
      const before = await fixture.chat.listIndicators(member);
      expect(before.threads[active.threadId]).toBe("active");
      expect(before.unreadAt[active.threadId]).toBeUndefined();

      await complete(active);
      const after = await fixture.chat.listIndicators(member);
      expect(after.threads[active.threadId]).toBe("unread");
      expect(after.unreadAt[active.threadId]).toBeDefined();

      for (const actor of [null, fixture.bdd.user({ orgId: null })]) {
        const denied = await accept(
          fixture.chat.requestIndicators(actor, [401]),
          [401],
        );
        expect(denied.body.error.code).toBe("UNAUTHORIZED");
      }
      const peer = fixture.bdd.user({
        orgId: member.orgId,
        orgRole: "org:member",
      });
      const inOtherOrg = fixture.bdd.user({ userId: member.userId });
      await expect(fixture.chat.listThreadUnreads(peer)).resolves.toStrictEqual(
        [],
      );
      await expect(
        fixture.chat.listThreadUnreads(inOtherOrg),
      ).resolves.toStrictEqual([]);

      const readCursorTopic = {
        channel: memberChannel(member),
        topic: "chatThreadReadCursorUpdated",
      };
      const originalCount = countPublishedTo(context.mocks, readCursorTopic);
      const read = await fixture.chat.markThreadRead(member, active.threadId);
      await flushWaitUntilForTest();
      expect(read.lastReadAt).toBe(after.unreadAt[active.threadId]);
      expect(countPublishedTo(context.mocks, readCursorTopic)).toBe(
        originalCount + 1,
      );
      expect(context.mocks.ably.publish).toHaveBeenCalledWith(
        "chatThreadReadCursorUpdated",
        { threadId: active.threadId, lastReadAt: read.lastReadAt },
      );
      await expect(
        fixture.chat.markThreadRead(member, active.threadId),
      ).resolves.toStrictEqual(read);
      await flushWaitUntilForTest();
      expect(countPublishedTo(context.mocks, readCursorTopic)).toBe(
        originalCount + 1,
      );
      await expect(
        fixture.chat.listUnreadChatThreadIds(member),
      ).resolves.toStrictEqual([]);
    },
  );

  it(
    "chat-threads.bdd-016 keeps a sibling thread unread after muting a completed thread",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const muted = await launch(owner, "Complete a thread to mute");
      await complete(muted);
      const sibling = await launch(
        owner,
        "Complete a sibling that remains unread",
      );
      await complete(sibling);

      const member = owner.actor;
      expect(
        [...(await fixture.chat.listUnreadChatThreadIds(member))].sort(),
      ).toStrictEqual([muted.threadId, sibling.threadId].sort());
      await fixture.chat.requestSetThreadMuted(
        member,
        muted.threadId,
        true,
        [204],
      );
      await expect(
        fixture.chat.listUnreadChatThreadIds(member),
      ).resolves.toStrictEqual([sibling.threadId]);
      await fixture.chat.markThreadRead(member, sibling.threadId);
      await fixture.chat.requestSetThreadMuted(
        member,
        muted.threadId,
        false,
        [204],
      );
      await expect(
        fixture.chat.listUnreadChatThreadIds(member),
      ).resolves.toStrictEqual([muted.threadId]);
    },
  );

  it(
    "chat-threads.bdd-017 keeps an unread thread visible while another thread is active",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const previous = await launch(owner, "Finish the earlier thread");
      await complete(previous);
      const running = await launch(owner, "Keep this thread active");
      const member = owner.actor;
      const before = await fixture.chat.listIndicators(member);
      expect(before.threads).toStrictEqual({
        [previous.threadId]: "unread",
        [running.threadId]: "active",
      });
      expect(Object.keys(before.unreadAt)).toStrictEqual([previous.threadId]);
    },
  );

  it(
    "chat-threads.bdd-018 expires week-old unread state while an equally old Run stays active",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const realNow = now();
      const old = realNow - 7 * 24 * 60 * 60 * 1000 - 1000;
      mockNow(old);
      const owner = await publicChatActor(context, {
        runner: { maxConcurrent: 4 },
        clockTime: old,
      });
      const expired = await launch(
        owner,
        "Complete before the unread lookback",
      );
      await complete(expired);
      const active = await launch(
        owner,
        "Stay active past the unread lookback",
      );
      const recent = await launch(owner, "Complete inside the unread lookback");
      mockNow(old + 2000);
      await complete(recent);
      mockNow(realNow);

      const { threads: indicators, unreadAt } =
        await fixture.chat.listIndicators(owner.actor);
      expect(indicators).toStrictEqual({
        [recent.threadId]: "unread",
        [active.threadId]: "active",
      });
      expect(Object.keys(unreadAt)).toStrictEqual([recent.threadId]);
    },
  );

  it(
    "chat-threads.bdd-020 marks every unread thread and publishes a single bulk update",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const unread = [];
      for (const prompt of [
        "Close report",
        "Summarize discussion",
        "Review checklist",
      ]) {
        const run = await launch(owner, prompt);
        await complete(run);
        unread.push(run.threadId);
      }
      const member = owner.actor;
      expect(
        [...(await fixture.chat.listUnreadChatThreadIds(member))].sort(),
      ).toStrictEqual(unread.sort());
      const updated = {
        channel: memberChannel(member),
        topic: "chatIndicatorsChanged",
      };
      const originalCount = countPublishedTo(context.mocks, updated);
      await fixture.chat.requestMarkAllThreadsRead(member, [204]);
      await flushWaitUntilForTest();
      expect(countPublishedTo(context.mocks, updated)).toBe(originalCount + 1);
      expect(context.mocks.ably.publish).toHaveBeenCalledWith(
        "chatIndicatorsChanged",
        null,
      );
      await expect(
        fixture.chat.listUnreadChatThreadIds(member),
      ).resolves.toStrictEqual([]);
      await fixture.chat.requestMarkAllThreadsRead(member, [204]);
      await flushWaitUntilForTest();
      expect(countPublishedTo(context.mocks, updated)).toBe(originalCount + 1);
    },
  );

  it("chat-threads.bdd-021 returns only the rows after a cached rejection cursor", async () => {
    const member = fixture.bdd.user();
    fixture.chatCallbacks.acceptChatObjectStorage();
    const firstId = randomUUID();
    const secondId = randomUUID();
    const first = await accept(
      fixture.chat.requestSendEvent(
        member,
        {
          model: null,
          prompt: "First unfunded prompt",
          clientEventId: firstId,
        },
        [201],
      ),
      [201],
    );
    const { threadId } = first.body;
    await flushWaitUntilForTest();
    await fixture.chat.requestSendEvent(
      member,
      { threadId, prompt: "Second unfunded prompt", clientEventId: secondId },
      [201],
    );
    await flushWaitUntilForTest();

    const rows = await fixture.chat.listThreadEventRows(member, threadId);
    expect(
      rows.map((row) => {
        return row.eventType;
      }),
    ).toStrictEqual([
      "input.prompt",
      "input.rejected",
      "output.error",
      "input.prompt",
      "input.rejected",
      "output.error",
    ]);
    for (const [index, id, text] of [
      [0, firstId, "First unfunded prompt"],
      [3, secondId, "Second unfunded prompt"],
    ] as const) {
      expect(rows[index]).toMatchObject({
        id,
        payload: { userMessage: { parts: [{ type: "text", text }] } },
      });
      expect(rows[index + 1]).toMatchObject({
        revokesEventId: id,
        payload: { error: "insufficient_credits" },
      });
      expect(rows[index + 2]?.payload?.content).toContain(
        "Insufficient credits",
      );
    }
    const sequences = rows.map((row) => {
      return row.seqId;
    });
    expect(sequences).toStrictEqual(
      [...new Set(sequences)].sort((a, b) => {
        return a - b;
      }),
    );

    const cursor = rows[2];
    if (!cursor) {
      throw new Error("Expected the first output.error row");
    }
    await expect(
      fixture.chat.listThreadEventRows(member, threadId, {
        lastEventId: cursor.id,
        lastSeqId: cursor.seqId,
      }),
    ).resolves.toStrictEqual(rows.slice(3));
  });
});

const uploads = setupApp({
  context,
  routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
})(uploadsContract);
const wordMime =
  "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
const sheetMime =
  "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
const docsMime = "application/vnd.google-apps.document";
const sheetsMime = "application/vnd.google-apps.spreadsheet";

async function connectDrive(actor: ApiTestUser, label: string) {
  mockGoogleDriveConnectorOAuth({
    userInfo: { id: randomUUID(), email: `${label}@example.test`, name: label },
  });
  const started = await fixture.connectors.startOauth(
    actor,
    "google-drive",
    "oauth",
  );
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Drive OAuth state");
  }
  const { body } = await fixture.connectors.completeOauthCallbackResult(
    "google-drive",
    { code: label, state },
  );
  expect(body.status).toBe("success");
  return started.oauthAttemptId;
}

const connectorAccounts = setupApp({ context, routes: connectorAccountRoutes })(
  connectorAccountsContract,
);

async function driveConnectionForAttempt(
  actor: ApiTestUser,
  attemptId: string,
) {
  app(actor);
  const receipt = await accept(
    connectorAccounts.oauthCompletion({
      headers,
      params: { attemptId },
      query: { kind: "builtin", connectorSlug: "google-drive" },
    }),
    [200],
  );
  return receipt.body.connectionId;
}

async function grantArtifactPlan(actor: ApiTestUser) {
  const orgId = actor.orgId;
  if (!orgId) {
    throw new Error("Expected an artifact workspace");
  }
  await postSubscriptionInvoicePaid(context.signal, {
    orgId,
    userId: actor.userId,
    tier: "pro",
    customerId: generatedStripeCustomerId(),
    subscriptionId: generatedStripeSubscriptionId(),
    currentPeriodEnd: new Date(now() + 30 * 86_400_000),
  });
}

async function startArtifactRun(driveLabel?: string) {
  const actor = fixture.bdd.user();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  fixture.chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-artifact-dispatch-key");
  const storage = fixture.chatCallbacks.acceptChatObjectStorage();
  installHostedUploadTransport(context, storage);
  const [runnerGroup] = await Promise.all([
    runs.configureRunnerGroup(),
    grantArtifactPlan(actor),
    driveLabel ? connectDrive(actor, driveLabel) : undefined,
  ]);
  await fixture.bdd.completeOnboarding(actor);
  const owner = publicRunOwner(context, actor);
  return owner.run(async () => {
    const sent = await accept(
      fixture.chat.requestSendEvent(
        actor,
        {
          prompt: "Produce a report for Drive",
          model: null,
          clientEventId: randomUUID(),
        },
        [201],
      ),
      [201],
    );
    const execution = await runs.nextReceivedExecution(runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    const token = execution.platformEnvironment.OKOU_TOKEN;
    if (!token) {
      throw new Error("Expected the dispatched Run token");
    }
    return { actor, run: { threadId: sent.body.threadId }, storage, token };
  });
}

type DriveRun = Awaited<ReturnType<typeof startArtifactRun>>;

async function publishedFiles(
  session: DriveRun,
  kind: "hosted-site" | "presentation-html",
  visibility: "public" | "private",
  files: Readonly<Record<string, string>>,
) {
  const authorization = `Bearer ${session.token}`;
  const prepared = await fixture.chat.prepareHostedSiteWithBearer(
    authorization,
    {
      site: `report-${randomUUID().slice(0, 8)}`,
      title: "Drive export report",
      artifactKind: kind,
      visibility,
      spaFallback: false,
      files: Object.entries(files).map(([path, value]) => {
        return path.endsWith(".css")
          ? hostedTextFile(path, value, "text/css")
          : hostedTextFile(path, value, "text/html");
      }),
    },
  );
  await uploadHostedTextFiles(prepared, files);
  await fixture.chat.completeHostedSiteWithBearer(
    authorization,
    prepared.deploymentId,
  );
  const catalog = await fixture.chat.listArtifactCatalog(session.actor, {
    chatThreadId: session.run.threadId,
  });
  expect(catalog.artifacts).toHaveLength(1);
  const artifact = catalog.artifacts[0];
  if (!artifact) {
    throw new Error(
      "Expected the published site in the owner's artifact catalog",
    );
  }
  return artifact.id;
}

async function uploadDriveSource(
  session: DriveRun,
  filename: string,
  contentType: string,
  bytes: Buffer,
) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  const tokenHeaders = { authorization: `Bearer ${session.token}` };
  const { body } = await accept(
    uploads.prepare({
      headers: tokenHeaders,
      body: {
        filename,
        contentType,
        size: bytes.byteLength,
        purpose: "artifact",
      },
    }),
    [200],
  );
  if (!("uploadUrl" in body)) {
    throw new Error("Expected a direct artifact upload");
  }
  const transfer = await fetch(body.uploadUrl, {
    method: "PUT",
    headers: body.uploadHeaders,
    body: new Uint8Array(bytes),
  });
  expect(transfer.status).toBe(200);
  await accept(
    uploads.complete({
      headers: tokenHeaders,
      body: { id: body.id, contentType },
    }),
    [200],
  );
  return body.id;
}

function driveUpload(
  session: DriveRun,
  artifactId: string,
  mode: "original" | "google",
) {
  return accept(
    fixture.chat.requestUploadArtifactToGoogleDrive(
      session.actor,
      artifactId,
      { chatThreadId: session.run.threadId, mode },
      [200],
    ),
    [200],
  );
}

async function checkBundleExport(
  kind: "hosted-site" | "presentation-html",
  visibility: "public" | "private",
) {
  const session = await startArtifactRun("bundle-owner");
  const files = {
    "/index.html":
      '<link rel="stylesheet" href="assets/style-5e0c7a94.css"><h1>Report</h1>',
    "/assets/style-5e0c7a94.css": "h1 { color: navy; }",
  };
  const artifactId = await publishedFiles(session, kind, visibility, files);
  const file = {
    id: "bundle-drive-file",
    name: "report.zip",
    mimeType: "application/zip",
  };
  const upload = mockGoogleDriveArtifactUpload(file);
  const result = await driveUpload(session, artifactId, "original");
  expect(result.body).toMatchObject(file);
  expect(context.mocks.ably.publish).toHaveBeenCalledWith("artifact:changed", {
    artifactId,
  });
  expect(upload.contentTypeHeaders).toStrictEqual(["application/zip"]);
  const [body] = upload.bodies;
  if (!body) {
    throw new Error("Expected one resumable upload body");
  }
  expect(upload.bodies).toHaveLength(1);
  const archive = new AdmZip(Buffer.from(body));
  expect(
    Object.fromEntries(
      archive.getEntries().map((entry) => {
        return [`/${entry.entryName}`, entry.getData().toString("utf8")];
      }),
    ),
  ).toStrictEqual(files);
  expect(
    session.storage.puts.filter((put) => {
      return put.key.startsWith("artifacts/");
    }),
  ).toStrictEqual([]);
}

function officeZip(entries: Readonly<Record<string, string>>): Buffer {
  const archive = new AdmZip();
  for (const [name, value] of Object.entries(entries)) {
    archive.addFile(name, Buffer.from(value));
  }
  return archive.toBuffer();
}

function simpleWordDocument() {
  return officeZip({
    "[Content_Types].xml":
      '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>',
    "_rels/.rels":
      '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
    "word/document.xml":
      '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Original report</w:t></w:r></w:p></w:body></w:document>',
  });
}

function simpleWorkbook() {
  return officeZip({
    "[Content_Types].xml":
      '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>',
    "_rels/.rels":
      '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>',
    "xl/workbook.xml":
      '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Report" sheetId="1" r:id="rId1"/></sheets></workbook>',
    "xl/_rels/workbook.xml.rels":
      '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>',
    "xl/worksheets/sheet1.xml":
      '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>42</v></c></row></sheetData></worksheet>',
  });
}

async function checkNativeConversion(
  filename: string,
  sourceMime: string,
  targetMime: string,
  bytes: Buffer,
) {
  const session = await startArtifactRun("conversion-owner");
  const artifact = await uploadDriveSource(
    session,
    filename,
    sourceMime,
    bytes,
  );
  const file = {
    id: "native-drive-result",
    name: "Converted report",
    mimeType: targetMime,
  };
  const upload = mockGoogleDriveArtifactUpload(file);
  const readback = mockGoogleWorkspaceReadback(file);
  const result = await driveUpload(session, artifact, "google");
  expect(result.body).toMatchObject(file);
  expect(
    upload.metadata.map((entry) => {
      return JSON.parse(entry);
    }),
  ).toStrictEqual([expect.objectContaining({ mimeType: targetMime })]);
  expect(upload.contentTypeHeaders).toStrictEqual([sourceMime]);
  expect(
    upload.bodies.map((body) => {
      return Buffer.from(body);
    }),
  ).toStrictEqual([bytes]);
  expect(readback.readFileIds).toStrictEqual([file.id]);
  expect(readback.trashedFileIds).toStrictEqual([]);
}

beforeAll(async () => {
  // Initialize the public enrollment and admission paths without dispatching
  // a Run. The scenarios below build their own workspaces and credentials.
  const warmupActor = fixture.bdd.user();
  await grantArtifactPlan(warmupActor);
  await fixture.bdd.completeOnboarding(warmupActor);
  const unfunded = fixture.bdd.user();
  fixture.chatCallbacks.acceptChatObjectStorage();
  const rejected = await accept(
    fixture.chat.requestSendEvent(
      unfunded,
      {
        model: null,
        prompt: "Initialize unfunded admission",
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  await flushWaitUntilForTest();
  const { events: history } = await fixture.chat.listThreadEvents(
    unfunded,
    rejected.body.threadId,
  );
  if (
    !history.some((event) => {
      return (
        event.eventType === "input.rejected" &&
        event.error === "insufficient_credits"
      );
    })
  ) {
    throw new Error(
      "Expected unfunded initialization to reject without dispatch",
    );
  }
  const id = randomUUID();
  await Promise.all([
    fixture.chat.requestPrepareUpload(
      null,
      { filename: "report.txt", contentType: "text/plain", size: 1 },
      [401],
    ),
    fixture.chat.requestUploadArtifactToGoogleDrive(
      null,
      id,
      { chatThreadId: id, mode: "original" },
      [401],
    ),
    fixture.chat.requestPrepareHostedSite(
      null,
      {
        site: "schema-warmup",
        title: "Schema warmup",
        artifactKind: "hosted-site",
        visibility: "private",
        spaFallback: false,
        files: [hostedTextFile("/index.html", "Warmup")],
      },
      [401],
    ),
    fixture.connectors.requestOauthStart(null, "google-drive", "oauth", {
      statuses: [401],
    }),
  ]);
});

describe("Chat artifact exports to Drive", () => {
  it(
    "chat-threads.bdd-033 sends the original Word bytes and verifies the native Docs result",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkNativeConversion(
          "report.docx",
          wordMime,
          docsMime,
          simpleWordDocument(),
        ),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-024 exports a website and its stylesheet as one Drive bundle",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkBundleExport("hosted-site", "public"),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-026 exports a public presentation discovered through its conversation catalog",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkBundleExport("presentation-html", "public"),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-027 exports a self-contained presentation as its original HTML",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("page-owner");
      const page = "<h1>Self-contained report</h1>";
      const artifact = await publishedFiles(
        session,
        "presentation-html",
        "public",
        { "/index.html": page },
      );
      const upload = mockGoogleDriveArtifactUpload({
        id: "page-result",
        name: "report.html",
        mimeType: "text/html",
      });
      await expect(
        driveUpload(session, artifact, "original"),
      ).resolves.toMatchObject({ body: { id: "page-result" } });
      expect(upload.contentTypeHeaders).toStrictEqual(["text/html"]);
      expect(
        upload.bodies.map((body) => {
          return Buffer.from(body).toString("utf8");
        }),
      ).toStrictEqual([page]);
    },
  );
  it(
    "chat-threads.bdd-028 recovers an original file export after connecting Drive",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun();
      const bytes = Buffer.from("item,count\nreport,2\n");
      const artifact = await uploadDriveSource(
        session,
        "data.csv",
        "text/csv",
        bytes,
      );
      const body = {
        chatThreadId: session.run.threadId,
        mode: "original" as const,
      };
      const unavailable = await accept(
        fixture.chat.requestUploadArtifactToGoogleDrive(
          session.actor,
          artifact,
          body,
          [400],
        ),
        [400],
      );
      expect(unavailable.body.error.message).toMatch(
        /Google Drive account is unavailable|Connect Google Drive/,
      );
      await connectDrive(session.actor, "csv-owner");
      const file = {
        id: "csv-result",
        name: "data.csv",
        mimeType: "text/csv",
        webViewLink: "https://drive.google.com/file/d/csv-result/view",
      };
      const upload = mockGoogleDriveArtifactUpload(file);
      await expect(
        driveUpload(session, artifact, "original"),
      ).resolves.toMatchObject({ body: file });
      expect(upload.contentTypeHeaders).toStrictEqual(["text/csv"]);
      expect(
        upload.bodies.map((data) => {
          return Buffer.from(data);
        }),
      ).toStrictEqual([bytes]);
      expect(upload.authorizationHeaders).toStrictEqual([
        "Bearer drive-access-csv-owner",
      ]);
    },
  );
  it(
    "chat-threads.bdd-034 sends the original Markdown and verifies the native Docs result",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkNativeConversion(
          "report.md",
          "text/markdown",
          docsMime,
          Buffer.from("# Original\n\n- Report\n"),
        ),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-037 sends the original workbook and verifies the native Sheets result",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkNativeConversion(
          "table.xlsx",
          sheetMime,
          sheetsMime,
          simpleWorkbook(),
        ),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-110 sends export requests through the selected Drive account",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("default-owner");
      const artifact = await uploadDriveSource(
        session,
        "account.txt",
        "text/plain",
        Buffer.from("Selected Drive"),
      );
      const selectedAttempt = await connectDrive(
        session.actor,
        "selected-owner",
      );
      const selected = await driveConnectionForAttempt(
        session.actor,
        selectedAttempt,
      );
      const accounts = await fixture.connectors.listBuiltinConnectorAccounts(
        session.actor,
        "google-drive",
      );
      const defaultAccount = accounts.find((account) => {
        return account.isDefault;
      });
      expect(defaultAccount?.id).toBeDefined();
      expect(defaultAccount?.id).not.toBe(selected);
      const selection = {
        target: {
          kind: "builtin" as const,
          connectorSlug: "google-drive" as const,
        },
        connectionId: selected,
      };
      const client = app(session.actor)(chatThreadConnectorSelectionContract);
      const params = { id: session.run.threadId };
      await accept(client.update({ headers, params, body: selection }), [200]);
      const upload = mockGoogleDriveArtifactUpload({
        id: "selected-drive-file",
        name: "account.txt",
      });
      await expect(
        driveUpload(session, artifact, "original"),
      ).resolves.toMatchObject({ body: { id: "selected-drive-file" } });
      expect(new Set(upload.folderAuthorizationHeaders)).toStrictEqual(
        new Set(["Bearer drive-access-selected-owner"]),
      );
      expect(upload.authorizationHeaders).toStrictEqual([
        "Bearer drive-access-selected-owner",
      ]);
    },
  );
});
