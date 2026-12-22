import { randomUUID } from "node:crypto";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { runsCancelContract } from "@okouai/api-contracts/contracts/run-routes";
import { webhookCompleteContract } from "@okouai/api-contracts/contracts/webhooks";
import { describe, expect, it, onTestFinished } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { chatEventsRoutes } from "../chat-events";
import { runsCancelRoutes } from "../runs-cancel";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";

const NATIVE_CLAUDE_MODEL = "claude-fable-5-1";

describe("Runner runtime operations", () => {
  const context = testContext();
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const routeMocks = createRouteMocks(context);

  const chatEventsApi = setupAppWithRoutes({
    context,
    routes: chatEventsRoutes,
  })(chatEventsContract);
  const runsCancelApi = setupAppWithRoutes({
    context,
    routes: runsCancelRoutes,
  })(runsCancelContract);
  const webhookCompleteApi = setupAppWithRoutes({
    context,
    routes: webhooksAgentCompleteRoutes,
  })(webhookCompleteContract);

  function sessionHeadersFor(actor: ApiTestUser) {
    routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
    return { authorization: "Bearer clerk-session" };
  }

  function registerRunCleanup(
    actor: ApiTestUser,
    runId: string,
    sandboxToken: string,
  ): void {
    onTestFinished(async () => {
      useSecretKmsProbe();
      context.mocks.ably.publish.mockResolvedValue(undefined);
      await accept(
        runsCancelApi.cancel({
          headers: sessionHeadersFor(actor),
          params: { id: runId },
        }),
        [200, 400, 404],
      );
      await accept(
        webhookCompleteApi.complete({
          headers: { authorization: `Bearer ${sandboxToken}` },
          body: {
            runId,
            exitCode: 137,
            error: "Run cancelled by test cleanup",
          },
        }),
        [200, 400, 404],
      );
      await flushApiTasksForTest();
    });
  }

  describe("Runner environment ownership", () => {
    it(
      "runner-environment-ownership-001 separates trusted platform environment from untrusted entries",
      { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
      async () => {
        const actor = bdd.user({ orgRole: "org:admin" });
        bdd.acceptStorageWrites();
        runs.acceptStorageDownloads();

        const [runnerGroup] = await Promise.all([
          runs.configureRunnerGroup(),
          runs.grantProEntitlement(actor),
        ]);
        await runs.ensurePersonalSubscriptionModel(actor, {
          model: NATIVE_CLAUDE_MODEL,
        });

        const sent = await accept(
          chatEventsApi.send({
            headers: sessionHeadersFor(actor),
            body: {
              prompt: "Inspect separated platform and Agent environments",
              clientEventId: randomUUID(),
              model: NATIVE_CLAUDE_MODEL,
              hasTextContent: true,
              userMessage: {
                version: 1,
                parts: [
                  {
                    type: "text",
                    text: "Inspect separated platform and Agent environments",
                  },
                ],
              },
            },
          }),
          [201],
        );
        const execution = await runs.nextReceivedExecution(runnerGroup);
        registerRunCleanup(actor, execution.runId, execution.sandboxToken);

        const issuedToken = execution.platformEnvironment.OKOU_TOKEN;
        expect(issuedToken).toBeTruthy();
        expect(execution.platformEnvironment.OKOU_CHAT_THREAD_ID).toBe(
          sent.body.threadId,
        );

        const agentEnvKeys = Object.keys(execution.environment ?? {});
        for (const platformKey of Object.keys(execution.platformEnvironment)) {
          expect(agentEnvKeys).not.toContain(platformKey);
        }
        expect(
          agentEnvKeys.filter((key) => {
            return key.startsWith("OKOU_");
          }),
        ).toStrictEqual([]);

        const cancelled = await accept(
          runsCancelApi.cancel({
            headers: sessionHeadersFor(actor),
            params: { id: execution.runId },
          }),
          [200],
        );
        expect(cancelled.status).toBe(200);
      },
    );
  });
});
