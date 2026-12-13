import { randomUUID } from "node:crypto";
import { HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { createDeferredPromise } from "../../utils";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";

describe("Runner run lookup ownership", () => {
  const context = testContext();

  it(
    "runners-run-lookups-001 requires official runner auth for runtime synchronization and reports terminal runs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const bdd = createBddApi(context);
      const runs = createRunsApi(context);
      const owner = bdd.user();
      const foreignMember = bdd.user({
        orgId: owner.orgId,
        orgRole: "org:member",
      });
      const dispatchArrived = createDeferredPromise<string>(context.signal);
      const releaseDispatch = createDeferredPromise<void>(context.signal);
      let dispatchReleased = false;
      const release = () => {
        if (!dispatchReleased) {
          dispatchReleased = true;
          releaseDispatch.resolve();
        }
      };
      onTestFinished(release);

      const runOwner = publicRunOwner(context, owner);
      fixture.chatCallbacks.acceptChatObjectStorage();
      fixture.api.acceptStorageDownloads();
      fixture.api.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();

      const runnerIdentity = {
        runnerId: randomUUID(),
        heartbeatGeneration: 1,
      };
      await fixture.api.configureRunnerGroup({
        runnerIdentity,
        reply: async (envelope) => {
          dispatchArrived.resolve(envelope.executionContext.runId);
          await releaseDispatch.promise;
          return HttpResponse.json({
            ...runnerIdentity,
            runId: envelope.executionContext.runId,
            disposition: "accepted",
          });
        },
      });

      await runOwner.run(async () => {
        await bdd.bootstrapLimitedFreeOnboarding(owner);
        await fixture.api.ensurePersonalSubscriptionModel(owner);
      });

      const ownerCli = await runOwner.run(() => {
        return fixture.api.createCliToken(owner);
      });
      const foreignCli = await runOwner.run(() => {
        return fixture.api.createCliToken(foreignMember);
      });
      const officialRunnerAuth = `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`;

      const prompt = "Verify runtime synchronization ownership";
      const missingConnectorSlug = "missing-builtin-connector";
      const syncBody = {
        targets: [
          {
            kind: "builtin" as const,
            connectorSlug: missingConnectorSlug,
          },
        ],
      };

      const sent = await runOwner.run(() => {
        return fixture.chat.requestSendEvent(
          owner,
          {
            prompt,
            clientEventId: randomUUID(),
          },
          [201],
        );
      });
      expect(sent.status).toBe(201);
      if (sent.status !== 201) {
        throw new Error("Expected 201 for thread send");
      }

      const runId = await dispatchArrived.promise;

      const [ownerBeforeDispatch, foreignBeforeDispatch] = await Promise.all([
        runs.requestSyncConnectorRuntimeAs(
          `Bearer ${ownerCli.token}`,
          runId,
          syncBody,
          [401],
        ),
        runs.requestSyncConnectorRuntimeAs(
          `Bearer ${foreignCli.token}`,
          runId,
          syncBody,
          [401],
        ),
      ]);
      expect(ownerBeforeDispatch.body.error.code).toBe("UNAUTHORIZED");
      expect(foreignBeforeDispatch.body.error.code).toBe("UNAUTHORIZED");

      release();

      const execution = await runOwner.executionInput(runId);
      const sandboxHeaders = {
        authorization: `Bearer ${execution.sandboxToken}`,
      };
      expect(execution.prompt).toBe(prompt);
      expect(execution.isFirstRun).toBeTruthy();
      expect(execution.cliAgentType).toBe("claude-code");

      const [ownerDuringExecution, foreignDuringExecution] = await Promise.all([
        runs.requestSyncConnectorRuntimeAs(
          `Bearer ${ownerCli.token}`,
          runId,
          syncBody,
          [401],
        ),
        runs.requestSyncConnectorRuntimeAs(
          `Bearer ${foreignCli.token}`,
          runId,
          syncBody,
          [401],
        ),
      ]);
      expect(ownerDuringExecution.body.error.code).toBe("UNAUTHORIZED");
      expect(foreignDuringExecution.body.error.code).toBe("UNAUTHORIZED");

      const officialDuringExecution = await runs.requestSyncConnectorRuntimeAs(
        officialRunnerAuth,
        runId,
        syncBody,
        [200],
      );
      expect(officialDuringExecution.body.results).toStrictEqual([
        {
          target: {
            kind: "builtin",
            connectorSlug: missingConnectorSlug,
          },
          state: "absent",
          reason: "connector-unavailable",
        },
      ]);

      await runOwner.run(() => {
        return fixture.completeChatRunOk(runId, sandboxHeaders, {
          cliAgentType: "claude-code",
        });
      });
      await expect(
        fixture.api.readThreadRunOutcome(owner, sent.body.threadId, runId),
      ).resolves.toMatchObject({
        status: "completed",
      });

      const [ownerAfterCompletion, foreignAfterCompletion] = await Promise.all([
        runs.requestSyncConnectorRuntimeAs(
          `Bearer ${ownerCli.token}`,
          runId,
          syncBody,
          [401],
        ),
        runs.requestSyncConnectorRuntimeAs(
          `Bearer ${foreignCli.token}`,
          runId,
          syncBody,
          [401],
        ),
      ]);
      expect(ownerAfterCompletion.body.error.code).toBe("UNAUTHORIZED");
      expect(foreignAfterCompletion.body.error.code).toBe("UNAUTHORIZED");

      const officialAfterCompletion = await runs.requestSyncConnectorRuntimeAs(
        officialRunnerAuth,
        runId,
        syncBody,
        [409],
      );
      expect(officialAfterCompletion.body.error.code).toBe("RUN_TERMINAL");
    },
  );
});
