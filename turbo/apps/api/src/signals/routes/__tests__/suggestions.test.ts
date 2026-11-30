import { randomUUID } from "node:crypto";

import {
  feedContract,
  type SuggestionCreate,
} from "@okouai/api-contracts/contracts/feed";
import { beforeAll, describe, expect, it, onTestFinished } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { clearMockNow, mockNow, now, nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { settleIncludingAbort } from "../../utils";
import { feedRoutes } from "../feed";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";

const ONE_MINUTE_MS = 60_000;
const TWENTY_FOUR_HOURS_MS = 24 * 60 * 60 * 1000;

function suggestionDraft(text: string) {
  return {
    draftUserMessage: {
      version: 1 as const,
      parts: [{ type: "text" as const, text }],
    },
    draftAttachments: null,
  };
}

function buildSuggestion(
  overrides: {
    readonly id?: string;
    readonly priority?: number;
    readonly title?: string;
    readonly rationale?: string;
    readonly expiresAt?: string;
    readonly threadId?: string | null;
    readonly quote?: string;
    readonly options?: SuggestionCreate["content"]["options"];
  } = {},
): SuggestionCreate {
  const threadId = overrides.threadId ?? null;
  return {
    id: overrides.id ?? randomUUID(),
    type: "suggestion",
    priority: overrides.priority ?? 0,
    ...(overrides.expiresAt === undefined
      ? {}
      : { expiresAt: overrides.expiresAt }),
    content: {
      title: overrides.title ?? "Review launch readiness",
      rationale: overrides.rationale ?? "Release tasks need review",
      options: overrides.options ?? [
        {
          id: "review",
          label: "Review checklist",
          description: "Inspect the current launch checklist",
          threadId,
          draft: suggestionDraft("Review the current launch checklist"),
        },
      ],
      customOption: {
        id: "custom",
        threadId: null,
        draft: {
          draftUserMessage: {
            version: 1,
            parts: [
              {
                type: "feedback",
                quote:
                  overrides.quote ??
                  "Background facts for the launch readiness check.",
                note: [],
              },
            ],
          },
          draftAttachments: null,
        },
      },
    },
  };
}

describe("Agent suggestions", () => {
  const context = testContext();
  const runsApi = createRunsApi(context);
  const fixture = createChatEventsFixture(context);
  const feedClient = setupAppWithRoutes({
    context,
    routes: feedRoutes,
  })(feedContract);

  beforeAll(async () => {
    await settleIncludingAbort(async () => {
      const warmupUser = createBddApi(context).user();
      await runsApi.grantProEntitlement(warmupUser);
      await runsApi.configureRunnerGroup();
    });
  });

  function memberHeaders(actor: ApiTestUser | null) {
    if (!actor) {
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      return {};
    }
    return fixture.sessionHeaders(actor);
  }

  function agentHeaders(token: string) {
    return { authorization: `Bearer ${token}` };
  }

  async function startAgentRun(
    options: { readonly restoreClockAt?: number } = {},
  ) {
    const { actor } = await fixture.entitledNativeChatActor();
    const launched = await fixture.sendChatRun(actor, {
      prompt: "Check proactive suggestions",
    });
    const { execution, sandboxHeaders } = await fixture.runExecution(
      launched.runId,
    );
    const token = okouTokenFromExecution(execution);
    onTestFinished(async () => {
      if (options.restoreClockAt !== undefined) {
        mockNow(options.restoreClockAt);
      }
      await fixture.completeChatRunOk(launched.runId, sandboxHeaders);
      await flushWaitUntilForTest();
    });
    return {
      actor,
      threadId: launched.threadId,
      runId: launched.runId,
      execution,
      sandboxHeaders,
      runHeaders: agentHeaders(token),
    };
  }

  it(
    "suggestions-012 lets a member read Suggestions and reserves publication for the personal Run",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, execution } = await startAgentRun();
      expect(execution.appendSystemPrompt ?? "").not.toContain(
        "# Suggestions feedback context",
      );

      await accept(
        feedClient.create({
          headers: memberHeaders(actor),
          body: buildSuggestion({ title: "Member publish attempt" }),
        }),
        [403],
      );

      const listed = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listed.body.items).toStrictEqual([]);
    },
  );

  it(
    "suggestions-002 keeps delivered cards when a source is disabled, persists partial source choices and resumes alerts when enabled",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const firstCard = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Delivered before disable" }),
        }),
        [200],
      );

      const firstPatch = await accept(
        feedClient.updateSources({
          headers: memberHeaders(actor),
          body: {
            suggestions: false,
            offers: false,
            systemUpdates: false,
          },
        }),
        [200],
      );
      expect(firstPatch.body).toStrictEqual({
        suggestions: false,
        whatsNew: true,
        offers: false,
        systemUpdates: false,
      });

      await accept(
        feedClient.updateSources({
          headers: memberHeaders(actor),
          body: { whatsNew: false },
        }),
        [200],
      );

      const readSources = await accept(
        feedClient.sources({ headers: memberHeaders(actor) }),
        [200],
      );
      expect(readSources.body).toStrictEqual({
        suggestions: false,
        whatsNew: false,
        offers: false,
        systemUpdates: false,
      });

      const summaryDisabled = await accept(
        feedClient.summary({ headers: memberHeaders(actor) }),
        [200],
      );
      expect(summaryDisabled.body.hasUnread).toBeFalsy();

      await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Blocked while disabled" }),
        }),
        [403],
      );

      const listWhileDisabled = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(
        listWhileDisabled.body.items.map((item) => {
          return item.id;
        }),
      ).toStrictEqual([firstCard.body.id]);

      await accept(
        feedClient.updateSources({
          headers: memberHeaders(actor),
          body: { suggestions: true },
        }),
        [200],
      );

      const summaryReenabled = await accept(
        feedClient.summary({ headers: memberHeaders(actor) }),
        [200],
      );
      expect(summaryReenabled.body.hasUnread).toBeTruthy();

      const secondCard = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Delivered after re-enable" }),
        }),
        [200],
      );
      expect(secondCard.body.state.status).toBe("active");

      const listAfter = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listAfter.body.items).toHaveLength(2);
    },
  );

  it(
    "suggestions-003 protects For you preferences and read receipts across owners",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const card = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Owner card" }),
        }),
        [200],
      );
      const teammate = fixture.bdd.user({
        orgId: actor.orgId,
        orgRole: "org:member",
      });

      await accept(feedClient.summary({ headers: memberHeaders(null) }), [401]);

      const agentUpdate = await accept(
        feedClient.updateSources({
          headers: runHeaders,
          body: { offers: false },
        }),
        [200],
      );
      expect(agentUpdate.body.offers).toBeFalsy();

      await accept(
        feedClient.markRead({
          headers: memberHeaders(teammate),
          params: { id: card.body.id },
        }),
        [404],
      );

      const teammateSources = await accept(
        feedClient.sources({ headers: memberHeaders(teammate) }),
        [200],
      );
      expect(teammateSources.body).toStrictEqual({
        suggestions: true,
        whatsNew: true,
        offers: true,
        systemUpdates: true,
      });

      const teammateSummary = await accept(
        feedClient.summary({ headers: memberHeaders(teammate) }),
        [200],
      );
      expect(teammateSummary.body.hasUnread).toBeFalsy();
    },
  );

  it(
    "suggestions-005 renews a card for 24 hours after an update",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      onTestFinished(() => {
        clearMockNow();
      });
      const startMs = now();
      const { actor, runHeaders } = await startAgentRun({
        restoreClockAt: startMs,
      });

      mockNow(startMs);
      const created = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Original title", priority: 10 }),
        }),
        [200],
      );
      mockNow(startMs + TWENTY_FOUR_HOURS_MS);
      const expectedInitialExpiry = nowDate().toISOString();
      expect(created.body.expiresAt).toBe(expectedInitialExpiry);

      mockNow(startMs + ONE_MINUTE_MS);
      const updated = await accept(
        feedClient.update({
          headers: runHeaders,
          params: { id: created.body.id },
          body: { priority: 50, content: { title: "Updated title" } },
        }),
        [200],
      );
      mockNow(startMs + TWENTY_FOUR_HOURS_MS + ONE_MINUTE_MS);
      const expectedRenewedExpiry = nowDate().toISOString();
      expect(updated.body.expiresAt).toBe(expectedRenewedExpiry);
      expect(updated.body.createdAt).toBe(created.body.createdAt);

      mockNow(startMs + TWENTY_FOUR_HOURS_MS);
      const atOriginalExpiry = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(atOriginalExpiry.body.items).toHaveLength(1);

      mockNow(startMs + TWENTY_FOUR_HOURS_MS + ONE_MINUTE_MS);
      const afterRenewedExpiry = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(afterRenewedExpiry.body.items).toStrictEqual([]);
    },
  );

  it(
    "suggestions-006 honors an earlier deadline and caps a later deadline at 24 hours",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      onTestFinished(() => {
        clearMockNow();
      });
      const startMs = now();
      const { actor, runHeaders } = await startAgentRun({
        restoreClockAt: startMs,
      });

      mockNow(startMs + ONE_MINUTE_MS);
      const oneMinuteLaterIso = nowDate().toISOString();
      mockNow(startMs + 2 * ONE_MINUTE_MS);
      const twoMinutesLaterIso = nowDate().toISOString();
      mockNow(startMs + TWENTY_FOUR_HOURS_MS);
      const twentyFourHoursLaterIso = nowDate().toISOString();
      mockNow(startMs + 2 * TWENTY_FOUR_HOURS_MS);
      const fortyEightHoursLaterIso = nowDate().toISOString();
      mockNow(startMs - 1000);
      const oneSecondAgoIso = nowDate().toISOString();

      mockNow(startMs);
      const cardA = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({
            title: "Expires in 1 min",
            expiresAt: oneMinuteLaterIso,
          }),
        }),
        [200],
      );
      const cardB = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({
            title: "Requests 48h expiry",
            expiresAt: fortyEightHoursLaterIso,
          }),
        }),
        [200],
      );
      expect(cardB.body.expiresAt).toBe(twentyFourHoursLaterIso);

      await accept(
        feedClient.update({
          headers: runHeaders,
          params: { id: cardB.body.id },
          body: { expiresAt: twoMinutesLaterIso },
        }),
        [200],
      );

      await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({
            title: "Already expired",
            expiresAt: oneSecondAgoIso,
          }),
        }),
        [400],
      );

      mockNow(startMs + ONE_MINUTE_MS);
      const listAtOneMin = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(
        listAtOneMin.body.items.map((item) => {
          return item.id;
        }),
      ).toStrictEqual([cardB.body.id]);

      await accept(
        feedClient.update({
          headers: runHeaders,
          params: { id: cardA.body.id },
          body: { priority: 99 },
        }),
        [409],
      );

      const consumed = await accept(
        feedClient.consume({
          headers: memberHeaders(actor),
          params: { id: cardA.body.id },
          body: { optionId: "review" },
        }),
        [200],
      );
      expect(consumed.body.content.options).toStrictEqual(
        cardA.body.content.options,
      );
      expect(consumed.body.state.status).toBe("consumed");
      expect(consumed.body.state.selectedOptionId).toBe("review");

      mockNow(startMs + 2 * ONE_MINUTE_MS);
      const listAtTwoMin = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listAtTwoMin.body.items).toStrictEqual([]);
    },
  );

  it(
    "suggestions-013 limits homepage display while managing all concurrent cards and consumes once without replay resurrection",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const inputs = Array.from({ length: 16 }, (_unused, priority) => {
        return buildSuggestion({ priority, title: `Card ${priority}` });
      });
      await Promise.all(
        inputs.map((body) => {
          return accept(
            feedClient.create({ headers: runHeaders, body }),
            [200],
          );
        }),
      );

      const managed = await accept(
        feedClient.manage({ headers: runHeaders, query: {} }),
        [200],
      );
      expect(managed.body.items).toHaveLength(16);

      await accept(
        feedClient.manage({ headers: memberHeaders(actor), query: {} }),
        [403],
      );

      const home = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      // #51925 limits the homepage to the five highest-priority cards.
      expect(home.body.items).toHaveLength(5);
      expect(
        home.body.items.map((item) => {
          return item.priority;
        }),
      ).toStrictEqual([15, 14, 13, 12, 11]);

      const topInput = inputs[15]!;
      await accept(
        feedClient.create({ headers: runHeaders, body: topInput }),
        [200],
      );

      const [clickA, clickB] = await Promise.all([
        accept(
          feedClient.consume({
            headers: memberHeaders(actor),
            params: { id: topInput.id },
            body: { optionId: "review" },
          }),
          [200, 409],
        ),
        accept(
          feedClient.consume({
            headers: memberHeaders(actor),
            params: { id: topInput.id },
            body: { optionId: "review" },
          }),
          [200, 409],
        ),
      ]);
      const statuses = [clickA.status, clickB.status].sort((a, b) => {
        return a - b;
      });
      expect(statuses).toStrictEqual([200, 409]);
      const winner = clickA.status === 200 ? clickA : clickB;
      if (winner.status !== 200) {
        throw new Error("Expected one winning consume");
      }
      expect(winner.body.state.status).toBe("consumed");
      expect(winner.body.state.selectedOptionId).toBe("review");
      expect(winner.body.content.options).toStrictEqual(
        topInput.content.options,
      );

      await accept(
        feedClient.create({ headers: runHeaders, body: topInput }),
        [409],
      );
      await accept(
        feedClient.update({
          headers: runHeaders,
          params: { id: topInput.id },
          body: { priority: 50 },
        }),
        [409],
      );

      await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ priority: 100, title: "Top replacement" }),
        }),
        [200],
      );

      const homeAfter = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(homeAfter.body.items).toHaveLength(5);
      expect(
        homeAfter.body.items.map((item) => {
          return item.id;
        }),
      ).not.toContain(topInput.id);
      const consumedReceipt = homeAfter.body.receipts?.find((entry) => {
        return entry.id === topInput.id;
      });
      expect(consumedReceipt?.state.status).toBe("consumed");
    },
  );

  it(
    "suggestions-014 updates one priority and preserves the terminal receipt after removal",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const firstInput = buildSuggestion({ priority: 0, title: "First card" });
      const secondInput = buildSuggestion({
        priority: 20,
        title: "Second card",
      });
      await accept(
        feedClient.create({ headers: runHeaders, body: firstInput }),
        [200],
      );
      await accept(
        feedClient.create({ headers: runHeaders, body: secondInput }),
        [200],
      );

      await accept(
        feedClient.update({
          headers: runHeaders,
          params: { id: firstInput.id },
          body: { priority: 30 },
        }),
        [200],
      );

      const listed = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(
        listed.body.items.map((item) => {
          return item.id;
        }),
      ).toStrictEqual([firstInput.id, secondInput.id]);

      await accept(
        feedClient.remove({
          headers: runHeaders,
          params: { id: firstInput.id },
        }),
        [204],
      );

      await accept(
        feedClient.create({ headers: runHeaders, body: firstInput }),
        [409],
      );
    },
  );

  it(
    "suggestions-015 selects one of several options once and retains the choice in compacted receipts",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const cardInput = buildSuggestion({
        options: [
          {
            id: "review",
            label: "Review checklist",
            description: "Inspect launch checklist",
            threadId: null,
            draft: suggestionDraft("Review the launch checklist"),
          },
          {
            id: "prepare",
            label: "Prepare a draft",
            description: "Draft release notes",
            threadId: null,
            draft: suggestionDraft("Prepare a draft of release notes"),
          },
        ],
      });
      const published = await accept(
        feedClient.create({ headers: runHeaders, body: cardInput }),
        [200],
      );

      const [resA, resB] = await Promise.all([
        accept(
          feedClient.consume({
            headers: memberHeaders(actor),
            params: { id: published.body.id },
            body: { optionId: "review" },
          }),
          [200, 409],
        ),
        accept(
          feedClient.consume({
            headers: memberHeaders(actor),
            params: { id: published.body.id },
            body: { optionId: "prepare" },
          }),
          [200, 409],
        ),
      ]);
      const statuses = [resA.status, resB.status].sort((a, b) => {
        return a - b;
      });
      expect(statuses).toStrictEqual([200, 409]);

      const winner = resA.status === 200 ? resA : resB;
      if (winner.status !== 200) {
        throw new Error("Expected winning consume");
      }
      const chosenOptionId = winner.body.state.selectedOptionId;
      const chosenLabel = cardInput.content.options.find((option) => {
        return option.id === chosenOptionId;
      })?.label;
      expect(winner.body.content.options).toStrictEqual(
        cardInput.content.options,
      );
      expect(winner.body.state.status).toBe("consumed");

      await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Another card" }),
        }),
        [200],
      );

      const listed = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      const receipt = listed.body.receipts?.find((entry) => {
        return entry.id === published.body.id;
      });
      expect(receipt).toBeDefined();
      expect(receipt?.content).toBeNull();
      expect(receipt?.state.status).toBe("consumed");
      expect(receipt?.state.selectedOptionId).toBe(chosenOptionId);
      expect(receipt?.state.feedbacks).toHaveLength(1);
      expect(receipt?.state.feedbacks[0]).toMatchObject({
        kind: "option_selected",
        context: { optionLabel: chosenLabel },
      });
    },
  );

  it(
    "suggestions-016 rejects a removed option without consuming the card, then accepts dismissal with no selected option",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const published = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({ title: "Replaceable options" }),
        }),
        [200],
      );

      await accept(
        feedClient.update({
          headers: runHeaders,
          params: { id: published.body.id },
          body: {
            content: {
              options: [
                {
                  id: "prepare",
                  label: "Prepare a draft",
                  description: "Draft release notes",
                  threadId: null,
                  draft: suggestionDraft("Prepare a draft"),
                },
              ],
            },
          },
        }),
        [200],
      );

      await accept(
        feedClient.consume({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: { optionId: "review" },
        }),
        [409],
      );

      const listStillActive = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listStillActive.body.items).toHaveLength(1);
      const activeItem = listStillActive.body.items[0];
      expect(activeItem?.type).toBe("suggestion");
      if (activeItem?.type !== "suggestion") {
        throw new Error("Expected active suggestion");
      }
      expect(activeItem.state.selectedOptionId).toBeNull();

      const dismissed = await accept(
        feedClient.consume({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: { optionId: null },
        }),
        [200],
      );
      expect(dismissed.body.state.status).toBe("consumed");
      expect(dismissed.body.state.selectedOptionId).toBeNull();

      const listAfter = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listAfter.body.items).toStrictEqual([]);
      const receipt = listAfter.body.receipts?.find((entry) => {
        return entry.id === published.body.id;
      });
      expect(receipt?.content).toBeNull();
      expect(receipt?.state.status).toBe("consumed");
      expect(receipt?.state.selectedOptionId).toBeNull();
      expect(receipt?.state.feedbacks).toHaveLength(1);
      expect(receipt?.state.feedbacks[0]?.kind).toBe("dismissed");
    },
  );

  it(
    "suggestions-028 keeps feedback private, accepts retries and reason edits, and restores a valid card on undo",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runHeaders } = await startAgentRun();
      const teammate = fixture.bdd.user({
        orgId: actor.orgId,
        orgRole: "org:member",
      });

      const published = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({
            title: "Audit Q4 access",
            rationale: "Quarterly review is open",
          }),
        }),
        [200],
      );
      const listedInitial = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      const snapshot = listedInitial.body.items[0];
      if (!snapshot || snapshot.type !== "suggestion") {
        throw new Error("Expected suggestion snapshot");
      }

      const feedbackId = randomUUID();
      await accept(
        feedClient.feedback({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: { id: feedbackId, kind: "not_planned", snapshot },
        }),
        [200],
      );
      await accept(
        feedClient.feedback({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: { id: feedbackId, kind: "not_planned", snapshot },
        }),
        [200],
      );

      const listAfterFeedback = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listAfterFeedback.body.items).toStrictEqual([]);
      const receiptAfterFeedback = listAfterFeedback.body.receipts?.find(
        (entry) => {
          return entry.id === published.body.id;
        },
      );
      expect(receiptAfterFeedback?.state.feedbacks).toHaveLength(1);
      expect(receiptAfterFeedback?.state.feedbacks[0]).toMatchObject({
        id: feedbackId,
        kind: "not_planned",
        learnedAt: null,
        context: {
          title: "Audit Q4 access",
          rationale: "Quarterly review is open",
        },
      });

      const reasonId = randomUUID();
      await accept(
        feedClient.feedback({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: {
            id: reasonId,
            kind: "reason",
            targetId: feedbackId,
            note: "A teammate owns these reviews",
          },
        }),
        [200],
      );

      const listAfterReason = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      const receiptAfterReason = listAfterReason.body.receipts?.find(
        (entry) => {
          return entry.id === published.body.id;
        },
      );
      expect(receiptAfterReason?.state.feedbacks).toContainEqual(
        expect.objectContaining({
          id: reasonId,
          kind: "reason",
          targetId: feedbackId,
          note: "A teammate owns these reviews",
        }),
      );

      const teammateList = await accept(
        feedClient.list({ headers: memberHeaders(teammate), query: {} }),
        [200],
      );
      expect(teammateList.body.items).toStrictEqual([]);
      expect(teammateList.body.receipts ?? []).toStrictEqual([]);

      await accept(
        feedClient.feedback({
          headers: memberHeaders(teammate),
          params: { id: published.body.id },
          body: {
            id: randomUUID(),
            kind: "undo",
            targetId: feedbackId,
            snapshot,
          },
        }),
        [409],
      );

      const ownerUndo = await accept(
        feedClient.feedback({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: {
            id: randomUUID(),
            kind: "undo",
            targetId: feedbackId,
            snapshot,
          },
        }),
        [200],
      );
      expect(ownerUndo.body).toStrictEqual({ restored: true });

      const listAfterUndo = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(listAfterUndo.body.items).toHaveLength(1);
      const restored = listAfterUndo.body.items[0];
      expect(restored?.type).toBe("suggestion");
      if (restored?.type !== "suggestion") {
        throw new Error("Expected restored suggestion");
      }
      expect(restored.state.status).toBe("active");
    },
  );
});
