import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { listImageStyles } from "@okouai/core/resource-registry";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { chatThreadFollowupRoutes } from "../chat-threads-followup";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import {
  mockGoogleText,
  VERTEX_TEXT_URL,
  vertexTextRequest,
  vertexTextResponse,
} from "./helpers/google-text";

const STAFF_ORG_ID = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";

function assistantTextEvent(sequenceNumber: number, text: string) {
  return {
    type: "assistant" as const,
    sequenceNumber,
    message: {
      role: "assistant" as const,
      content: [{ type: "text" as const, text }],
    },
  };
}

describe("chat thread follow-up v2, negative cache, and single-flight", () => {
  const context = testContext();
  const webhooks = createWebhookCallbackApi(context);
  const fixture = createChatEventsFixture(context);
  const followupClient = setupAppWithRoutes({
    context,
    routes: chatThreadFollowupRoutes,
  })(chatThreadFollowupContract);

  function mockFollowupModel(
    handler: (
      request: ReturnType<typeof vertexTextRequest>,
    ) => Response | Promise<Response>,
  ) {
    mockGoogleText();
    const requests: ReturnType<typeof vertexTextRequest>[] = [];
    server.use(
      http.post(VERTEX_TEXT_URL, async ({ request }) => {
        const parsed = vertexTextRequest(await request.json(), request.url);
        if (parsed.model !== "gemini-3.8-flash") {
          return vertexTextResponse("Follow-up Test Thread");
        }
        requests.push(parsed);
        return await handler(parsed);
      }),
    );
    return requests;
  }

  async function completeTurnWithReply(args: {
    readonly actor: ApiTestUser;
    readonly threadId?: string;
    readonly prompt: string;
    readonly userMessage?: Parameters<
      typeof fixture.sendChatRun
    >[1]["userMessage"];
    readonly assistantReplies: readonly string[];
  }) {
    const launched = await fixture.sendChatRun(args.actor, {
      ...(args.threadId ? { threadId: args.threadId } : {}),
      prompt: args.prompt,
      ...(args.userMessage ? { userMessage: args.userMessage } : {}),
    });
    const { sandboxHeaders } = await fixture.runExecution(launched.runId);
    await webhooks.requestAgentEvents(
      {
        runId: launched.runId,
        events: args.assistantReplies.map((text, index) => {
          return assistantTextEvent(index, text);
        }),
      },
      sandboxHeaders,
      [200],
    );
    await fixture.completeChatRunOk(launched.runId, sandboxHeaders, {
      lastEventSequence: args.assistantReplies.length - 1,
    });
    await flushWaitUntilForTest();

    const listed = await fixture.chat.listThreadEvents(
      args.actor,
      launched.threadId,
    );
    const inputEvent = [...listed.events].reverse().find((event) => {
      return (
        event.eventType === "input.prompt" && event.runId === launched.runId
      );
    });
    if (!inputEvent) {
      throw new Error("Expected completed input.prompt event");
    }
    return {
      threadId: launched.threadId,
      runId: launched.runId,
      userEventId: inputEvent.id,
    };
  }

  function suggestFollowup(
    actor: ApiTestUser,
    threadId: string,
    userEventId: string,
  ) {
    return accept(
      followupClient.suggest({
        headers: fixture.sessionHeaders(actor),
        params: { id: threadId },
        body: { userEventId },
      }),
      [200],
    );
  }

  it(
    "gates v2 tail-preserving extraction, structured signals, and JSON schema behind the beta feature switch",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const style = listImageStyles()[0];
      if (!style) {
        throw new Error("Expected a built-in illustration style");
      }
      const requests = mockFollowupModel(() => {
        return vertexTextResponse(
          JSON.stringify({
            kind: "talk",
            prompt: "Deploy to staging now",
          }),
        );
      });

      const { actor } = await fixture.entitledNativeChatActor();
      if (!actor.orgId) {
        throw new Error("Expected entitled chat actor to have an orgId");
      }
      const featureSwitchActor = {
        userId: actor.userId,
        orgId: actor.orgId,
        orgRole: actor.orgRole,
      };
      const longMiddle = "Detailed analysis section. ".repeat(110);
      const longReply = `OPENING_SUMMARY_HEAD\n${longMiddle}\nTAIL_NEXT_STEP_QUESTION: Should I deploy this to staging?`;

      // 1. Default for external org: switch is OFF -> v1 path (no responseJsonSchema, head-only slice).
      const v1Turn = await completeTurnWithReply({
        actor,
        prompt: "Review the release readiness",
        assistantReplies: [longReply],
      });
      const v1Res = await suggestFollowup(
        actor,
        v1Turn.threadId,
        v1Turn.userEventId,
      );
      expect(v1Res.body).toStrictEqual({
        userEventId: v1Turn.userEventId,
        status: "available",
        followup: { kind: "talk", prompt: "Deploy to staging now" },
      });
      expect(requests).toHaveLength(1);
      expect(requests[0]?.generationConfig.responseJsonSchema).toBeUndefined();
      const v1UserText =
        requests[0]?.messages.find((m) => {
          return m.role === "user";
        })?.content ?? "";
      expect(v1UserText).toContain("OPENING_SUMMARY_HEAD");
      expect(v1UserText).not.toContain("TAIL_NEXT_STEP_QUESTION");

      // 2. Opt into beta switch -> v2 path with JSON schema, tail-preserving reply, and clean user text.
      await updateFeatureSwitchesForUser(context, featureSwitchActor, {
        [FeatureSwitchKey.ChatFollowupV2]: true,
      });
      const v2Turn = await completeTurnWithReply({
        actor,
        threadId: v1Turn.threadId,
        prompt: "Draft the launch illustration",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "template",
              titleSnapshot: style.name,
              template: {
                type: "illustration",
                selection: { illustrationStyleId: style.id },
              },
            },
            { type: "text", text: " Create a launch hero banner" },
          ],
        },
        assistantReplies: [
          "Opening draft overview.",
          `OPENING_V2_HEAD\n${longMiddle}\nTAIL_V2_CUE: Want me to export the 2x PNG?`,
        ],
      });
      const v2Res = await suggestFollowup(
        actor,
        v2Turn.threadId,
        v2Turn.userEventId,
      );
      expect(v2Res.body).toStrictEqual({
        userEventId: v2Turn.userEventId,
        status: "available",
        followup: { kind: "talk", prompt: "Deploy to staging now" },
      });
      expect(requests).toHaveLength(2);
      const v2Req = requests[1];
      expect(v2Req?.generationConfig.responseMimeType).toBe("application/json");
      expect(v2Req?.generationConfig.responseJsonSchema).toMatchObject({
        type: "object",
        required: ["kind"],
        properties: {
          kind: {
            enum: ["none", "talk", "generate", "workflow", "email"],
          },
        },
      });
      const v2UserText =
        v2Req?.messages.find((m) => {
          return m.role === "user";
        })?.content ?? "";
      expect(v2UserText).toMatch(/^Completed turn context \(JSON\):\n/u);
      const parsedPayload = JSON.parse(
        v2UserText.replace("Completed turn context (JSON):\n", ""),
      ) as {
        latestUserMessage: string;
        latestAssistantReply: string;
        turnSignals?: { userUsedTemplate?: boolean };
      };
      expect(parsedPayload.latestUserMessage).toContain(
        `[Template: ${style.name}]`,
      );
      expect(parsedPayload.latestAssistantReply).toContain(
        "Opening draft overview.",
      );
      expect(parsedPayload.latestAssistantReply).toContain(
        "TAIL_V2_CUE: Want me to export the 2x PNG?",
      );
      expect(parsedPayload.turnSignals).toMatchObject({
        userUsedTemplate: true,
      });
    },
  );

  it(
    "negatively caches explicit none responses in v2 while allowing retries after transient provider failures",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      let callCount = 0;
      const requests = mockFollowupModel(() => {
        callCount += 1;
        if (callCount === 1) {
          return vertexTextResponse(JSON.stringify({ kind: "none" }));
        }
        if (callCount === 2) {
          return new HttpResponse("temporary upstream error", { status: 500 });
        }
        return vertexTextResponse(
          JSON.stringify({
            kind: "talk",
            prompt: "Run the regression tests",
          }),
        );
      });

      // Staff workspace gets ChatFollowupV2 enabled by default (beta stage).
      const { actor } = await fixture.entitledNativeChatActor({
        orgId: STAFF_ORG_ID,
      });

      // Turn 1: model returns explicit {"kind":"none"} -> persisted to omissions table.
      const noneTurn = await completeTurnWithReply({
        actor,
        prompt: "Thanks, that answers everything!",
        assistantReplies: [
          "Glad to help! Let me know if you need anything else.",
        ],
      });
      const firstNone = await suggestFollowup(
        actor,
        noneTurn.threadId,
        noneTurn.userEventId,
      );
      expect(firstNone.body).toStrictEqual({
        userEventId: noneTurn.userEventId,
        followup: null,
        status: "unavailable",
      });
      expect(requests).toHaveLength(1);

      // Revisiting the same turn hits the negative cache with zero extra model calls.
      const replayedNone = await suggestFollowup(
        actor,
        noneTurn.threadId,
        noneTurn.userEventId,
      );
      expect(replayedNone.body).toStrictEqual(firstNone.body);
      expect(requests).toHaveLength(1);

      // Turn 2: transient 500 error is NOT negatively cached, so the next visit retries and succeeds.
      const retryTurn = await completeTurnWithReply({
        actor,
        threadId: noneTurn.threadId,
        prompt: "Patch the pagination bug",
        assistantReplies: ["Patched the pagination offset calculation."],
      });
      const transientFailure = await suggestFollowup(
        actor,
        retryTurn.threadId,
        retryTurn.userEventId,
      );
      expect(transientFailure.body).toStrictEqual({
        userEventId: retryTurn.userEventId,
        followup: null,
        status: "unavailable",
      });
      expect(requests).toHaveLength(2);

      const retried = await suggestFollowup(
        actor,
        retryTurn.threadId,
        retryTurn.userEventId,
      );
      expect(retried.body).toStrictEqual({
        userEventId: retryTurn.userEventId,
        status: "available",
        followup: { kind: "talk", prompt: "Run the regression tests" },
      });
      expect(requests).toHaveLength(3);
    },
  );

  it(
    "deduplicates concurrent follow-up requests for the same turn into a single model call",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const gate = createDeferredPromise<void>(context.signal);
      const started = createDeferredPromise<void>(context.signal);
      const requests = mockFollowupModel(async () => {
        if (!started.settled()) {
          started.resolve(undefined);
        }
        await gate.promise;
        return vertexTextResponse(
          JSON.stringify({
            kind: "talk",
            prompt: "Verify the preview build",
          }),
        );
      });

      const { actor } = await fixture.entitledNativeChatActor({
        orgId: STAFF_ORG_ID,
      });
      const turn = await completeTurnWithReply({
        actor,
        prompt: "Update the sidebar layout",
        assistantReplies: ["Updated the sidebar spacing and alignment."],
      });

      const firstPromise = suggestFollowup(
        actor,
        turn.threadId,
        turn.userEventId,
      );
      await started.promise;
      const secondPromise = suggestFollowup(
        actor,
        turn.threadId,
        turn.userEventId,
      );

      gate.resolve(undefined);
      const [first, second] = await Promise.all([firstPromise, secondPromise]);

      expect(requests).toHaveLength(1);
      expect(first.body).toStrictEqual({
        userEventId: turn.userEventId,
        status: "available",
        followup: { kind: "talk", prompt: "Verify the preview build" },
      });
      expect(second.body).toStrictEqual(first.body);
    },
  );
});
