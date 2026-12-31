import { randomUUID } from "node:crypto";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { HttpResponse, http } from "msw";
import { server } from "../../../mocks/server";
import { mockOptionalEnv } from "../../../lib/env";
import { publicRunOwner } from "./helpers/public-run-owner";
import AdmZip from "adm-zip";
import { SaxesParser } from "saxes";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { connectorAccountRoutes } from "../connector-accounts";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { uploadsCompleteRoutes } from "../uploads-complete";
import {
  mockGoogleDriveArtifactUpload,
  mockGoogleDriveConnectorOAuth,
  mockGoogleDriveFilesList,
  mockGoogleWorkspaceReadback,
} from "./helpers/api-bdd-connectors";
import {
  hostedTextFile,
  installHostedUploadTransport,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import {
  chatThreadByIdContract,
  chatThreadMetadataContract,
  chatThreadModelSelectionContract,
  chatThreadRenameContract,
  chatSearchContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatThreadRoutes } from "../chat-threads";
import { projectRoutes } from "../projects";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { mockNow, now } from "../../../lib/time";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { countPublishedTo } from "./helpers/realtime-publications";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";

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

async function indicatorsWithRecents(actor: ApiTestUser) {
  const { body } = await accept(
    threads(actor).indicators({ headers, query: { includeRecents: "true" } }),
    [200],
  );
  return body;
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
    await expect(events(member, 1)).resolves.toStrictEqual({
      events: page.events.slice(1),
      hasMore: false,
    });
    const expired = await accept(
      threads(member).events({ headers, query: { sinceSeqId: 999_999 } }),
      [410],
    );
    expect(expired.body.error).toMatchObject({
      code: "CHAT_THREAD_EVENTS_EXPIRED",
      message: "Chat thread events cursor has expired",
    });
  });

  it("resumes the sidebar without mixing the same cursor across members or workspaces", async () => {
    const bdd = createBddApi(context);
    const member = bdd.user();
    const peer = bdd.user({ orgId: member.orgId });
    const elsewhere = bdd.user({ userId: member.userId });
    await createThread(member);
    const first = await events(member);
    const [cursor] = first.events;
    if (!cursor) {
      throw new Error("Expected a thread creation event");
    }

    for (const other of [peer, elsewhere]) {
      await createThread(other);
      await createThread(other);
    }
    const next = await createThread(member);
    await expect(events(member, cursor.seqId)).resolves.toMatchObject({
      events: [{ kind: "created", chatThreadId: next.id }],
      hasMore: false,
    });
  });

  it("keeps a thread and its stream intact when create or delete reuses an event ID", async () => {
    const member = createBddApi(context).user();
    const eventId = randomUUID();
    const { id } = await createThread(member, { eventId, title: "Keep me" });
    await accept(threads(member).create({ headers, body: { eventId } }), [400]);
    const remove = (identity: string) => {
      return app(member)(chatThreadByIdContract).delete({
        headers,
        params: { id },
        query: { eventId: identity },
      });
    };
    await accept(remove(eventId), [400]);
    await expect(metadata(member, id)).resolves.toMatchObject({
      title: "Keep me",
    });
    const deleted = randomUUID();
    await accept(remove(deleted), [204]);
    await expect(events(member)).resolves.toMatchObject({
      events: [
        { kind: "created", id: eventId, seqId: 1 },
        { kind: "deleted", chatThreadId: id, id: deleted, seqId: 2 },
      ],
    });
  });

  it("settles a retried rename without reverting a later edit or accepting a different payload", async () => {
    const member = createBddApi(context).user();
    const { id } = await createThread(member);
    const first = randomUUID();
    const rename = (eventId: string, title: string) => {
      return app(member)(chatThreadRenameContract).rename({
        headers,
        params: { id },
        body: { title, eventId },
      });
    };
    await accept(rename(first, "Original"), [204]);
    await accept(rename(randomUUID(), "Later"), [204]);
    await accept(rename(first, "Original"), [204]);
    await accept(rename(first, "Collision"), [400]);
    await expect(metadata(member, id)).resolves.toMatchObject({
      title: "Later",
    });
    await expect(events(member)).resolves.toMatchObject({
      events: [
        { kind: "created", seqId: 1 },
        { kind: "renamed", seqId: 2, title: "Original" },
        { kind: "renamed", seqId: 3, title: "Later" },
      ],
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
      "Select Okou or a model from your connected personal subscription",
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
      "Select Okou or a model from your connected personal subscription",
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

  it("chat-threads.bdd-011 stores canonical Auto intent for limited-free-1 workspaces", async () => {
    const member = createBddApi(context).user();
    const orgId = member.orgId ?? "";
    const customerId = apiTestStripeCustomerId(orgId);
    const subscriptionId = generatedStripeSubscriptionId();
    await postSubscriptionInvoicePaid(context.signal, {
      orgId,
      userId: member.userId,
      tier: "pro",
      customerId,
      subscriptionId,
      currentPeriodEnd: new Date(now() + 30 * 86_400_000),
    });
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
}

function memberChannel(actor: ApiTestUser) {
  return `user-org:${actor.userId}:${actor.orgId}`;
}

describe("CHAT-01 run state and thread read cursors", () => {
  it(
    "chat-threads.bdd-014 cancels only the deleted thread's active Run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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

      await accept(
        fixture.chat.requestDeleteThread(member, target.threadId, [204]),
        [204],
      );
      const [
        queue,
        siblingRun,
        otherRun,
        cancellation,
        otherCancellation,
        missing,
        lifecycle,
      ] = await Promise.all([
        runs.readRunQueue(member),
        runs.readThreadRunOutcome(member, sibling.threadId, sibling.runId),
        runs.readThreadRunOutcome(member, other.threadId, other.runId),
        runs.readRunnerCancellation(
          target.sandboxToken,
          target.runId,
          owner.runnerGroup,
        ),
        runs.readRunnerCancellation(
          other.sandboxToken,
          other.runId,
          owner.runnerGroup,
        ),
        fixture.chat.requestReadThread(member, target.threadId, [404]),
        events(member),
      ]);
      expect(
        queue.body.runningTasks.map((task) => {
          return task.runId;
        }),
      ).toStrictEqual([other.runId]);
      expect([siblingRun.status, otherRun.status]).toStrictEqual([
        "completed",
        "running",
      ]);
      expect(cancellation).toMatchObject({ mode: "hard" });
      expect(otherCancellation).toMatchObject({ state: "present", mode: null });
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      for (const other of [peer, inOtherOrg]) {
        await expect(indicatorsWithRecents(other)).resolves.toStrictEqual({
          threads: {},
          unreadAt: {},
          recentThreadIds: [],
        });
      }

      const readCursorTopic = {
        channel: memberChannel(member),
        topic: "chatThreadReadCursorUpdated",
      };
      const originalCount = countPublishedTo(context.mocks, readCursorTopic);
      const read = await fixture.chat.markThreadRead(member, active.threadId);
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await expect(indicatorsWithRecents(member)).resolves.toStrictEqual({
        threads: {},
        unreadAt: {},
        recentThreadIds: [sibling.threadId],
      });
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
    "chat-threads.bdd-017 scopes unread and active threads to the requested Project",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const previous = await launch(owner, "Finish the earlier thread");
      await complete(previous);
      const running = await launch(owner, "Keep this thread active");
      const member = owner.actor;
      const projectId = createProjectOperationId(now(), randomUUID());
      const projects = setupApp({ context, routes: projectRoutes })(
        projectsContract,
      );
      await accept(
        projects.create({
          headers,
          body: {
            id: projectId,
            eventId: projectId,
            name: "Launch",
            fromThreadId: previous.threadId,
          },
        }),
        [201],
      );
      const before = await fixture.chat.listIndicators(member);
      expect(before.threads).toStrictEqual({
        [previous.threadId]: "unread",
        [running.threadId]: "active",
      });
      expect(Object.keys(before.unreadAt)).toStrictEqual([previous.threadId]);
      const scoped = await accept(
        threads(member).indicators({ headers, query: { projectId } }),
        [200],
      );
      expect(scoped.body).toStrictEqual({
        threads: { [previous.threadId]: "unread" },
        unreadAt: before.unreadAt,
        unreadComplete: true,
      });
      const other = await accept(
        threads(member).indicators({
          headers,
          query: { projectId: randomUUID() },
        }),
        [200],
      );
      expect(other.body).toStrictEqual({
        threads: {},
        unreadAt: {},
        unreadComplete: true,
      });

      await accept(
        projects.membership({
          headers,
          params: { id: running.threadId },
          body: {
            projectId,
            eventId: createProjectOperationId(now(), randomUUID()),
          },
        }),
        [200],
      );
      const setArchived = (archived: boolean) => {
        return accept(
          projects.update({
            headers,
            params: { id: projectId },
            body: {
              archived,
              eventId: createProjectOperationId(now(), randomUUID()),
            },
          }),
          [200],
        );
      };
      await setArchived(true);
      await expect(fixture.chat.listIndicators(member)).resolves.toStrictEqual({
        threads: { [running.threadId]: "active" },
        unreadAt: {},
      });

      await setArchived(false);
      await complete(running);
      const restored = await accept(
        threads(member).indicators({ headers, query: { projectId } }),
        [200],
      );
      expect(restored.body).toStrictEqual({
        threads: { [running.threadId]: "unread" },
        unreadAt: { [running.threadId]: expect.any(String) },
        unreadComplete: true,
      });
    },
  );

  it(
    "keeps an active thread's previous unread timestamp only when requested",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { actor } = owner;
      const first = await launch(owner, "Summarize the report");
      await complete(first);
      const { threadId } = first;
      const completed = await fixture.chat.listIndicators(actor);
      const unreadAt = completed.unreadAt[threadId];
      expect(unreadAt).toBeDefined();

      await owner.sendChatRun(actor, { threadId, prompt: "Add a chart" });
      await fixture.chat.markThreadUnread(actor, threadId);

      await expect(fixture.chat.listIndicators(actor)).resolves.toStrictEqual({
        threads: { [threadId]: "active" },
        unreadAt: {},
      });
      const withUnread = await accept(
        threads(actor).indicators({
          headers,
          query: { includeActiveUnread: "true", includeRecents: "true" },
        }),
        [200],
      );
      expect(withUnread.body).toStrictEqual({
        threads: { [threadId]: "active" },
        unreadAt: { [threadId]: unreadAt },
        recentThreadIds: [threadId],
      });
    },
  );

  it(
    "chat-threads.bdd-018 expires week-old unread state while an equally old Run stays active",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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

      const {
        threads: indicators,
        unreadAt,
        recentThreadIds,
      } = await indicatorsWithRecents(owner.actor);
      expect(recentThreadIds).toStrictEqual([
        recent.threadId,
        expired.threadId,
      ]);
      expect(indicators).toStrictEqual({
        [recent.threadId]: "unread",
        [active.threadId]: "active",
      });
      expect(Object.keys(unreadAt)).toStrictEqual([recent.threadId]);
    },
  );

  it(
    "chat-threads.bdd-020 marks every unread thread and publishes a single bulk update",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      expect(countPublishedTo(context.mocks, updated)).toBe(originalCount + 1);
      expect(context.mocks.ably.publish).toHaveBeenCalledWith(
        "chatIndicatorsChanged",
        null,
      );
      await expect(
        fixture.chat.listUnreadChatThreadIds(member),
      ).resolves.toStrictEqual([]);
      await fixture.chat.requestMarkAllThreadsRead(member, [204]);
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
    await fixture.chat.requestSendEvent(
      member,
      { threadId, prompt: "Second unfunded prompt", clientEventId: secondId },
      [201],
    );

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
        payload: {
          userMessage: {
            parts: [
              { type: "text", text },
              presentationPreferenceContextPart({ format: null }),
            ],
          },
        },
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
    customerId: apiTestStripeCustomerId(orgId),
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
  const catalog = await fixture.chat.listPersonalArtifacts(session.actor, {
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

function simpleWordDocument(run = "<w:r><w:t>Original report</w:t></w:r>") {
  return officeZip({
    "[Content_Types].xml":
      '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>',
    "_rels/.rels":
      '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
    "word/document.xml": `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p>${run}</w:p></w:body></w:document>`,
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

describe("Chat artifact exports to Drive", () => {
  it(
    "chat-threads.bdd-033 sends the original Word bytes and verifies the native Docs result",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkBundleExport("hosted-site", "public"),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-026 exports a public presentation discovered through its conversation catalog",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkBundleExport("presentation-html", "public"),
      ).resolves.toBeUndefined();
    },
  );
  it(
    "chat-threads.bdd-025 sends an owner's private presentation bundle to Drive with the original files",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkBundleExport("presentation-html", "private"),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-threads.bdd-101 reuses the verified native Docs file when retrying the same export",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("convert-once");
      const source = Buffer.from("Quarterly report for the review team\n");
      const artifactId = await uploadDriveSource(
        session,
        "report.txt",
        "text/plain",
        source,
      );
      const document = {
        id: "quarterly-native-doc",
        name: "Quarterly report",
        mimeType: docsMime,
        webViewLink:
          "https://docs.google.com/document/d/quarterly-native-doc/edit",
      };
      const upload = mockGoogleDriveArtifactUpload(document, {
        reuseUploadedFile: true,
      });
      mockGoogleWorkspaceReadback(document);
      const initial = await driveUpload(session, artifactId, "google");
      const retry = await driveUpload(session, artifactId, "google");
      expect(initial.body).toMatchObject(document);
      expect(retry.body).toMatchObject(document);
      expect(upload.bodies).toStrictEqual([new Uint8Array(source)]);
      expect(upload.contentTypeHeaders).toStrictEqual(["text/plain"]);
    },
  );

  it(
    "chat-threads.bdd-027 exports a self-contained presentation as its original HTML",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      const runAccounts = setupApp({
        context,
        routes: runConnectorAccountRoutes,
      })(runConnectorAccountsContract);
      await accept(
        runAccounts.select({
          headers: { authorization: `Bearer ${session.token}` },
          body: selection,
        }),
        [200],
      );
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

function bilingualWordDocument() {
  return simpleWordDocument(
    '<w:r><w:rPr><w:rFonts w:ascii="Liberation Serif" w:hAnsi="Liberation Serif" w:eastAsia="Noto Serif CJK SC"/><w:b/><w:color w:val="123456"/><w:sz w:val="24"/></w:rPr><w:t>中文English</w:t></w:r>',
  );
}

function uploadedOfficeFile(bodies: readonly Uint8Array[]) {
  const body = bodies[0];
  if (!body) {
    throw new Error("Expected an Office file at the Drive upload boundary");
  }
  return new AdmZip(Buffer.from(body));
}

function sheetsCells(sheet: string) {
  const parser = new SaxesParser({ xmlns: true });
  const cells: { type: string | undefined; text: string }[] = [];
  let readingText = false;
  let hasFormula = false;
  parser.on("opentag", (tag) => {
    if (tag.local === "c") {
      cells.push({ type: tag.attributes["t"]?.value, text: "" });
    }
    if (tag.local === "t") {
      readingText = true;
    }
    if (tag.local === "f") {
      hasFormula = true;
    }
  });
  parser.on("text", (text) => {
    const current = cells.at(-1);
    if (readingText && current) {
      current.text += text;
    }
  });
  parser.on("closetag", (tag) => {
    if (tag.local === "t") {
      readingText = false;
    }
  });
  parser.write(sheet).close();
  return { cells, hasFormula };
}

function wordTextRuns(document: string) {
  const parser = new SaxesParser({ xmlns: true });
  const runs: {
    text: string;
    fonts: Record<string, string>;
    bold?: boolean;
    color?: string;
    size?: string;
  }[] = [];
  let readingText = false;
  parser.on("opentag", (tag) => {
    if (tag.local === "r") {
      runs.push({ text: "", fonts: {} });
    }
    const run = runs.at(-1);
    if (!run) {
      return;
    }
    if (tag.local === "rFonts") {
      run.fonts = Object.fromEntries(
        Object.values(tag.attributes).map((attribute) => {
          return [attribute.local, attribute.value];
        }),
      );
    } else if (tag.local === "b") {
      run.bold = true;
    } else if (tag.local === "color") {
      run.color = tag.attributes["w:val"]?.value;
    } else if (tag.local === "sz") {
      run.size = tag.attributes["w:val"]?.value;
    } else if (tag.local === "t") {
      readingText = true;
    }
  });
  parser.on("text", (text) => {
    const run = runs.at(-1);
    if (readingText && run) {
      run.text += text;
    }
  });
  parser.on("closetag", (tag) => {
    if (tag.local === "t") {
      readingText = false;
    }
  });
  parser.write(document).close();
  return runs;
}

async function readExportedDelimitedCells(
  extension: "csv" | "tsv",
  delimiter: string,
) {
  const session = await startArtifactRun("literal-cells");
  const input = [
    "00123",
    "12345678901234567890",
    "=SUM(A1:A2)",
    "2026-08-20",
    `"first${delimiter}field\nsecond line"`,
    '"a ""quote"""',
    "<&>",
    "_x0041_",
  ].join(delimiter);
  const artifact = await uploadDriveSource(
    session,
    `table.${extension}`,
    extension === "csv" ? "text/csv" : "text/tab-separated-values",
    Buffer.from(`\uFEFF${input}\n`),
  );
  const file = { id: "literal-sheet", name: "table", mimeType: sheetsMime };
  const upload = mockGoogleDriveArtifactUpload(file);
  mockGoogleWorkspaceReadback(file);
  await expect(driveUpload(session, artifact, "google")).resolves.toMatchObject(
    {
      body: {
        ...file,
        webViewLink:
          "https://docs.google.com/spreadsheets/d/literal-sheet/edit",
      },
    },
  );
  expect(upload.contentTypeHeaders[0]).toBe(sheetMime);
  const sheet = uploadedOfficeFile(upload.bodies).readAsText(
    "xl/worksheets/sheet1.xml",
  );
  return sheetsCells(sheet);
}

function literalSheetCells(delimiter: string) {
  return [
    "00123",
    "12345678901234567890",
    "=SUM(A1:A2)",
    "2026-08-20",
    `first${delimiter}field\nsecond line`,
    'a "quote"',
    "<&>",
    "_x005F_x0041_",
  ].map((text) => {
    return { type: "inlineStr", text };
  });
}

async function uploadFailure(
  session: DriveRun,
  artifactId: string,
  status: 400 | 403,
  mode: "original" | "google" = "google",
) {
  return await accept(
    fixture.chat.requestUploadArtifactToGoogleDrive(
      session.actor,
      artifactId,
      { chatThreadId: session.run.threadId, mode },
      [status],
    ),
    [status],
  );
}

const artifactDetails = setupApp({ context, routes: artifactCatalogRoutes })(
  artifactCatalogContract,
);

async function driveArtifactDetail(session: DriveRun, uploadedFileId: string) {
  const { artifacts } = await fixture.chat.listPersonalArtifacts(
    session.actor,
    {
      chatThreadId: session.run.threadId,
    },
  );
  const [artifact] = artifacts;
  if (artifacts.length !== 1 || !artifact) {
    throw new Error(`Expected one artifact for upload ${uploadedFileId}`);
  }
  app(session.actor);
  return await accept(
    artifactDetails.get({
      headers,
      params: { artifactId: artifact.id },
      query: { chatThreadId: session.run.threadId },
    }),
    [200],
  );
}

function previousDriveCopy(
  fileId: string,
  file: {
    readonly id: string;
    readonly mimeType: string;
    readonly pending?: boolean;
  },
) {
  return {
    id: file.id,
    name: "Report",
    mimeType: file.mimeType,
    appProperties: {
      vm0Artifact: "true",
      vm0FileId: fileId,
      ...(file.pending ? { okouTextImport: "pending-v1" } : {}),
    },
  };
}

describe("Chat artifact fidelity and Drive recovery", () => {
  it(
    "chat-threads.bdd-038 preserves the typefaces and styling of bilingual Word text in the editable export",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("bilingual-conversion");
      const source = bilingualWordDocument();
      const artifact = await uploadDriveSource(
        session,
        "bilingual.docx",
        wordMime,
        source,
      );
      const file = {
        id: "bilingual-editable",
        name: "Bilingual report",
        mimeType: docsMime,
      };
      const upload = mockGoogleDriveArtifactUpload(file);
      mockGoogleWorkspaceReadback(file);
      await expect(
        driveUpload(session, artifact, "google"),
      ).resolves.toMatchObject({ body: file });

      const archive = uploadedOfficeFile(upload.bodies);
      const runs = wordTextRuns(archive.readAsText("word/document.xml"));
      const style = { bold: true, color: "123456", size: "24" };
      expect(runs).toMatchObject([
        {
          ...style,
          text: "中文",
          fonts: Object.fromEntries(
            ["ascii", "hAnsi", "eastAsia", "cs"].map((slot) => {
              return [slot, "Noto Serif SC"];
            }),
          ),
        },
        {
          ...style,
          text: "English",
          fonts: { ascii: "Times New Roman", hAnsi: "Times New Roman" },
        },
      ]);
      expect(archive.readFile("_rels/.rels")).toStrictEqual(
        new AdmZip(source).readFile("_rels/.rels"),
      );
    },
  );

  it(
    "chat-threads.bdd-040 exports the bilingual Word package with its original font declarations",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("bilingual-original");
      const source = bilingualWordDocument();
      const artifact = await uploadDriveSource(
        session,
        "bilingual.docx",
        wordMime,
        source,
      );
      const file = {
        id: "bilingual-original",
        name: "bilingual.docx",
        mimeType: wordMime,
      };
      const upload = mockGoogleDriveArtifactUpload(file);
      await expect(
        driveUpload(session, artifact, "original"),
      ).resolves.toMatchObject({ body: file });
      expect(upload.bodies[0]).toStrictEqual(new Uint8Array(source));
    },
  );

  it(
    "chat-threads.bdd-043 keeps comma-delimited content as literal Sheets cells",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const sheet = await readExportedDelimitedCells("csv", ",");
      expect(sheet).toStrictEqual({
        hasFormula: false,
        cells: literalSheetCells(","),
      });
    },
  );

  it(
    "chat-threads.bdd-044 keeps tab-delimited content as literal Sheets cells",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const sheet = await readExportedDelimitedCells("tsv", "\t");
      expect(sheet).toStrictEqual({
        hasFormula: false,
        cells: literalSheetCells("\t"),
      });
    },
  );

  it(
    "chat-threads.bdd-087 provides an exact account reconnect action when Drive consent is missing",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("scope-recovery");
      const artifact = await uploadDriveSource(
        session,
        "report.docx",
        wordMime,
        simpleWordDocument(),
      );
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected-copy",
        name: "report",
      });
      mockGoogleDriveFilesList(() => {
        return {
          status: 403,
          body: JSON.stringify({
            error: { errors: [{ reason: "insufficientPermissions" }] },
          }),
        };
      });
      const response = await uploadFailure(session, artifact, 403);
      const accounts = await fixture.connectors.listBuiltinConnectorAccounts(
        session.actor,
        "google-drive",
      );
      const [account] = accounts;
      if (!account) {
        throw new Error("Expected the connected Drive account");
      }
      expect(account.connectionStatus).toBe("connected");
      expect(response.body).toStrictEqual({
        error: {
          code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
          message:
            "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
        },
        recovery: { action: "reconnect", connectionId: account.id },
      });
      expect(upload.bodies).toStrictEqual([]);
    },
  );

  it(
    "chat-threads.bdd-094 gives safe retry copy for a rate-limited conversion lookup",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("rate-limited-export");
      const artifact = await uploadDriveSource(
        session,
        "report.docx",
        wordMime,
        simpleWordDocument(),
      );
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected-copy",
        name: "report",
      });
      mockGoogleDriveFilesList(() => {
        return {
          status: 429,
          body: JSON.stringify({
            error: {
              message:
                "private-file-id owner@example.test private-provider-token",
              errors: [{ reason: "rateLimitExceeded" }],
              details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }],
            },
          }),
        };
      });
      const response = await uploadFailure(session, artifact, 400);
      expect(response.body).toStrictEqual({
        error: {
          code: "BAD_REQUEST",
          message:
            "Google Drive could not check previous conversions (HTTP 429). Try again.",
        },
      });
      expect(upload.bodies).toStrictEqual([]);
    },
  );

  it(
    "chat-threads.bdd-102 reports the original file together with the editable Docs copy",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("drive-copy-status");
      const artifact = await uploadDriveSource(
        session,
        "report.txt",
        "text/plain",
        Buffer.from("Report"),
      );
      const editable = previousDriveCopy(artifact, {
        id: "editable-report",
        mimeType: docsMime,
      });
      const original = {
        ...previousDriveCopy(artifact, {
          id: "original-report",
          mimeType: "text/plain",
        }),
        webViewLink: "https://drive.google.com/file/d/original-report/view",
      };
      mockGoogleDriveFilesList(() => {
        return { status: 200, files: [editable, original] };
      });
      const detail = await driveArtifactDetail(session, artifact);
      expect(detail.body.googleDriveSync).toStrictEqual({
        status: "synced",
        id: editable.id,
        name: editable.name,
        originalUploaded: true,
        mimeType: docsMime,
        webViewLink: "https://docs.google.com/document/d/editable-report/edit",
      });

      await fixture.connectors.updateFeatureSwitches(session.actor, {
        [FeatureSwitchKey.ArtifactOpenInGoogleDrive]: true,
      });
      for (const files of [
        [editable, original],
        [original, editable],
      ]) {
        mockGoogleDriveFilesList(() => {
          return { status: 200, files };
        });
        await expect(
          driveArtifactDetail(session, artifact),
        ).resolves.toMatchObject({
          body: {
            googleDriveSync: {
              status: "synced",
              id: "editable-report",
              originalUploaded: true,
              originalWebViewLink: original.webViewLink,
              mimeType: docsMime,
              webViewLink:
                "https://docs.google.com/document/d/editable-report/edit",
            },
          },
        });
      }
    },
  );
});

