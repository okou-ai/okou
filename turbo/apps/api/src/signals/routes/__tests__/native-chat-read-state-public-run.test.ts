import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { chatThreadMarkReadContract } from "@okouai/api-contracts/contracts/chat-threads";
import { iosNotificationsContract } from "@okouai/api-contracts/contracts/ios-notifications";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { v7 } from "uuid";
import { expect, test } from "vitest";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { chatThreadRoutes } from "../chat-threads";
import { iosNotificationsRoutes } from "../ios-notifications";
import { projectRoutes } from "../projects";
import { createBddApi, type ApiTestUserOptions } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  authenticateIosSession,
  createApnsFixture,
  registerIosPush,
} from "./helpers/ios-push";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const api = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const notices = setupApp({ context, routes: iosNotificationsRoutes })(
  iosNotificationsContract,
);
const mark = setupApp({ context, routes: chatThreadRoutes })(
  chatThreadMarkReadContract,
);

async function readState() {
  bdd.acceptStorageWrites();
  api.acceptStorageDownloads();
  api.acceptTelemetryIngest();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  await api.configureRunnerGroup();
  function advance() {
    mockNow(now() + 1000);
  }
  async function member(options: ApiTestUserOptions = {}, paid = true) {
    const user = bdd.user(options);
    if (!user.orgId) {
      throw new Error("Expected a Chat member with an organization");
    }
    const actor = { ...user, orgId: user.orgId };
    const owner = publicRunOwner(context, actor, {
      continueAcceptedOperations: true,
    });
    await owner.run(async () => {
      if (paid) {
        await api.grantProEntitlement(actor, { stripeTransport: "http" });
        await api.ensurePersonalSubscriptionModel(actor);
      } else {
        const path = "/v1/customers/search";
        server.use(
          http.get(`https://api.stripe.com${path}`, ({ request }) => {
            const query = new URL(request.url).searchParams.get("query");
            if (!query?.includes(`metadata['orgId']:'${actor.orgId}'`)) {
              return HttpResponse.json(
                { error: { message: "Unexpected workspace" } },
                { status: 400 },
              );
            }
            return HttpResponse.json({
              object: "search_result",
              data: [
                {
                  id: apiTestStripeCustomerId(actor.orgId),
                  object: "customer",
                  metadata: { orgId: actor.orgId },
                },
              ],
              has_more: false,
              url: path,
            });
          }),
        );
        await bdd.bootstrapLimitedFreeOnboarding(actor);
      }
    });
    return actorWithRunMethods(actor, owner);
  }
  function actorWithRunMethods(
    actor: ReturnType<typeof bdd.user> & { orgId: string },
    owner: ReturnType<typeof publicRunOwner>,
  ) {
    async function start(prompt: string, threadId?: string) {
      advance();
      const sent = await owner.run(() => {
        return chat.sendAndLaunch(actor, { prompt, threadId });
      });
      const execution = await owner.run(async () => {
        const input = await api.executionInput(sent.runId);
        owner.rememberExecution(sent.runId, input.sandboxToken);
        return input;
      });
      async function finish(exitCode: 0 | 1 = 0) {
        advance();
        await owner.run(async () => {
          await callbacks.requestAgentComplete(
            exitCode === 0
              ? {
                  runId: sent.runId,
                  exitCode,
                  completion: {},
                }
              : {
                  runId: sent.runId,
                  exitCode,
                  error: "Temporary provider interruption",
                  failureReason: "provider_server_error",
                },
            { authorization: `Bearer ${execution.sandboxToken}` },
            [200],
          );
        });
      }
      return { runId: sent.runId, threadId: sent.threadId, finish };
    }
    async function completed(prompt: string, threadId?: string) {
      const run = await start(prompt, threadId);
      await run.finish();
      return run;
    }
    return { actor, start, completed };
  }
  return { member, advance };
}

type Member = Awaited<
  ReturnType<Awaited<ReturnType<typeof readState>>["member"]>
>;
type NotificationRequest = Parameters<typeof notices.reconcile>[0]["body"];
type Registration = { installationId: string; revision: number };

