import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { captureAblyPublications } from "./helpers/ably-publications";
import { createRunEstimatesFixture } from "./helpers/run-estimates-fixture";

describe("chat thread run estimates", () => {
  const context = testContext();
  const { fixture, mockClassifier, autoActor, enableEstimates, readEstimates } =
    createRunEstimatesFixture(context);

  it(
    "chat-threads-estimates-001 estimates an Auto deck from the midpoint of the requested range for its owner only",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const prompts = mockClassifier({
        kind: "presentation",
        slidesMin: 10,
        slidesMax: 13,
        images: 1,
        researchComplexity: "high",
        productionComplexity: "medium",
      });
      const actor = await autoActor();
      await enableEstimates(actor);
      const publications = captureAblyPublications(context);

      const prompt =
        "对比三家光伏企业近三年的年报，写成 10-13 页 PPT，生成一张配图。";
      const run = await fixture.sendChatRun(actor, { prompt, model: null });

      expect(prompts).toStrictEqual([prompt]);
      expect(
        publications.filter(({ name }) => {
          return name.startsWith("chatThreadEstimatesChanged:");
        }),
      ).toStrictEqual([
        {
          channel: `user-org:${actor.userId}:${actor.orgId}:member`,
          name: `chatThreadEstimatesChanged:${run.threadId}`,
        },
      ]);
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
            estimatedSecondsLow: 192,
            estimatedSeconds: 240,
            estimatedSecondsHigh: 420,
            estimatedCredits: 179,
          },
        ],
      });

      const outsider = fixture.bdd.user({ orgId: actor.orgId });
      await accept(readEstimates(outsider, run.threadId, [run.runId]), [404]);
    },
  );

  it("chat-threads-estimates-008 uses eight slides when no count is supplied", async () => {
    mockClassifier({ kind: "presentation" });
    const actor = await autoActor();
    await enableEstimates(actor);
    const run = await fixture.sendChatRun(actor, {
      prompt: "Create a deck about solar power",
      model: null,
    });
    const read = await accept(
      readEstimates(actor, run.threadId, [run.runId]),
      [200],
    );
    expect(read.body.runs).toMatchObject([
      {
        pages: 8,
        estimatedSecondsLow: 128,
        estimatedSeconds: 160,
        estimatedSecondsHigh: 280,
        estimatedCredits: 76,
      },
    ]);
  });

  it.each([
    {
      classification: { kind: "image", count: 3 },
      imageModel: "google/gemini-nano-banana-2.1",
      prompt: "Draw three watercolor foxes",
      images: 3,
      estimatedSeconds: 450,
      estimatedCredits: 249,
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
      estimatedCredits: 59,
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
      imageModel: "openai/gpt-image-2.6-sunburst",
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
      imageModel: "google/gemini-nano-banana-3",
      prompt: "Write a handbook and generate one cover image",
      images: 1,
      estimatedSeconds: 360,
      estimatedCredits: 175,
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
    "chat-threads-estimates-002 hides a background estimate until its owner enables display",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockClassifier({ kind: "document" });
      const actor = await autoActor();

      const run = await fixture.sendChatRun(actor, {
        prompt: "Write a one-page memo",
        model: null,
      });

      const hidden = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(hidden.body).toStrictEqual({ runs: [] });
      const outsider = fixture.bdd.user({ orgId: actor.orgId });
      await accept(readEstimates(outsider, run.threadId, [run.runId]), [404]);

      await enableEstimates(actor);
      const visible = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(visible.body.runs).toMatchObject([
        { runId: run.runId, estimatedSeconds: 300, estimatedCredits: 100 },
      ]);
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
      const prompts = mockClassifier(classification);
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

    const revision = "Continue with 15 slides";
    const second = await fixture.sendChatRun(actor, {
      threadId: first.threadId,
      model: null,
      prompt: revision,
    });
    await fixture.cancelAndCompleteChatRun(actor, second.runId);
    const prompts = mockClassifier({ kind: "presentation", slidesMin: 15 });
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
});
