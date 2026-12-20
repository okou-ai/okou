import { randomUUID } from "node:crypto";

import type { UserMessageInputPart } from "@okouai/api-contracts/contracts/chat-threads";
import {
  feedContract,
  type SuggestionCreate,
} from "@okouai/api-contracts/contracts/feed";
import { suggestionContextPart } from "@okouai/api-contracts/contracts/suggestion-context";
import { runInnerVoiceContract } from "@okouai/api-contracts/contracts/runners";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { runInnerVoiceRoutes } from "../run-inner-voice";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { feedRoutes } from "../feed";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const fixture = createChatEventsFixture(context);
const chatFiles = createChatFilesBddApi(context);
const feedClient = setupAppWithRoutes({
  context,
  routes: feedRoutes,
})(feedContract);

function memberHeaders(actor: ApiTestUser) {
  return fixture.sessionHeaders(actor);
}

function agentHeaders(token: string) {
  return { authorization: `Bearer ${token}` };
}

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
    readonly threadId?: string | null;
    readonly quote?: string;
  } = {},
): SuggestionCreate {
  const threadId = overrides.threadId ?? null;
  return {
    id: overrides.id ?? randomUUID(),
    type: "suggestion",
    priority: overrides.priority ?? 0,
    content: {
      title: overrides.title ?? "Review launch readiness",
      rationale: overrides.rationale ?? "Release tasks need review",
      options: [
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

async function startOwnedAgentRun() {
  const owner = await publicChatActor(context);
  const { runId, threadId } = await owner.sendChatRun(owner.actor, {
    prompt: "Check proactive suggestions",
  });
  const execution = await owner.executionInput(runId);
  return {
    owner,
    actor: owner.actor,
    threadId,
    runId,
    runHeaders: agentHeaders(okouTokenFromExecution(execution)),
  };
}

describe("Agent suggestions public runs", () => {
  it("quietly flags live options and custom directions linked to the running chat beyond the homepage", async () => {
    const owner = await publicChatActor(context);
    owner.ownsFeatureSwitches();
    const actor = { ...owner.actor, orgId: requireOrgId(owner.actor) };
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.OnDemandConnectorSkills]: false,
      [FeatureSwitchKey.ForYouInnerVoice]: true,
    });
    const { runId, threadId } = await owner.sendChatRun(actor, {
      prompt: "Continue the launch review",
    });
    const { execution, sandboxHeaders } = await owner.runExecution(runId);
    expect(execution.featureFlags?.forYouInnerVoice).toBeTruthy();
    const headers = agentHeaders(okouTokenFromExecution(execution));
    const voice = setupAppWithRoutes({ context, routes: runInnerVoiceRoutes })(
      runInnerVoiceContract,
    );
    await accept(voice.suggestions({ headers, body: {} }), [401, 403]);
    async function hint() {
      const result = await accept(
        voice.suggestions({ headers: sandboxHeaders, body: {} }),
        [200],
      );
      return result.body.prompt;
    }
    const other = await chatFiles.createThread(actor, {
      title: "Unrelated chat",
    });
    for (let i = 0; i < 5; i++) {
      await accept(
        feedClient.create({
          headers,
          body: buildSuggestion({ priority: 10, threadId: other.id }),
        }),
        [200],
      );
    }
    await expect(hint()).resolves.toBeNull();
    const card = buildSuggestion({ threadId });
    await accept(feedClient.create({ headers, body: card }), [200]);
    const reminder = await hint();
    expect(reminder).toContain("grants no permissions");
    expect(reminder).toContain(threadId);
    expect(reminder).toContain("okou feed update");
    expect(reminder).toContain("okou feed delete");
    expect(reminder).not.toContain(card.content.title);
    expect(reminder).not.toContain(other.id);
    await accept(
      feedClient.remove({ headers, params: { id: card.id } }),
      [204],
    );
    await expect(hint()).resolves.toBeNull();

    const selected = buildSuggestion({ threadId });
    await accept(feedClient.create({ headers, body: selected }), [200]);
    await accept(
      feedClient.consume({
        headers: memberHeaders(actor),
        params: { id: selected.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    await expect(hint()).resolves.toBeNull();

    const custom = buildSuggestion();
    custom.content.customOption.threadId = threadId;
    await accept(feedClient.create({ headers, body: custom }), [200]);
    await expect(hint()).resolves.toBe(reminder);
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.ForYouInnerVoice]: false,
    });
    await expect(hint()).resolves.toBeNull();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.ForYouInnerVoice]: true,
    });
    await fixture.completeChatRunOk(runId, sandboxHeaders);
    await expect(hint()).resolves.toBeNull();
  });

  it(
    "suggestions-019 isolates owners and refuses a suggestion targeting another user's thread",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const first = await startOwnedAgentRun();
      const second = await startOwnedAgentRun();
      const firstCard = await accept(
        feedClient.create({
          headers: first.runHeaders,
          body: buildSuggestion({
            title: "Continue first owner thread",
            threadId: first.threadId,
          }),
        }),
        [200],
      );

      const secondListBefore = await accept(
        feedClient.list({ headers: memberHeaders(second.actor), query: {} }),
        [200],
      );
      expect(secondListBefore.body.items).toStrictEqual([]);

      await Promise.all([
        accept(
          feedClient.consume({
            headers: memberHeaders(second.actor),
            params: { id: firstCard.body.id },
            body: { optionId: "review" },
          }),
          [409],
        ),

        accept(
          feedClient.update({
            headers: second.runHeaders,
            params: { id: firstCard.body.id },
            body: { priority: 50 },
          }),
          [409],
        ),

        accept(
          feedClient.create({
            headers: second.runHeaders,
            body: buildSuggestion({
              title: "Foreign target attempt",
              threadId: first.threadId,
            }),
          }),
          [404],
        ),
      ]);

      const secondCard = await accept(
        feedClient.create({
          headers: second.runHeaders,
          body: buildSuggestion({
            title: "Second owner own card",
            threadId: null,
          }),
        }),
        [200],
      );

      await accept(
        feedClient.update({
          headers: second.runHeaders,
          params: { id: secondCard.body.id },
          body: {
            content: {
              ...secondCard.body.content,
              options: [
                {
                  id: "hijack",
                  label: "Open foreign thread",
                  description: "Should be refused",
                  threadId: first.threadId,
                  draft: suggestionDraft("Foreign thread follow-up"),
                },
              ],
            },
          },
        }),
        [404],
      );

      const secondListAfter = await accept(
        feedClient.list({ headers: memberHeaders(second.actor), query: {} }),
        [200],
      );
      expect(secondListAfter.body.items).toHaveLength(1);
      const secondListedItem = secondListAfter.body.items[0];
      if (!secondListedItem || secondListedItem.type !== "suggestion") {
        throw new Error("Expected second owner's suggestion card");
      }
      expect(secondListedItem.id).toBe(secondCard.body.id);
      expect(secondListedItem.content.options).toStrictEqual(
        secondCard.body.content.options,
      );

      const firstListAfter = await accept(
        feedClient.list({ headers: memberHeaders(first.actor), query: {} }),
        [200],
      );
      expect(firstListAfter.body.items).toHaveLength(1);
      expect(firstListAfter.body.items[0]?.id).toBe(firstCard.body.id);
    },
  );

  it(
    "suggestions-023 keeps the card until a complete follow-up is accepted and repairs the receipt on replay",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owner, actor, runHeaders } = await startOwnedAgentRun();
      const quote =
        "Q4 rollout depends on completing the database migration check first.";
      const published = await accept(
        feedClient.create({
          headers: runHeaders,
          body: buildSuggestion({
            title: "Verify Q4 rollout risks",
            rationale: "Migration check is still open",
            quote,
          }),
        }),
        [200],
      );
      const thread = await chatFiles.createThread(actor, {
        title: "Rollout risks",
      });

      await accept(
        feedClient.consume({
          headers: memberHeaders(actor),
          params: { id: published.body.id },
          body: { optionId: "custom" },
        }),
        [409],
      );

      const initialList = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      const listedCard = initialList.body.items.find((item) => {
        return item.id === published.body.id;
      });
      if (
        !listedCard ||
        listedCard.type !== "suggestion" ||
        !listedCard.customContextVersion
      ) {
        throw new Error("Expected published suggestion in feed list");
      }
      const contextPart = suggestionContextPart({
        suggestionId: listedCard.id,
        draftId: randomUUID(),
        optionId: "custom",
        titleSnapshot: listedCard.content.title,
        rationaleSnapshot: listedCard.content.rationale,
        contextVersion: listedCard.customContextVersion,
        attachmentIds: [],
      });

      const sendWithParts = (
        parts: UserMessageInputPart[],
        expected: readonly (201 | 400 | 404 | 409)[],
        clientEventId = randomUUID(),
      ) => {
        return owner.requestSendEvent(
          actor,
          {
            threadId: thread.id,
            prompt: "Follow up on suggestion",
            clientEventId,
            userMessage: { version: 1, parts },
          },
          expected,
        );
      };

      await sendWithParts(
        [contextPart, { type: "feedback", quote, note: [] }],
        [400],
      );

      await sendWithParts(
        [
          contextPart,
          {
            type: "feedback",
            quote,
            note: [
              { type: "text", text: "Check risks" },
              {
                type: "project",
                projectId: randomUUID(),
                nameSnapshot: "Missing project",
              },
            ],
          },
        ],
        [404],
      );

      const stillListed = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(
        stillListed.body.items.map((item) => {
          return item.id;
        }),
      ).toContain(published.body.id);

      const noteText = "Assess the risks before choosing what to do";
      await sendWithParts(
        [
          contextPart,
          {
            type: "feedback",
            quote: quote.slice(0, 15),
            note: [{ type: "text", text: noteText }],
          },
        ],
        [409],
      );

      const completeParts: UserMessageInputPart[] = [
        contextPart,
        {
          type: "feedback",
          quote,
          note: [{ type: "text", text: noteText }],
        },
      ];
      const replayEventId = randomUUID();
      await sendWithParts(completeParts, [201], replayEventId);
      await sendWithParts(completeParts, [201], replayEventId);

      const afterComplete = await accept(
        feedClient.list({ headers: memberHeaders(actor), query: {} }),
        [200],
      );
      expect(afterComplete.body.items).toStrictEqual([]);
      const receipt = afterComplete.body.receipts?.find((entry) => {
        return entry.id === published.body.id;
      });
      expect(receipt?.state).toMatchObject({
        status: "consumed",
        selectedOptionId: "custom",
      });
      expect(receipt?.state.feedbacks).toContainEqual(
        expect.objectContaining({
          kind: "custom_sent",
          choice: noteText,
          context: expect.objectContaining({
            title: "Verify Q4 rollout risks",
            rationale: "Migration check is still open",
          }),
        }),
      );
    },
  );
});