describe("CHAT-01 chat search access", () => {
  it(
    "chat-threads.bdd-023 rejects search with an anonymous request or a sandbox credential",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const search = setupApp({ context, routes: chatThreadRoutes })(
        chatSearchContract,
      );
      const query = { keyword: "hello" };
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      const anonymous = await accept(search.search({ headers, query }), [401]);
      expect(anonymous.body.error.code).toBe("UNAUTHORIZED");

      const withoutOrg = fixture.bdd.user();
      createRouteMocks(context).clerk.session(withoutOrg.userId, null);
      const orgless = await accept(search.search({ headers, query }), [401]);
      expect(orgless.body.error.code).toBe("UNAUTHORIZED");

      const owner = await publicChatActor(context);
      const run = await launch(owner, "Search earlier conversations");
      const sandbox = await accept(
        search.search({ headers: run.headers, query }),
        [403],
      );
      expect(sandbox.body.error).toMatchObject({
        code: "FORBIDDEN",
        message: expect.stringContaining("not available for sandbox tokens"),
      });
    },
  );
});

const googleDriveFilesUrl = "https://www.googleapis.com/drive/v3/files";

async function rejectedConversion(
  label: string,
  filename: string,
  contentType: string,
  bytes: Buffer,
) {
  const session = await startArtifactRun(label);
  const artifact = await uploadDriveSource(
    session,
    filename,
    contentType,
    bytes,
  );
  const upload = mockGoogleDriveArtifactUpload({
    id: `unexpected-${label}`,
    name: filename,
  });
  const response = await uploadFailure(session, artifact, 400);
  return {
    message: response.body.error.message,
    metadata: upload.metadata,
    bodies: upload.bodies,
  };
}

