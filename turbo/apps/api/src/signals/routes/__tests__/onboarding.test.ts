import { randomUUID } from "node:crypto";
import { createStore } from "ccstate";
import { CONTENT_INDUSTRY_ID } from "@okouai/api-contracts/validators/onboarding";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  onboardingCompleteContract,
  onboardingDraftContract,
  onboardingStatusContract,
} from "@okouai/api-contracts/contracts/onboarding";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { describe, expect, it } from "vitest";
import { mockNow, now } from "../../../lib/time";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { feedRoutes } from "../feed";
import { userPreferencesRoutes } from "../user-preferences";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { billingStatusRoutes } from "../billing-status";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { onboardingDraftRoutes } from "../onboarding-draft";
import { onboardingStatusRoutes } from "../onboarding-status";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { runModelsRoutes } from "../run-models";
import { mockClerkUsers } from "./helpers/clerk-users";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

type Role = "org:admin" | "org:member";

function signIn(userId: string, orgId: string, role: Role) {
  createRouteMocks(context).clerk.session(userId, orgId, role);
}

function newWorkspace() {
  return {
    orgId: `org_${randomUUID()}`,
    adminId: `user_${randomUUID()}`,
    memberId: `user_${randomUUID()}`,
  };
}

const draftApi = () => {
  return setupApp({ context, routes: onboardingDraftRoutes })(
    onboardingDraftContract,
  );
};
const statusApi = () => {
  return setupApp({ context, routes: onboardingStatusRoutes })(
    onboardingStatusContract,
  );
};
const completeApi = () => {
  return setupApp({ context, routes: onboardingCompleteRoutes })(
    onboardingCompleteContract,
  );
};
const suggestionsApi = () => {
  return setupApp({ context, routes: proactiveSuggestionsRoutes })(
    proactiveSuggestionsContract,
  );
};

function draftBody(
  revision: string | null,
  step: "industry" | "capabilities" = "industry",
) {
  return {
    revision,
    step,
    answers: {
      industry: "marketing" as const,
      experienced: null,
      provider: null,
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  };
}

async function readStatus() {
  return (await accept(statusApi().getStatus({ headers }), [200])).body;
}

async function complete(
  body: { timezone?: string; industry?: "marketing" | "design" } = {},
) {
  return await accept(completeApi().complete({ headers, body }), [200]);
}

async function readSuggestions() {
  return (await accept(suggestionsApi().get({ headers }), [200])).body;
}

async function turnSuggestionsOff() {
  await accept(
    suggestionsApi().updateWithFeed({ headers, body: { enabled: false } }),
    [200],
  );
}

async function listRunModels() {
  const response = await accept(
    setupApp({ context, routes: runModelsRoutes })(runModelsMainContract).list({
      headers,
    }),
    [200],
  );
  return response.body.models.map((model) => {
    return model.model;
  });
}

async function readBilling() {
  return (
    await accept(
      setupApp({ context, routes: billingStatusRoutes })(
        billingStatusContract,
      ).get({ headers }),
      [200],
    )
  ).body;
}

async function createThread() {
  await accept(
    setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    ).create({ headers, body: {} }),
    [201],
  );
}

/** Accounts registered now are inside the Suggestions rollout cohort. */
function registerNewAccounts(...userIds: string[]) {
  mockClerkUsers(
    context,
    userIds.map((id) => {
      return { id, createdAt: now() };
    }),
  );
}

