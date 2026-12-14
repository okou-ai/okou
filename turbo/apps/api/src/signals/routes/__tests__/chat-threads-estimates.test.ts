import { chatThreadEstimatesContract } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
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
    await fixture.api.grantProEntitlement(actor);
    return actor;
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
      if (!actor.orgId) {
        throw new Error("Expected the actor's workspace");
      }
      await updateFeatureSwitchesForUser(
        context,
        { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
        { [FeatureSwitchKey.RunEstimate]: true },
      );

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
            estimatedCredits: 204,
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
      prompt: "Draw three watercolor foxes",
      images: 3,
      estimatedSeconds: 450,
      estimatedCredits: 315,
    },
    {
      classification: { kind: "image" },
      prompt: "Draw a watercolor fox",
      images: 1,
      estimatedSeconds: 150,
      estimatedCredits: 115,
    },
    {
      classification: { kind: "website" },
      prompt: "Create a portfolio website",
      images: 0,
      estimatedSeconds: 480,
      estimatedCredits: 120,
    },
    {
      classification: { kind: "website", images: 3 },
      prompt: "Create a portfolio website and generate three images",
      images: 3,
      estimatedSeconds: 540,
      estimatedCredits: 420,
    },
    {
      classification: { kind: "document", images: 1 },
      prompt: "Write a handbook and generate one cover image",
      images: 1,
      estimatedSeconds: 360,
      estimatedCredits: 200,
    },
    {
      classification: { kind: "report", images: 2 },
      prompt:
        "Research solar panels and generate two illustrations for the report",
      images: 2,
      estimatedSeconds: 480,
      estimatedCredits: 310,
    },
  ])(
    "chat-threads-estimates-003 estimates time and credits for $prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({
      classification,
      prompt,
      images,
      estimatedSeconds,
      estimatedCredits,
    }) => {
      mockClassifier(classification);
      const actor = await autoActor();
      if (!actor.orgId) {
        throw new Error("Expected the actor's workspace");
      }
      await updateFeatureSwitchesForUser(
        context,
        { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
        { [FeatureSwitchKey.RunEstimate]: true },
      );

      const run = await fixture.sendChatRun(actor, {
        prompt,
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
      if (!actor.orgId) {
        throw new Error("Expected the actor's workspace");
      }
      await updateFeatureSwitchesForUser(
        context,
        { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
        { [FeatureSwitchKey.RunEstimate]: true },
      );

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
});