function isFolderLookup(request: Request) {
  const query = new URL(request.url).searchParams.get("q") ?? "";
  return query.includes("mimeType = 'application/vnd.google-apps.folder'");
}

async function folderLookupFailure(
  label: string,
  status: 400 | 403,
  reasons: Readonly<Record<"errors" | "details", readonly string[]>>,
) {
  const session = await startArtifactRun(label);
  const artifact = await uploadDriveSource(
    session,
    "report.docx",
    wordMime,
    simpleWordDocument(),
  );
  const upload = mockGoogleDriveArtifactUpload({
    id: `unexpected-${label}`,
    name: "report.docx",
  });
  server.use(
    http.get(googleDriveFilesUrl, ({ request }) => {
      if (!isFolderLookup(request)) {
        return undefined;
      }
      return HttpResponse.json(
        {
          error: {
            errors: reasons.errors.map((reason) => {
              return { reason };
            }),
            details: reasons.details.map((reason) => {
              return { reason };
            }),
          },
        },
        { status: 403 },
      );
    }),
  );
  const response = await uploadFailure(session, artifact, status, "original");
  const [account, ...others] =
    await fixture.connectors.listBuiltinConnectorAccounts(
      session.actor,
      "google-drive",
    );
  if (!account || others.length > 0) {
    throw new Error("Expected exactly one connected Drive account");
  }
  return { response, account, upload };
}

