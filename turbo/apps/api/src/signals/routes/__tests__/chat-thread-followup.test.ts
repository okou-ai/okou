import { randomUUID } from "node:crypto";
import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import { listImageStyles } from "@okouai/core/resource-registry";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { createDeferredPromise } from "../../utils";
import { chatThreadFollowupRoutes } from "../chat-threads-followup";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";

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

describe("chat thread follow-up for the latest run", () => {
  const context = testContext();
  const webhooks = createWebhookCallbackApi(context);
  const fixture = createChatEventsFixture(context);
  const followupClient = setupAppWithRoutes({
    context,
    routes: chatThreadFollowupRoutes,
  })(chatThreadFollowupContract);

  function mockFollowupModel(
    handler: (
      request: ReturnType<typeof openRouterTextRequest>,
    ) => Response | Promise<Response>,
  ) {
    const requests: ReturnType<typeof openRouterTextRequest>[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const parsed = openRouterTextRequest(await request.json());
        if (parsed.model !== "google/gemini-3.8-flash") {
          return openRouterTextResponse("Follow-up Test Thread");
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
    await flushApiTasksForTest();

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
    "preserves the reply tail and sends structured turn signals with a JSON schema",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const style = listImageStyles()[0];
      if (!style) {
        throw new Error("Expected a built-in illustration style");
      }
      const requests = mockFollowupModel(() => {
        return openRouterTextResponse(
          JSON.stringify({
            kind: "talk",
            prompt: "Deploy to staging now",
          }),
        );
      });

      const { actor } = await fixture.entitledNativeChatActor();
      const longMiddle = "Detailed analysis section. ".repeat(110);

      const turn = await completeTurnWithReply({
        actor,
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
          `OPENING_HEAD\n${longMiddle}\nTAIL_CUE: Want me to export the 2x PNG?`,
        ],
      });
      const result = await suggestFollowup(
        actor,
        turn.threadId,
        turn.userEventId,
      );
      expect(result.body).toStrictEqual({
        userEventId: turn.userEventId,
        status: "available",
        followup: { kind: "talk", prompt: "Deploy to staging now" },
      });
      expect(requests).toHaveLength(1);
      const request = requests[0];
      expect(request?.response_format?.type).toBe("json_schema");
      expect(request?.response_format?.json_schema.schema).toMatchObject({
        type: "object",
        required: ["kind"],
        properties: {
          kind: {
            enum: ["none", "talk", "generate", "workflow", "email"],
          },
        },
      });
      const userText =
        request?.messages.find((m) => {
          return m.role === "user";
        })?.content ?? "";
      expect(userText).toMatch(/^Completed turn context \(JSON\):\n/u);
      const parsedPayload = JSON.parse(
        userText.replace("Completed turn context (JSON):\n", ""),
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
        "TAIL_CUE: Want me to export the 2x PNG?",
      );
      expect(parsedPayload.turnSignals).toMatchObject({
        userUsedTemplate: true,
      });
    },
  );

  async function switchToFree(customerId: string, subscriptionId: string) {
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
    await flushApiTasksForTest();
  }

  it("stops serving a paid presentation suggestion after a downgrade", async () => {
    const { actor, customerId, subscriptionId } =
      await fixture.entitledNativeChatActor();
    const turn = await completeTurnWithReply({
      actor,
      prompt: "Prepare a 12-slide presentation",
      assistantReplies: ["The 12 slides are ready."],
    });
    const suggestion = {
      kind: "generate",
      generationType: "presentation",
      prompt: "Expand this to 15 slides",
    };
    mockFollowupModel(() => {
      return openRouterTextResponse(JSON.stringify(suggestion));
    });
    const read = () => {
      return suggestFollowup(actor, turn.threadId, turn.userEventId);
    };
    expect((await read()).body.followup).toStrictEqual(suggestion);
    await switchToFree(customerId, subscriptionId);
    expect((await read()).body.followup).toBeNull();
  });

  it.each([
    { prompt: "Add a slide for FAQs", presentationSlides: 13, allowed: false },
    {
      prompt: "Expand this deck",
      presentationSlides: undefined,
      allowed: false,
    },
    {
      prompt: "Polish the layout in place",
      presentationSlides: 0,
      allowed: true,
    },
    {
      prompt: "Make a 12-slide version",
      presentationSlides: 12,
      allowed: true,
    },
  ])(
    "checks free-plan follow-ups against the final count: $prompt",
    async ({ prompt, presentationSlides, allowed }) => {
      const { actor, customerId, subscriptionId } =
        await fixture.entitledNativeChatActor();
      const turn = await completeTurnWithReply({
        actor,
        prompt: "Prepare a 12-slide presentation",
        assistantReplies: ["The 12 slides are ready."],
      });
      await switchToFree(customerId, subscriptionId);
      const suggestion = {
        kind: "generate",
        generationType: "presentation",
        prompt,
      };
      const requests = mockFollowupModel(() => {
        return openRouterTextResponse(
          JSON.stringify({ ...suggestion, presentationSlides }),
        );
      });
      const result = await suggestFollowup(
        actor,
        turn.threadId,
        turn.userEventId,
      );
      expect(requests[0]?.messages[0]?.content).toContain(
        "at most 12 slides per presentation",
      );
      expect(result.body).toStrictEqual({
        userEventId: turn.userEventId,
        status: allowed ? "available" : "unavailable",
        followup: allowed ? suggestion : null,
      });
      const replay = await suggestFollowup(
        actor,
        turn.threadId,
        turn.userEventId,
      );
      expect(replay.body).toStrictEqual(result.body);
    },
  );

  it(
    "negatively caches explicit none responses while allowing retries after transient provider failures",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      let callCount = 0;
      const requests = mockFollowupModel(() => {
        callCount += 1;
        if (callCount === 1) {
          return openRouterTextResponse(JSON.stringify({ kind: "none" }));
        }
        if (callCount === 2) {
          return new HttpResponse("temporary upstream error", { status: 500 });
        }
        return openRouterTextResponse(
          JSON.stringify({
            kind: "talk",
            prompt: "Run the regression tests",
          }),
        );
      });

      const { actor } = await fixture.entitledNativeChatActor();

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

  it.each(["suggestion", "none"])(
    "returns the first stored %s to a concurrent caller with the opposite result and to later visits",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (winner) => {
      const gate = createDeferredPromise<void>(context.signal);
      const started = createDeferredPromise<void>(context.signal);
      const suggestion = {
        kind: "generate",
        prompt: "Generate a preview image",
        generationType: "image",
      };
      const none = { kind: "none" };
      const requests = mockFollowupModel(async () => {
        if (!started.settled()) {
          started.resolve(undefined);
          await gate.promise;
          return openRouterTextResponse(
            JSON.stringify(winner === "none" ? suggestion : none),
          );
        }
        return openRouterTextResponse(
          JSON.stringify(winner === "none" ? none : suggestion),
        );
      });

      const { actor } = await fixture.entitledNativeChatActor();
      const turn = await completeTurnWithReply({
        actor,
        prompt: "Update the sidebar layout",
        assistantReplies: ["Updated the sidebar spacing and alignment."],
      });
      const suggest = () => {
        return suggestFollowup(actor, turn.threadId, turn.userEventId);
      };

      const delayed = suggest();
      await started.promise;
      const first = await suggest();
      gate.resolve(undefined);
      const late = await delayed;
      const replay = await suggest();

      expect(first.body).toStrictEqual({
        userEventId: turn.userEventId,
        status: winner === "none" ? "unavailable" : "available",
        followup: winner === "none" ? null : suggestion,
      });
      expect(late.body).toStrictEqual(first.body);
      expect(replay.body).toStrictEqual(first.body);
      expect(requests).toHaveLength(2);
    },
  );

  it.each(["running", "completed"])(
    "rejects a late suggestion while the next run is %s",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (state) => {
      const gate = createDeferredPromise<void>(context.signal);
      const started = createDeferredPromise<void>(context.signal);
      const requests = mockFollowupModel(async () => {
        if (started.settled()) {
          return openRouterTextResponse(JSON.stringify({ kind: "none" }));
        }
        started.resolve(undefined);
        await gate.promise;
        return openRouterTextResponse(
          JSON.stringify({ kind: "talk", prompt: "Verify the preview build" }),
        );
      });
      const { actor } = await fixture.entitledNativeChatActor();
      const turn = await completeTurnWithReply({
        actor,
        prompt: "Update the preview",
        assistantReplies: ["Updated the preview."],
      });
      const delayed = suggestFollowup(actor, turn.threadId, turn.userEventId);
      await started.promise;

      const next = {
        threadId: turn.threadId,
        prompt: "Move on to the deployment",
      };
      const newer =
        state === "completed"
          ? await completeTurnWithReply({
              actor,
              ...next,
              assistantReplies: ["Deployment succeeded."],
            })
          : null;
      if (newer) {
        await suggestFollowup(actor, newer.threadId, newer.userEventId);
      } else {
        await fixture.sendChatRun(actor, next);
      }
      gate.resolve(undefined);
      const late = await delayed;
      expect(late.body).toStrictEqual({
        userEventId: turn.userEventId,
        status: "ineligible",
        followup: null,
      });
      if (newer) {
        const replay = await suggestFollowup(
          actor,
          newer.threadId,
          newer.userEventId,
        );
        expect(replay.body).toStrictEqual({
          userEventId: newer.userEventId,
          status: "unavailable",
          followup: null,
        });
        expect(requests).toHaveLength(2);
      } else {
        expect(requests).toHaveLength(1);
      }
    },
  );
});
