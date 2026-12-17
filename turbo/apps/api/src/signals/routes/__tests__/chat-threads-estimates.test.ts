import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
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
    await flushWaitUntilForTest();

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