describe("Chat artifact validation and Drive lookup recovery", () => {
  it(
    "chat-threads.bdd-045 rejects a Word file whose bytes are a workbook before creating a Drive file",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        rejectedConversion(
          "renamed-workbook",
          "renamed.docx",
          wordMime,
          simpleWorkbook(),
        ),
      ).resolves.toStrictEqual({
        message: expect.stringContaining("does not match"),
        metadata: [],
        bodies: [],
      });
    },
  );

  it(
    "chat-threads.bdd-046 rejects a script that has no Google editor format before creating a Drive file",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        rejectedConversion(
          "python-script",
          "script.py",
          "text/x-python",
          Buffer.from('print("report")\n'),
        ),
      ).resolves.toStrictEqual({
        message: expect.stringContaining("cannot be converted"),
        metadata: [],
        bodies: [],
      });
    },
  );

  it(
    "chat-threads.bdd-047 rejects a table with an unfinished quoted field before creating a Drive file",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        rejectedConversion(
          "unclosed-quote",
          "table.csv",
          "text/csv",
          Buffer.from('item,note\nreport,"unfinished note\n'),
        ),
      ).resolves.toStrictEqual({
        message: expect.stringContaining("unclosed quoted field"),
        metadata: [],
        bodies: [],
      });
    },
  );

  it(
    "chat-threads.bdd-049 rejects a table cell beyond the Sheets limit before creating a Drive file",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        rejectedConversion(
          "oversized-cell",
          "table.csv",
          "text/csv",
          Buffer.from(`${"x".repeat(50_001)}\n`),
        ),
      ).resolves.toStrictEqual({
        message: expect.stringContaining("50,000"),
        metadata: [],
        bodies: [],
      });
    },
  );

  it("pf-349 translates canonical Google Workspace conversionUnsupportedConversionPath rejections to safe HTTP 400 copy", async () => {
    const actor = fixture.bdd.user();
    const storage = fixture.chatCallbacks.acceptChatObjectStorage();
    installHostedUploadTransport(context, storage);
    const [thread] = await Promise.all([
      createThread(actor),
      connectDrive(actor, "conversion-failure-owner"),
    ]);

    const source = simpleWordDocument();
    const memberHeaders = fixture.sessionHeaders(actor);
    const prepared = await accept(
      uploads.prepare({
        headers: memberHeaders,
        body: {
          filename: "report.docx",
          contentType: wordMime,
          size: source.byteLength,
        },
      }),
      [200],
    );
    if (!("uploadUrl" in prepared.body)) {
      throw new Error("Expected a direct upload URL for report.docx");
    }
    const transfer = await fetch(prepared.body.uploadUrl, {
      method: "PUT",
      headers: prepared.body.uploadHeaders,
      body: new Uint8Array(source),
    });
    expect(transfer.status).toBe(200);
    await accept(
      uploads.complete({
        headers: memberHeaders,
        body: { id: prepared.body.id, contentType: wordMime },
      }),
      [200],
    );
    const artifactId = prepared.body.id;

    let rejectionBody = JSON.stringify({
      error: {
        errors: [{ reason: "conversionUnsupportedConversionPath" }],
      },
    });
    mockGoogleDriveArtifactUpload(
      { id: "unexpected-converted", name: "report.docx" },
      {
        sessionResponse: () => {
          return new HttpResponse(rejectionBody, {
            status: 400,
            headers: { "content-type": "application/json" },
          });
        },
      },
    );

    const standard = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "google" },
        [400],
      ),
      [400],
    );
    expect(standard.body.error.message).toBe(
      "Google could not convert this document or spreadsheet",
    );

    rejectionBody = JSON.stringify({
      error: {
        message: "x".repeat(18_000),
        errors: [{ reason: "conversionUnsupportedConversionPath" }],
      },
    });
    const largeCanonical = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "google" },
        [400],
      ),
      [400],
    );
    expect(largeCanonical.body.error.message).toBe(
      "Google could not convert this document or spreadsheet",
    );

    rejectionBody = JSON.stringify({
      error: {
        details: [{ reason: "conversionUnsupportedConversionPath" }],
      },
    });
    const detailsOnly = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "google" },
        [400],
      ),
      [400],
    );
    expect(detailsOnly.body.error.message).toBe(
      "Google Drive upload failed with HTTP 400",
    );
  });

  it(
    "chat-threads.bdd-073 asks the user to reconnect when the folder lookup lacks Drive consent",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { response, account, upload } = await folderLookupFailure(
        "folder-scope",
        403,
        { errors: ["insufficientPermissions"], details: [] },
      );
      expect(response.body).toStrictEqual({
        error: {
          code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
          message:
            "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
        },
        recovery: { action: "reconnect", connectionId: account.id },
      });
      expect(account.connectionStatus).toBe("connected");
      expect({
        metadata: upload.metadata,
        bodies: upload.bodies,
      }).toStrictEqual({ metadata: [], bodies: [] });
    },
  );

  it(
    "chat-threads.bdd-075 reports other folder lookup refusals without asking for a reconnect",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { response, account, upload } = await folderLookupFailure(
        "folder-policy",
        400,
        {
          errors: [
            "insufficientFilePermissions",
            "domainPolicy",
            "rateLimitExceeded",
          ],
          details: [],
        },
      );
      expect(response.body).toStrictEqual({
        error: {
          code: "BAD_REQUEST",
          message: "Google Drive folder lookup failed with HTTP 403",
        },
      });
      expect(account.connectionStatus).toBe("connected");
      expect({
        metadata: upload.metadata,
        bodies: upload.bodies,
      }).toStrictEqual({ metadata: [], bodies: [] });
    },
  );

  it(
    "chat-threads.bdd-076 refreshes an expired Drive token during the folder lookup and finishes the upload",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await startArtifactRun("folder-refresh");
      const source = simpleWordDocument();
      const artifact = await uploadDriveSource(
        session,
        "report.docx",
        wordMime,
        source,
      );
      mockGoogleDriveConnectorOAuth({
        refreshOutcome: { type: "ok", accessToken: "drive-refreshed-folder" },
      });
      const file = {
        id: "refreshed-report",
        name: "report.docx",
        mimeType: wordMime,
      };
      const upload = mockGoogleDriveArtifactUpload(file);
      server.use(
        http.get(googleDriveFilesUrl, ({ request }) => {
          return request.headers.get("authorization") ===
            "Bearer drive-access-folder-refresh" && isFolderLookup(request)
            ? new HttpResponse(null, { status: 401 })
            : undefined;
        }),
      );
      await expect(
        driveUpload(session, artifact, "original"),
      ).resolves.toMatchObject({ body: { ...file, webViewLink: null } });
      expect(upload.authorizationHeaders).toStrictEqual([
        "Bearer drive-refreshed-folder",
      ]);
      expect(upload.bodies).toStrictEqual([new Uint8Array(source)]);
      const accounts = await fixture.connectors.listBuiltinConnectorAccounts(
        session.actor,
        "google-drive",
      );
      expect(
        accounts.map((account) => {
          return account.connectionStatus;
        }),
      ).toStrictEqual(["connected"]);
    },
  );

  it("chat-threads.bdd-103 distinguishes full storage from other quota refusals before sending file content", async () => {
    const session = await startArtifactRun("upload-session-quota");
    const artifact = await uploadDriveSource(
      session,
      "report.txt",
      "text/plain",
      Buffer.from("Quarterly report"),
    );
    let reason = "storageQuotaExceeded";
    const upload = mockGoogleDriveArtifactUpload(
      { id: "unexpected-copy", name: "report.txt" },
      {
        sessionResponse: () => {
          return HttpResponse.json(
            { error: { errors: [{ reason }] } },
            { status: 403 },
          );
        },
      },
    );
    const full = await uploadFailure(session, artifact, 400);
    expect(full.body).toStrictEqual({
      error: {
        code: "GOOGLE_DRIVE_STORAGE_FULL",
        message:
          "Your Google Drive storage is full. Free up space or switch to another account, then try again.",
      },
    });
    expect(upload.metadata).toHaveLength(1);
    expect(upload.bodies).toStrictEqual([]);

    reason = "quotaExceeded";
    const other = await uploadFailure(session, artifact, 400);
    expect(other.body).toStrictEqual({
      error: {
        code: "BAD_REQUEST",
        message: "Google Drive upload failed with HTTP 403",
      },
    });
  });

  async function prepareMemberDriveReport(label: string) {
    const actor = fixture.bdd.user();
    installArtifactStorageHttp(context);
    const [thread] = await Promise.all([
      createThread(actor),
      connectDrive(actor, label),
    ]);

    const source = simpleWordDocument();
    const memberHeaders = fixture.sessionHeaders(actor);
    const prepared = await accept(
      uploads.prepare({
        headers: memberHeaders,
        body: {
          filename: "report.docx",
          contentType: wordMime,
          size: source.byteLength,
        },
      }),
      [200],
    );
    if (!("uploadUrl" in prepared.body)) {
      throw new Error("Expected a direct upload URL for report.docx");
    }
    const transfer = await fetch(prepared.body.uploadUrl, {
      method: "PUT",
      headers: prepared.body.uploadHeaders,
      body: new Uint8Array(source),
    });
    expect(transfer.status).toBe(200);
    await accept(
      uploads.complete({
        headers: memberHeaders,
        body: { id: prepared.body.id, contentType: wordMime },
      }),
      [200],
    );
    const url = new URL(prepared.body.uploadUrl);
    return {
      actor,
      thread,
      artifactId: prepared.body.id,
      source,
      objectUrl: url.origin + url.pathname,
    };
  }

  it("reconciles an original after Drive accepts the bytes but loses the response", async () => {
    const { actor, thread, artifactId, source } =
      await prepareMemberDriveReport("lost-receipt");
    const file = {
      id: "accepted-report",
      name: "report.docx",
      mimeType: wordMime,
      webViewLink: "https://drive.google.com/file/d/accepted-report/view",
    };
    const upload = mockGoogleDriveArtifactUpload(file, {
      reuseUploadedFile: true,
      contentResponse: () => {
        return HttpResponse.error();
      },
    });
    const save = () => {
      return fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [200, 503],
      );
    };
    const uncertain = await accept(save(), [503]);
    expect(uncertain.body.error).toStrictEqual({
      code: "GOOGLE_DRIVE_UPLOAD_UNCONFIRMED",
      message:
        "The upload could not be confirmed. Check Google Drive before trying again.",
    });

    // An incomplete search is not evidence that Drive has no copy.
    server.use(
      http.get(
        googleDriveFilesUrl,
        () => {
          return HttpResponse.json({ files: [], incompleteSearch: true });
        },
        { once: true },
      ),
    );
    const unavailable = await accept(save(), [503]);
    expect(unavailable.body.error.code).toBe("GOOGLE_DRIVE_UPLOAD_UNAVAILABLE");
    const recovered = await accept(save(), [200]);
    expect(recovered.body).toStrictEqual(file);
    expect(upload.metadata).toHaveLength(1);
    expect(upload.bodies).toStrictEqual([new Uint8Array(source)]);
    expect(upload.folderQueries.at(-1)).toContain(
      `key='vm0FileId' and value='${artifactId}'`,
    );
  });

  it("verifies the existing Docs copy after a truncated upload receipt", async () => {
    const { actor, thread, artifactId } =
      await prepareMemberDriveReport("truncated-receipt");
    const file = { id: "converted-report", name: "report", mimeType: docsMime };
    const upload = mockGoogleDriveArtifactUpload(file, {
      reuseUploadedFile: true,
      contentResponse: () => {
        return new HttpResponse('{"id":', { status: 201 });
      },
    });
    const readback = mockGoogleWorkspaceReadback(file);
    const save = () => {
      return fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "google" },
        [200, 503],
      );
    };
    const uncertain = await accept(save(), [503]);
    expect(uncertain.body.error.code).toBe("GOOGLE_DRIVE_UPLOAD_UNCONFIRMED");
    const recovered = await accept(save(), [200]);
    expect(recovered.body).toStrictEqual({
      ...file,
      webViewLink: "https://docs.google.com/document/d/converted-report/edit",
    });
    expect(readback.readFileIds).toStrictEqual([file.id]);
    expect(upload.bodies).toHaveLength(1);
  });

  it("preserves a new Docs file when Drive cannot confirm its type", async () => {
    const { actor, thread, artifactId } =
      await prepareMemberDriveReport("partial-readback");
    const file = { id: "pending-doc", name: "report" };
    const upload = mockGoogleDriveArtifactUpload({
      ...file,
      mimeType: docsMime,
    });
    const readback = mockGoogleWorkspaceReadback(file);
    const result = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "google" },
        [503],
      ),
      [503],
    );
    expect(result.body.error.code).toBe("GOOGLE_DRIVE_UPLOAD_UNCONFIRMED");
    expect(upload.bodies).toHaveLength(1);
    expect(readback.readFileIds).toStrictEqual([file.id]);
    expect(readback.trashedFileIds).toStrictEqual([]);
  });

  it("allows retry after storage cannot open the original stream", async () => {
    const { actor, thread, artifactId, objectUrl, source } =
      await prepareMemberDriveReport("source-read");
    const file = { id: "drive-retry", name: "report.docx", mimeType: wordMime };
    const upload = mockGoogleDriveArtifactUpload(file);
    server.use(
      http.get(
        objectUrl,
        () => {
          return HttpResponse.xml("<Error><Code>AccessDenied</Code></Error>", {
            status: 403,
          });
        },
        { once: true },
      ),
    );
    const save = () => {
      return fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [200, 503],
      );
    };
    const blocked = await accept(save(), [503]);
    expect(blocked.body.error.code).toBe("GOOGLE_DRIVE_UPLOAD_UNAVAILABLE");
    const saved = await accept(save(), [200]);
    expect(saved.body).toMatchObject(file);
    expect(upload.bodies).toStrictEqual([new Uint8Array(source)]);
  });

  it("rejects a document beyond the conversion limit before reading the object body", async () => {
    const { actor, thread, artifactId, objectUrl } =
      await prepareMemberDriveReport("large-doc");
    server.use(
      http.head(objectUrl, () => {
        return new HttpResponse(null, {
          headers: { "Content-Length": "152753102", ETag: '"large"' },
        });
      }),
    );
    const result = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "google" },
        [400],
      ),
      [400],
    );
    expect(result.body.error.message).toBe(
      "This file is too large to convert to the selected Google format",
    );
  });

  it("chat-threads.bdd-111 reopens the original file after Drive consumes the body and rejects the token", async () => {
    const { actor, thread, artifactId, source, objectUrl } =
      await prepareMemberDriveReport("upload-refresh");
    mockGoogleDriveConnectorOAuth({
      refreshOutcome: { type: "ok", accessToken: "refreshed-upload" },
    });
    const file = {
      id: "drive-report",
      name: "report.docx",
      mimeType: wordMime,
    };
    let expired = true;
    const upload = mockGoogleDriveArtifactUpload(file, {
      contentResponse: () => {
        if (expired) {
          expired = false;
          return new HttpResponse(null, { status: 401 });
        }
        return HttpResponse.json(file);
      },
    });
    const readAfterSession: number[] = [];
    server.use(
      http.get(objectUrl, () => {
        readAfterSession.push(upload.metadata.length);
      }),
    );

    const result = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [200],
      ),
      [200],
    );
    expect(result.body).toStrictEqual({ ...file, webViewLink: null });
    expect(upload.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-upload-refresh",
      "Bearer refreshed-upload",
    ]);
    expect(
      upload.folderQueries.filter((query) => {
        return query.includes(`key='vm0FileId' and value='${artifactId}'`);
      }),
    ).toHaveLength(2);
    expect(readAfterSession).toStrictEqual([1, 2]);
    expect(upload.contentLengthHeaders).toStrictEqual([
      String(source.byteLength),
      String(source.byteLength),
    ]);
    const range = `bytes 0-${String(source.byteLength - 1)}/${String(source.byteLength)}`;
    expect(upload.contentRangeHeaders).toStrictEqual([range, range]);
    expect(upload.bodies).toStrictEqual([
      new Uint8Array(source),
      new Uint8Array(source),
    ]);
  });

  it("chat-threads.bdd-112 refuses to send a same-size replacement during Drive token refresh", async () => {
    const { actor, thread, artifactId, source, objectUrl } =
      await prepareMemberDriveReport("replaced-upload");
    mockGoogleDriveConnectorOAuth({
      refreshOutcome: { type: "ok", accessToken: "refreshed-upload" },
    });
    const upload = mockGoogleDriveArtifactUpload(
      { id: "unexpected-copy", name: "report.docx", mimeType: wordMime },
      {
        contentResponse: () => {
          server.use(
            http.get(objectUrl, () => {
              return HttpResponse.arrayBuffer(
                new ArrayBuffer(source.byteLength),
                {
                  headers: {
                    "Content-Length": String(source.byteLength),
                    ETag: '"replacement"',
                  },
                },
              );
            }),
          );
          return new HttpResponse(null, { status: 401 });
        },
      },
    );
    const result = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [400],
      ),
      [400],
    );
    expect(result.body.error.message).toBe(
      "The artifact changed during upload. Try again.",
    );
    expect(upload.bodies).toStrictEqual([new Uint8Array(source)]);
  });

  it("chat-threads.bdd-077 distinguishes account-scope 403s from other upload refusals and preserves retry safety", async () => {
    const { actor, thread, artifactId } =
      await prepareMemberDriveReport("upload-403-owner");

    const [account, ...others] =
      await fixture.connectors.listBuiltinConnectorAccounts(
        actor,
        "google-drive",
      );
    if (!account || others.length > 0) {
      throw new Error("Expected exactly one connected Drive account");
    }

    const expectedReconnectBody = {
      error: {
        code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
        message:
          "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
      },
      recovery: { action: "reconnect", connectionId: account.id },
    };

    const uploadedFile = {
      id: "retried-report-id",
      name: "report.docx",
      mimeType: wordMime,
    };

    let contentOutcome: "scope" | "quota" | "ok" = "scope";
    mockGoogleDriveArtifactUpload(uploadedFile, {
      contentResponse: () => {
        if (contentOutcome === "scope") {
          return HttpResponse.json(
            {
              error: {
                details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }],
              },
            },
            { status: 403 },
          );
        }
        if (contentOutcome === "quota") {
          return HttpResponse.json(
            {
              error: {
                errors: [{ reason: "storageQuotaExceeded" }],
              },
            },
            { status: 403 },
          );
        }
        return HttpResponse.json(uploadedFile);
      },
    });

    const scopeDenied = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [403],
      ),
      [403],
    );
    expect(scopeDenied.body).toStrictEqual(expectedReconnectBody);

    contentOutcome = "quota";
    const quotaDenied = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [400],
      ),
      [400],
    );
    expect(quotaDenied.body).toStrictEqual({
      error: {
        code: "GOOGLE_DRIVE_STORAGE_FULL",
        message:
          "Your Google Drive storage is full. Free up space or switch to another account, then try again.",
      },
    });

    contentOutcome = "ok";
    const retried = await accept(
      fixture.chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        { chatThreadId: thread.id, mode: "original" },
        [200],
      ),
      [200],
    );
    expect(retried.body).toStrictEqual({
      ...uploadedFile,
      webViewLink: null,
    });
  });
});