async function reconcile(
  member: Member,
  binding: Registration,
  notifications: NotificationRequest["notifications"] = [],
  badgeClearSequence?: number,
) {
  authenticateIosSession(context, member.actor.userId, member.actor.orgId);
  return (
    await accept(
      notices.reconcile({
        headers: { authorization: "Bearer clerk-session" },
        body: {
          installationId: binding.installationId,
          registrationRevision: binding.revision,
          notifications,
          ...(badgeClearSequence === undefined ? {} : { badgeClearSequence }),
        },
      }),
      [200],
    )
  ).body;
}

function receipt(identifier: string, run: { threadId: string; runId: string }) {
  return { identifier, threadId: run.threadId, runId: run.runId };
}

async function readCursor(member: Member, threadId: string) {
  const response = await chat.requestReadThread(member.actor, threadId, [200]);
  if (response.status !== 200) {
    throw new Error("Expected the owner’s Chat read cursor");
  }
  return response.body.lastReadAt;
}

test(
  "chat-thread-read-cursor-001 lets a Chat OAuth reader acknowledge a finished conversation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await readState();
    const owned = await member();
    const { threadId } = await owned.completed("Check the release checklist");
    await expect(chat.listUnreadChatThreadIds(owned.actor)).resolves.toContain(
      threadId,
    );
    const prior = await readCursor(owned, threadId);
    const token = createMcpWebApi(context).authorize(owned.actor)({
      scope: "okou:chat:read",
    });
    const result = await accept(
      mark.markRead({
        headers: { authorization: `Bearer ${token}` },
        params: { id: threadId },
      }),
      [200],
    );
    expect(result.body.lastReadAt).toStrictEqual(expect.any(String));
    expect(result.body.lastReadAt).not.toBe(prior);
    await expect(readCursor(owned, threadId)).resolves.toBe(
      result.body.lastReadAt,
    );
    await expect(
      chat.listUnreadChatThreadIds(owned.actor),
    ).resolves.not.toContain(threadId);
  },
);

test(
  "chat-thread-read-cursor-006 shows a previously read conversation as unread again",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await readState();
    const owned = await member();
    const { threadId } = await owned.completed(
      "Record the deployment decision",
    );
    expect(
      (await chat.markThreadRead(owned.actor, threadId)).lastReadAt,
    ).toStrictEqual(expect.any(String));
    await expect(
      chat.listUnreadChatThreadIds(owned.actor),
    ).resolves.not.toContain(threadId);
    await expect(
      chat.markThreadUnread(owned.actor, threadId),
    ).resolves.toStrictEqual({ lastReadAt: null });
    await expect(readCursor(owned, threadId)).resolves.toBeNull();
    await expect(chat.listUnreadChatThreadIds(owned.actor)).resolves.toContain(
      threadId,
    );
  },
);

