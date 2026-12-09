import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";
import { mockSecretKmsApplicationEnvHttp } from "./helpers/secret-kms-http";

const context = testContext();
const fixture = createChatEventsFixture(context);

test(
  "chat-events-pi-codex-credentials-002 dispatches personal Luna while stored-secret decryption is unavailable",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockSecretKmsApplicationEnvHttp();
    const actor = fixture.bdd.user();
    const owner = publicRunOwner(context, actor);
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.chatCallbacks.disableVapid();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    await owner.run(async () => {
      await fixture.api.configureRunnerGroup();
      await fixture.api.grantProEntitlement(actor, { stripeTransport: "http" });
      await fixture.connectSubscriptionPiModel(actor);
      server.use(
        http.post("https://kms.us-west-2.amazonaws.com/", ({ request }) => {
          if (request.headers.get("x-amz-target") === "TrentService.Decrypt") {
            return HttpResponse.json(
              { __type: "InvalidCiphertextException" },
              {
                status: 400,
                headers: { "content-type": "application/x-amz-json-1.1" },
              },
            );
          }
        }),
      );
      const started = await fixture.sendChatRun(actor, {
        model: "gpt-6-luna",
        prompt: "Write a recap of the planning call",
      });
      const execution = await owner.executionInput(started.runId);
      expect(execution.cliAgentType).toBe("codex");
      expect(execution.environment).toMatchObject({
        OPENAI_MODEL: "gpt-6-luna",
      });
      expect(execution.runId).toBe(started.runId);
      expect(execution.prompt).toContain("Write a recap of the planning call");
      await expect(
        fixture.api.readThreadRunOutcome(
          actor,
          started.threadId,
          started.runId,
        ),
      ).resolves.toMatchObject({
        status: "running",
      });
    });
  },
);
