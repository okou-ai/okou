import { randomUUID } from "node:crypto";
import { chatThreadEstimatesContract } from "@okouai/api-contracts/contracts/chat-threads";
import { cronRunEstimatesContract } from "@okouai/api-contracts/contracts/cron";
import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronRunEstimatesRoutes } from "../cron-run-estimates";
import { chatThreadEstimatesRoutes } from "../chat-threads-estimates";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import {
  mockGoogleText,
  VERTEX_TEXT_URL,
  vertexTextRequest,
  vertexTextResponse,
} from "./helpers/google-text";

describe("chat thread run estimates", () => {
  const context = testContext();
  const fixture = createChatEventsFixture(context);
  const estimates = setupApp({
    context,
    routes: chatThreadEstimatesRoutes,
  })(chatThreadEstimatesContract);

  /** Vertex boundary: answer estimate classifications, title everything else. */
  function mockClassifier(classification: unknown) {
    mockGoogleText();
    const prompts: string[] = [];
    server.use(
      http.post(VERTEX_TEXT_URL, async ({ request }) => {
        const parsed = vertexTextRequest(await request.json(), request.url);
        const system = parsed.messages
          .filter((message) => {
            return message.role === "system";
          })
          .map((message) => {
            return message.content;
          })
          .join("\n");
        if (!system.includes("Classify the deliverable")) {
          return vertexTextResponse("Estimate Test Thread");
        }
        prompts.push(
          parsed.messages
            .filter((message) => {
              return message.role === "user";
            })
            .map((message) => {
              return message.content;
            })
            .join("\n"),
        );
        return vertexTextResponse(JSON.stringify(classification));
      }),
    );
    return prompts;
  }

  async function autoActor(): Promise<ApiTestUser> {
    const actor = fixture.bdd.user();
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    fixture.chatCallbacks.disableVapid();
    fixture.mockPiObjectStore();
    await fixture.api.configureRunnerGroup();
    await fixture.api.grantProEntitlement(actor, { stripeTransport: "http" });
    return actor;
  }

  async function enableEstimates(actor: ApiTestUser) {
    if (!actor.orgId) {
      throw new Error("Expected the actor's workspace");
    }
    await updateFeatureSwitchesForUser(
      context,
      { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
      { [FeatureSwitchKey.RunEstimate]: true },
    );
  }

  function readEstimates(
    actor: ApiTestUser,
    threadId: string,
    runIds: string[],
  ) {
    return estimates.read({
      headers: fixture.sessionHeaders(actor),
      params: { id: threadId },
      body: { runIds },
    });
  }

  it(
    "chat-threads-estimates-001 estimates an Auto deck from the midpoint of the requested range for its owner only",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const prompts = mockClassifier({
        kind: "presentation",
        slidesMin: 10,
        slidesMax: 13,
        images: 1,
      });
      const actor = await autoActor();
      await enableEstimates(actor);

      const prompt =
        "Make a 10-13 slide deck about rooftop solar and generate one illustration";
      const run = await fixture.sendChatRun(actor, { prompt, model: null });

      expect(prompts).toStrictEqual([prompt]);
      const owned = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(owned.body).toStrictEqual({
        runs: [
          {
            runId: run.runId,
            kind: "presentation",
            pages: 12,
            images: 1,
            estimatedSeconds: 540,
            estimatedCredits: 116,
          },
        ],
      });

      const outsider = fixture.bdd.user({ orgId: actor.orgId });
      await accept(readEstimates(outsider, run.threadId, [run.runId]), [404]);
    },
  );

  it.each([
    {
      classification: { kind: "image", count: 3 },
      imageModel: "google/nano-banana-2-lite",
      prompt: "Draw three watercolor foxes",
      images: 3,
      estimatedSeconds: 450,
      estimatedCredits: 141,
    },
    {
      classification: { kind: "image", count: 3 },
      imageModel: "fal-ai/nano-banana-2",
      prompt: "Draw three watercolor foxes",
      images: 3,
      estimatedSeconds: 450,
      estimatedCredits: 255,
    },
    {
      classification: { kind: "image" },
      imageModel: "gpt-image-2",
      prompt: "Draw a watercolor fox",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 226,
    },
    {
      classification: { kind: "image", imageShape: "non-square" },
      imageModel: "gpt-image-2",
      prompt: "Draw a 16:9 watercolor fox",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 416,
    },
    {
      classification: { kind: "image", imageQuality: "medium" },
      imageModel: "gpt-image-2",
      prompt: "Draw a medium quality watercolor fox",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 68,
    },
    {
      classification: {
        kind: "image",
        count: 3,
        imageQuality: "low",
        imageSize: "1024x1024",
      },
      imageModel: "gpt-image-2",
      prompt: "Draw three low quality 1024x1024 sketches",
      images: 3,
      estimatedSeconds: 450,
      estimatedCredits: 33,
    },
    {
      classification: { kind: "image" },
      imageModel: "google/gemini-nano-banana-3",
      prompt: "Draw a watercolor fox",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 93,
    },
    {
      classification: { kind: "image" },
      imageModel: "gpt-image-2.5-sunburst",
      prompt: "Draw a lighthouse",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 23,
    },
    {
      classification: {
        kind: "website",
        images: 1,
        imageQuality: "high",
        imageShape: "square",
      },
      imageModel: "gpt-image-2",
      prompt: "Build a website with a high quality square illustration",
      images: 1,
      estimatedSeconds: 540,
      estimatedCredits: 331,
    },
    {
      classification: {
        kind: "image",
        imageSize: "1536x1024",
        imageQuality: "high",
      },
      imageModel: "gpt-image-2",
      prompt: "Draw a watercolor fox in high quality at 1536x1024",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 416,
    },
    {
      classification: { kind: "image" },
      imageModel: "gpt-image-2.5-flare",
      prompt: "Draw a lighthouse",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 22,
    },
    {
      classification: { kind: "image", imageSize: "1536x1024" },
      imageModel: "fal-ai/flux-2-pro",
      prompt: "Draw a lighthouse at 1536x1024",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 60,
    },
    {
      classification: { kind: "website" },
      imageModel: "gpt-image-2",
      prompt: "Create a portfolio website",
      images: 0,
      estimatedSeconds: 480,
      estimatedCredits: 120,
    },
    {
      classification: { kind: "website", images: 3 },
      imageModel: "google/gemini-nano-banana-3",
      prompt: "Create a portfolio website and generate three images",
      images: 3,
      estimatedSeconds: 540,
      estimatedCredits: 345,
    },
    {
      classification: { kind: "document", images: 1 },
      imageModel: "google/nano-banana-2-lite",
      prompt: "Write a handbook and generate one cover image",
      images: 1,
      estimatedSeconds: 360,
      estimatedCredits: 142,
    },
    {
      classification: { kind: "report", images: 2 },
      imageModel: "ideogram/v4",
      prompt:
        "Research solar panels and generate two illustrations for the report",
      images: 2,
      estimatedSeconds: 480,
      estimatedCredits: 140,
    },
  ] as const)(
    "chat-threads-estimates-003 estimates time and credits with $imageModel for $prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({
      classification,
      imageModel,
      prompt,
      images,
      estimatedSeconds,
      estimatedCredits,
    }) => {
      mockClassifier(classification);
      const actor = await autoActor();
      await enableEstimates(actor);

      const run = await fixture.sendChatRun(actor, {
        prompt,
        model: null,
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: prompt },
            imageModelContextPart(imageModel),
          ],
        },
      });

      const read = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(read.body).toStrictEqual({
        runs: [
          {
            runId: run.runId,
            kind: classification.kind,
            pages: null,
            images,
            estimatedSeconds,
            estimatedCredits,
          },
        ],
      });
    },
  );

  it(
    "chat-threads-estimates-004 drops counts that do not belong to the kind or are out of range",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockClassifier({ kind: "document", slidesMin: 500, images: -2 });
      const actor = await autoActor();
      await enableEstimates(actor);

      const run = await fixture.sendChatRun(actor, {
        prompt: "Write a 500-page handbook",
        model: null,
      });

      const read = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(read.body).toStrictEqual({
        runs: [
          {
            runId: run.runId,
            kind: "document",
            pages: null,
            images: 0,
            estimatedSeconds: 300,
            estimatedCredits: 100,
          },
        ],
      });
    },
  );

  it(
    "chat-threads-estimates-002 records nothing while the switch is off",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const prompts = mockClassifier({ kind: "document" });
      const actor = await autoActor();

      const run = await fixture.sendChatRun(actor, {
        prompt: "Write a one-page memo",
        model: null,
      });

      expect(prompts).toStrictEqual([]);
      const read = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(read.body).toStrictEqual({ runs: [] });
    },
  );

  it.each([
    {
      followUp: "continue",
      classification: { kind: "image" },
      expected: [{ kind: "image", images: 1 }],
    },
    {
      followUp: "继续，改成三张",
      classification: { kind: "image", count: 3 },
      expected: [{ kind: "image", images: 3 }],
    },
    {
      followUp: "Why did it stop?",
      classification: { kind: "none" },
      expected: [],
    },
    {
      followUp: "Build a website instead",
      classification: { kind: "website" },
      expected: [{ kind: "website", images: 0 }],
    },
  ])(
    "chat-threads-estimates-006 separates the cancelled image request from the current request: $followUp",
    async ({ followUp, classification, expected }) => {
      const prompts = mockClassifier(classification);
      const actor = await autoActor();
      const original = await fixture.sendChatRun(actor, {
        model: null,
        prompt: "create a dog",
        userMessage: {
          version: 1,
          parts: [
            { type: "additional_info", text: "Create an image." },
            { type: "text", text: "create a dog" },
          ],
        },
      });
      const { sandboxHeaders } = await fixture.runExecution(original.runId);
      await fixture.cancelChatRun(actor, original.runId, sandboxHeaders);

      // The interrupted run need not have had an estimate of its own.
      await enableEstimates(actor);
      const next = await fixture.sendChatRun(actor, {
        threadId: original.threadId,
        model: null,
        prompt: followUp,
      });
      expect(prompts).toStrictEqual([
        JSON.stringify({
          incompleteRequests: ["Create an image.\n\ncreate a dog"],
          currentRequest: followUp,
        }),
      ]);
      const read = await accept(
        readEstimates(actor, next.threadId, [original.runId, next.runId]),
        [200],
      );
      expect(read.body.runs).toMatchObject(expected);
    },
  );

  it("chat-threads-estimates-007 keeps the latest changes ahead of long history and excludes assistant replies", async () => {
    const prompts = mockClassifier({ kind: "presentation", slidesMin: 15 });
    const actor = await autoActor();
    const brief = "Make a 10-slide deck about " + "solar energy ".repeat(400);
    const first = await fixture.sendChatRun(actor, {
      prompt: brief,
      model: null,
    });
    const { sandboxHeaders } = await fixture.runExecution(first.runId);
    await fixture.webhooks.requestAgentEvents(
      {
        runId: first.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: {
              content: [{ type: "text", text: "I suggest 20 slides." }],
            },
          },
        ],
      },
      sandboxHeaders,
      [200],
    );
    await fixture.failChatRun(first.runId, sandboxHeaders, "Interrupted");
    await flushWaitUntilForTest();

    const revision = "Continue with 15 slides";
    const second = await fixture.sendChatRun(actor, {
      threadId: first.threadId,
      model: null,
      prompt: revision,
    });
    await fixture.cancelAndCompleteChatRun(actor, second.runId);
    await enableEstimates(actor);
    const currentRequest = "Try again";
    const next = await fixture.sendChatRun(actor, {
      threadId: first.threadId,
      model: null,
      prompt: currentRequest,
    });
    expect(prompts).toStrictEqual([
      JSON.stringify({
        incompleteRequests: [
          brief.slice(0, 4000 - currentRequest.length - revision.length),
          revision,
        ],
        currentRequest,
      }),
    ]);
    const read = await accept(
      readEstimates(actor, next.threadId, [next.runId]),
      [200],
    );
    expect(read.body.runs).toMatchObject([
      { runId: next.runId, kind: "presentation", pages: 15 },
    ]);
  });

  it.each([
    { scenario: "uses an unmodified run", steer: false, samples: 1 },
    { scenario: "excludes a steered run", steer: true, samples: 0 },
  ])(
    "chat-threads-estimates-005 pairs completed usage once and $scenario for calibration",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({ steer, samples }) => {
      // Both scheduled operators scan eligible estimates across workspaces.
      const cron = (
        await setupApp({
          context,
          routes: cronRunEstimatesRoutes,
          isolatePg: true,
        })
      )(cronRunEstimatesContract);
      const headers = { authorization: `Bearer ${env("CRON_SECRET")}` };
      const invalid = { headers: { authorization: "Bearer wrong" } };
      await accept(cron.reconcile(invalid), [401]);
      await accept(cron.calibrate(invalid), [401]);

      const day = 24 * 60 * 60 * 1000;
      const midnight = (Math.floor(now() / day) + 1) * day;
      mockNow(midnight - 60_000);
      mockClassifier({ kind: "website", images: 3 });
      const actor = await autoActor();
      await enableEstimates(actor);
      const run = await fixture.sendChatRun(actor, {
        prompt: "Build a portfolio site and generate three images",
        model: null,
      });
      const initial = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(initial.body.runs).toMatchObject([
        { estimatedSeconds: 540, estimatedCredits: 156 },
      ]);
      const { execution, sandboxHeaders } = await fixture.runExecution(
        run.runId,
      );
      if (steer) {
        const eventId = randomUUID();
        await fixture.chat.requestSendEvent(
          actor,
          {
            threadId: run.threadId,
            prompt: "Also add a blog",
            clientEventId: eventId,
          },
          [201],
        );
        await flushWaitUntilForTest();
        const next = await fixture.api.nextSteerableInput(
          execution.sandboxToken,
          run.runId,
        );
        expect(next.input?.eventId).toBe(eventId);
        await fixture.api.declareSteeredInput(
          execution.sandboxToken,
          run.runId,
          eventId,
        );
      }
      await fixture.webhooks.requestAgentUsageEvent(
        {
          runId: run.runId,
          events: [
            {
              idempotencyKey: randomUUID(),
              kind: "model",
              provider: "gpt-6-astra",
              category: "tokens.output",
              quantity: 10_000,
            },
            {
              idempotencyKey: randomUUID(),
              kind: "image",
              provider: "google/nano-banana-2-lite",
              category: "output_image",
              quantity: 2,
            },
          ],
        },
        sandboxHeaders,
        [200],
      );
      expect(
        (await accept(cron.reconcile({ headers }), [200])).body.reconciled,
      ).toBe(0);
      mockNow(midnight);
      await fixture.completeChatRunOk(run.runId, sandboxHeaders, {
        cliAgentType: "pi",
        cliAgentSessionId: execution.piSessionId,
      });
      await flushWaitUntilForTest();
      expect(
        (await accept(cron.reconcile({ headers }), [200])).body.reconciled,
      ).toBe(1);
      expect(
        (await accept(cron.reconcile({ headers }), [200])).body.reconciled,
      ).toBe(0);

      // The first instant of the oldest complete UTC day is still in scope.
      mockNow(midnight + 28 * day + 17 * 60_000);
      expect(
        (await accept(cron.calibrate({ headers }), [200])).body,
      ).toStrictEqual({
        success: true,
        samples,
        updatedKinds: [],
        deletedOutcomes: 0,
      });

      // Even excluded runs expire, and a retry must not delete a second time.
      mockNow(now() + day);
      expect(
        (await accept(cron.calibrate({ headers }), [200])).body,
      ).toStrictEqual({
        success: true,
        samples: 0,
        updatedKinds: [],
        deletedOutcomes: 1,
      });
      expect(
        (await accept(cron.calibrate({ headers }), [200])).body.deletedOutcomes,
      ).toBe(0);
      const after = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(after.body).toStrictEqual(initial.body);
    },
  );
});
