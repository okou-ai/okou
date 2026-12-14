import { randomUUID } from "node:crypto";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { runsCancelContract } from "@okouai/api-contracts/contracts/run-routes";
import {
  webhookCompleteContract,
  webhookTelemetryContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it, onTestFinished } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatEventsRoutes } from "../chat-events";
import { featureSwitchesRoutes } from "../feature-switches";
import { runsCancelRoutes } from "../runs-cancel";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createAuthDeviceApiActions } from "./helpers/api-bdd-auth-device";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";

const NATIVE_CLAUDE_MODEL = "claude-fable-5-1";

describe("Runner runtime operations", () => {
  const context = testContext();
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const authDevice = createAuthDeviceApiActions(context);
  const routeMocks = createRouteMocks(context);

  const chatEventsApi = setupAppWithRoutes({
    context,
    routes: chatEventsRoutes,
  })(chatEventsContract);
  const featureSwitchesApi = setupAppWithRoutes({
    context,
    routes: featureSwitchesRoutes,
  })(featureSwitchesContract);
  const runsCancelApi = setupAppWithRoutes({
    context,
    routes: runsCancelRoutes,
  })(runsCancelContract);
  const webhookCompleteApi = setupAppWithRoutes({
    context,
    routes: webhooksAgentCompleteRoutes,
  })(webhookCompleteContract);
  const webhookTelemetryApi = setupAppWithRoutes({
    context,
    routes: webhooksAgentHealthUsageTelemetryRoutes,
  })(webhookTelemetryContract);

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
      await flushWaitUntilForTest();
    });
  }

  describe("Runner sandbox operations without a Run", () => {
    it("runner-home-operations-001 accepts runless GC from official runner and rejects CLI PAT", async () => {
      const user = bdd.user();
      const device = await authDevice.startCliDevice();
      const approved = await authDevice.requestCliApproval(
        user,
        { device_code: device.device_code },
        [200],
      );
      expect(approved.status).toBe(200);

      const exchanged = await authDevice.requestCliToken(
        device.device_code,
        [200],
      );
      if (!("access_token" in exchanged.body)) {
        throw new Error("Expected CLI OAuth access token");
      }
      const cliAuthHeaders = {
        authorization: `Bearer ${exchanged.body.access_token}`,
      };
      const officialRunnerHeaders = {
        authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
      };
      const operationTime = nowDate().toISOString();

      const officialRunlessGc = await accept(
        webhookTelemetryApi.send({
          headers: officialRunnerHeaders,
          body: {
            runnerHostname: "runner-official-home-gc.okou.app",
            runnerVersion: "1.0.0",
            sandboxOperations: [
              {
                ts: operationTime,
                action_type: "runner_home_image_removal",
                duration_ms: 18,
                success: true,
                outcome: "removed",
                reason: "gc",
              },
            ],
          },
        }),
        [200],
      );
      expect(officialRunlessGc.body).toStrictEqual({ success: true });

      const [patRunlessGc, patWithRunIdGc] = await Promise.all([
        accept(
          webhookTelemetryApi.send({
            headers: cliAuthHeaders,
            body: {
              runnerHostname: "runner-user-home-gc.okou.app",
              runnerVersion: "1.0.0",
              sandboxOperations: [
                {
                  ts: operationTime,
                  action_type: "runner_home_image_removal",
                  duration_ms: 18,
                  success: true,
                  outcome: "removed",
                  reason: "gc",
                },
              ],
            },
          }),
          [401],
        ),
        accept(
          webhookTelemetryApi.send({
            headers: cliAuthHeaders,
            body: {
              runnerHostname: "runner-user-home-gc.okou.app",
              runnerVersion: "1.0.0",
              sandboxOperations: [
                {
                  ts: operationTime,
                  action_type: "runner_home_image_removal",
                  duration_ms: 18,
                  success: true,
                  outcome: "removed",
                  reason: "gc",
                  run_id: randomUUID(),
                },
              ],
            },
          }),
          [401],
        ),
      ]);
      expect(patRunlessGc.body.error.code).toBe("UNAUTHORIZED");
      expect(patWithRunIdGc.body.error.code).toBe("UNAUTHORIZED");
    });
  });

  describe("Runner environment ownership", () => {
    it(
      "runner-environment-ownership-001 separates trusted platform environment from untrusted entries",
      { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
      async () => {
        const actor = bdd.user({ orgRole: "org:admin" });
        bdd.acceptStorageWrites();
        runs.acceptStorageDownloads();

        await accept(
          featureSwitchesApi.update({
            headers: sessionHeadersFor(actor),
            body: { switches: { [FeatureSwitchKey.OkouDebug]: true } },
          }),
          [200],
        );
        const capturedRunContextSnapshots: Record<string, unknown>[] = [];
        context.mocks.axiom.ingest.mockImplementation(
          (dataset: unknown, events: unknown) => {
            if (
              typeof dataset === "string" &&
              dataset.includes("run-context") &&
              Array.isArray(events)
            ) {
              for (const event of events) {
                if (typeof event === "object" && event !== null) {
                  capturedRunContextSnapshots.push(
                    event as Record<string, unknown>,
                  );
                }
              }
            }
            return true;
          },
        );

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

        const snapshot = capturedRunContextSnapshots.find((entry) => {
          return entry.runId === execution.runId;
        });
        expect(snapshot).toBeDefined();
        expect(JSON.stringify(snapshot)).not.toContain(issuedToken);
        expect(snapshot?.environmentEntries).toStrictEqual(
          expect.arrayContaining([
            { name: "OKOU_TOKEN", value: "***" },
            { name: "OKOU_CHAT_THREAD_ID", value: sent.body.threadId },
          ]),
        );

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