test(
  "ios-notifications-001 dismisses archived reminders and restores their badge without changing read cursors",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const apns = createApnsFixture(context);
    const { member } = await readState();
    const owned = await member();
    const unread = await owned.completed("Check production logs");
    const read = await owned.completed("Summarize the deployment");
    await chat.markThreadRead(owned.actor, read.threadId);
    const cursors = [
      await readCursor(owned, unread.threadId),
      await readCursor(owned, read.threadId),
    ];
    const binding = await registerIosPush(context, owned.actor);
    const delivered = [receipt("unread", unread)];

    await expect(reconcile(owned, binding, delivered)).resolves.toStrictEqual({
      unreadCount: 1,
      removeIdentifiers: [],
    });
    const beforeArchive = apns.requests.length;
    await chat.requestSetThreadArchived(
      owned.actor,
      read.threadId,
      true,
      [204],
    );
    await chat.requestSetThreadArchived(
      owned.actor,
      unread.threadId,
      true,
      [204],
    );
    expect(apns.requests.slice(beforeArchive)).toContainEqual(
      expect.objectContaining({
        payload: expect.objectContaining({
          aps: expect.objectContaining({ badge: 0 }),
        }),
      }),
    );
    await expect(reconcile(owned, binding, delivered)).resolves.toStrictEqual({
      unreadCount: 0,
      removeIdentifiers: ["unread"],
    });
    await expect(chat.listUnreadChatThreadIds(owned.actor)).resolves.toContain(
      unread.threadId,
    );
    expect([
      await readCursor(owned, unread.threadId),
      await readCursor(owned, read.threadId),
    ]).toStrictEqual(cursors);

    const beforeRestore = apns.requests.length;
    await chat.requestSetThreadArchived(
      owned.actor,
      read.threadId,
      false,
      [204],
    );
    await chat.requestSetThreadArchived(
      owned.actor,
      unread.threadId,
      false,
      [204],
    );
    expect(apns.requests.slice(beforeRestore)).toContainEqual(
      expect.objectContaining({
        payload: expect.objectContaining({
          aps: expect.objectContaining({ badge: 1 }),
        }),
      }),
    );
    expect((await reconcile(owned, binding)).unreadCount).toBe(1);
    await expect(chat.listUnreadChatThreadIds(owned.actor)).resolves.toContain(
      unread.threadId,
    );
    expect([
      await readCursor(owned, unread.threadId),
      await readCursor(owned, read.threadId),
    ]).toStrictEqual(cursors);
  },
);

test(
  "ios-notifications-002 restores an unmuted conversation reminder after a new result",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await readState();
    const owned = await member();
    const first = await owned.completed("Draft the status update");
    const second = await owned.start(
      "Add the production verification",
      first.threadId,
    );
    const binding = await registerIosPush(context, owned.actor);
    await chat.requestSetThreadArchived(
      owned.actor,
      first.threadId,
      true,
      [204],
    );
    await second.finish(1);
    const details = await chat.requestReadThreadMetadata(
      owned.actor,
      first.threadId,
      [200],
    );
    expect(details.body).toMatchObject({ archived: false });
    await expect(chat.listUnreadChatThreadIds(owned.actor)).resolves.toContain(
      first.threadId,
    );
    expect((await reconcile(owned, binding)).unreadCount).toBe(1);
  },
);

test(
  "ios-notifications-003 (1/2) acknowledges one device without reading conversations in either workspace",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member, advance } = await readState();
    const owner = await member();
    const secondWorkspace = await member({ userId: owner.actor.userId }, false);
    const first = await owner.completed("Review the release notes");
    const second = await secondWorkspace.completed(
      "Review the support response",
    );
    const phone = await registerIosPush(context, owner.actor);
    const tablet = await registerIosPush(context, owner.actor, {
      deviceToken: "cd".repeat(32),
    });
    advance();
    await expect(reconcile(owner, phone, [], 1)).resolves.toStrictEqual({
      unreadCount: 2,
      badgeCount: 0,
      removeIdentifiers: [],
    });
    await expect(reconcile(owner, tablet)).resolves.toStrictEqual({
      unreadCount: 2,
      removeIdentifiers: [],
    });
    await expect(chat.listUnreadChatThreadIds(owner.actor)).resolves.toContain(
      first.threadId,
    );
    await expect(
      chat.listUnreadChatThreadIds(secondWorkspace.actor),
    ).resolves.toContain(second.threadId);
  },
);

test(
  "ios-notifications-003 (2/2) preserves the badge cursor across re-registration and read changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member, advance } = await readState();
    const owner = await member();
    const old = await owner.completed("Check the deployment window");
    const phone = await registerIosPush(context, owner.actor);
    advance();
    await expect(reconcile(owner, phone, [], 1)).resolves.toStrictEqual({
      unreadCount: 1,
      badgeCount: 0,
      removeIdentifiers: [],
    });
    const newer = await owner.completed("Check the new deployment");
    advance();
    await expect(reconcile(owner, phone, [], 1)).resolves.toStrictEqual({
      unreadCount: 2,
      badgeCount: 1,
      removeIdentifiers: [],
    });
    const updated = await registerIosPush(context, owner.actor, {
      installationId: phone.installationId,
      revision: phone.revision + 1,
      deviceToken: phone.deviceToken,
    });
    advance();
    await expect(reconcile(owner, updated, [], 1)).resolves.toStrictEqual({
      unreadCount: 2,
      badgeCount: 1,
      removeIdentifiers: [],
    });
    await chat.markThreadRead(owner.actor, newer.threadId);
    await chat.markThreadUnread(owner.actor, old.threadId);
    await expect(reconcile(owner, updated, [], 1)).resolves.toStrictEqual({
      unreadCount: 1,
      badgeCount: 0,
      removeIdentifiers: [],
    });
  },
);