describe("Onboarding draft", () => {
  it("restores the developer plan and its skill import reference for this member", async () => {
    const { orgId, memberId } = newWorkspace();
    signIn(memberId, orgId, "org:member");
    const draft = draftApi();
    const body = {
      revision: null,
      step: "skills" as const,
      answers: {
        ...draftBody(null).answers,
        industry: null,
        experienced: true,
        provider: "codex" as const,
        flow: "developer" as const,
        skillImportKey: randomUUID(),
        skillImportOutcome: "imported" as const,
      },
    };
    const saved = await accept(draft.save({ headers, body }), [200]);
    const restored = await accept(draft.get({ headers }), [200]);
    expect(restored.body.draft).toStrictEqual({
      ...body,
      revision: saved.body.revision,
    });
  });

  it("onboarding-001 restores one member's draft and refuses stale edits or another member's reads", async () => {
    const { orgId, adminId, memberId } = newWorkspace();
    signIn(memberId, orgId, "org:member");
    const draft = draftApi();

    const first = await accept(
      draft.save({ headers, body: draftBody(null) }),
      [200],
    );
    const second = await accept(
      draft.save({
        headers,
        body: draftBody(first.body.revision, "capabilities"),
      }),
      [200],
    );
    await accept(
      draft.save({ headers, body: draftBody(first.body.revision) }),
      [409],
    );
    const restored = await accept(draft.get({ headers }), [200]);

    expect(restored.body.draft).toMatchObject({
      step: "capabilities",
      revision: second.body.revision,
    });
    signIn(adminId, orgId, "org:member");
    const other = await accept(draft.get({ headers }), [200]);
    expect(other.body.draft).toBeNull();
  });

  it("onboarding-002 expires abandoned drafts and blocks restoration or late saves after completion", async () => {
    const { orgId, memberId } = newWorkspace();
    signIn(memberId, orgId, "org:member");
    const draft = draftApi();
    const savedAt = Date.parse("2026-11-18T00:00:00.000Z");
    mockNow(savedAt);
    await accept(draft.save({ headers, body: draftBody(null) }), [200]);

    mockNow(savedAt + 7 * 24 * 60 * 60 * 1000);
    const expired = await accept(draft.get({ headers }), [200]);
    expect(expired.body.draft).toBeNull();
    const fresh = await accept(
      draft.save({ headers, body: draftBody(null) }),
      [200],
    );

    await complete();
    await accept(draft.get({ headers }), [404]);
    await accept(
      draft.save({ headers, body: draftBody(fresh.body.revision) }),
      [404],
    );
  });
});

describe("member source-first onboarding", () => {
  it("onboarding-004 starts onboarding for a new member", async () => {
    const { orgId, memberId } = newWorkspace();
    signIn(memberId, orgId, "org:member");

    await expect(readStatus()).resolves.toStrictEqual({
      needsOnboarding: true,
      onboardingComplete: false,
      isAdmin: false,
      hasOrg: true,
    });
  });

  it("onboarding-006 records a member's completion without changing the organization's onboarding", async () => {
    const { orgId, adminId, memberId } = newWorkspace();
    signIn(adminId, orgId, "org:admin");
    await expect(readStatus()).resolves.toMatchObject({
      needsOnboarding: true,
      onboardingComplete: false,
    });

    signIn(memberId, orgId, "org:member");
    const completed = await complete({
      timezone: "Asia/Shanghai",
      industry: "marketing",
    });
    expect(completed.body).toStrictEqual({
      onboardingComplete: true,
      needsOnboarding: false,
    });
    await expect(readStatus()).resolves.toMatchObject({
      needsOnboarding: false,
      onboardingComplete: false,
    });

    signIn(adminId, orgId, "org:admin");
    await expect(readStatus()).resolves.toMatchObject({
      needsOnboarding: true,
      onboardingComplete: false,
      isAdmin: true,
    });
    await expect(listRunModels()).resolves.toStrictEqual(["auto"]);
  });

  it("onboarding-008 only counts the member's own threads in the current workspace", async () => {
    const { orgId, adminId: peerId, memberId } = newWorkspace();
    signIn(peerId, orgId, "org:member");
    await createThread();
    signIn(memberId, `org_${randomUUID()}`, "org:member");
    await createThread();

    signIn(memberId, orgId, "org:member");
    const before = await readStatus();
    await createThread();
    const after = await readStatus();

    expect(before).toMatchObject({ needsOnboarding: true, isAdmin: false });
    expect(after).toMatchObject({ needsOnboarding: false, isAdmin: false });
  });
});

