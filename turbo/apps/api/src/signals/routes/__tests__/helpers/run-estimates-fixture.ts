import { chatThreadEstimatesContract } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http } from "msw";

import type { TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { chatThreadEstimatesRoutes } from "../../chat-threads-estimates";
import type { ApiTestUser } from "./api-bdd";
import { createChatEventsFixture } from "./chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./feature-switches";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./openrouter";

export function createRunEstimatesFixture(context: TestContext) {
  const fixture = createChatEventsFixture(context);
  const estimates = setupApp({
    context,
    routes: chatThreadEstimatesRoutes,
  })(chatThreadEstimatesContract);

  /** OpenRouter boundary: answer estimate classifications, title everything else. */
  function mockClassifier(classification: unknown) {
    const prompts: string[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const parsed = openRouterTextRequest(await request.json());
        const system = parsed.messages
          .filter((message) => {
            return message.role === "system";
          })
          .map((message) => {
            return message.content;
          })
          .join("\n");
        if (!system.includes("Classify the deliverable")) {
          return openRouterTextResponse("Estimate Test Thread");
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
        return openRouterTextResponse(JSON.stringify(classification));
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

  return { fixture, mockClassifier, autoActor, enableEstimates, readEstimates };
}