test(
  "ios-notifications-006 (1/2) dismisses read and inaccessible delivered reminders",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await readState();
    const owner = await member();
    const foreignOwner = await member({}, false);
    const read = await owner.completed("Review the release note");
    await chat.markThreadRead(owner.actor, read.threadId);
    const foreign = await foreignOwner.completed("Review a separate release");
    const binding = await registerIosPush(context, owner.actor);
    const delivered = [
      receipt("read", read),
      receipt("foreign", foreign),
      receipt("missing", { threadId: randomUUID(), runId: randomUUID() }),
    ];
    await expect(reconcile(owner, binding, delivered)).resolves.toStrictEqual({
      unreadCount: 0,
      removeIdentifiers: ["read", "foreign", "missing"],
    });
    await expect(
      chat.listUnreadChatThreadIds(foreignOwner.actor),
    ).resolves.toContain(foreign.threadId);
  },
);

test(
  "ios-notifications-006 (2/2) retains a reminder from another workspace until the conversation is muted",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await readState();
    const owner = await member();
    const otherWorkspace = await member({ userId: owner.actor.userId }, false);
    const unread = await otherWorkspace.completed(
      "Review the second workspace",
    );
    const binding = await registerIosPush(context, owner.actor);
    const delivered = [receipt("unread", unread)];
    await expect(reconcile(owner, binding, delivered)).resolves.toStrictEqual({
      unreadCount: 1,
      removeIdentifiers: [],
    });
    await chat.requestSetThreadMuted(
      otherWorkspace.actor,
      unread.threadId,
      true,
      [204],
    );
    await expect(reconcile(owner, binding, delivered)).resolves.toStrictEqual({
      unreadCount: 0,
      removeIdentifiers: ["unread"],
    });
  },
);

test(
  "ios-notifications-007 removes the older read result while keeping a newer unread result in the same Chat",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await readState();
    const owned = await member();
    const old = await owned.completed("Draft notes from the review");
    await chat.markThreadRead(owned.actor, old.threadId);
    const updated = await owned.completed(
      "Add outstanding action items",
      old.threadId,
    );
    const binding = await registerIosPush(context, owned.actor);
    await expect(
      reconcile(owned, binding, [
        receipt("older", old),
        receipt("newer", updated),
      ]),
    ).resolves.toStrictEqual({
      unreadCount: 1,
      removeIdentifiers: ["older"],
    });
  },
);

test("ios-notifications-008 expires unread and badge counts after seven days without dismissing the reminder", async () => {
  const apns = createApnsFixture(context);
  const { member, advance } = await readState();
  const owner = await member();
  const phone = await registerIosPush(context, owner.actor);
  advance();
  await reconcile(owner, phone, [], 1);
  const unread = await owner.completed("Review the weekly report");
  const delivered = [receipt("weekly", unread)];
  const boundary = now() + 7 * 24 * 60 * 60 * 1000;
  mockNow(boundary);
  await expect(reconcile(owner, phone, delivered, 1)).resolves.toStrictEqual({
    unreadCount: 1,
    badgeCount: 1,
    removeIdentifiers: [],
  });

  mockNow(boundary + 1);
  await expect(reconcile(owner, phone, delivered, 1)).resolves.toStrictEqual({
    unreadCount: 0,
    badgeCount: 0,
    removeIdentifiers: [],
  });
  const beforeUnread = apns.requests.length;
  await chat.markThreadUnread(owner.actor, unread.threadId);
  expect(apns.requests.slice(beforeUnread).at(-1)?.payload).toMatchObject({
    aps: { badge: 0 },
  });
});