describe("POST /api/onboarding/complete", () => {
  it("onboarding-009 starts Suggestions for each new account when that person finishes onboarding", async () => {
    const { orgId, adminId, memberId } = newWorkspace();
    registerNewAccounts(adminId, memberId);
    const people = [
      { userId: adminId, role: "admin" as const },
      { userId: memberId, role: "member" as const },
    ];
    const store = createStore();
    await Promise.all(
      people.map((person) => {
        return store.set(
          seedOrgMembership$,
          { ...person, orgId },
          context.signal,
        );
      }),
    );

    for (const person of people) {
      signIn(person.userId, orgId, `org:${person.role}`);
      const before = await readSuggestions();
      await complete({ timezone: "Asia/Shanghai" });
      const after = await readSuggestions();

      expect(before.enabled).toBeFalsy();
      expect(after).toMatchObject({ enabled: true, status: "enabled" });
    }

    await turnSuggestionsOff();
    await complete({ timezone: "Asia/Shanghai" });

    await expect(readSuggestions()).resolves.toMatchObject({
      enabled: false,
    });
  });

  it("onboarding-011 preserves a new account's opt-out made before onboarding", async () => {
    const { orgId, adminId } = newWorkspace();
    registerNewAccounts(adminId);
    signIn(adminId, orgId, "org:admin");
    await turnSuggestionsOff();

    await complete({ timezone: "Asia/Shanghai" });

    expect((await readSuggestions()).enabled).toBeFalsy();
  });

  it("onboarding-012 can retry onboarding after Clerk temporarily fails to return the account", async () => {
    const { orgId, adminId } = newWorkspace();
    await createStore().set(
      seedOrgMembership$,
      { userId: adminId, orgId, role: "admin" },
      context.signal,
    );
    signIn(adminId, orgId, "org:admin");
    context.mocks.clerk.users.getUser.mockRejectedValueOnce(
      new Error("Clerk is unavailable"),
    );

    await expect(
      setupApp({
        context,
        routes: onboardingCompleteRoutes,
        rethrowErrors: true,
      })(onboardingCompleteContract).complete({ headers, body: {} }),
    ).rejects.toThrow("Clerk is unavailable");
    expect((await readStatus()).needsOnboarding).toBeTruthy();

    registerNewAccounts(adminId);
    await complete({ timezone: "Asia/Shanghai" });
    expect((await readSuggestions()).enabled).toBeTruthy();
  });

  it("onboarding-013 publishes the free Plan on completion and keeps it on replay", async () => {
    const { orgId, adminId } = newWorkspace();
    signIn(adminId, orgId, "org:admin");

    const completed = await complete({ industry: "marketing" });
    const billing = await readBilling();

    const completionBody = {
      onboardingComplete: true,
      needsOnboarding: false,
    };
    expect(completed.body).toStrictEqual(completionBody);
    expect(billing).toMatchObject({
      tier: "limited-free-1",
      status: "active",
      concurrencyLimit: 2,
      canBuyConcurrency: false,
      canBuyCredits: true,
      showUsagePack: false,
      autoRechargeAllowed: false,
      restrictedBuiltInModels: true,
      workflowWebhookAutomationAllowed: false,
      credits: 0,
      hasSubscription: false,
    });
    expect((await complete({ industry: "design" })).body).toStrictEqual(
      completionBody,
    );
    expect((await complete()).body).toStrictEqual(completionBody);
    await expect(readBilling()).resolves.toStrictEqual(billing);
    await expect(readStatus()).resolves.toStrictEqual({
      needsOnboarding: false,
      onboardingComplete: true,
      isAdmin: true,
      hasOrg: true,
    });
  });

  it("onboarding-016 persists an admin's completed onboarding state", async () => {
    const { orgId, adminId } = newWorkspace();
    signIn(adminId, orgId, "org:admin");
    await expect(readStatus()).resolves.toStrictEqual({
      needsOnboarding: true,
      onboardingComplete: false,
      isAdmin: true,
      hasOrg: true,
    });

    const completed = await complete();

    expect(completed.body).toStrictEqual({
      onboardingComplete: true,
      needsOnboarding: false,
    });
    await expect(readStatus()).resolves.toMatchObject({
      needsOnboarding: false,
      onboardingComplete: true,
    });
    await expect(listRunModels()).resolves.toStrictEqual(["auto"]);
  });
});