describe("CHAT-01 execution token sync and sort touches", () => {
  it(
    "chat-threads.bdd-002 lets a Run's execution token sync its owner's snapshot and events",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Sync my conversations");
      const token = runs.dispatchedRun(run.runId).executionContext
        .platformEnvironment.OKOU_TOKEN;
      if (!token) {
        throw new Error("Expected the Run's execution token");
      }
      const client = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      );
      const read = async (requestHeaders: {
        readonly authorization: string;
      }) => {
        const [snapshot, history] = await Promise.all([
          accept(client.snapshot({ headers: requestHeaders }), [200]),
          accept(client.events({ headers: requestHeaders, query: {} }), [200]),
        ]);
        return { snapshot: snapshot.body, history: history.body };
      };
      const viaToken = await read({ authorization: `Bearer ${token}` });
      expect(viaToken.snapshot).toStrictEqual({
        chatThreads: [],
        latestEventId: null,
        latestSeqId: null,
      });
      expect(viaToken.history.events).toContainEqual(
        expect.objectContaining({
          kind: "created",
          chatThreadId: run.threadId,
        }),
      );
      app(owner.actor);
      await expect(read(headers)).resolves.toStrictEqual(viaToken);
    },
  );

  it(
    "chat-threads.bdd-007 touches the thread sort for a direct send and its finished Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const thread = await createThread(owner.actor);
      const sortEventId = randomUUID();
      await accept(
        owner.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            prompt: "Bring this thread forward",
            clientEventId: randomUUID(),
            threadId: thread.id,
            chatThreadSortEventId: sortEventId,
          },
          [201],
        ),
        [201],
      );
      const sortTouches = async () => {
        const { events: history } = await events(owner.actor);
        return history.filter((event) => {
          return (
            event.kind === "sort_touched" && event.chatThreadId === thread.id
          );
        });
      };
      await expect(sortTouches()).resolves.toMatchObject([{ id: sortEventId }]);
      const execution = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      await complete({
        runId: execution.runId,
        headers: { authorization: `Bearer ${execution.sandboxToken}` },
      });
      await expect(sortTouches()).resolves.toHaveLength(2);
    },
  );
});