test("ios-notifications-009 clears a Project's badge on archive and counts only new replies after restore", async () => {
  const apns = createApnsFixture(context);
  // Project archives use the database clock. Complete the first reply before it.
  mockNow(now() - 60_000);
  const { member } = await readState();
  const owner = await member();
  const phone = await registerIosPush(context, owner.actor);
  function expectCounts(expected: number) {
    return expect(reconcile(owner, phone, [], 1)).resolves.toMatchObject({
      unreadCount: expected,
      badgeCount: expected,
    });
  }
  await expectCounts(0);
  const previous = await owner.completed("Review the launch plan");
  const projects = setupApp({ context, routes: projectRoutes })(
    projectsContract,
  );
  const headers = { authorization: "Bearer clerk-session" };
  const id = v7({ msecs: now() });
  await accept(
    projects.create({
      headers,
      body: {
        id,
        eventId: id,
        name: "Launch",
        fromThreadId: previous.threadId,
      },
    }),
    [201],
  );
  function setArchived(archived: boolean) {
    return accept(
      projects.update({
        headers,
        params: { id },
        body: { eventId: v7({ msecs: now() }), archived },
      }),
      [200],
    );
  }
  await expectCounts(1);
  const beforeArchive = apns.requests.length;
  await setArchived(true);
  expect(apns.requests.slice(beforeArchive).at(-1)?.payload).toStrictEqual({
    aps: { badge: 0 },
  });
  await expectCounts(0);

  await setArchived(false);
  await expectCounts(0);
  clearMockNow();
  await owner.completed("Check the revised plan", previous.threadId);
  await expectCounts(1);
  expect(apns.requests.at(-1)?.payload).toMatchObject({
    aps: { badge: 1, alert: expect.anything() },
  });
});

test(
  "chat-callbacks.bdd-076 gives each iOS device a badge from its own acknowledged notification set",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const apns = createApnsFixture(context);
    const { member } = await readState();
    const owner = await member();
    const phone = await registerIosPush(context, owner.actor);
    const tablet = await registerIosPush(context, owner.actor, {
      deviceToken: "cd".repeat(32),
    });
    const original = await owner.start("Review the deployment plan");
    const another = await owner.start("Review the service health report");
    await original.finish();
    await expect(reconcile(owner, phone, [], 1)).resolves.toMatchObject({
      unreadCount: 1,
      badgeCount: 0,
    });
    await expect(
      chat.listUnreadChatThreadIds(owner.actor),
    ).resolves.toStrictEqual([original.threadId]);

    function expectBadge(
      from: number,
      token: string,
      badge: number,
      hasAlert = false,
    ) {
      const request = apns.requests
        .slice(from)
        .filter(({ path }) => {
          return path === `/3/device/${token}`;
        })
        .at(-1);
      expect(request?.payload).toMatchObject({
        aps: { badge, ...(hasAlert ? { alert: expect.anything() } : {}) },
      });
      if (!hasAlert) {
        expect(request?.payload).not.toHaveProperty("aps.alert");
      }
    }
    const beforeUnread = apns.requests.length;
    await chat.markThreadUnread(owner.actor, original.threadId);
    expectBadge(beforeUnread, phone.deviceToken, 0);
    expectBadge(beforeUnread, tablet.deviceToken, 1);

    const beforeCompletion = apns.requests.length;
    await another.finish();
    expectBadge(beforeCompletion, phone.deviceToken, 1, true);
    expectBadge(beforeCompletion, tablet.deviceToken, 2, true);

    const beforeRead = apns.requests.length;
    await chat.markThreadRead(owner.actor, another.threadId);
    expectBadge(beforeRead, phone.deviceToken, 0);
    expectBadge(beforeRead, tablet.deviceToken, 1);
    await expect(
      chat.listUnreadChatThreadIds(owner.actor),
    ).resolves.toStrictEqual([original.threadId]);
  },
);