describe("First For You suggestion", () => {
  const feed = setupApp({ context, routes: feedRoutes })(feedContract);

  async function cards() {
    return (await accept(feed.list({ headers, query: {} }), [200])).body.items;
  }

  it("delivers one localized industry suggestion across concurrent completion and never reissues it after expiry", async () => {
    const { orgId, adminId } = newWorkspace();
    signIn(adminId, orgId, "org:admin");
    registerNewAccounts(adminId);
    await accept(
      setupApp({ context, routes: userPreferencesRoutes })(
        userPreferencesContract,
      ).update({
        headers,
        body: { locale: "zh-Hans", timezone: "Asia/Shanghai" },
      }),
      [200],
    );

    await Promise.all([
      complete({ industry: "design" }),
      complete({ industry: "design" }),
    ]);
    await expect(cards()).resolves.toMatchObject([
      {
        type: "suggestion",
        content: {
          title: "做一份设计稿交付前的自查清单",
          options: [{ threadId: null }],
        },
        consumeToken: expect.any(String),
      },
    ]);
    const unread = await accept(feed.summary({ headers }), [200]);
    expect(unread.body.hasUnread).toBeTruthy();

    mockNow(now() + 25 * 60 * 60 * 1000);
    await complete({ industry: CONTENT_INDUSTRY_ID });
    await expect(cards()).resolves.toHaveLength(0);
  });

  it("offers a starter to a member without borrowing the admin's field or cards", async () => {
    const { orgId, adminId, memberId } = newWorkspace();
    registerNewAccounts(adminId, memberId);
    signIn(adminId, orgId, "org:admin");
    await complete({ industry: CONTENT_INDUSTRY_ID });
    const adminCards = await cards();
    expect(adminCards).toMatchObject([
      {
        content: {
          title: "Turn one customer question into three social posts",
        },
      },
    ]);

    signIn(memberId, orgId, "org:member");
    await complete();
    await expect(cards()).resolves.toMatchObject([
      {
        content: { title: "Turn a messy to-do list into a plan for today" },
      },
    ]);
    signIn(adminId, orgId, "org:admin");
    await expect(cards()).resolves.toStrictEqual(adminCards);
  });

  it.each(["proactive", "feed"])(
    "respects a %s opt-out even after a later completion retry",
    async (preference) => {
      const { orgId, memberId } = newWorkspace();
      registerNewAccounts(memberId);
      signIn(memberId, orgId, "org:member");
      if (preference === "feed") {
        await accept(
          feed.updateSources({ headers, body: { suggestions: false } }),
          [200],
        );
      } else {
        await accept(
          suggestionsApi().update({ headers, body: { enabled: false } }),
          [200],
        );
      }
      await complete({ industry: CONTENT_INDUSTRY_ID });
      await accept(
        suggestionsApi().updateWithFeed({ headers, body: { enabled: true } }),
        [200],
      );
      await complete();
      await expect(cards()).resolves.toHaveLength(0);
    },
  );

  it("continues a real first request in the original chat when no field or tool was chosen", async () => {
    const chat = createChatEventsFixture(context);
    const { actor } = await chat.entitledNativeChatActor();
    const { runId, threadId } = await chat.sendChatRun(actor, {
      prompt: "Plan my first workshop",
    });
    const { sandboxHeaders } = await chat.runExecution(runId);
    await chat.completeChatRunOk(runId, sandboxHeaders);
    await flushApiTasksForTest();

    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:member",
    );
    registerNewAccounts(actor.userId);
    await complete();
    await expect(cards()).resolves.toMatchObject([
      {
        content: {
          title:
            "Turn the first request in this chat into a checklist for reviewing the result",
          options: [{ threadId }],
          customOption: { threadId },
        },
      },
    ]);
  });
});
