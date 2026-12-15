import { randomUUID } from "node:crypto";

import {
  chatSearchContract,
  chatThreadMetadataContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  cronCleanupSandboxesContract,
  cronProactiveContract,
} from "@okouai/api-contracts/contracts/cron";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import {
  webhookClerkContract,
  webhookEventsContract,
  webhookSessionOutputContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import { createStore } from "ccstate";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { cronCleanupSandboxesRoutes } from "../cron-cleanup-sandboxes";
import { cronProactiveRoutes } from "../cron-proactive";
import { feedRoutes } from "../feed";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { webhooksAgentEventsRoutes } from "../webhooks-agent-events";
import { webhooksAgentSessionOutputRoutes } from "../webhooks-agent-session-output";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { workflowsRoutes } from "../workflows";
import { createBddApi } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

interface Member {
  readonly orgId: string;
  readonly userId: string;
}

async function workspaceMember(): Promise<Member> {
  const member = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  await createStore().set(
    seedOrgMembership$,
    { ...member, role: "member" },
    context.signal,
  );
  createRouteMocks(context).clerk.session(
    member.userId,
    member.orgId,
    "org:member",
  );
  return member;
}

async function deliverOrganizationCreated(member: Member) {
  const data = {
    id: member.orgId,
    createdBy: member.userId,
    createdAt: Date.parse("2026-01-01T00:00:00Z"),
  };
  context.mocks.clerk.verifyWebhook.mockResolvedValue({
    type: "organization.created",
    data,
  });
  await accept(
    setupApp({ context, routes: webhooksClerkRoutes })(
      webhookClerkContract,
    ).post({
      body: JSON.stringify({ type: "organization.created", data }),
      extraHeaders: {
        "svix-id": `msg_${randomUUID()}`,
        "svix-timestamp": String(Math.floor(now() / 1000)),
        "svix-signature": "v1,signed-by-clerk",
      },
    }),
    [200],
  );
}

function proactive() {
  return setupApp({ context, routes: proactiveSuggestionsRoutes })(
    proactiveSuggestionsContract,
  );
}

function feed() {
  return setupApp({ context, routes: feedRoutes })(feedContract);
}

function morningBrief() {
  return setupApp({ context, routes: morningBriefPreferenceRoutes })(
    morningBriefPreferenceContract,
  );
}

async function readHourly() {
  return (await accept(proactive().get({ headers }), [200])).body;
}

async function readSources() {
  return (await accept(feed().sources({ headers }), [200])).body;
}

describe("Morning Brief preference", () => {
  it("official-workflows-004 enabling without a time zone keeps the intent and installs no workflow", async () => {
    await workspaceMember();

    const initial = await accept(morningBrief().get({ headers }), [200]);
    expect(initial.body).toStrictEqual({
      status: "paused",
      enabled: false,
      unavailableReason: null,
    });

    const updated = await accept(
      morningBrief().update({ headers, body: { enabled: true } }),
      [200],
    );
    expect(updated.body).toStrictEqual({
      status: "preparing",
      enabled: true,
      unavailableReason: "missing-timezone",
    });

    const workflows = await accept(
      setupApp({ context, routes: workflowsRoutes })(
        workflowsCollectionContract,
      ).list({ headers, query: {} }),
      [200],
    );
    expect(
      workflows.body.filter((workflow) => {
        return workflow.official?.definitionName === "morning-brief";
      }),
    ).toStrictEqual([]);
  });
});

describe("My Okou proactive settings", () => {
  async function memberWithOffersOff() {
    const member = await workspaceMember();
    await deliverOrganizationCreated(member);
    await accept(
      feed().updateSources({ headers, body: { offers: false } }),
      [200],
    );
  }

  async function setTogether(enabled: boolean) {
    await accept(
      proactive().updateWithFeed({ headers, body: { enabled } }),
      [200],
    );
    await expect(readHourly()).resolves.toMatchObject({ enabled });
    await expect(readSources()).resolves.toStrictEqual({
      suggestions: enabled,
      offers: false,
      whatsNew: true,
      systemUpdates: true,
    });
  }

  it("official-workflows-001 (1/2) turning hourly checks off also stops new suggestion delivery", async () => {
    const member = await workspaceMember();
    await deliverOrganizationCreated(member);
    await expect(readHourly()).resolves.toMatchObject({ enabled: false });
    await accept(
      feed().updateSources({ headers, body: { offers: false } }),
      [200],
    );
    await expect(readSources()).resolves.toMatchObject({ suggestions: true });

    await setTogether(false);
  });

  it("official-workflows-001 (2/2) turning both on again survives a legacy hourly update", async () => {
    await memberWithOffersOff();
    await accept(
      proactive().updateWithFeed({ headers, body: { enabled: false } }),
      [200],
    );

    await setTogether(true);

    await accept(
      proactive().update({ headers, body: { enabled: false } }),
      [200],
    );
    await expect(readSources()).resolves.toMatchObject({ suggestions: true });
  });

  it("pf-103 keeps the Suggestions choice while the member has no timezone", async () => {
    await workspaceMember();

    const updated = await accept(
      proactive().update({ headers, body: { enabled: true } }),
      [200],
    );
    expect(updated.body).toStrictEqual({
      status: "preparing",
      enabled: true,
      unavailableReason: "missing-timezone",
    });

    await expect(readHourly()).resolves.toStrictEqual({
      status: "preparing",
      enabled: true,
      unavailableReason: "missing-timezone",
    });
  });

  it("pf-102 clears the departed member's proactive opt-in on membership deletion", async () => {
    const member = await workspaceMember();
    await Promise.all([
      accept(proactive().update({ headers, body: { enabled: true } }), [200]),
      accept(
        morningBrief().update({ headers, body: { enabled: true } }),
        [200],
      ),
    ]);

    const deletion = {
      organization: { id: member.orgId },
      public_user_data: { user_id: member.userId },
    };
    context.mocks.clerk.verifyWebhook.mockResolvedValue({
      type: "organizationMembership.deleted",
      data: deletion,
    });
    await accept(
      setupApp({ context, routes: webhooksClerkRoutes })(
        webhookClerkContract,
      ).post({
        body: JSON.stringify({
          type: "organizationMembership.deleted",
          data: deletion,
        }),
        extraHeaders: {
          "svix-id": `msg_${randomUUID()}`,
          "svix-timestamp": String(Math.floor(now() / 1000)),
          "svix-signature": "v1,signed-by-clerk",
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    await createStore().set(
      seedOrgMembership$,
      { ...member, role: "member" },
      context.signal,
    );
    const [hourly, brief] = await Promise.all([
      readHourly(),
      accept(morningBrief().get({ headers }), [200]),
    ]);
    expect(hourly).toMatchObject({ enabled: false, status: "paused" });
    expect(brief.body).toMatchObject({ enabled: false, status: "paused" });
  });

  it("pf-109 clears missing-timezone when onboarding supplies a timezone after opt-in", async () => {
    await workspaceMember();
    await accept(
      morningBrief().update({ headers, body: { enabled: true } }),
      [200],
    );
    await accept(
      proactive().update({ headers, body: { enabled: true } }),
      [200],
    );

    await accept(
      setupApp({ context, routes: onboardingCompleteRoutes })(
        onboardingCompleteContract,
      ).complete({
        headers,
        body: { timezone: "Asia/Shanghai" },
      }),
      [200],
    );

    const [brief, suggestions] = await Promise.all([
      accept(morningBrief().get({ headers }), [200]),
      readHourly(),
    ]);
    expect(brief.body).toMatchObject({
      enabled: true,
      unavailableReason: null,
    });
    expect(suggestions).toMatchObject({
      enabled: true,
      unavailableReason: null,
    });
  });

  async function startMorningBriefWorkspace() {
    mockNow(Date.parse("2020-01-01T06:00:00Z"));
    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const chats = createChatFilesBddApi(context);
    const callbacks = createChatCallbacksApi(context);
    bdd.acceptStorageWrites();
    callbacks.acceptChatObjectStorage();
    callbacks.disableVapid();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-morning-brief-key");

    const actor = bdd.user({ orgRole: "org:admin" });
    if (!actor.orgId) {
      throw new Error("Expected organization member");
    }
    const member: Member = { orgId: actor.orgId, userId: actor.userId };
    const [group] = await Promise.all([
      runs.configureRunnerGroup({ registerRunner: false }),
      deliverOrganizationCreated(member),
      createStore().set(
        seedOrgMembership$,
        { ...member, role: "admin" },
        context.signal,
      ),
    ]);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );

    await accept(
      setupApp({ context, routes: onboardingCompleteRoutes })(
        onboardingCompleteContract,
      ).complete({
        headers,
        body: { timezone: "UTC" },
      }),
      [200],
    );
    const enabled = await accept(
      morningBrief().update({ headers, body: { enabled: true } }),
      [200],
    );
    expect(enabled.body).toMatchObject({
      enabled: true,
      unavailableReason: null,
    });

    async function sendPrompt(prompt: string) {
      const sent = await accept(
        chats.requestSendEvent(
          actor,
          { prompt, clientEventId: randomUUID(), model: null },
          [201],
        ),
        [201],
      );
      await flushWaitUntilForTest();
      if (!("threadId" in sent.body)) {
        throw new Error("Expected thread ID");
      }
      return sent.body.threadId;
    }
    mockNow(Date.parse("2020-01-01T06:59:58Z"));
    await runs.registerDirectRunner(group, { maxConcurrent: 3 });
    const visibleThreadId = await sendPrompt(
      "Morning status check for visible thread",
    );
    return { actor, chats, runs, group, visibleThreadId, member, sendPrompt };
  }

  async function dispatchMorningBrief() {
    mockNow(Date.parse("2020-01-01T07:00:00Z"));
    const cronRes = await accept(
      setupApp({ context, routes: cronProactiveRoutes })(
        cronProactiveContract,
      ).dispatch({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    expect(cronRes.body.enqueued).toBeGreaterThanOrEqual(1);
    await flushWaitUntilForTest();
  }

  it(
    "pf-346 keeps the hidden Morning Brief conversation out of chat search and the sidebar",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await setupApp({ context, routes: cronProactiveRoutes, isolatePg: true });
      const { member, visibleThreadId } = await startMorningBriefWorkspace();
      await dispatchMorningBrief();
      createRouteMocks(context).clerk.session(
        member.userId,
        member.orgId,
        "org:admin",
      );
      const threadsApi = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      );
      const searchApi = setupApp({ context, routes: chatThreadRoutes })(
        chatSearchContract,
      );
      const metadataApi = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadMetadataContract,
      );
      const [snapshot, events, search] = await Promise.all([
        accept(threadsApi.snapshot({ headers }), [200]),
        accept(threadsApi.events({ headers, query: {} }), [200]),
        accept(
          searchApi.search({ headers, query: { keyword: "Morning" } }),
          [200],
        ),
      ]);

      const hiddenCreated = events.body.events.find((event) => {
        return event.kind === "created" && event.hidden === true;
      });
      expect(hiddenCreated).toBeDefined();
      if (!hiddenCreated) {
        throw new Error("Expected hidden Morning Brief created event");
      }
      const hiddenThreadId = hiddenCreated.chatThreadId;
      expect(hiddenThreadId).not.toBe(visibleThreadId);

      const hiddenMeta = await accept(
        metadataApi.get({
          headers,
          params: { id: hiddenThreadId },
        }),
        [200],
      );
      expect(hiddenMeta.body).toMatchObject({
        id: hiddenThreadId,
        title: "Morning Brief",
        hidden: true,
      });

      expect(
        "chatThreads" in snapshot.body ? snapshot.body.chatThreads : [],
      ).toStrictEqual([]);
      const visibleCreatedIds = events.body.events
        .filter((event) => {
          return event.kind === "created" && event.hidden !== true;
        })
        .map((event) => {
          return event.chatThreadId;
        });
      expect(visibleCreatedIds).toContain(visibleThreadId);
      expect(visibleCreatedIds).not.toContain(hiddenThreadId);
      expect(
        events.body.events.filter((event) => {
          return (
            event.chatThreadId === hiddenThreadId &&
            event.kind === "sort_touched"
          );
        }),
      ).toStrictEqual([]);
      expect(
        search.body.results.some((result) => {
          return result.chatThreadId === hiddenThreadId;
        }),
      ).toBeFalsy();
      expect(
        search.body.results.some((result) => {
          return result.chatThreadId === visibleThreadId;
        }),
      ).toBeTruthy();
    },
  );

  it("persists hidden Morning Brief output without broadcasting chat updates", async () => {
    await setupApp({ context, routes: cronProactiveRoutes, isolatePg: true });
    const { actor, chats, runs, group, visibleThreadId } =
      await startMorningBriefWorkspace();
    const visible = await runs.nextReceivedExecution(group);
    await dispatchMorningBrief();
    await accept(
      setupApp({ context, routes: cronCleanupSandboxesRoutes })(
        cronCleanupSandboxesContract,
      ).cleanup({ headers: { authorization: `Bearer ${env("CRON_SECRET")}` } }),
      [200],
    );
    await flushWaitUntilForTest();
    const brief = await runs.nextReceivedExecution(group);
    const threads = await accept(
      setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      ).events({ headers, query: {} }),
      [200],
    );
    const hidden = threads.body.events.find((event) => {
      return event.kind === "created" && event.hidden;
    });
    if (!hidden) {
      throw new Error("Expected hidden Morning Brief");
    }
    const session = setupApp({
      context,
      routes: webhooksAgentSessionOutputRoutes,
    })(webhookSessionOutputContract);
    const events = setupApp({ context, routes: webhooksAgentEventsRoutes })(
      webhookEventsContract,
    );
    const complete = setupApp({ context, routes: webhooksAgentCompleteRoutes })(
      webhookCompleteContract,
    );
    const text = "Daily briefing ready";
    for (const [run, threadId] of [
      [visible, visibleThreadId],
      [brief, hidden.chatThreadId],
    ] as const) {
      const { runId, sandboxToken, cliAgentType } = run;
      const auth = { authorization: `Bearer ${sandboxToken}` };
      await accept(
        session.send({
          headers: auth,
          body: {
            runId,
            threadId,
            runEventId: randomUUID(),
            chunkIndex: 0,
            delta: text,
          },
        }),
        [204],
      );
      await accept(
        events.send({
          headers: auth,
          body: {
            runId,
            events: [
              {
                type: "assistant",
                sequenceNumber: 1,
                message: { content: [{ type: "text", text }] },
              },
            ],
          },
        }),
        [200],
      );
      await accept(
        complete.complete({
          headers: auth,
          body: {
            runId,
            exitCode: 0,
            completion: {
              cliAgentType,
              cliAgentSessionId: run.piSessionId ?? threadId,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
    }
    const history = await chats.listThreadEvents(actor, hidden.chatThreadId);
    expect(history.events).toContainEqual(
      expect.objectContaining({ runId: brief.runId, content: text }),
    );
    const topics = context.mocks.ably.publish.mock.calls.map(([topic]) => {
      return topic;
    });
    expect(topics).toContain(visible.runId);
    expect(topics).toContain(`chatThreadMessageCreated:${visibleThreadId}`);
    expect(topics).toContain(`chatThreadUsageChanged:${visibleThreadId}`);
    expect(topics).not.toContain(brief.runId);
    expect(topics).not.toContain(
      `chatThreadMessageCreated:${hidden.chatThreadId}`,
    );
    expect(topics).not.toContain(
      `chatThreadUsageChanged:${hidden.chatThreadId}`,
    );
  });

  it(
    "launches Morning Brief past a queued user task when the workspace is full",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const cleanupApi = (
        await setupApp({
          context,
          routes: cronCleanupSandboxesRoutes,
          isolatePg: true,
        })
      )(cronCleanupSandboxesContract);
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      const { actor, chats, runs, group, sendPrompt } =
        await startMorningBriefWorkspace();
      const visible = await runs.nextReceivedExecution(group);
      // The blocked user input is ahead of Morning Brief in the org queue.
      const waitingThreadId = await sendPrompt("Wait for workspace capacity");
      await dispatchMorningBrief();
      await accept(
        cleanupApi.cleanup({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      await flushWaitUntilForTest();

      const brief = await runs.nextReceivedExecution(group);
      expect(brief.runId).not.toBe(visible.runId);
      const blocked = await chats.listThreadEvents(actor, waitingThreadId);
      expect(
        blocked.events.some((event) => {
          return event.runId !== undefined;
        }),
      ).toBeFalsy();
      const queue = await runs.readRunQueue(actor);
      expect(queue.body.runningTasks).toMatchObject([{ runId: visible.runId }]);
      expect(queue.body.concurrency).toMatchObject({
        limit: 1,
        active: 1,
        available: 0,
      });
    },
  );
});
