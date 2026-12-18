import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { builtInGenerationContract } from "@okouai/api-contracts/contracts/built-in-generation";
import {
  chatSearchContract,
  chatThreadSnapshotArchiveSchema,
  chatThreadMetadataContract,
  chatThreadUsageContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import {
  cronBrowserReconcileContract,
  cronCheckMailBouncesContract,
  cronCleanupSandboxesContract,
  cronCompactChatThreadSnapshotsContract,
  cronCompactUsageEventsContract,
  cronConnectorCatalogContract,
  cronProcessUsageEventsContract,
  cronProactiveContract,
  cronProjectChatEventSearchContract,
  cronPruneMemoryVersionsContract,
  cronReconcileBillingEntitlementsContract,
  cronReconcileImageGenerationsContract,
  cronRefreshCodexTokensContract,
  cronRunEstimatesContract,
  cronSnapshotChatEventsContract,
} from "@okouai/api-contracts/contracts/cron";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { imageIoGenerateContract } from "@okouai/api-contracts/contracts/image-io-generate";
import { MCP_ELICITATION_MAX_INVOCATION_BYTES } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import { mailDraftChangedEvent } from "@okouai/api-contracts/contracts/realtime";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import {
  runnersBuiltinFirewallCatalogContract,
  runnersConnectorRuntimeSyncContract,
} from "@okouai/api-contracts/contracts/runners";
import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import {
  runWebhookContract,
  webhookClerkContract,
  webhookCompleteContract,
  webhookEventsContract,
  webhookSessionOutputContract,
} from "@okouai/api-contracts/contracts/webhooks";
import {
  MCP_ELICITATION_MAX_MESSAGE_LENGTH,
  parseElicitationActionUrlParts,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import {
  AUTO_RUN_PROVIDER,
  PROACTIVE_USAGE_PRICING_PROVIDER,
} from "@okouai/core/auto-run-model";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { escapeUTF8 } from "entities";
import { DomUtils, parseDocument } from "htmlparser2";
import { HttpResponse, http } from "msw";
import { createHash, randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import {
  beforeEach,
  describe,
  expect,
  it,
  onTestFinished,
  type TestContext,
  vi,
} from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { MODEL_PROVIDER_TYPES } from "../../../lib/model-provider-config";
import {
  clearMockNow,
  mockNow,
  now,
  withMockNowForTest,
} from "../../../lib/time";
import { server } from "../../../mocks/server";
import { API_TEST_CONNECTOR_CATALOG } from "../../../test-fixtures/connector-catalog";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise, joinAll } from "../../utils";
import { auditEventsRoutes } from "../audit-events";
import { billingStatusRoutes } from "../billing-status";
import { builtInGenerationRoutes } from "../built-in-generation";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadUsageRoutes } from "../chat-threads-usage";
import { connectorCatalogRoutes } from "../connector-catalog";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { builtinConnectorsRoutes } from "../connectors";
import { cronBrowserReconcileRoutes } from "../cron-browser-reconcile";
import { cronCheckMailBouncesRoutes } from "../cron-check-mail-bounces";
import { cronCleanupSandboxesRoutes } from "../cron-cleanup-sandboxes";
import { cronCompactChatThreadSnapshotsRoutes } from "../cron-compact-chat-thread-snapshots";
import { cronCompactUsageEventsRoutes } from "../cron-compact-usage-events";
import { cronConnectorCatalogRoutes } from "../cron-connector-catalog";
import { cronProcessUsageEventsRoutes } from "../cron-process-usage-events";
import { cronProactiveRoutes } from "../cron-proactive";
import { cronProjectChatEventSearchRoutes } from "../cron-project-chat-event-search";
import { cronPruneMemoryVersionsRoutes } from "../cron-prune-memory-versions";
import { cronReconcileBillingEntitlementsRoutes } from "../cron-reconcile-billing-entitlements";
import { cronReconcileImageGenerationsRoutes } from "../cron-reconcile-image-generations";
import { cronRunEstimatesRoutes } from "../cron-run-estimates";
import { cronSnapshotChatEventsRoutes } from "../cron-snapshot-chat-events";
import { feedRoutes } from "../feed";
import { imageIoGenerateRoutes } from "../image-io-generate";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { orgReadRoutes } from "../org-read";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { runnersRoutes } from "../runners";
import { usageRecordRoutes } from "../usage-record";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksAgentEventsRoutes } from "../webhooks-agent-events";
import { webhooksAgentSessionOutputRoutes } from "../webhooks-agent-session-output";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { captureAblyBatchPublications } from "./helpers/ably-publications";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  manualHttpCustomConnectorCreateBody,
  mockGmailConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { storageTextFile } from "./helpers/api-bdd-storage-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { MINUTE, START } from "./helpers/browser-fixture";
import { createBrowserInvalidationFixture } from "./helpers/browser-invalidation-fixture";
import { createCatalogPublicationFixture } from "./helpers/catalog-publication-fixture";
import { createChatEventSnapshotFixture } from "./helpers/chat-event-snapshot-fixture";
import {
  createChatEventsFixture,
  executionEnvironment,
} from "./helpers/chat-events-fixture";
import { createCodexRefreshFixture } from "./helpers/codex-refresh-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import { createImageResponseFixture } from "./helpers/image-response-fixture";
import {
  createMorningBriefFixture,
  type Member,
} from "./helpers/morning-brief-fixture";
import {
  OPENAI_RESPONSES_URL,
  mockOpenAiImageResponses,
} from "./helpers/openai-image-responses";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createPublicRunnerMemory } from "./helpers/public-runner-memory";
import { countPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import { createRunCompletionFixture } from "./helpers/run-completion-fixture";
import { createRunEstimatesFixture } from "./helpers/run-estimates-fixture";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
import {
  decodeSandboxClaims,
  sandboxBillingClaimsSchema,
} from "./helpers/sandbox-billing-claims";
import {
  createInvoiceGrantFixture,
  ends,
  grantInvoice,
  proPrice,
  teamPrice,
} from "./helpers/stripe-invoice-grants";
import { createThreadSharingFixture } from "./helpers/thread-sharing-fixture";
import { createUsageCompactionFixture } from "./helpers/usage-compaction-fixture";
import { workspaceCatalog } from "./helpers/workspace-catalog";
import { createWorkspaceToolsFixture } from "./helpers/workspace-tools";

// Count collected tests so each parameter row uses one slot.
function enforceGlobalCaseLimit({ task }: TestContext) {
  const tasks = [...task.file.tasks];
  let cases = 0;
  for (const entry of tasks) {
    if (entry.type === "suite") {
      tasks.push(...entry.tasks);
    } else {
      cases += 1;
    }
  }
  if (cases > 30) {
    throw new Error(
      `global-cron-effect.test.ts has ${cases} cases (maximum 30). Revisit resource isolation and assert only case-owned effects in the feature suites.`,
    );
  }
}

beforeEach(enforceGlobalCaseLimit);

describe("usage compaction", () => {
  const context = testContext();
  const { callbacks, session } = createUsageCompactionFixture(context);

  it(
    "compacts hot usage events by thread hour, preserves usage records, and omits per-turn details after compaction",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      onTestFinished(() => {
        clearMockNow();
      });
      // Compaction deletes expired rows across every tenant.
      const compactApi = (
        await setupApp({
          context,
          routes: cronCompactUsageEventsRoutes,
          isolatePg: true,
        })
      )(cronCompactUsageEventsContract);
      const startAt = Date.parse("2026-11-10T10:15:00Z");
      mockNow(startAt);

      const owner = await publicChatActor(context, {
        stripeTransport: "http",
        clockTime: now,
      });
      const turn1 = await owner.sendChatRun(owner.actor, {
        prompt: "First turn in thread A",
        model: null,
      });
      const exec1 = await owner.executionInput(turn1.runId);

      const usageApi = setupApp({ context, routes: chatThreadUsageRoutes })(
        chatThreadUsageContract,
      );
      const telemetryApi = setupApp({
        context,
        routes: webhooksAgentHealthUsageTelemetryRoutes,
      })(runWebhookContract);
      const usageRecordApi = setupApp({ context, routes: usageRecordRoutes })(
        usageRecordContract,
      );

      const reportModelOutput = (
        runId: string,
        sandboxToken: string,
        quantity: number,
      ) => {
        return accept(
          telemetryApi.usageEvent({
            headers: { authorization: `Bearer ${sandboxToken}` },
            body: {
              runId,
              events: [
                {
                  kind: "model",
                  provider: "gpt-6-astra",
                  category: "tokens.output",
                  quantity,
                  idempotencyKey: randomUUID(),
                },
              ],
            },
          }),
          [200],
        );
      };

      const finishRun = (runId: string, sandboxToken: string) => {
        return callbacks.requestAgentComplete(
          {
            runId,
            exitCode: 0,
            completion: {},
          },
          { authorization: `Bearer ${sandboxToken}` },
          [200],
        );
      };

      await reportModelOutput(turn1.runId, exec1.sandboxToken, 10_000);
      await reportModelOutput(turn1.runId, exec1.sandboxToken, 20_000);
      await finishRun(turn1.runId, exec1.sandboxToken);
      await flushWaitUntilForTest();

      // Verify per-turn hot usage before compaction
      const hotUsage = await accept(
        usageApi.read({
          headers: session(owner.actor),
          params: { id: turn1.threadId },
          body: { chatEventIds: [turn1.runId] },
        }),
        [200],
      );
      expect(hotUsage.body.runs).toStrictEqual([
        {
          runId: turn1.runId,
          usage: expect.objectContaining({
            totalCredits: 30,
          }),
        },
      ]);

      // Advance clock past the 4-day hot compaction window and compact
      mockNow(startAt + 5 * 24 * 60 * 60 * 1000);
      const compacted = await accept(
        compactApi.compact({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      expect(compacted.body.rawRowsDeleted).toBeGreaterThanOrEqual(2);
      expect(compacted.body.hourlyRowsInserted).toBeGreaterThanOrEqual(1);
      expect(compacted.body.hourlyRowsInserted).toBeLessThan(
        compacted.body.rawRowsDeleted,
      );

      // Settings -> Usage Records still reports the compacted thread row
      const recordAfter = await accept(
        usageRecordApi.get({
          headers: session(owner.actor),
          query: { range: "7d", tz: "UTC" },
        }),
        [200],
      );
      expect(recordAfter.body.totalCredits).toBe(30);
      expect(recordAfter.body.rows).toStrictEqual([
        expect.objectContaining({
          threadId: turn1.threadId,
          tokens: 30_000,
          credits: 30,
        }),
      ]);

      // Compacted (>4d) turns no longer return per-turn in-thread breakdowns
      const compactedThreadUsage = await accept(
        usageApi.read({
          headers: session(owner.actor),
          params: { id: turn1.threadId },
          body: { chatEventIds: [turn1.runId] },
        }),
        [200],
      );
      expect(compactedThreadUsage.body.runs).toStrictEqual([]);
    },
  );

  it(
    "keeps unpriced usage inside the compaction window and deletes it after the window",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      onTestFinished(() => {
        clearMockNow();
      });
      // Compaction deletes expired rows across every tenant.
      const compactApi = (
        await setupApp({
          context,
          routes: cronCompactUsageEventsRoutes,
          isolatePg: true,
        })
      )(cronCompactUsageEventsContract);
      const usageApi = setupApp({ context, routes: chatThreadUsageRoutes })(
        chatThreadUsageContract,
      );
      const telemetryApi = setupApp({
        context,
        routes: webhooksAgentHealthUsageTelemetryRoutes,
      })(runWebhookContract);

      const settleUnpricedTurn = async (prompt: string) => {
        const owner = await publicChatActor(context, {
          stripeTransport: "http",
          clockTime: now,
        });
        const turn = await owner.sendChatRun(owner.actor, {
          prompt,
          model: null,
        });
        const execution = await owner.executionInput(turn.runId);
        await accept(
          telemetryApi.usageEvent({
            headers: { authorization: `Bearer ${execution.sandboxToken}` },
            body: {
              runId: turn.runId,
              events: [
                {
                  kind: "connector",
                  provider: "fixture-unpriced-connector",
                  category: "invocation",
                  quantity: 1,
                  idempotencyKey: randomUUID(),
                },
              ],
            },
          }),
          [200],
        );
        await callbacks.requestAgentComplete(
          {
            runId: turn.runId,
            exitCode: 0,
            completion: {},
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
        await flushWaitUntilForTest();
        return { ...turn, actor: owner.actor };
      };
      const readTurnUsage = async (turn: {
        readonly actor: ApiTestUser;
        readonly threadId: string;
        readonly runId: string;
      }) => {
        const read = await accept(
          usageApi.read({
            headers: session(turn.actor),
            params: { id: turn.threadId },
            body: { chatEventIds: [turn.runId] },
          }),
          [200],
        );
        return read.body.runs;
      };
      const unpricedUsage = (runId: string) => {
        return [
          {
            runId,
            usage: expect.objectContaining({
              totalCredits: 0,
              breakdown: [
                expect.objectContaining({ kind: "connector", credits: 0 }),
              ],
            }),
          },
        ];
      };

      // Settle this turn ten days before the database clock, past the window.
      mockNow(now() - 10 * 24 * 60 * 60 * 1000);
      const expired = await settleUnpricedTurn(
        "Unpriced usage past the window",
      );
      clearMockNow();
      const recent = await settleUnpricedTurn(
        "Unpriced usage inside the window",
      );
      await expect(readTurnUsage(expired)).resolves.toStrictEqual(
        unpricedUsage(expired.runId),
      );
      await expect(readTurnUsage(recent)).resolves.toStrictEqual(
        unpricedUsage(recent.runId),
      );

      const compacted = await accept(
        compactApi.compact({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      // The held-row signal still reports the error row it removes.
      expect(compacted.body).toMatchObject({
        billingErrorHeldRows: 1,
        billingErrorRowsDeleted: 1,
      });

      await expect(readTurnUsage(expired)).resolves.toStrictEqual([]);
      await expect(readTurnUsage(recent)).resolves.toStrictEqual(
        unpricedUsage(recent.runId),
      );
    },
  );
});

describe("chat event snapshots", () => {
  const context = testContext();
  const { bdd, chat, headers, events, sendAuto, coldStartRows } =
    createChatEventSnapshotFixture(context);
  it("ignores a cross-thread replay until the thread has an event to snapshot", async () => {
    const operator = await setupApp({
      context,
      routes: [
        ...cronProjectChatEventSearchRoutes,
        ...cronSnapshotChatEventsRoutes,
      ],
      isolatePg: true,
    });
    const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
    const archive = async () => {
      await accept(
        operator(cronProjectChatEventSearchContract).project({
          headers: cronHeaders,
        }),
        [200],
      );
      const result = await accept(
        operator(cronSnapshotChatEventsContract).snapshot({
          headers: cronHeaders,
        }),
        [200],
      );
      return result.body;
    };

    bdd.acceptStorageWrites();
    const owner = bdd.user();
    const input = {
      prompt: "First message",
      clientEventId: randomUUID(),
      model: null,
    };
    await sendAuto(owner, input);
    const { id: threadId } = await chat.createThread(owner, { model: null });
    await sendAuto(owner, { ...input, threadId });
    await flushWaitUntilForTest();

    await expect(archive()).resolves.toMatchObject({
      snapshots: 1,
      skippedFailedHeads: 0,
    });
    await expect(archive()).resolves.toMatchObject({ selectedCandidates: 0 });
    const snapshot = () => {
      return events(owner).snapshot({ headers, params: { threadId } });
    };
    const missing = await accept(snapshot(), [404]);
    expect(missing.body.error.code).toBe("CHAT_EVENT_SNAPSHOT_NOT_FOUND");

    await sendAuto(owner, { threadId, prompt: "New message", model: null });
    await flushWaitUntilForTest();
    const { first, rows } = await coldStartRows(owner, threadId);
    expect(first.seqId).toBeGreaterThan(1);
    await archive();
    const published = await accept(snapshot(), [200]);
    expect(published.body.lastEventId).toBe(rows.at(-1)?.id);
  });
});

describe("chat thread run estimates", () => {
  const context = testContext();
  const { fixture, mockClassifier, autoActor, enableEstimates, readEstimates } =
    createRunEstimatesFixture(context);
  it.each([
    { scenario: "uses an unmodified run", steer: false, samples: 1 },
    { scenario: "excludes a steered run", steer: true, samples: 0 },
  ])(
    "chat-threads-estimates-005 pairs hidden estimates with usage once and $scenario for calibration",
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
      const run = await fixture.sendChatRun(actor, {
        prompt: "Build a portfolio site and generate three images",
        model: null,
      });
      const initial = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(initial.body).toStrictEqual({ runs: [] });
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
      await fixture.completeChatRunOk(run.runId, sandboxHeaders);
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
      await enableEstimates(actor);
      const after = await accept(
        readEstimates(actor, run.threadId, [run.runId]),
        [200],
      );
      expect(after.body.runs).toMatchObject([
        { estimatedSeconds: 540, estimatedCredits: 156 },
      ]);
    },
  );
});

describe("connector catalog preparation", () => {
  const context = testContext();
  const { headers, useCatalogR2Http } =
    createCatalogPublicationFixture(context);

  it(
    "cron-connector-catalog-011 preserves connector policies and skills across warm reuse, partial expansion, and catalog rotation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const [app] = await joinAll([
        setupApp({
          context,
          routes: builtinConnectorsRoutes,
          isolatePg: true,
        }),
        // The R2 HTTP fixture needs the real SDK on its first request.
        vi.importActual("@aws-sdk/client-s3"),
      ]);
      const manualGrant = app(builtinConnectorManualGrantContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };

      const fixture = createChatEventsFixture(context);
      const runs = createRunsApi(context);
      const actor = fixture.bdd.user();
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();
      const catalogStorage = useCatalogR2Http();

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const [runnerGroup] = await joinAll([
        runs.configureRunnerGroup(),
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "figma" },
            body: {
              authMethod: "api-token",
              values: { accessToken: "catalog-reuse-figma-token" },
              account: { intent: "add" },
            },
          }),
          [200],
        ),
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "runtime" },
            body: {
              authMethod: "api-token",
              values: { apiKey: "catalog-reuse-runtime-token" },
              account: { intent: "add" },
            },
          }),
          [200],
        ),
        owner.run(() => {
          return fixture.bdd.provisionWorkspace(actor);
        }),
      ]);

      async function launchRun(prompt: string) {
        const sent = await owner.run(() => {
          return fixture.chat.requestSendEvent(
            actor,
            { prompt, model: null, clientEventId: randomUUID() },
            [201],
          );
        });
        if (sent.status !== 201) {
          throw new Error("Expected chat send to be accepted");
        }
        const execution = await runs.nextReceivedExecution(runnerGroup);
        owner.rememberExecution(execution.runId, execution.sandboxToken);
        expect(execution.platformEnvironment.OKOU_CHAT_THREAD_ID).toBe(
          sent.body.threadId,
        );
        return execution;
      }

      async function completeRun(
        execution: Awaited<ReturnType<typeof launchRun>>,
      ) {
        await fixture.webhooks.requestAgentComplete(
          {
            runId: execution.runId,
            exitCode: 0,
            completion: {
              storageOutputs: [],
            },
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
      }

      async function launchAndComplete(prompt: string) {
        const execution = await launchRun(prompt);
        await completeRun(execution);
        return execution;
      }

      const rotationConnectors = API_TEST_CONNECTOR_CATALOG.connectors.filter(
        ({ slug }) => {
          return slug === "figma" || slug === "reap" || slug === "runtime";
        },
      );
      const initialDigest = catalogStorage.registerRelease({
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: `20261205-${randomUUID().slice(0, 8)}`,
        connectors: rotationConnectors.filter(({ slug }) => {
          return slug !== "runtime";
        }),
      });
      mockOptionalEnv("VERCEL_REGION", "iad1");
      const cron = setupApp({
        context,
        routes: cronConnectorCatalogRoutes,
      })(cronConnectorCatalogContract);
      const initialSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(initialSync.body.outcome).toBe("accepted");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(initialDigest)).toMatchObject({
        schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
        hash: initialDigest,
        absentSlugs: ["runtime"],
        entries: [
          {
            entry: {
              slug: "figma",
              firewall: { kind: "http" },
              skillSourceVersionId: null,
            },
            skillPublication: { bundle: null, sourceVersionId: null },
          },
        ],
      });
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      const firstExecution = await launchAndComplete(
        "Run 1 with Figma and a delisted Runtime connector",
      );
      expect(firstExecution.connectorRuntimeTargets).toStrictEqual([
        expect.objectContaining({ kind: "builtin", connectorSlug: "figma" }),
      ]);
      expect(firstExecution.environment?.RUNTIME_API_KEY).toBeUndefined();
      expect(firstExecution.networkPolicies?.figma).toStrictEqual({
        allow: ["file_content:read"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      await accept(
        manualGrant.connect({
          headers,
          params: { connectorSlug: "reap" },
          body: {
            authMethod: "api-token",
            values: {
              apiKey: "catalog-reuse-reap-token",
              apiBaseUrl: "https://reap-cache-test.example.org",
            },
            account: { intent: "add" },
          },
        }),
        [200],
      );

      const secondExecution = await launchAndComplete(
        "Run 2 adding Reap on the same generation",
      );
      expect(secondExecution.connectorRuntimeTargets).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({ kind: "builtin", connectorSlug: "figma" }),
          expect.objectContaining({ kind: "builtin", connectorSlug: "reap" }),
        ]),
      );
      expect(secondExecution.networkPolicies?.figma).toStrictEqual({
        allow: ["file_content:read"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });
      expect(secondExecution.networkPolicies?.reap).toStrictEqual({
        allow: ["read", "write"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });

      const thirdExecution = await launchRun(
        "Run 3 warm reuse on the same generation",
      );
      expect(thirdExecution.networkPolicies?.figma).toStrictEqual(
        secondExecution.networkPolicies?.figma,
      );
      expect(thirdExecution.networkPolicies?.reap).toStrictEqual(
        secondExecution.networkPolicies?.reap,
      );
      expect(
        thirdExecution.startupInputs.contentBundles.skills.map((skill) => {
          return skill.name;
        }),
      ).not.toContain("figma");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      const rotatedVersion = `20261206-${randomUUID().slice(0, 8)}`;
      const rotatedFigmaSkillVersionId = createHash("sha256")
        .update(`figma-skill-${rotatedVersion}`)
        .digest("hex");
      const rotatedFigmaBundleSha = createHash("sha256")
        .update(`bundle-figma-${rotatedVersion}`)
        .digest("hex");
      const rotatedArtifact = {
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: rotatedVersion,
        connectors: rotationConnectors.map((connector) => {
          if (connector.slug !== "figma") {
            return connector;
          }
          if (!("apis" in connector.firewall)) {
            throw new Error("Expected HTTP Figma firewall in fixture");
          }
          const [primaryApi, ...otherApis] = connector.firewall.apis;
          if (!primaryApi) {
            throw new Error("Expected primary Figma API in fixture");
          }
          return {
            ...connector,
            skill: {
              kind: "bundled" as const,
              versionId: rotatedFigmaSkillVersionId,
              size: 128,
              archiveSize: 256,
              fileCount: 1,
            },
            firewall: {
              ...connector.firewall,
              defaultAllowed: ["file_content:read"],
              defaultUnknownPolicy: "deny" as const,
              apis: [
                {
                  ...primaryApi,
                  permissions: [
                    ...(primaryApi.permissions ?? []),
                    {
                      name: "file_content:write",
                      rules: ["POST /v1/files/{file_key}/comments"],
                    },
                  ],
                },
                ...otherApis,
              ],
            },
          };
        }),
      };
      const rotatedDigest = catalogStorage.registerRelease(rotatedArtifact);
      context.mocks.ably.batchPublish.mockClear();
      const rotatedSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(rotatedSync.body).toStrictEqual({
        outcome: "accepted",
        failureCode: null,
      });
      expect(context.mocks.ably.batchPublish).toHaveBeenCalledTimes(1);
      const [wakeupBatch] = context.mocks.ably.batchPublish.mock.calls[0] ?? [];
      expect(wakeupBatch?.channels).toStrictEqual([
        `runner-group:${runnerGroup}`,
      ]);
      expect(wakeupBatch?.messages).toHaveLength(2);
      expect(wakeupBatch?.messages).toStrictEqual(
        expect.arrayContaining([
          {
            name: "connector-runtime-sync",
            data: JSON.stringify({
              runId: thirdExecution.runId,
              target: { kind: "builtin", connectorSlug: "figma" },
            }),
            encoding: "json",
          },
          {
            name: "connector-runtime-sync",
            data: JSON.stringify({
              runId: thirdExecution.runId,
              target: { kind: "builtin", connectorSlug: "runtime" },
            }),
            encoding: "json",
          },
        ]),
      );
      await completeRun(thirdExecution);
      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
        {
          hash: rotatedDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(rotatedDigest)).toMatchObject({
        schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
        hash: rotatedDigest,
        entries: expect.arrayContaining([
          {
            entry: expect.objectContaining({
              slug: "figma",
              skillSourceVersionId: rotatedFigmaSkillVersionId,
            }),
            skillPublication: {
              sourceVersionId: rotatedFigmaSkillVersionId,
              bundle: { sha256: rotatedFigmaBundleSha, archiveBytes: 256 },
            },
          },
          expect.objectContaining({
            entry: expect.objectContaining({ slug: "reap" }),
          }),
        ]),
      });

      const fourthExecution = await launchAndComplete(
        "Run 4 immediately after catalog generation rotation",
      );
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([
        initialDigest,
        rotatedDigest,
      ]);
      expect(fourthExecution.secretConnectorMap?.RUNTIME_API_KEY).toBe(
        "runtime",
      );
      expect(fourthExecution.networkPolicies?.figma).toStrictEqual({
        allow: ["file_content:read"],
        deny: ["file_content:write"],
        ask: [],
        unknownPolicy: "deny",
      });
      expect(fourthExecution.networkPolicies?.reap).toStrictEqual({
        allow: ["read", "write"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });
      expect(fourthExecution.startupInputs.contentBundles.skills).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            name: "figma",
            bundle: expect.objectContaining({
              sha256: rotatedFigmaBundleSha,
              archiveBytes: 256,
            }),
          }),
        ]),
      );
    },
  );

  it(
    "cron-connector-catalog-012 resolves custom permission-bundle metadata dependencies and delisted connectors across folded bootstrap reads",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const manualGrant = (
        await setupApp({
          context,
          routes: builtinConnectorsRoutes,
          isolatePg: true,
        })
      )(builtinConnectorManualGrantContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };

      const fixture = createChatEventsFixture(context);
      const bdd = createBddApi(context);
      const actor = bdd.user();
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      fixture.api.acceptStorageDownloads();
      fixture.api.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();
      const catalogStorage = useCatalogR2Http();

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const [customConnector] = await Promise.all([
        owner.run(() => {
          return fixture.connectors.createCustomConnector(
            actor,
            manualHttpCustomConnectorCreateBody({
              displayName: "Folded Slack Metadata Overlay",
              prefixTemplates: ["https://folded-slack.example.test/api"],
              permissionBundleRef: "builtin:slack@1",
            }),
          );
        }),
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "reap" },
            body: {
              authMethod: "api-token",
              values: {
                apiKey: "folded-reap-token",
                apiBaseUrl: "https://folded-reap.example.org",
              },
              account: { intent: "add" },
            },
          }),
          [200],
        ),
        fixture.api.configureRunnerGroup(),
        owner.run(() => {
          return bdd.bootstrapLimitedFreeOnboarding(actor);
        }),
      ]);
      await owner.run(() => {
        return fixture.connectors.setCustomConnectorSecret(
          actor,
          customConnector.id,
          "folded-custom-slack-secret",
        );
      });

      async function launchAndComplete(prompt: string) {
        const launched = await owner.run(() => {
          return fixture.sendChatRun(actor, { prompt, model: null });
        });
        const execution = await owner.executionInput(launched.runId);
        await createWebhookCallbackApi(context).requestAgentComplete(
          {
            runId: launched.runId,
            exitCode: 0,
            completion: {
              storageOutputs: [],
            },
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
        return execution;
      }

      // A positive-only v1 snapshot covers Reap. Slack is a metadata-only
      // dependency and has no connected builtin account at publication.
      const initialDigest = catalogStorage.registerRelease({
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: `20261206-${randomUUID().slice(0, 8)}`,
      });
      mockOptionalEnv("VERCEL_REGION", "iad1");
      const cron = setupApp({
        context,
        routes: cronConnectorCatalogRoutes,
      })(cronConnectorCatalogContract);
      context.mocks.ably.batchPublish.mockClear();
      const initialSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(initialSync.body.outcome).toBe("accepted");
      expect(context.mocks.ably.batchPublish).not.toHaveBeenCalled();
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(initialDigest)).toStrictEqual({
        schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
        hash: initialDigest,
        entries: [
          expect.objectContaining({
            entry: expect.objectContaining({ slug: "reap" }),
          }),
        ],
      });
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      const firstExecution = await launchAndComplete(
        "Run 1 with custom Slack bundle dependency and builtin Reap",
      );
      expect(firstExecution.connectorRuntimeTargets).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({ kind: "builtin", connectorSlug: "reap" }),
          expect.objectContaining({
            kind: "custom",
            customConnectorId: customConnector.id,
          }),
        ]),
      );
      expect(firstExecution.connectorRuntimeTargets).not.toContainEqual(
        expect.objectContaining({ kind: "builtin", connectorSlug: "slack" }),
      );
      const firstCustomFirewall = firstExecution.firewalls?.find((entry) => {
        return (
          entry.kind === "inline" &&
          entry.customConnectorId === customConnector.id
        );
      });
      if (!firstCustomFirewall || firstCustomFirewall.kind !== "inline") {
        throw new Error("Expected inline custom firewall on Run 1");
      }
      expect(
        firstExecution.networkPolicies?.[firstCustomFirewall.firewall.name]
          ?.deny,
      ).toContain("chat:write");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      // Rotate catalog to delist Reap while retaining Slack metadata dependency.
      const rotatedVersion = `20261207-${randomUUID().slice(0, 8)}`;
      const rotatedArtifact = {
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: rotatedVersion,
        connectors: API_TEST_CONNECTOR_CATALOG.connectors.filter(
          (connector) => {
            return connector.slug !== "reap";
          },
        ),
      };
      const rotatedDigest = catalogStorage.registerRelease(rotatedArtifact);
      const rotatedSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(rotatedSync.body).toStrictEqual({
        outcome: "accepted",
        failureCode: null,
      });

      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
        {
          hash: rotatedDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(rotatedDigest)).toMatchObject({
        hash: rotatedDigest,
        entries: [],
        absentSlugs: ["reap"],
      });

      const secondExecution = await launchAndComplete(
        "Run 2 after delisting Reap on rotated generation",
      );
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([
        initialDigest,
        rotatedDigest,
      ]);
      expect(secondExecution.connectorRuntimeTargets).toStrictEqual([
        expect.objectContaining({
          kind: "custom",
          customConnectorId: customConnector.id,
        }),
      ]);
      expect(
        secondExecution.networkPolicies?.[firstCustomFirewall.firewall.name]
          ?.deny,
      ).toContain("chat:write");

      const thirdExecution = await launchAndComplete(
        "Run 3 warm reuse with delisted Reap cached as absent",
      );
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([
        initialDigest,
        rotatedDigest,
      ]);
      expect(thirdExecution.connectorRuntimeTargets).toStrictEqual(
        secondExecution.connectorRuntimeTargets,
      );
      expect(
        thirdExecution.networkPolicies?.[firstCustomFirewall.firewall.name],
      ).toStrictEqual(
        secondExecution.networkPolicies?.[firstCustomFirewall.firewall.name],
      );
    },
  );
});

describe("Connector tool catalog promotion", () => {
  const context = testContext();
  const { headers, target, prepareWorkspace, startTools } =
    createWorkspaceToolsFixture(context);
  type ToolRun = Awaited<ReturnType<typeof startTools>>;

  async function prepareAccountsBeforeKeyChange() {
    const workspace = await prepareWorkspace();
    const connectors = createConnectorBddApi(context);
    await Promise.all([
      connectors.requestManualGrant(
        workspace.actor,
        "jira",
        "api-token",
        {
          apiToken: "jira-token",
          domain: "acme.atlassian.net",
          email: "jira@example.test",
        },
        { statuses: [200] },
      ),
      connectors.requestManualGrant(
        workspace.actor,
        "figma",
        "api-token",
        {
          accessToken: "figma-token",
        },
        { statuses: [200] },
      ),
    ]);
    return workspace;
  }

  async function checkAccountIsolation(
    workspace: Awaited<ReturnType<typeof prepareWorkspace>>,
  ) {
    // The new catalog no longer accepts this account's region. The other
    // accounts predate its required field names.
    const run = await startTools(workspace, {
      datadogDomain: "us5.datadoghq.com",
    });
    const { execution } = run;
    const invalid = ["jira", "figma", "datadog"];
    for (const slug of invalid) {
      expect(execution.connectorRuntimeTargets).not.toContainEqual(
        expect.objectContaining({ connectorSlug: slug }),
      );
      expect(execution.firewalls).not.toContainEqual(
        expect.objectContaining({ name: slug }),
      );
      expect(execution.networkPolicies?.[slug]).toBeUndefined();
      expect(Object.values(execution.secretConnectorMap ?? {})).not.toContain(
        slug,
      );
    }
    for (const key of [
      "DATADOG_TOKEN",
      "DATADOG_DOMAIN",
      "JIRA_API_TOKEN",
      "JIRA_DOMAIN",
      "JIRA_EMAIL",
      "FIGMA_TOKEN",
    ]) {
      expect(executionEnvironment(execution)).not.toHaveProperty(key);
      expect(execution.vars?.[key]).toBeUndefined();
      expect(execution.secretConnectorMetadataMap?.[key]).toBeUndefined();
    }
    expect(run.connectors).not.toContainEqual(
      expect.objectContaining({ slug: "datadog", runtimeAvailable: true }),
    );
    const results = await workspace.owner.run(() => {
      return createRunsApi(context).syncConnectorRuntime(run.runId, {
        targets: [...invalid, "gmail"].map((connectorSlug) => {
          return { kind: "builtin" as const, connectorSlug };
        }),
      });
    });
    expect(
      results.map((item) => {
        return item.state;
      }),
    ).toStrictEqual(["absent", "absent", "absent", "available"]);
    await run.firewallGmail(undefined, [200]);
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: run.runId, exitCode: 0, completion: { storageOutputs: [] } },
      { authorization: "Bearer " + execution.sandboxToken },
      [200],
    );
    await flushWaitUntilForTest();
    const outcome = await workspace.owner.run(() => {
      return workspace.fixture.api.readThreadRunOutcome(
        run.actor,
        run.threadId,
        run.runId,
      );
    });
    expect(outcome.status).toBe("completed");
  }

  async function restorePrunedBaseline(
    setup: ReturnType<typeof workspaceCatalog>,
  ) {
    const cron = setupApp({ context, routes: cronConnectorCatalogRoutes })(
      cronConnectorCatalogContract,
    );
    const auth = { headers: { authorization: `Bearer ${env("CRON_SECRET")}` } };
    const hour = 60 * 60 * 1000;
    const start = now() - 46 * hour;
    async function sync() {
      expect((await setup.sync()).body.outcome).toBe("accepted");
      await flushWaitUntilForTest();
    }
    async function prune() {
      return (await accept(cron.prune(auth), [200])).body;
    }

    mockNow(start);
    await sync();
    await expect(prune()).resolves.toStrictEqual({ versions: 0, entries: 0 });
    mockNow(start + hour);
    await accept(cron.prune({ headers }), [401]);

    setup.publishNewBaseline();
    await sync();
    expect((await prune()).versions).toBe(0);
    mockNow(start + 23 * hour);
    // The test database seed was retired one hour before the baseline.
    await expect(prune()).resolves.toStrictEqual({
      versions: 1,
      entries: API_TEST_CONNECTOR_CATALOG.connectors.length,
    });
    setup.restoreBaseline();
    await sync();
    setup.publishNewBaseline();
    await sync();
    expect((await prune()).versions).toBe(0);
    mockNow(start + 24 * hour);
    expect((await prune()).versions).toBe(0);
    mockNow(start + 46 * hour);
    await expect(prune()).resolves.toStrictEqual({
      versions: 1,
      entries: setup.baselineSize,
    });
    await expect(prune()).resolves.toStrictEqual({ versions: 0, entries: 0 });

    // Restoring a pruned generation must rebuild it from the release.
    setup.restoreBaseline();
    await sync();
    clearMockNow();
  }

  it("cron-connector-catalog-013a restores a pruned baseline, migrates permissions across promotion and isolates stale-key accounts", async () => {
    const grants = (
      await setupApp({
        context,
        routes: connectorPermissionsRoutes,
        isolatePg: true,
      })
    )(connectorPermissionsContract);
    const actor = {
      ...createBddApi(context).user(),
      orgId: "org_" + randomUUID(),
    };
    mockGmailConnectorOAuth();
    await createWorkflowsBddApi(context).connectConnector(actor, "gmail");
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const second = { ...createBddApi(context).user(), orgId: actor.orgId };
    mockGmailConnectorOAuth({ subject: "other", email: "other@example.test" });
    await createWorkflowsBddApi(context).connectConnector(second, "gmail");
    const sessions = createRouteMocks(context).clerk;
    const accountsWithStaleKeys = await prepareAccountsBeforeKeyChange();
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    const setup = workspaceCatalog(context);
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const read = async () => {
      return (await accept(grants.get({ headers, query: target }), [200])).body;
    };
    await restorePrunedBaseline(setup);
    const restored = await accept(
      catalog.get({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    expect(restored.body.connector.slug).toBe("gmail");
    const httpGrants = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [
            { permission: "trash_message", action: "allow", expiresIn: "7d" },
            { permission: "create_filter", action: "allow" },
            { permission: "messages.read", action: "allow" },
          ],
        },
      }),
      [200],
    );
    expect(httpGrants.body.grants).toHaveLength(3);
    // Workspaces with HTTP grants whose names match the new tools must migrate
    // on the same promotion.
    const httpGrantOwner = await prepareWorkspace({ httpGrant: true });
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    const release = async () => {
      return (await accept(catalog.release({ headers }), [200])).body.catalog;
    };
    await accept(setup.promote({ catalogHash: setup.baselineHash }), [409]);
    await accept(setup.promote(), [409]);
    await accept(
      setup.promote({ catalogHash: setup.publishUnsupported() }),
      [409],
    );
    expect((await setup.sync()).body).toStrictEqual({
      outcome: "rejected",
      failureCode: "unsupported-schema",
    });
    setup.restoreCandidate();
    setup.corruptCandidate();
    await accept(setup.promote(), [409]);
    setup.restoreCandidate();
    // A failed Skill receipt leaves prepared entries invisible to readers.
    setup.corruptBundleReceipt();
    await accept(setup.promote(), [409]);
    await expect(release()).resolves.toMatchObject({
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogDigest: setup.baselineHash,
    });
    setup.restoreCandidate();
    // The publisher can withdraw a release without touching the serving row.
    const held = setup.holdCandidate();
    const withdrawn = setup.sync();
    await held.started;
    setup.restoreBaseline();
    held.release();
    expect((await withdrawn).body).toStrictEqual({
      outcome: "rejected",
      failureCode: "invalid-reference",
    });
    await expect(release()).resolves.toMatchObject({
      catalogDigest: setup.baselineHash,
    });
    setup.restoreCandidate();

    // A scheduled refresh can change the serving digest while the pinned
    // download is in flight, even if the requested release is active again.
    const candidate = setup.holdCandidate();
    const pending = setup.promote();
    await candidate.started;
    const baselineHash = setup.publishNewBaseline();
    const synced = await setup.sync().finally(() => {
      setup.restoreCandidate();
      candidate.release();
    });
    await accept(pending, [409]);
    expect(synced.body.outcome).toBe("accepted");
    await expect(release()).resolves.toMatchObject({
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogDigest: baselineHash,
    });
    expect((await read()).grants).toStrictEqual(httpGrants.body.grants);

    expect(
      (await accept(setup.promote({ baselineHash }), [200])).body,
    ).toStrictEqual({
      success: true,
    });
    await expect(release()).resolves.toMatchObject({
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogDigest: setup.catalogHash,
    });
    // A cold API warms only the serving snapshot.
    mockOptionalEnv("VERCEL_REGION", "iad1");
    const builtinFirewalls = setupApp({ context, routes: runnersRoutes })(
      runnersBuiltinFirewallCatalogContract,
    );
    const catalogResponse = await accept(
      builtinFirewalls.get({
        headers: {
          authorization: "Bearer vm0_official_" + env("OFFICIAL_RUNNER_SECRET"),
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(setup.snapshotReads).toStrictEqual([
      "connectors/v5/run-snapshots/v1/" + setup.catalogHash + ".json.gz",
    ]);
    const { firewalls } = catalogResponse.body;
    expect(firewalls.gmail?.apis).toMatchObject([
      { mcpEndpoint: "https://gmailmcp.googleapis.com/mcp/v1" },
    ]);
    expect(
      firewalls.notion?.apis.map(({ mcpEndpoint }) => {
        return mcpEndpoint;
      }),
    ).toStrictEqual([
      undefined,
      undefined,
      "https://mcp.notion.com/comments",
      undefined,
      "https://mcp.notion.com/mcp",
      undefined,
    ]);
    expect(setup.runSnapshot()).toMatchObject({
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      entries: expect.arrayContaining([
        {
          entry: expect.objectContaining({
            slug: "gmail",
            mcp: expect.objectContaining({
              servers: [
                expect.objectContaining({
                  id: "gmail",
                  toolPermissions: expect.objectContaining({
                    search_threads: "allow",
                    trash_message: "deny",
                  }),
                }),
              ],
            }),
            firewall: expect.objectContaining({ kind: "http" }),
          }),
          skillPublication: expect.any(Object),
        },
      ]),
    });
    const [preview, calendar, currentGrants, beforeReset] = await Promise.all([
      accept(
        catalog.permissions({
          headers,
          params: { connectorSlug: "google-drive" },
        }),
        [200],
      ),
      accept(
        catalog.permissions({
          headers,
          params: { connectorSlug: "google-calendar" },
        }),
        [200],
      ),
      read(),
      accept(
        catalog.get({ headers, params: { connectorSlug: "gmail" } }),
        [200],
      ),
    ]);
    expect(preview.body.permissions).toMatchObject({
      supportsUnknownEndpoints: false,
    });
    expect(calendar.body.permissions.permissions).toMatchObject([
      { name: "events.read" },
    ]);
    // A name keeps its grant when its catalog route changes.
    expect(currentGrants.grants).toStrictEqual(httpGrants.body.grants);
    expect(beforeReset.body.connector.permissionSummary.permissionCount).toBe(
      4,
    );
    // An editor on another device can still be saving a personal rule when
    // the member restores defaults and keeps only one exception.
    await Promise.all([
      accept(
        grants.apply({
          headers,
          body: {
            target,
            mode: "replace",
            grants: [{ permission: "messages.read", action: "deny" }],
          },
        }),
        [200],
      ),
      accept(
        grants.apply({
          headers,
          body: {
            target,
            mode: "patch",
            grants: [
              { permission: "create_filter", action: "allow", expiresIn: "1h" },
            ],
          },
        }),
        [200, 400],
      ),
    ]);
    expect((await read()).grants).toStrictEqual([
      { permission: "messages.read", action: "deny", expiresAt: null },
    ]);
    await accept(
      grants.apply({ headers, body: { target, mode: "replace", grants: [] } }),
      [200],
    );
    expect((await read()).grants).toStrictEqual([]);
    sessions.session(second.userId, second.orgId, second.orgRole);
    expect((await read()).grants).toStrictEqual([]);
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    const [detail, status, listing] = await Promise.all([
      accept(
        catalog.permissions({ headers, params: { connectorSlug: "gmail" } }),
        [200],
      ),
      accept(
        catalog.get({ headers, params: { connectorSlug: "gmail" } }),
        [200],
      ),
      accept(catalog.list({ headers }), [200]),
    ]);
    expect(status.body.connector.permissionSummary).toStrictEqual({
      hasPermissions: true,
      permissionCount: 2,
      hasCategories: true,
      hasDefaultPolicyOverrides: true,
    });
    expect(status.body.connector.mcp?.endpoint).toBe(
      "https://gmailmcp.googleapis.com/mcp/v1",
    );
    const bySlug = new Map(
      listing.body.connectors.map((entry) => {
        return [entry.slug, entry];
      }),
    );
    expect(bySlug.get("google-drive")?.permissionSummary.permissionCount).toBe(
      2,
    );
    expect(bySlug.get("google-drive")?.mcp).toBeUndefined();
    expect(bySlug.get("automatic-mcp-query")?.mcp).toStrictEqual({
      transport: "streamable-http",
      endpoint:
        "https://automatic-mcp.example.test/server?login&tag=one&tag=two&empty=&encoded=a%20b&literal=a+b&slash=%2f",
    });
    expect(detail.body.permissions.categories).toStrictEqual({
      categories: { search_threads: "Mail", trash_message: "Other" },
      displayOrder: ["Mail", "Other"],
    });
    expect(detail.body.permissions).toMatchObject({
      supportsUnknownEndpoints: false,
    });
    expect(
      detail.body.permissions.permissions
        .map((p) => {
          return p.name;
        })
        .sort(),
    ).toStrictEqual(["search_threads", "trash_message"]);
    const changedAt = now();
    mockNow(changedAt);
    const change = {
      target,
      mode: "patch" as const,
      grants: [
        {
          permission: "trash_message",
          action: "allow" as const,
        },
      ],
    };
    // A catalog preset cannot make a blocked delivery action grantable.
    await Promise.all(
      [
        "not_discovered",
        "create_filter",
        "send_message",
        "reply",
        "forward",
      ].map((permission) => {
        return accept(
          grants.apply({
            headers,
            body: {
              ...change,
              grants: [...change.grants, { permission, action: "allow" }],
            },
          }),
          [400],
        );
      }),
    );
    expect((await read()).grants).toStrictEqual([]);
    const saved = await accept(
      grants.apply({
        headers,
        body: {
          ...change,
          grants: [
            { permission: "trash_message", action: "allow", expiresIn: "1h" },
          ],
        },
      }),
      [200],
    );
    expect(saved.body.grants).toStrictEqual([
      {
        permission: "trash_message",
        action: "allow",
        expiresAt: new Date(changedAt + 3_600_000).toISOString(),
      },
    ]);
    // Same semantics as HTTP: a repeated patch preserves the original deadline.
    mockNow(changedAt + 1000);
    expect(
      (await accept(grants.apply({ headers, body: change }), [200])).body,
    ).toStrictEqual(saved.body);
    sessions.session(second.userId, second.orgId, second.orgRole);
    expect((await read()).grants).toStrictEqual([]);
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    await accept(setup.promote({ baselineHash }), [409]);
    expect((await read()).grants).toStrictEqual(saved.body.grants);
    // An override for a current preset must not count as an extra personal tool.
    const updated = await accept(
      catalog.get({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    expect(updated.body.connector.permissionSummary.permissionCount).toBe(2);
    mockNow(changedAt + 3_600_000);
    expect((await read()).grants).toStrictEqual([]);

    // A new durationless allow has the same meaning as in the HTTP editor.
    const permanent = await accept(
      grants.apply({ headers, body: change }),
      [200],
    );
    expect(permanent.body.grants).toStrictEqual([
      { permission: "trash_message", action: "allow", expiresAt: null },
    ]);
    expect(
      (await accept(grants.apply({ headers, body: change }), [200])).body,
    ).toStrictEqual(permanent.body);

    clearMockNow();
    await checkCredentialRenewal(await startTools(httpGrantOwner), setup);
    clearMockNow();
    await checkAccountIsolation(accountsWithStaleKeys);

    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    expect((await read()).grants).toStrictEqual(permanent.body.grants);
  });

  it("cron-connector-catalog-013b switches workspaces in one promotion and keeps mixed-connector and Team approvals scoped to each member", async () => {
    const catalog = (
      await setupApp({
        context,
        routes: connectorCatalogRoutes,
        isolatePg: true,
      })
    )(connectorCatalogContract);
    const setup = workspaceCatalog(context);
    expect((await setup.sync()).body.outcome).toBe("accepted");
    await flushWaitUntilForTest();
    // All Runs must use the same promotion across mixed and Team workspaces.
    const mixed = await prepareWorkspace();
    const team = await prepareWorkspace({ tier: "team" });
    setup.restoreCandidate();
    expect((await accept(setup.promote(), [200])).body).toStrictEqual({
      success: true,
    });
    createRouteMocks(context).clerk.session(
      mixed.actor.userId,
      mixed.actor.orgId,
      mixed.actor.orgRole,
    );
    await expect(
      accept(catalog.release({ headers }), [200]),
    ).resolves.toMatchObject({
      body: {
        catalog: {
          schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
          catalogDigest: setup.catalogHash,
        },
      },
    });

    const mixedRun = await startTools(mixed, { mixedConnectors: true });
    await checkRegionalFirewall(mixedRun);
    await checkMixedConnectors(mixedRun);
    clearMockNow();
    await createConnectorBddApi(context).updateFeatureSwitches(team.actor, {
      _googleOAuthRemediation: true,
    });
    const reviewed = await startTools(team);
    expect(reviewed.execution.platformEnvironment.OKOU_WORKSPACE_MCP_ONLY).toBe(
      "1",
    );
    await createFirewallApi(context).requestFirewallAuth(
      { authorization: "Bearer " + reviewed.execution.firewallToken },
      {
        authHeaders: {
          Authorization: "Bearer " + secretTemplate("GMAIL_TOKEN"),
        },
        secretConnectorMap: { GMAIL_TOKEN: "gmail" },
      },
      [424],
    );
    await checkTeamApprovals(reviewed);
  });

  async function checkRegionalFirewall(run: ToolRun) {
    const host = { authorization: "Bearer " + run.execution.firewallToken };
    const firewall = createFirewallApi(context);
    const datadog = run.connectors.find((item) => {
      return item.slug === "datadog";
    });
    const domain = run.execution.vars?.DATADOG_DOMAIN;
    if (!datadog || !domain) {
      throw new Error("Missing regional account");
    }
    const regional = {
      authHeaders: {
        Authorization: "Bearer " + secretTemplate("DATADOG_TOKEN"),
      },
      secretConnectorMap: run.execution.secretConnectorMap ?? undefined,
      secretConnectorMetadataMap:
        run.execution.secretConnectorMetadataMap ?? undefined,
      matchedFirewall: {
        name: datadog.slug,
        connectorSlug: datadog.slug,
        sourceId: datadog.connectionId,
        apiId: "api-0",
        base: "https://api.us3.datadoghq.com",
        routingVariables: { DATADOG_DOMAIN: domain },
      },
    };
    await Promise.all([
      firewall
        .requestFirewallAuth(host, regional, [200])
        .then((regionalAuth) => {
          expect(regionalAuth.body).toMatchObject({
            headers: { Authorization: "Bearer bdd-datadog-access-token" },
          });
        }),
      ...[
        { base: "https://api.us5.datadoghq.com" },
        { routingVariables: {} },
        { base: datadog.endpoint },
      ].map((mismatch) => {
        return firewall.requestFirewallAuth(
          host,
          {
            ...regional,
            matchedFirewall: { ...regional.matchedFirewall, ...mismatch },
          },
          [424],
        );
      }),
    ]);
  }

  // Concurrent callbacks and a lost write response must not repeat a tool call.
  async function checkMixedConnectors(run: ToolRun) {
    const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
      connectorPermissionsContract,
    );
    const {
      api,
      agent,
      invoke,
      answer,
      saveAnswer,
      resume,
      threadId,
      connectors,
    } = run;
    const call = {
      ...invoke,
      action: "call" as const,
      arguments: { id: "original" },
    };
    await accept(
      api.tools({
        headers: agent,
        body: { ...call, toolName: "send_message" },
      }),
      [404],
    );
    await accept(
      api.tools({
        headers: agent,
        body: { ...call, arguments: { action: { forward: "blocked" } } },
      }),
      [404],
    );
    const preset = await accept(
      api.tools({
        headers: agent,
        body: { ...call, toolName: "trash_message" },
      }),
      [200],
    );
    expect(preset.body).toMatchObject({ kind: "approval", source: "okou" });
    expect(run.execution.networkPolicies?.gmail?.mcpTools).toStrictEqual({
      "https://gmailmcp.googleapis.com/mcp/v1": ["search_threads"],
    });
    const local = await accept(
      api.tools({ headers: agent, body: call }),
      [200],
    );
    expect(local.body).toMatchObject({
      kind: "approval",
      source: "okou",
      verifyToolOn: "gmail",
    });
    if (local.body.kind !== "approval") {
      throw new Error("Expected member authorization");
    }
    // Changing another connector must leave the pending Gmail form valid.
    const notion = connectors.find((item) => {
      return item.slug === "notion";
    });
    if (!notion) {
      throw new Error("Expected a Notion tool connector");
    }
    const account = { slug: notion.slug, connectionId: notion.connectionId };
    const direct = await accept(api.list({ headers: agent }), [200]);
    expect(direct.body.connectors).toStrictEqual(
      expect.arrayContaining(
        ["notes", "tasks"].map((id) => {
          return expect.objectContaining({
            ...account,
            server: id,
            endpoint: "https://mcp.notion.com/" + id,
          });
        }),
      ),
    );
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const {
      body: { permissions },
    } = await accept(
      catalog.permissions({ headers, params: { connectorSlug: notion.slug } }),
      [200],
    );
    expect(
      permissions.permissions
        .map(({ name }) => {
          return name;
        })
        .sort(),
    ).toStrictEqual(["read_comment", "read_content", "read_page"]);
    expect(permissions.permissionCount).toBe(3);
    expect(permissions.supportsUnknownEndpoints).toBeUndefined();
    const runner = setupApp({ context, routes: runnersRoutes })(
      runnersConnectorRuntimeSyncContract,
    );
    const syncTools = async (selected: {
      slug: string;
      connectionId: string;
    }) => {
      const response = await accept(
        runner.sync({
          headers: {
            authorization:
              "Bearer vm0_official_" + env("OFFICIAL_RUNNER_SECRET"),
          },
          params: { runId: run.runId },
          body: {
            targets: [
              {
                kind: "builtin",
                connectorSlug: selected.slug,
                sourceId: selected.connectionId,
              },
            ],
          },
        }),
        [200],
      );
      return response.body.results;
    };
    await expect(syncTools(account)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          deny: expect.arrayContaining(["read_page"]),
          mcpTools: {
            "https://mcp.notion.com/mcp": [],
            "https://mcp.notion.com/comments": ["read_comment"],
          },
        },
      },
    ]);
    await accept(
      api.tools({
        headers: agent,
        body: {
          ...account,
          connectionId: invoke.connectionId,
          action: "call",
          server: "pages",
          toolName: "read_page",
          arguments: {},
        },
      }),
      [404],
    );
    expect(direct.body.connectors).toContainEqual(
      expect.objectContaining({
        ...account,
        server: "comments",
        toolPermissions: {
          presets: ["read_comment", "read_page"],
          allowed: ["read_comment"],
        },
      }),
    );
    await accept(
      grants.apply({
        headers,
        body: {
          target: notion.target,
          mode: "patch",
          grants: [
            { permission: "read_content", action: "deny" },
            { permission: "read_comment", action: "deny" },
            { permission: "__unknown__", action: "deny" },
          ],
        },
      }),
      [200],
    );
    const ambiguous = {
      ...account,
      action: "call" as const,
      toolName: "read_page",
      arguments: {},
    };
    await Promise.all([
      accept(api.tools({ headers: agent, body: ambiguous }), [409]),
      accept(
        api.tools({ headers: agent, body: { ...ambiguous, toolName: "find" } }),
        [409],
      ),
      accept(
        api.tools({
          headers: agent,
          body: { ...ambiguous, server: "missing" },
        }),
        [404],
      ),
    ]);
    const readPage = { ...ambiguous, server: "pages" };
    const pending = await accept(
      api.tools({ headers: agent, body: readPage }),
      [200],
    );
    if (pending.body.kind !== "approval" || pending.body.source !== "okou") {
      throw new Error("Expected a member approval for read_page");
    }
    // The shared HTTP rule must refresh even before Chat resumes the tool.
    const ablyBatches = captureAblyBatchPublications(context);
    const callback = await saveAnswer(pending.body.requestId, {
      duration: "always",
    });
    expect(callback.message).toContain(
      `okou mcp call --elicitation-id ${pending.body.requestId} -- builtin:notion read_page`,
    );
    expect(ablyBatches).toStrictEqual([
      {
        channels: [`runner-group:${run.runnerGroup}`],
        messages: [
          {
            name: "connector-runtime-sync",
            encoding: "json",
            data: { runId: run.runId, target: notion.target },
          },
        ],
      },
    ]);
    await expect(syncTools(account)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          allow: expect.arrayContaining(["read_page"]),
          deny: expect.arrayContaining(["read_content"]),
          mcpTools: {
            "https://mcp.notion.com/mcp": ["read_page"],
            "https://mcp.notion.com/comments": ["read_page"],
          },
        },
      },
    ]);
    const auth = await createFirewallApi(context).requestFirewallAuth(
      { authorization: "Bearer " + run.execution.firewallToken },
      {
        authHeaders: {
          Authorization: "Bearer " + secretTemplate("NOTION_TOKEN"),
        },
        secretConnectorMap: { NOTION_TOKEN: "notion" },
        secretConnectorMetadataMap: {
          NOTION_TOKEN: {
            sourceType: "connector",
            sourceId: notion.connectionId,
          },
        },
      },
      [200],
    );
    expect(auth.body).toMatchObject({
      headers: { Authorization: "Bearer notion-access-token" },
    });
    // Each direct transport resolves the selected account without relying
    // on a global environment alias supplied by the HTTP client.
    await Promise.all(
      ["notes", "tasks"].map(async (id, index) => {
        const directAuth = await createFirewallApi(context).requestFirewallAuth(
          { authorization: "Bearer " + run.execution.firewallToken },
          {
            authHeaders: {
              Authorization: "Bearer " + secretTemplate("NOTION_TOKEN"),
            },
            matchedFirewall: {
              name: notion.slug,
              connectorSlug: notion.slug,
              sourceId: notion.connectionId,
              apiId: "api-" + (index + 2),
              base: "https://mcp.notion.com/" + id,
              routingVariables: {},
            },
          },
          [200],
        );
        expect(directAuth.body).toMatchObject({
          headers: { Authorization: "Bearer notion-access-token" },
        });
      }),
    );
    const otherRoute = await accept(
      api.tools({ headers: agent, body: { ...readPage, server: "comments" } }),
      [200],
    );
    expect(otherRoute.body).toMatchObject({
      kind: "ready",
      server: "comments",
    });
    const endpoint = "https://mcp.notion.com/comments";
    const authRequest = {
      authHeaders: { Authorization: "Token " + secretTemplate("NOTION_TOKEN") },
      matchedFirewall: {
        name: notion.slug,
        connectorSlug: notion.slug,
        sourceId: notion.connectionId,
        base: endpoint,
        apiId: "api-2",
        routingVariables: {},
      },
    };
    const host = { authorization: "Bearer " + run.execution.firewallToken };
    const firewall = createFirewallApi(context);
    await firewall.requestFirewallAuth(host, authRequest, [424]);
    const admission = await firewall.requestFirewallAuth(
      host,
      {
        ...authRequest,
        mcpRequest: { endpoint },
      },
      [200],
    );
    expect(admission.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Token notion-access-token" },
    });
    await firewall.requestFirewallAuth(
      host,
      { ...authRequest, mcpRequest: { endpoint: endpoint + "?redirect" } },
      [403],
    );
    const updated = await accept(api.list({ headers: agent }), [200]);
    expect(updated.body.connectors).toContainEqual(
      expect.objectContaining({
        ...account,
        server: "pages",
        toolPermissions: { presets: ["read_page"], allowed: ["read_page"] },
      }),
    );
    const page = await accept(
      api.tools({
        headers: agent,
        body: {
          ...account,
          action: "resume",
          toolName: "read_page",
          requestId: pending.body.requestId,
        },
      }),
      [200],
    );
    expect(page.body).toMatchObject({
      kind: "ready",
      server: "pages",
      arguments: {},
    });

    // The shared name grants both routes, but a provider answer can resume
    // only on the server that requested it.
    const request = await accept(
      api.tools({
        headers: agent,
        body: {
          ...account,
          action: "confirm",
          server: "pages",
          toolName: "read_page",
          arguments: {},
          prompt: {
            key: "choice",
            payload: {
              v: 1,
              message: "Read the page?",
              requestedSchema: {
                type: "object",
                properties: {
                  approval_choice: {
                    type: "string",
                    enum: ["ALLOW_ONCE", "DENY_ONCE"],
                  },
                },
                required: ["approval_choice"],
              },
            },
          },
        },
      }),
      [200],
    );
    if (request.body.kind !== "approval") {
      throw new Error("Missing provider confirmation");
    }
    const confirmationId = request.body.requestId;
    const approvedContent = { approval_choice: "ALLOW_ONCE" };
    await saveAnswer(confirmationId, approvedContent);
    const operation = {
      confirmation: {
        name: "read_page",
        arguments: {},
        confirmationId,
        inputResponses: {
          choice: { action: "accept", content: approvedContent },
        },
      },
    };
    await firewall.requestFirewallAuth(
      host,
      { ...authRequest, mcpRequest: { endpoint, ...operation } },
      [403],
    );
    const pages = "https://mcp.notion.com/mcp";
    await firewall.requestFirewallAuth(
      host,
      {
        authHeaders: {
          Authorization: "Bearer " + secretTemplate("NOTION_TOKEN"),
        },
        matchedFirewall: {
          ...authRequest.matchedFirewall,
          base: pages,
          apiId: "api-4",
        },
        mcpRequest: { endpoint: pages, ...operation },
      },
      [200],
    );

    const query = { threadId, requestId: local.body.requestId };
    await Promise.all([
      accept(api.toolForm({ headers: agent, query }), [403]),
      // The Run cannot answer a member confirmation via direct MCP continuation.
      accept(
        api.consumeElicitation({
          headers: agent,
          body: {
            requestId: query.requestId,
            binding: {
              connectionId: invoke.connectionId,
              connectorTarget: target,
              endpoint: "https://gmailmcp.googleapis.com/mcp/v1",
              toolName: invoke.toolName,
              protocolEra: "modern",
            },
            answer: { action: "accept", content: { duration: "always" } },
          },
        }),
        [404],
      ),
      accept(
        api.toolForm({ headers, query: { ...query, threadId: randomUUID() } }),
        [404],
      ),
      accept(
        api.tools({
          headers: agent,
          body: { ...invoke, action: "resume", requestId: query.requestId },
        }),
        [409],
      ),
    ]);
    const ready = await accept(
      answer(local.body.requestId, { duration: "1h" }),
      [200],
    );
    expect(ready.body).toMatchObject({
      kind: "ready",
      server: "gmail",
      arguments: call.arguments,
    });
    const permitted = await run.firewallGmail(undefined, [200]);
    expect(permitted.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Bearer gmail-access-token" },
    });
    const provider = await accept(run.confirm(call.arguments), [200]);
    expect(provider.body).toMatchObject({
      kind: "approval",
      source: "provider",
    });
    await accept(api.toolForm({ headers, query }), [404]);
    await accept(resume(local.body.requestId), [409]);
    if (provider.body.kind !== "approval") {
      throw new Error("Expected Google confirmation");
    }
    expect(
      (
        await accept(
          answer(provider.body.requestId, { approval_choice: "DENY_ONCE" }),
          [200],
        )
      ).body.kind,
    ).toBe("refused");
    await accept(resume(provider.body.requestId), [409]);
    const next = await accept(run.confirm(call.arguments), [200]);
    if (next.body.kind !== "approval" || next.body.source !== "provider") {
      throw new Error("Expected Google confirmation");
    }
    const { requestId } = next.body;
    // A free-text value that starts with "deny_" is not a refusal.
    const content = { approval_choice: "ALLOW_ONCE", label: "deny_list" };
    await saveAnswer(requestId, content);
    await accept(
      api.tools({
        headers: agent,
        body: {
          ...invoke,
          toolName: "search_threads",
          action: "resume",
          requestId,
        },
      }),
      [409],
    );
    const resumed = await accept(resume(requestId), [200]);
    expect(resumed.body).toMatchObject({
      kind: "ready",
      server: "gmail",
      arguments: call.arguments,
      replay: {
        key: "decision",
        state: "provider-state",
        answer: { action: "accept", content },
      },
    });
    const continuation = {
      arguments: call.arguments,
      inputResponses: { decision: { action: "accept", content } },
      requestState: "provider-state",
    };
    // Only one of two identical requests can consume a member's provider answer.
    const send = () => {
      return run.firewallGmail(
        { ...continuation, confirmationId: requestId },
        [200, 403],
      );
    };
    const results = await Promise.all([send(), send()]);
    expect(
      results
        .map((r) => {
          return r.status;
        })
        .sort(),
    ).toStrictEqual([200, 403]);
    await accept(
      api.toolForm({ headers, query: { threadId, requestId } }),
      [404],
    );
    await accept(resume(requestId), [409]);
    const another = await accept(run.confirm(call.arguments), [200]);
    if (another.body.kind !== "approval") {
      throw new Error("Expected a provider prompt");
    }
    await saveAnswer(another.body.requestId, content);
    await run.firewallGmail(
      {
        ...continuation,
        confirmationId: another.body.requestId,
        arguments: { id: "changed" },
      },
      [403],
    );
    await run.firewallGmail(
      { ...continuation, confirmationId: another.body.requestId },
      [200],
    );

    const { body } = await accept(
      grants.get({ headers, query: target }),
      [200],
    );
    expect(body.grants).toMatchObject([
      { permission: "create_filter", action: "allow" },
    ]);
    const grantedAgain = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [
            { permission: "search_threads", action: "deny" },
            { permission: "create_filter", action: "allow", expiresIn: "7d" },
          ],
        },
      }),
      [200],
    );
    const deadline = grantedAgain.body.grants[0]?.expiresAt;
    if (!deadline) {
      throw new Error("Expected a grant deadline");
    }
    const retained = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [{ permission: "create_filter", action: "allow" }],
        },
      }),
      [200],
    );
    expect(retained.body.grants).toStrictEqual(grantedAgain.body.grants);
    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const history = await accept(
      audit.list({ headers, query: { action: "permission.changed" } }),
      [200],
    );
    expect(
      history.body.events.flatMap(({ details }) => {
        return (
          details.permissions?.filter((grant) => {
            return grant.expiresAt === deadline;
          }) ?? []
        );
      }),
    ).toStrictEqual([
      { permission: "create_filter", action: "allow", expiresAt: deadline },
    ]);
    mockNow(Date.parse(deadline) - 1);
    const gmail = "https://gmailmcp.googleapis.com/mcp/v1";
    await expect(syncTools(invoke)).resolves.toMatchObject([
      {
        state: "available",
        nextSyncAt: deadline,
        networkPolicy: { mcpTools: { [gmail]: ["create_filter"] } },
      },
    ]);
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual(grantedAgain.body.grants);
    mockNow(Date.parse(deadline));
    await expect(syncTools(invoke)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: { mcpTools: { [gmail]: [] } },
      },
    ]);
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual([
      { permission: "create_filter", action: "deny", expiresAt: null },
      { permission: "search_threads", action: "deny", expiresAt: null },
    ]);
    const saved = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "replace",
          grants: [],
        },
      }),
      [200],
    );
    expect(saved.body.grants).toStrictEqual([]);
    const afterReset = await accept(
      catalog.permissions({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    expect(
      afterReset.body.permissions.permissions.map(({ name }) => {
        return name;
      }),
    ).not.toContain("create_filter");
    await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [{ permission: "create_filter", action: "allow" }],
        },
      }),
      [400],
    );
    expect(
      (await accept(grants.get({ headers, query: notion.target }), [200])).body
        .grants,
    ).toHaveLength(4);
    clearMockNow();
    const restored = await accept(
      grants.apply({
        headers,
        body: { target: notion.target, mode: "replace", grants: [] },
      }),
      [200],
    );
    expect(restored.body.grants).toStrictEqual([]);
    await expect(syncTools(account)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          deny: expect.arrayContaining(["read_page"]),
          mcpTools: {
            "https://mcp.notion.com/mcp": [],
            "https://mcp.notion.com/comments": ["read_comment"],
          },
        },
      },
    ]);
    const again = await accept(
      api.tools({ headers: agent, body: readPage }),
      [200],
    );
    expect(again.body).toMatchObject({ kind: "approval", source: "okou" });
  }

  async function checkCredentialRenewal(
    run: ToolRun,
    setup: ReturnType<typeof workspaceCatalog>,
  ) {
    const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
      connectorPermissionsContract,
    );
    const { api, agent, invoke, answer, saveAnswer, resume, execution, runId } =
      run;
    expect(execution.connectorRuntimeTargets).toContainEqual(
      expect.objectContaining(target),
    );
    const gmailEndpoint = "https://gmailmcp.googleapis.com/mcp/v1";
    const initial = ["create_filter", "search_threads"];
    expect(execution.networkPolicies?.gmail).toMatchObject({
      unknownPolicy: "allow",
      deny: [],
      mcpTools: { [gmailEndpoint]: initial },
    });
    const sync = setupApp({ context, routes: runnersRoutes })(
      runnersConnectorRuntimeSyncContract,
    );
    const checkGmailPolicy = async (allowed: string[]) => {
      const response = await accept(
        sync.sync({
          headers: {
            authorization:
              "Bearer vm0_official_" + env("OFFICIAL_RUNNER_SECRET"),
          },
          params: { runId },
          body: { targets: [{ ...target, sourceId: invoke.connectionId }] },
        }),
        [200],
      );
      expect(response.body.results).toMatchObject([
        {
          target,
          state: "available",
          networkPolicy: { mcpTools: { [gmailEndpoint]: allowed } },
        },
      ]);
    };
    await checkGmailPolicy(initial);
    await createFirewallApi(context).requestFirewallAuth(
      { authorization: "Bearer " + execution.firewallToken },
      {
        authHeaders: {
          Authorization: "Bearer " + secretTemplate("GMAIL_TOKEN"),
        },
        secretConnectorMap: { GMAIL_TOKEN: "gmail" },
        secretConnectorMetadataMap: {
          GMAIL_TOKEN: {
            sourceType: "connector",
            sourceId: invoke.connectionId,
          },
        },
      },
      [424],
    );
    const prior = await accept(grants.get({ headers, query: target }), [200]);
    expect(prior.body.grants).toHaveLength(3);
    const listed = await accept(api.list({ headers: agent }), [200]);
    expect(listed.body.connectors).toContainEqual(
      expect.objectContaining({
        slug: invoke.slug,
        server: "gmail",
        toolPermissions: expect.objectContaining({ allowed: initial }),
      }),
    );
    await accept(
      grants.apply({ headers, body: { target, mode: "replace", grants: [] } }),
      [200],
    );
    const refreshes: string[] = [];
    server.use(
      http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
        const fields = new URLSearchParams(await request.text());
        refreshes.push(fields.get("refresh_token") ?? "");
        return HttpResponse.json({
          access_token: "gmail-access-token",
          token_type: "Bearer",
          scope: "https://www.googleapis.com/auth/gmail.modify",
          expires_in: 3600,
        });
      }),
    );
    mockNow(now() + 3_580_000);
    const call = {
      ...invoke,
      action: "call" as const,
      arguments: { id: "original" },
    };
    const local = await accept(
      api.tools({ headers: agent, body: call }),
      [200],
    );
    if (local.body.kind !== "approval") {
      throw new Error("Expected local approval");
    }
    expect(refreshes).toStrictEqual([]);
    // The approval takes effect immediately, even if Chat has not resumed.
    await saveAnswer(local.body.requestId, { duration: "always" });
    await checkGmailPolicy(initial);
    const auth = await run.firewallGmail(undefined, [200]);
    expect(auth.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Bearer gmail-access-token" },
    });
    expect(refreshes).toStrictEqual(["gmail-refresh-token"]);
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual([
      { permission: invoke.toolName, action: "allow", expiresAt: null },
    ]);
    await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "replace",
          grants: [],
        },
      }),
      [200],
    );
    await checkGmailPolicy(["search_threads"]);
    // Consuming an older approval cannot override a later reset.
    await accept(resume(local.body.requestId), [409]);
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual([]);
    const fresh = await accept(
      api.tools({ headers: agent, body: call }),
      [200],
    );
    if (fresh.body.kind !== "approval" || fresh.body.source !== "okou") {
      throw new Error("Expected a member approval");
    }
    const resumed = await accept(
      answer(fresh.body.requestId, { duration: "always" }),
      [200],
    );
    expect(resumed.body).toMatchObject({
      kind: "ready",
      server: "gmail",
      arguments: call.arguments,
    });
    await checkGmailPolicy(initial);
    await run.firewallGmail(undefined, [200]);
    // A matching digest and version need only the pointer, even if the release object is unavailable.
    setup.corruptCandidate();
    expect((await setup.sync()).body.outcome).toBe("unchanged");
    setup.restoreCandidate();
    const inventory = await accept(api.list({ headers: agent }), [200]);
    expect(inventory.body.connectors).toContainEqual(
      expect.objectContaining({
        slug: "gmail",
        connectionId: invoke.connectionId,
      }),
    );
  }

  async function checkTeamApprovals(run: ToolRun) {
    const question = "x".repeat(MCP_ELICITATION_MAX_MESSAGE_LENGTH);
    const { api, actor, threadId, invoke, agent, answer, resume } = run;
    await Promise.all(
      [
        "update_draft",
        "send_message",
        "forward_message",
        "reply_to_message",
      ].map((toolName) => {
        return accept(
          api.tools({
            headers: agent,
            body: {
              ...invoke,
              action: "call",
              toolName,
              arguments: { draftId: "reviewed" },
            },
          }),
          [404],
        );
      }),
    );
    const permissions = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const detail = async () => {
      const response = await accept(
        permissions.permissions({
          headers,
          params: { connectorSlug: "gmail" },
        }),
        [200],
      );
      return response.body.permissions;
    };
    // Personal permissions are scoped to this member.
    expect(
      (await detail()).permissions
        .map((tool) => {
          return tool.name;
        })
        .sort(),
    ).toStrictEqual(["search_threads", "trash_message"]);
    const search = {
      ...invoke,
      action: "call" as const,
      toolName: "search_threads",
      arguments: { id: "x".repeat(MCP_ELICITATION_MAX_INVOCATION_BYTES - 512) },
    };
    expect(Buffer.byteLength(JSON.stringify(search))).toBeLessThan(
      MCP_ELICITATION_MAX_INVOCATION_BYTES,
    );
    await accept(api.tools({ headers: agent, body: search }), [400]);
    const budget = MCP_ELICITATION_MAX_INVOCATION_BYTES / 2;
    const id = "x".repeat(
      budget - Buffer.byteLength(JSON.stringify({ id: "" })),
    );
    // The request can fit while the account binding and one-time token do not.
    const limit = MCP_ELICITATION_MAX_INVOCATION_BYTES;
    const oversized = await accept(
      run.confirm({ id }, search.toolName, question, limit - 1),
      [400],
    );
    expect(oversized.body.error.message).toContain("256 KiB");
    const atLimit = await accept(
      run.confirm({ id }, search.toolName, question, limit - 2048),
      [200],
    );
    if (
      atLimit.body.kind !== "approval" ||
      atLimit.body.source !== "provider"
    ) {
      throw new Error("Expected Google confirmation");
    }
    const questionForm = await accept(
      api.toolForm({
        headers,
        query: { threadId, requestId: atLimit.body.requestId },
      }),
      [200],
    );
    expect(questionForm.body.payload).toMatchObject({
      message: question,
      toolContext: expect.stringContaining("gmail · search_threads · "),
    });
    if (!("token" in questionForm.body)) {
      throw new Error("Expected a pending provider confirmation");
    }
    // An oversized answer cannot consume the form. A shorter one still works below.
    const tooLarge = await accept(
      api.answerToolForm({
        headers,
        body: {
          threadId,
          requestId: atLimit.body.requestId,
          token: questionForm.body.token,
          answer: {
            action: "accept",
            content: {
              approval_choice: "ALLOW_ONCE",
              label: "字".repeat(2000),
            },
          },
        },
      }),
      [400],
    );
    expect(tooLarge.body.error.message).toContain("256 KiB");
    const result = await accept(
      api.tools({
        headers: agent,
        body: {
          ...invoke,
          action: "call",
          arguments: { id: "review" },
        },
      }),
      [200],
    );
    if (result.body.kind !== "approval") {
      throw new Error("Expected a permission request");
    }
    const query = { threadId, requestId: result.body.requestId };
    for (const { requestId, actionUrl } of [atLimit.body, result.body]) {
      const parsed = parseElicitationActionUrlParts(
        new URL(actionUrl),
        actionUrl,
      );
      expect(parsed).toMatchObject({ requestId, threadId });
      expect(parsed?.payload).toStrictEqual({
        v: 1,
        confirmation: "member",
        message: "Review this connector request in Okou.",
        requestedSchema: { type: "object", properties: {} },
      });
    }
    const form = await accept(api.toolForm({ headers, query }), [200]);
    if (!("token" in form.body)) {
      throw new Error("Expected an unanswered tool request");
    }
    expect(form.body.source).toBe("okou");
    const body = { ...query, token: form.body.token };
    const approval = {
      ...body,
      answer: { action: "accept" as const, content: { duration: "always" } },
    };
    // Both the member session and the matching one-time token are required.
    await accept(api.answerToolForm({ headers: agent, body: approval }), [403]);
    await accept(
      api.answerToolForm({
        headers,
        body: { ...approval, token: randomUUID() },
      }),
      [404],
    );
    const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );
    await accept(
      org.setReverification({ headers, body: { enabled: true } }),
      [200],
    );
    const blocked = await accept(
      api.answerToolForm({ headers, body: approval }),
      [403],
    );
    expect(blocked.body.error.code).toBe("REVERIFICATION_REQUIRED");
    // The provider's question needs a member session but grants no access and skips reverification.
    await run.saveAnswer(atLimit.body.requestId, {
      approval_choice: "ALLOW_ONCE",
    });
    const declined = await accept(
      api.answerToolForm({
        headers,
        body: { ...body, answer: { action: "decline" } },
      }),
      [200],
    );
    expect(declined.body.refused).toBeTruthy();
    await accept(api.toolForm({ headers: agent, query }), [403]);
    const reopened = await accept(api.toolForm({ headers, query }), [200]);
    expect(reopened.body).toStrictEqual({
      payload: form.body.payload,
      callback: declined.body,
    });
    const resumed = await accept(
      api.tools({
        headers: agent,
        body: { ...invoke, action: "resume", requestId: query.requestId },
      }),
      [200],
    );
    expect(resumed.body.kind).toBe("refused");

    // A new request after verification can create a member-only permission.
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          userId: actor.userId,
          orgId: actor.orgId,
          orgRole: "org:admin",
          has: ({ reverification }: { reverification: string }) => {
            return reverification === "moderate";
          },
        };
      },
    });
    const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
      connectorPermissionsContract,
    );
    const call = {
      ...invoke,
      action: "call" as const,
      arguments: { id: "member" },
    };
    const request = async () => {
      const { body } = await accept(
        api.tools({ headers: agent, body: call }),
        [200],
      );
      if (body.kind !== "approval" || body.source !== "okou") {
        throw new Error("Expected member approval");
      }
      const query = { threadId, requestId: body.requestId };
      const form = await accept(api.toolForm({ headers, query }), [200]);
      if (!("token" in form.body)) {
        throw new Error("Expected an unanswered form");
      }
      const { token } = form.body;
      const submit = (duration: string) => {
        return api.answerToolForm({
          headers,
          body: {
            ...query,
            token,
            answer: { action: "accept", content: { duration } },
          },
        });
      };
      return { submit, requestId: body.requestId };
    };
    const local = await request();
    const earlierAccount = await request();
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual([]);
    const at = now();
    mockNow(at);
    // Two submissions race. Only the accepted answer may set the duration.
    const results = await Promise.all([
      local.submit("1h"),
      local.submit("24h"),
    ]);
    const winner = results.findIndex((result) => {
      return result.status === 200;
    });
    expect(winner).toBeGreaterThanOrEqual(0);
    expect([404, 409]).toContain(results[1 - winner]?.status);
    const audit = setupApp({ context, routes: auditEventsRoutes })(
      auditEventsContract,
    );
    const log = await accept(
      audit.list({ headers, query: { action: "verification.checked" } }),
      [200],
    );
    const decisions = log.body.events.map(({ details, outcome }) => {
      return [details.operation, outcome];
    });
    expect(decisions).toContainEqual(["connectorPermissions", "denied"]);
    expect(decisions).toContainEqual(["connectorPermissions", "success"]);
    const expiresAt = new Date(
      at + (winner === 0 ? 1 : 24) * 3_600_000,
    ).toISOString();
    const ready = await accept(resume(local.requestId), [200]);
    expect(ready.body.kind).toBe("ready");
    const provider = await accept(run.confirm({ id: "review" }), [200]);
    if (
      provider.body.kind !== "approval" ||
      provider.body.source !== "provider"
    ) {
      throw new Error("Expected a Google confirmation");
    }
    const inventory = setupApp({ context, routes: runConnectorAccountRoutes })(
      runConnectorAccountsContract,
    );
    const readRules = async () => {
      const response = await accept(
        inventory.list({ headers: agent, query: {} }),
        [200],
      );
      return response.body.permissionGrants;
    };
    const saved = await accept(grants.get({ headers, query: target }), [200]);
    expect(saved.body.grants).toStrictEqual([
      {
        permission: invoke.toolName,
        action: "allow",
        expiresAt,
      },
    ]);
    const inventoryBefore = await readRules();
    expect(inventoryBefore).toStrictEqual([
      {
        target,
        permission: invoke.toolName,
        action: "allow",
        expiresAt,
      },
    ]);
    const summaryCount = async () => {
      const response = await accept(
        permissions.get({ headers, params: { connectorSlug: "gmail" } }),
        [200],
      );
      return response.body.connector.permissionSummary.permissionCount;
    };
    const personal = await detail();
    await expect(summaryCount()).resolves.toBe(3);
    const listing = await accept(permissions.list({ headers }), [200]);
    expect(
      listing.body.connectors.find((entry) => {
        return entry.slug === "gmail";
      })?.permissionSummary.permissionCount,
    ).toBe(3);
    expect(
      personal.permissions
        .map((tool) => {
          return tool.name;
        })
        .sort(),
    ).toStrictEqual(["create_filter", "search_threads", "trash_message"]);
    expect(personal.categories?.categories[invoke.toolName]).toBe("Other");

    // Turning off Team verification must not share the grant or the pending form.
    await accept(
      org.setReverification({ headers, body: { enabled: false } }),
      [200],
    );
    const second = { ...createBddApi(context).user(), orgId: actor.orgId };
    const workflows = createWorkflowsBddApi(context);
    mockGmailConnectorOAuth({
      subject: "another-member",
      email: "other@example.test",
    });
    await workflows.connectConnector(second, "gmail");
    const sessions = createRouteMocks(context).clerk;
    sessions.session(second.userId, second.orgId, second.orgRole);
    const other = await detail();
    await expect(summaryCount()).resolves.toBe(2);
    expect(other.permissions).not.toContainEqual(
      expect.objectContaining({ name: invoke.toolName }),
    );
    expect(other.categories?.categories).not.toHaveProperty(invoke.toolName);
    await accept(
      api.toolForm({
        headers,
        query: { threadId, requestId: provider.body.requestId },
      }),
      [404],
    );
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    // An additional account shares grants but cannot reuse an earlier approval.
    mockGmailConnectorOAuth({
      subject: "additional",
      email: "additional@example.test",
    });
    await workflows.connectConnector(actor, "gmail");
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    await accept(earlierAccount.submit("always"), [409]);
    await expect(readRules()).resolves.toStrictEqual(inventoryBefore);
    await accept(
      answer(provider.body.requestId, { approval_choice: "ALLOW_ONCE" }),
      [409],
    );
  }
});

describe("GET /api/cron/refresh-codex-tokens", () => {
  const context = testContext();
  const {
    CODEX_USAGE_URL,
    HOUR_MS,
    DAY_MS,
    BASE_TIME,
    routes,
    encodeJwt,
    connectCodexMember,
    listCodexProviders,
  } = createCodexRefreshFixture(context);
  const CODEX_REFRESH_URL = "https://auth.openai.com/oauth/token";

  it("counts a blank token as a reconnect outside refresh groups and retries only the failed group", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    mockNow(BASE_TIME);
    const app = await setupApp({ context, routes, isolatePg: true });
    const cronClient = app(cronRefreshCodexTokensContract);

    const accountId = `acct_blank_rt_${randomUUID()}`;
    const member = {
      orgId: `org_blank_rt_${randomUUID()}`,
      userId: `user_blank_rt_${randomUUID()}`,
    };
    const exp7Days = Math.floor((BASE_TIME + 7 * DAY_MS) / 1000);
    const revokedAccessToken = encodeJwt({
      exp: exp7Days,
      jti: "at_blank_rt",
    });

    await connectCodexMember(app, {
      ...member,
      accountId,
      email: "blank-rt@example.test",
      accessToken: revokedAccessToken,
      refreshToken: "   ",
      expSeconds: exp7Days,
    });

    // The blank token is handled before HTTP. Check the exact global totals
    // alongside a group that has two accounts but only one refresh attempt.
    const sharedRefreshToken = `rt_retry_${randomUUID()}`;
    const sharedAccountId = `acct_retry_${randomUUID()}`;
    const revokedRefreshToken = `rt_revoked_${randomUUID()}`;
    const expSoon = Math.floor((BASE_TIME + 4 * HOUR_MS) / 1000);
    for (const token of [
      sharedRefreshToken,
      sharedRefreshToken,
      revokedRefreshToken,
    ]) {
      await connectCodexMember(app, {
        orgId: `org_${randomUUID()}`,
        userId: `user_${randomUUID()}`,
        accountId:
          token === sharedRefreshToken ? sharedAccountId : randomUUID(),
        email: "retry@example.test",
        accessToken: encodeJwt({ exp: expSoon, jti: randomUUID() }),
        refreshToken: token,
        expSeconds: expSoon,
      });
    }

    const attempts: unknown[] = [];
    let retryAttempts = 0;
    server.use(
      http.get(CODEX_USAGE_URL, () => {
        return HttpResponse.json({ detail: "revoked" }, { status: 401 });
      }),
      http.post(CODEX_REFRESH_URL, async ({ request }) => {
        const body = (await request.json()) as { refresh_token?: unknown };
        attempts.push(body.refresh_token);
        if (body.refresh_token === revokedRefreshToken) {
          return HttpResponse.json(
            { error: { code: "refresh_token_reused", message: "reused" } },
            { status: 401 },
          );
        }
        if (body.refresh_token === sharedRefreshToken) {
          retryAttempts += 1;
        }
        if (body.refresh_token !== sharedRefreshToken || retryAttempts === 1) {
          return HttpResponse.json({ error: "unavailable" }, { status: 503 });
        }
        return HttpResponse.json({
          access_token: encodeJwt({ exp: exp7Days, jti: randomUUID() }),
          refresh_token: `rt_recovered_${randomUUID()}`,
        });
      }),
    );

    // Observe 401 while token expiry is 7 days away to arm early refresh.
    await listCodexProviders(app, member);

    mockNow(BASE_TIME + HOUR_MS);
    const cronRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(cronRun.body).toStrictEqual({
      checked: 4,
      groups: 2,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 2,
      failedGroups: 1,
    });
    expect(attempts).toHaveLength(2);
    expect(attempts).toContain(sharedRefreshToken);
    expect(attempts).toContain(revokedRefreshToken);
    attempts.length = 0;

    const [listed] = await listCodexProviders(app, member);
    expect(listed).toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: null,
    });

    mockNow(BASE_TIME + 2 * HOUR_MS);
    const retry = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(retry.body).toStrictEqual({
      checked: 2,
      groups: 1,
      refreshed: 1,
      updatedAccounts: 2,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(attempts).toStrictEqual([sharedRefreshToken]);

    mockNow(BASE_TIME + 3 * HOUR_MS);
    const settledRun = await accept(
      cronClient.refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    expect(settledRun.body).toStrictEqual({
      checked: 0,
      groups: 0,
      refreshed: 0,
      updatedAccounts: 0,
      reconnectMarked: 0,
      failedGroups: 0,
    });
    expect(attempts).toStrictEqual([sharedRefreshToken]);
  });
});

describe("image generation recovery", () => {
  const context = testContext();
  const { AUTH_HEADERS, ONE_DAY_MS, signIn, createFundedOpenAiAdmin } =
    createImageResponseFixture(context);
  it("image-io-responses-014 defers retrieval errors within 24h and expires stale unrecovered jobs in cron", async () => {
    const startMs = Date.parse("2030-07-01T00:00:00Z");
    mockNow(startMs);
    mockEnv("CRON_SECRET", "image-reconcile-cron-secret");

    const isolatedApp = await setupApp({
      context,
      routes: [
        ...billingStatusRoutes,
        ...builtInGenerationRoutes,
        ...cronReconcileImageGenerationsRoutes,
        ...imageIoGenerateRoutes,
        ...userModelPreferenceRoutes,
      ],
      isolatePg: true,
    });
    const cronClient = isolatedApp(cronReconcileImageGenerationsContract);
    const isolatedGenerate = isolatedApp(imageIoGenerateContract);
    const isolatedGeneration = isolatedApp(builtInGenerationContract);
    const admin = await createFundedOpenAiAdmin();
    const openAi = mockOpenAiImageResponses();

    signIn(admin);
    const submitted = await accept(
      isolatedGenerate.post({
        headers: AUTH_HEADERS,
        body: {
          prompt: "A private product illustration",
          size: "1024x1024",
          quality: "medium",
          outputFormat: "png",
        },
      }),
      [202],
    );
    const generationId = submitted.body.generationId;
    const responseId = openAi.submission().id;

    // Simulate repeated upstream 500s on response retrieval.
    server.use(
      http.get(`${OPENAI_RESPONSES_URL}/${responseId}`, () => {
        return HttpResponse.json({ error: "server_error" }, { status: 500 });
      }),
    );

    // Within the 24h window, cron defers recovery without failing or resubmitting.
    const cronHeaders = { authorization: "Bearer image-reconcile-cron-secret" };
    const withinWindow = await accept(
      cronClient.process({ headers: cronHeaders }),
      [200],
    );
    expect(withinWindow.body).toStrictEqual({ processed: 1 });
    expect(openAi.submissions).toHaveLength(1);

    signIn(admin);
    const stillRunning = await accept(
      isolatedGeneration.get({
        headers: AUTH_HEADERS,
        params: { generationId },
      }),
      [200],
    );
    expect(stillRunning.body.status).toBe("running");

    // Once the unstored job reaches 24h old, cron expires it into a terminal failure.
    mockNow(startMs + ONE_DAY_MS);
    const expiredPass = await accept(
      cronClient.process({ headers: cronHeaders }),
      [200],
    );
    expect(expiredPass.body).toStrictEqual({ processed: 1 });
    expect(openAi.submissions).toHaveLength(1);

    signIn(admin);
    const failedRead = await accept(
      isolatedGeneration.get({
        headers: AUTH_HEADERS,
        params: { generationId },
      }),
      [200],
    );
    expect(failedRead.body).toMatchObject({
      generationId,
      status: "failed",
      error: { code: "OPENAI_IMAGE_RECOVERY_EXPIRED" },
    });

    // Next cron pass cleans up the provider response and finds no more active jobs.
    const cleanupPass = await accept(
      cronClient.process({ headers: cronHeaders }),
      [200],
    );
    expect(cleanupPass.body).toStrictEqual({ processed: 0 });
    expect(openAi.deletions).toStrictEqual([responseId]);
  });
});

describe("mail bounce checks", () => {
  const context = testContext();
  const {
    bdd,
    chats,
    mail,
    GMAIL,
    as,
    base64Url,
    mockGmail,
    gmailJson,
    connectGmail,
    gmailMember,
    linked,
    draftOf,
    listThread,
    send,
  } = createGmailDraftFixture(context);
  const MINUTE = 60_000;
  const HOUR = 60 * MINUTE;
  const REPORT_TYPE =
    'multipart/report; report-type=delivery-status; boundary="report"';

  interface BounceCheckCounts {
    readonly due: number;
    readonly checked: number;
    readonly bounced: number;
    readonly skipped: number;
    readonly failed: number;
  }

  const CRON_HEADERS = { authorization: "Bearer test-cron-secret" };

  async function bounceCheck<
    T extends { readonly status: number; readonly body: unknown },
  >(request: Promise<T>) {
    const response = await accept(request, [200]);
    await flushWaitUntilForTest();
    return response.body;
  }

  function checked(counts: Partial<BounceCheckCounts>): BounceCheckCounts {
    return {
      due: 0,
      checked: 0,
      bounced: 0,
      skipped: 0,
      failed: 0,
      ...counts,
    };
  }

  function threadMessage(
    id: string,
    labelIds: readonly string[],
    internalDate: number,
    headers: Readonly<Record<string, string>>,
  ) {
    return {
      id,
      threadId: "bounce-thread",
      labelIds,
      internalDate: String(internalDate),
      payload: {
        headers: Object.entries(headers).map(([name, value]) => {
          return { name, value };
        }),
      },
    };
  }

  function deliveryStatus(...recipients: readonly string[][]): string {
    return [["Reporting-MTA: dns; googlemail.com"], ...recipients]
      .map((block) => {
        return block.join("\r\n");
      })
      .join("\r\n\r\n");
  }

  function bounceReport(
    id: string,
    statusBody: { readonly data?: string; readonly attachmentId?: string },
    format: "flat" | "nested" = "flat",
  ) {
    const statusPart = {
      partId: "1",
      mimeType: "message/delivery-status",
      filename: "",
      headers: [{ name: "Content-Type", value: "message/delivery-status" }],
      body: { size: 1, ...statusBody },
    };
    return {
      id,
      threadId: "bounce-thread",
      payload: {
        partId: "",
        mimeType: "multipart/report",
        filename: "",
        headers: [{ name: "Content-Type", value: REPORT_TYPE }],
        body: { size: 0 },
        parts: [
          {
            partId: "0",
            mimeType: "text/plain",
            filename: "",
            headers: [],
            body: { size: 5, data: base64Url("Oops.") },
          },
          format === "nested"
            ? {
                ...statusPart,
                body: { size: 0 },
                parts: [
                  {
                    partId: "1.0",
                    mimeType: "text/plain",
                    filename: "",
                    headers: [
                      { name: "Reporting-MTA", value: "dns; googlemail.com" },
                    ],
                    body: statusPart.body,
                  },
                ],
              }
            : statusPart,
        ],
      },
    };
  }

  const checkBounceSchedule = async (
    format: "flat" | "nested",
    checkBounces: () => Promise<unknown>,
  ) => {
    const start = Date.parse("2026-12-09T08:00:00.000Z");
    mockNow(start);
    const actor = bdd.user();
    // Later checks run after the first access token expires.
    const gmail = await connectGmail(actor, {
      grantedScope: "https://www.googleapis.com/auth/gmail.modify",
    });
    const thread = await chats.createThread(actor, { model: null });
    mockGmail(gmail.token, { "b-draft": gmailJson("b-draft") }, () => {
      return HttpResponse.json({ id: "b-sent", threadId: "b-thread" });
    });
    const { mailDraftId } = await linked(actor, thread.id, "b-draft");
    const batch = await accept(
      mail.createBatch({
        headers: as(actor),
        body: {
          threadId: thread.id,
          mailDraftIds: [mailDraftId],
          title: "Pilot",
        },
      }),
      [200],
    );
    expect((await send(actor, mailDraftId)).status).toBe(200);

    const sentId = "<b-sent@mail.gmail.com>";
    const sent = threadMessage("b-sent", ["SENT"], start, {
      "Content-Type": "text/plain",
      To: "Ada <ada@example.com>, bob@example.com",
      Cc: "cy@example.com",
      "Message-ID": sentId,
    });
    // An older bounce in the same conversation belongs to an earlier email.
    const earlier = threadMessage("dsn-old", ["INBOX"], start - 10 * MINUTE, {
      "Content-Type": REPORT_TYPE,
      "In-Reply-To": "<earlier@mail.gmail.com>",
      References: "<earlier@mail.gmail.com>",
    });
    const reply = threadMessage("reply", ["INBOX"], start + 3000, {
      "Content-Type": "text/plain",
    });
    const firstReport = threadMessage("dsn-1", ["INBOX"], start + 5000, {
      "Content-Type": REPORT_TYPE,
      "In-Reply-To": sentId,
      References: sentId,
    });
    const laterReport = threadMessage("dsn-2", ["INBOX"], start + 30 * MINUTE, {
      "Content-Type": REPORT_TYPE,
      "In-Reply-To": sentId,
      References: sentId,
    });
    let threadMessages = [sent, earlier, reply, firstReport];
    const failedStatus = deliveryStatus(
      [
        "Final-Recipient: rfc822; ada@example.com",
        "Action: failed",
        "Status: 5.1.1",
        "Diagnostic-Code: smtp; The email account that you tried to reach",
        "  does not exist.",
      ],
      [
        "Final-Recipient: rfc822; bob@example.com",
        "Action: delayed",
        "Status: 4.4.1",
      ],
      [
        "Final-Recipient: rfc822; stranger@example.com",
        "Action: failed",
        "Status: 5.1.1",
      ],
    );
    const fullStatus = deliveryStatus([
      "Final-Recipient: rfc822; BOB@example.com",
      "Action: failed",
      "Status: 5.0.0",
      "Diagnostic-Code: smtp; 552-5.2.2 The recipient's inbox is out of storage space.",
    ]);
    server.use(
      http.get(`${GMAIL}/threads/b-thread`, () => {
        return HttpResponse.json({
          id: "b-thread",
          messages: threadMessages,
        });
      }),
      http.get(`${GMAIL}/messages/dsn-old`, () => {
        return HttpResponse.json(
          bounceReport("dsn-old", {
            data: base64Url(
              deliveryStatus([
                "Final-Recipient: rfc822; cy@example.com",
                "Action: failed",
                "Status: 5.1.1",
              ]),
            ),
          }),
        );
      }),
      http.get(`${GMAIL}/messages/dsn-1`, () => {
        return HttpResponse.json(
          bounceReport("dsn-1", { data: base64Url(failedStatus) }, format),
        );
      }),
      http.get(`${GMAIL}/messages/dsn-2`, () => {
        return HttpResponse.json(
          bounceReport("dsn-2", { attachmentId: "status-part" }, format),
        );
      }),
      http.get(`${GMAIL}/messages/dsn-2/attachments/status-part`, () => {
        return HttpResponse.json({
          size: fullStatus.length,
          data: base64Url(fullStatus),
        });
      }),
    );
    const channel = `user-org:${actor.userId}:${actor.orgId}`;
    const changes = () => {
      return countPublishedTo(context.mocks, {
        channel,
        topic: mailDraftChangedEvent(mailDraftId),
      });
    };
    const publishedBeforeBounce = changes();

    mockNow(start + 30_000);
    await expect(checkBounces()).resolves.toStrictEqual(checked({}));

    mockNow(start + MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, bounced: 1 }),
    );
    const ada = {
      recipient: "ada@example.com",
      reason: "address_not_found",
      bouncedAt: new Date(start + 5000).toISOString(),
    };
    await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
      status: "sent",
      bounces: [ada],
    });
    expect(changes()).toBe(publishedBeforeBounce + 1);
    const read = await accept(
      mail.getBatch({
        headers: as(actor),
        params: { batchId: batch.body.batchId },
      }),
      [200],
    );
    expect(read.body.drafts).toStrictEqual([
      { mailDraftId, provider: "gmail", status: "sent", bounced: true },
    ]);
    const listed = await listThread(actor, thread.id);
    expect(listed.status).toBe(200);
    expect(listed.body).toMatchObject({
      mails: [{ mailDraftId, status: "sent", bounced: true }],
    });

    // The next check waits for its scheduled time and adds nothing new.
    await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    mockNow(start + 10 * MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, checked: 1 }),
    );
    expect(changes()).toBe(publishedBeforeBounce + 1);

    threadMessages = [...threadMessages, laterReport];
    mockNow(start + HOUR + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, bounced: 1 }),
    );
    await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
      bounces: [
        ada,
        {
          recipient: "bob@example.com",
          reason: "mailbox_full",
          bouncedAt: new Date(start + 30 * MINUTE).toISOString(),
        },
      ],
    });
    expect(changes()).toBe(publishedBeforeBounce + 2);

    for (const offset of [6 * HOUR, 24 * HOUR]) {
      mockNow(start + offset + 1000);
      await expect(checkBounces()).resolves.toStrictEqual(
        checked({ due: 1, checked: 1 }),
      );
    }
    mockNow(start + 72 * HOUR);
    return checkBounces();
  };

  it.each(["flat", "nested"] as const)(
    "mail-084 records bounced recipients from the sent thread on schedule and stops after 24 hours (%s DSN)",
    async (format) => {
      // The cron reads due emails across every account.
      const cron = (
        await setupApp({
          context,
          routes: cronCheckMailBouncesRoutes,
          isolatePg: true,
        })
      )(cronCheckMailBouncesContract);
      const checkBounces = () => {
        return bounceCheck(cron.check({ headers: CRON_HEADERS }));
      };
      await expect(
        checkBounceSchedule(format, checkBounces),
      ).resolves.toStrictEqual(checked({}));
    },
  );

  it("mail-085 leaves emails unchecked while bounce status is off and stops when the sent thread is gone", async () => {
    // The cron reads due emails across every account.
    const cron = (
      await setupApp({
        context,
        routes: cronCheckMailBouncesRoutes,
        isolatePg: true,
      })
    )(cronCheckMailBouncesContract);
    const checkBounces = () => {
      return bounceCheck(cron.check({ headers: CRON_HEADERS }));
    };
    const start = Date.parse("2026-12-09T09:00:00.000Z");
    mockNow(start);
    const { actor, gmail, thread } = await gmailMember();
    await createConnectorBddApi(context).updateFeatureSwitches(actor, {
      mailBounceStatus: false,
    });
    mockGmail(gmail.token, { "plain-draft": gmailJson("plain-draft") });
    const plain = await linked(actor, thread.id, "plain-draft");
    expect((await send(actor, plain.mailDraftId)).status).toBe(200);
    // With the bounce switch opted out, the first check ends the schedule without reading Gmail.
    mockNow(start + 2 * MINUTE);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, skipped: 1 }),
    );

    const staff = bdd.user({ orgId: createUniqueStaffOrgIdFixture() });
    const staffGmail = await connectGmail(staff);
    const staffThread = await chats.createThread(staff, { model: null });
    mockGmail(
      staffGmail.token,
      { "gone-draft": gmailJson("gone-draft") },
      () => {
        return HttpResponse.json({ id: "gone-sent", threadId: "gone-thread" });
      },
    );
    server.use(
      http.get(`${GMAIL}/threads/gone-thread`, () => {
        return HttpResponse.json({ error: { code: 404 } }, { status: 404 });
      }),
    );
    const gone = await linked(staff, staffThread.id, "gone-draft");
    expect((await send(staff, gone.mailDraftId)).status).toBe(200);
    mockNow(start + 3 * MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, skipped: 1 }),
    );
    mockNow(start + 2 * HOUR);
    await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    await expect(draftOf(staff, gone.mailDraftId)).resolves.not.toHaveProperty(
      "bounces",
    );
    await expect(draftOf(actor, plain.mailDraftId)).resolves.not.toHaveProperty(
      "bounces",
    );
  });

  it("mail-086 reads each due email once across overlapping runs and leaves unstarted checks due", async () => {
    // The cron reads due emails across every account.
    const cron = (
      await setupApp({
        context,
        routes: cronCheckMailBouncesRoutes,
        isolatePg: true,
      })
    )(cronCheckMailBouncesContract);
    const checkBounces = () => {
      return bounceCheck(cron.check({ headers: CRON_HEADERS }));
    };
    const start = Date.parse("2026-12-09T10:00:00.000Z");
    mockNow(start);
    const actor = bdd.user({ orgId: createUniqueStaffOrgIdFixture() });
    const gmail = await connectGmail(actor);
    const thread = await chats.createThread(actor, { model: null });
    let sends = 0;
    mockGmail(
      gmail.token,
      {
        "one-draft": gmailJson("one-draft"),
        "two-draft": gmailJson("two-draft"),
      },
      () => {
        sends += 1;
        return HttpResponse.json({
          id: `sent-${sends}`,
          threadId: `thread-${sends}`,
        });
      },
    );
    const reads: string[] = [];
    let slowReadUntil: number | null = null;
    server.use(
      http.get(`${GMAIL}/threads/:threadId`, ({ params }) => {
        const threadId = String(params.threadId);
        reads.push(threadId);
        if (slowReadUntil !== null) {
          mockNow(slowReadUntil);
          slowReadUntil = null;
        }
        return HttpResponse.json({
          id: threadId,
          messages: [
            threadMessage(threadId.replace("thread", "sent"), ["SENT"], start, {
              "Content-Type": "text/plain",
              To: "ada@example.com",
              "Message-ID": `<${threadId}@mail.gmail.com>`,
            }),
          ],
        });
      }),
    );
    for (const draftId of ["one-draft", "two-draft"]) {
      const { mailDraftId } = await linked(actor, thread.id, draftId);
      expect((await send(actor, mailDraftId)).status).toBe(200);
    }

    // Two runs at the same time read each due email once between them.
    mockNow(start + MINUTE + 1000);
    await Promise.all([checkBounces(), checkBounces()]);
    expect(new Set(reads)).toStrictEqual(new Set(["thread-1", "thread-2"]));
    expect(reads).toHaveLength(2);

    // A slow read uses up the time budget; the check not started stays due.
    reads.length = 0;
    const tenMinutes = start + 10 * MINUTE + 1000;
    mockNow(tenMinutes);
    slowReadUntil = tenMinutes + 41_000;
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 2, checked: 1 }),
    );
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, checked: 1 }),
    );
    expect(new Set(reads)).toStrictEqual(new Set(["thread-1", "thread-2"]));
    expect(reads).toHaveLength(2);
  });

  it("mail-087 stops checking once every recipient has bounced", async () => {
    // The cron reads due emails across every account.
    const cron = (
      await setupApp({
        context,
        routes: cronCheckMailBouncesRoutes,
        isolatePg: true,
      })
    )(cronCheckMailBouncesContract);
    const checkBounces = () => {
      return bounceCheck(cron.check({ headers: CRON_HEADERS }));
    };
    const start = Date.parse("2026-12-09T11:00:00.000Z");
    mockNow(start);
    const actor = bdd.user({ orgId: createUniqueStaffOrgIdFixture() });
    const gmail = await connectGmail(actor);
    const thread = await chats.createThread(actor, { model: null });
    mockGmail(gmail.token, { "all-draft": gmailJson("all-draft") }, () => {
      return HttpResponse.json({ id: "all-sent", threadId: "all-thread" });
    });
    const { mailDraftId } = await linked(actor, thread.id, "all-draft");
    expect((await send(actor, mailDraftId)).status).toBe(200);
    const reads: string[] = [];
    server.use(
      http.get(`${GMAIL}/threads/all-thread`, () => {
        reads.push("all-thread");
        return HttpResponse.json({
          id: "all-thread",
          messages: [
            threadMessage("all-sent", ["SENT"], start, {
              "Content-Type": "text/plain",
              To: "ada@example.com",
              Cc: "Bob <BOB@example.com>",
              "Message-ID": "<all-sent@mail.gmail.com>",
            }),
            threadMessage("dsn-all", ["INBOX"], start + 5000, {
              "Content-Type": REPORT_TYPE,
              "In-Reply-To": "<all-sent@mail.gmail.com>",
              References: "<all-sent@mail.gmail.com>",
            }),
          ],
        });
      }),
      http.get(`${GMAIL}/messages/dsn-all`, () => {
        return HttpResponse.json(
          bounceReport("dsn-all", {
            data: base64Url(
              deliveryStatus(
                [
                  "Final-Recipient: rfc822; ada@example.com",
                  "Action: failed",
                  "Status: 5.1.1",
                ],
                [
                  "Final-Recipient: rfc822; bob@example.com",
                  "Action: failed",
                  "Status: 5.1.1",
                ],
              ),
            ),
          }),
        );
      }),
    );

    mockNow(start + MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, bounced: 1 }),
    );
    await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
      bounces: [
        { recipient: "ada@example.com", reason: "address_not_found" },
        { recipient: "BOB@example.com", reason: "address_not_found" },
      ],
    });

    // Nothing is left to find, so the later checks never run.
    for (const offset of [10 * MINUTE, HOUR, 6 * HOUR, 24 * HOUR]) {
      mockNow(start + offset + 1000);
      await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    }
    expect(reads).toStrictEqual(["all-thread"]);
  });

  it("mail-088 records only the bounces that report on the sent email", async () => {
    // The cron reads due emails across every account.
    const cron = (
      await setupApp({
        context,
        routes: cronCheckMailBouncesRoutes,
        isolatePg: true,
      })
    )(cronCheckMailBouncesContract);
    const checkBounces = () => {
      return bounceCheck(cron.check({ headers: CRON_HEADERS }));
    };
    const start = Date.parse("2026-12-09T12:00:00.000Z");
    mockNow(start);
    const actor = bdd.user({ orgId: createUniqueStaffOrgIdFixture() });
    const gmail = await connectGmail(actor);
    const thread = await chats.createThread(actor, { model: null });
    mockGmail(gmail.token, { "own-draft": gmailJson("own-draft") }, () => {
      return HttpResponse.json({ id: "own-sent", threadId: "own-thread" });
    });
    const { mailDraftId } = await linked(actor, thread.id, "own-draft");
    expect((await send(actor, mailDraftId)).status).toBe(200);
    const sentId = "<own-sent@mail.gmail.com>";
    const laterId = "<later-sent@mail.gmail.com>";
    server.use(
      http.get(`${GMAIL}/threads/own-thread`, () => {
        return HttpResponse.json({
          id: "own-thread",
          messages: [
            threadMessage("own-sent", ["SENT"], start, {
              "Content-Type": "text/plain",
              To: "ada@example.com",
              Cc: "bob@example.com",
              "Message-ID": sentId,
            }),
            // A later reply to Ada in the same conversation bounces on its own.
            threadMessage("later-sent", ["SENT"], start + 2000, {
              "Content-Type": "text/plain",
              To: "ada@example.com",
              "Message-ID": laterId,
              References: sentId,
            }),
            threadMessage("dsn-later", ["INBOX"], start + 4000, {
              "Content-Type": REPORT_TYPE,
              "In-Reply-To": laterId,
              References: `${sentId} ${laterId}`,
            }),
            // A report without reply headers names the email in its status fields.
            threadMessage("dsn-own", ["INBOX"], start + 5000, {
              "Content-Type": REPORT_TYPE,
            }),
          ],
        });
      }),
      http.get(`${GMAIL}/messages/dsn-later`, () => {
        return HttpResponse.json(
          bounceReport("dsn-later", {
            data: base64Url(
              deliveryStatus([
                "Final-Recipient: rfc822; ada@example.com",
                "Action: failed",
                "Status: 5.2.2",
              ]),
            ),
          }),
        );
      }),
      http.get(`${GMAIL}/messages/dsn-own`, () => {
        return HttpResponse.json(
          bounceReport("dsn-own", {
            data: base64Url(
              [
                `Reporting-MTA: dns; googlemail.com\r\nX-Original-Message-ID: ${sentId}`,
                "Final-Recipient: rfc822; bob@example.com\r\nAction: failed\r\nStatus: 5.1.1",
              ].join("\r\n\r\n"),
            ),
          }),
        );
      }),
    );

    mockNow(start + MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, bounced: 1 }),
    );
    await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
      bounces: [
        {
          recipient: "bob@example.com",
          reason: "address_not_found",
          bouncedAt: new Date(start + 5000).toISOString(),
        },
      ],
    });
  });
});

describe("memory version retention", () => {
  const context = testContext();
  const CRON_SECRET = "memory-retention-cron-secret";
  const R2_ENDPOINT = "https://memory-retention.r2.example.com";
  const HOUR_MS = 60 * 60 * 1000;
  const CHECKLIST = "Launch checklist.";
  const ROLLOUT = "Launch checklist and rollout owner.";

  type RunnerMemory = ReturnType<typeof createPublicRunnerMemory>;

  function notes(content: string) {
    return [{ path: "notes.md", content }];
  }

  /** Run the operator sweep as it happens the given number of hours later. */
  async function hoursLater<T>(hours: number, sweep: () => Promise<T>) {
    return await withMockNowForTest(now() + hours * HOUR_MS, sweep);
  }

  function storedObjects(memory: RunnerMemory, versionId: string) {
    return [...memory.objects.keys()]
      .filter((key) => {
        return key.includes(`/${versionId}/`);
      })
      .sort();
  }

  /** Serve the case's uploaded objects at the R2 HTTP boundary. */
  function mockR2Storage(
    memory: RunnerMemory,
    beforeDelete?: (keys: readonly string[]) => Promise<void>,
  ) {
    mockEnv("S3_ENDPOINT", R2_ENDPOINT);
    mockEnv("S3_FORCE_PATH_STYLE", "true");
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const bucketPath = `/${bucket}`;
    context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
    server.use(
      http.head(`${R2_ENDPOINT}${bucketPath}/*`, ({ request }) => {
        const path = new URL(request.url).pathname;
        const key = decodeURIComponent(path.slice(bucketPath.length + 1));
        const bytes = memory.objects.get(key);
        return bytes
          ? new HttpResponse(null, {
              headers: { "Content-Length": String(bytes.length) },
            })
          : new HttpResponse(null, { status: 404 });
      }),
      http.post(`${R2_ENDPOINT}${bucketPath}`, async ({ request }) => {
        expect(new URL(request.url).searchParams.has("delete")).toBeTruthy();
        const body = parseDocument(await request.text(), { xmlMode: true });
        const keys = DomUtils.getElementsByTagName("Key", body.children).map(
          (node) => {
            return DomUtils.textContent(node);
          },
        );
        expect(keys.length).toBeGreaterThan(0);
        await beforeDelete?.(keys);
        for (const key of keys) {
          memory.objects.delete(key);
        }
        const deleted = keys.map((key) => {
          return `<Deleted><Key>${escapeUTF8(key)}</Key></Deleted>`;
        });
        return HttpResponse.xml(
          `<DeleteResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">${deleted.join("")}</DeleteResult>`,
        );
      }),
    );
  }

  it(
    "memory-version-retention-002 makes a Run prepare again when it reuses a version retention is deleting",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CRON_SECRET", CRON_SECRET);
      const retention = (
        await setupApp({
          context,
          routes: cronPruneMemoryVersionsRoutes,
          isolatePg: true,
        })
      )(cronPruneMemoryVersionsContract);
      const prune = () => {
        return accept(
          retention.prune({
            headers: { authorization: `Bearer ${CRON_SECRET}` },
          }),
          [200],
        );
      };
      const memory = createPublicRunnerMemory(context);
      const deletionStarted = createDeferredPromise<readonly string[]>(
        context.signal,
      );
      const deletionGate = createDeferredPromise<void>(context.signal);
      mockR2Storage(memory, async (keys) => {
        if (!deletionStarted.settled()) {
          deletionStarted.resolve(keys);
        }
        await deletionGate.promise;
      });
      await memory.run(async () => {
        await memory.initializeNative();
        memory.installObjects();
        const first = await memory.startExecution("Write the launch checklist");
        const checklist = await memory.publish(first, notes(CHECKLIST));
        const checklistObjects = storedObjects(memory, checklist);
        expect(checklistObjects).toHaveLength(2);
        const second = await memory.startExecution("Add the rollout owner");
        const rollout = await memory.publish(second, notes(ROLLOUT));
        const reviver = await memory.startExecution("Bring back the checklist");
        const files = [storageTextFile("notes.md", CHECKLIST)];
        const writeback = {
          runId: reviver.run.runId,
          storageId: reviver.memory.storageId,
        };
        const reused = await memory.webhooks.requestAgentStoragePrepare(
          { ...writeback, files },
          reviver.headers,
          [200],
        );
        expect(reused.body).toMatchObject({
          versionId: checklist,
          existing: true,
        });

        await flushWaitUntilForTest();
        const sweeping = hoursLater(48, prune);
        const committing = (async () => {
          const keys = await Promise.race([
            deletionStarted.promise,
            sweeping.then(() => {
              throw new Error("Expected the sweep to reach the R2 deletion");
            }),
          ]);
          expect(keys).toStrictEqual(expect.arrayContaining(checklistObjects));
          // The fenced version cannot be reused while its objects are deleted.
          await memory.webhooks.requestAgentStorageCommit(
            {
              ...writeback,
              parentVersionId: rollout,
              versionId: checklist,
              files,
            },
            reviver.headers,
            [409],
          );
        })().finally(() => {
          if (!deletionGate.settled()) {
            deletionGate.resolve();
          }
        });
        await joinAll([committing, sweeping]);
        expect(storedObjects(memory, checklist)).toStrictEqual([]);
      });
    },
  );

  it(
    "memory-version-retention-003 deletes a version a day after it leaves HEAD and makes a Run that reused it upload it again",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CRON_SECRET", CRON_SECRET);
      const retention = (
        await setupApp({
          context,
          routes: cronPruneMemoryVersionsRoutes,
          isolatePg: true,
        })
      )(cronPruneMemoryVersionsContract);
      const prune = () => {
        return accept(
          retention.prune({
            headers: { authorization: `Bearer ${CRON_SECRET}` },
          }),
          [200],
        );
      };
      const memory = createPublicRunnerMemory(context);
      mockR2Storage(memory);
      await memory.run(async () => {
        await memory.initializeNative();
        memory.installObjects();
        const first = await memory.startExecution("Write the launch checklist");
        const checklist = await memory.publish(first, notes(CHECKLIST));
        const second = await memory.startExecution("Add the rollout owner");
        const rollout = await memory.publish(second, notes(ROLLOUT));
        const checklistObjects = storedObjects(memory, checklist);
        expect(checklistObjects).toHaveLength(2);
        expect(storedObjects(memory, rollout)).toHaveLength(2);
        await flushWaitUntilForTest();

        // The replaced HEAD stays available during the one-day retention window.
        await hoursLater(12, prune);
        expect(storedObjects(memory, checklist)).toStrictEqual(
          checklistObjects,
        );

        const reviver = await memory.startExecution("Bring back the checklist");
        const files = [storageTextFile("notes.md", CHECKLIST)];
        const writeback = {
          runId: reviver.run.runId,
          storageId: reviver.memory.storageId,
        };
        const reused = await memory.webhooks.requestAgentStoragePrepare(
          { ...writeback, files },
          reviver.headers,
          [200],
        );
        expect(reused.body).toMatchObject({
          versionId: checklist,
          existing: true,
        });
        await flushWaitUntilForTest();

        // A day after it left HEAD, retention removes it before the Run commits it.
        await hoursLater(48, prune);
        expect(storedObjects(memory, checklist)).toStrictEqual([]);
        const retired = await memory.webhooks.requestAgentStorageCommit(
          {
            ...writeback,
            parentVersionId: rollout,
            versionId: checklist,
            files,
          },
          reviver.headers,
          [409],
        );
        expect(retired.body).toMatchObject({ error: { code: "CONFLICT" } });

        // Preparing again issues uploads, so the Run publishes a fresh copy.
        const restored = await memory.prepare(reviver, notes(CHECKLIST));
        expect(restored.versionId).toBe(checklist);
        const committed = await memory.webhooks.requestAgentStorageCommit(
          {
            ...writeback,
            parentVersionId: rollout,
            versionId: checklist,
            files: restored.files,
          },
          reviver.headers,
          [200],
        );
        expect(committed.body).toMatchObject({ versionId: checklist });
        await memory.completePublication(reviver, checklist);
        await flushWaitUntilForTest();

        // The restored HEAD survives later sweeps; the version it replaced goes.
        await hoursLater(48, prune);
        expect(storedObjects(memory, checklist)).toHaveLength(2);
        expect(storedObjects(memory, rollout)).toStrictEqual([]);
      });
    },
  );

  it(
    "skips peer warming when deleting all files recreates the retired empty Memory archive",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CRON_SECRET", CRON_SECRET);
      const retention = (
        await setupApp({
          context,
          routes: cronPruneMemoryVersionsRoutes,
          isolatePg: true,
        })
      )(cronPruneMemoryVersionsContract);
      const memory = createPublicRunnerMemory(context);
      await memory.run(async () => {
        const group = await memory.initializeNative();
        memory.installObjects();
        const first = await memory.startExecution("Write the launch checklist");
        await memory.api.registerDirectRunner(group, {
          hostname: "peer.example.com",
        });
        const warmed: string[] = [];
        server.use(
          http.post(/\/control\/memory-warm$/, ({ request }) => {
            warmed.push(request.url);
            return new HttpResponse(null, { status: 202 });
          }),
        );
        await memory.publish(first, notes(CHECKLIST));
        await flushWaitUntilForTest();
        expect(warmed).toHaveLength(1);

        await hoursLater(48, () => {
          return accept(
            retention.prune({
              headers: { authorization: `Bearer ${CRON_SECRET}` },
            }),
            [200],
          );
        });
        // A fresh tar.gz has nonzero size even when its manifest has no files.
        const clear = await memory.startExecution("Remove all notes");
        const empty = await memory.publish(clear, []);
        expect(empty).toBe(first.memory.versionId);
        await flushWaitUntilForTest();
        expect(warmed).toHaveLength(1);
      });
    },
  );
});

describe("RUN-03: run lifecycle completion, cancellation, and runner authentication", () => {
  const context = testContext();
  const {
    CLAUDE_MODEL,
    webhooksAgentCompleteApi,
    captureRunContextIngest,
    sandboxHeaders,
    setupNativeRunMember,
  } = createRunCompletionFixture(context);

  it(
    "records a stale Run timeout through sandbox cleanup and preserves it on late completion",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      // Sandbox cleanup expires Runner registrations across all groups.
      const cronCleanupSandboxesApi = (
        await setupApp({
          context,
          routes: cronCleanupSandboxesRoutes,
          isolatePg: true,
        })
      )(cronCleanupSandboxesContract);
      const setup = await setupNativeRunMember();
      const ingest = captureRunContextIngest();
      const launched = await setup.launchChatRun({
        prompt: "A Run whose Runner stops sending heartbeats",
        model: CLAUDE_MODEL,
      });
      const cleanup = await withMockNowForTest(now() + 6 * 60_000, () => {
        return accept(
          cronCleanupSandboxesApi.cleanup({
            headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
          }),
          [200],
        );
      });
      expect(cleanup.body.results).toContainEqual(
        expect.objectContaining({ runId: launched.runId, status: "cleaned" }),
      );
      launched.trackedEntry.done = true;

      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(launched.execution.sandboxToken),
          body: { runId: launched.runId, exitCode: 1 },
        }),
        [200],
      );
      await expect(ingest.completions(launched.runId)).resolves.toMatchObject([
        {
          status: "timeout",
          orgId: setup.actor.orgId,
          chatThreadId: launched.threadId,
          failureReason: "unknown",
          framework: "claude-code",
          triggerSource: "web",
          selectedModel: CLAUDE_MODEL,
          runnerHostname: setup.registeredRunner.hostname,
          runnerId: setup.registeredRunner.runnerId,
          runnerHeartbeatGeneration: setup.registeredRunner.heartbeatGeneration,
          sandboxStartupPath: null,
          startedAt: expect.any(String),
        },
      ]);
    },
  );
});

describe("browser window reconciliation", () => {
  const context = testContext();
  const { fixtures, activeInstance, invalidation, invalidations } =
    createBrowserInvalidationFixture(context);
  beforeEach(() => {
    mockNow(START);
  });
  it(
    "invalidates only the expired chat when reconciliation keeps a sibling window alive",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const cronApp = await setupApp({
        context,
        routes: cronBrowserReconcileRoutes,
        isolatePg: true,
      });
      const cron = cronApp(cronBrowserReconcileContract);
      const { owned, start, provider } = await fixtures.fixture();
      const first = await start();
      const sibling = await start();
      const instanceId = activeInstance(await fixtures.open(first));
      expect(activeInstance(await fixtures.open(sibling))).toBe(instanceId);

      mockNow(START + 9 * MINUTE);
      expect(activeInstance(await fixtures.renew(sibling))).toBe(instanceId);
      mockNow(START + 11 * MINUTE);
      const invalidationsBeforeClose: ReturnType<typeof invalidations>[] = [];
      provider.native.beforeCloseWindowReply = () => {
        invalidationsBeforeClose.push(invalidations());
      };
      const result = await accept(
        cron.reconcile({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );

      expect(result.body).toMatchObject({ stopped: 0, errors: 0 });
      expect(invalidationsBeforeClose).toStrictEqual([
        [invalidation(owned.runnerGroup, first.runId, instanceId)],
      ]);
      expect(invalidations()).toStrictEqual([
        invalidation(owned.runnerGroup, first.runId, instanceId),
      ]);
      expect((await fixtures.view(first)).status).toBe("suspended");
      expect(activeInstance(await fixtures.view(sibling))).toBe(instanceId);
    },
  );
});

describe("archived thread sharing", () => {
  const context = testContext();
  const { shares, signIn, threadWithMessage, setupVisibilityStorage } =
    createThreadSharingFixture(context);
  it("shares a selected message from archived history with an anonymous reader", async () => {
    const operator = await setupApp({
      context,
      routes: [
        ...cronProjectChatEventSearchRoutes,
        ...cronSnapshotChatEventsRoutes,
      ],
      isolatePg: true,
    });
    setupVisibilityStorage();
    const owner = createBddApi(context).user();
    const { threadId, eventId, content } = await threadWithMessage(owner);
    await flushWaitUntilForTest();
    const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
    await accept(
      operator(cronProjectChatEventSearchContract).project({
        headers: cronHeaders,
      }),
      [200],
    );
    const archived = await accept(
      operator(cronSnapshotChatEventsContract).snapshot({
        headers: cronHeaders,
      }),
      [200],
    );
    expect(archived.body.snapshots).toBe(1);

    // A missing ID forces an archive read. UUID casing must work as it does in SQL.
    const created = await accept(
      shares.create({
        headers: signIn(owner),
        params: { threadId: threadId.toUpperCase() },
        body: { eventIds: [eventId.toUpperCase(), randomUUID()] },
      }),
      [201],
    );
    const read = await accept(
      shares.get({ headers: signIn(null), params: { id: created.body.id } }),
      [200],
    );
    expect(read.body.messages).toMatchObject([{ content }]);
  });
});

describe("invoice grant reconciliation", () => {
  const context = testContext();
  const { runs, workspace, deliver } = createInvoiceGrantFixture(context);

  it("the billing reconciliation cron expires invoice gifts and preserves a later paid subscription", async () => {
    const cron = (
      await setupApp({
        context,
        routes: cronReconcileBillingEntitlementsRoutes,
        isolatePg: true,
      })
    )(cronReconcileBillingEntitlementsContract);
    const secret = "cron-reconcile-invoice-gifts-test";
    mockEnv("CRON_SECRET", secret);
    const legacy = await workspace({ provisionOnly: true });
    await deliver(
      "invoice.paid",
      grantInvoice(legacy.customer, teamPrice, 1, {
        orgId: legacy.orgId,
        planExpiresAt: ends,
      }),
    );
    const current = await workspace({ provisionOnly: true });
    await deliver(
      "invoice.paid",
      grantInvoice(current.customer, proPrice, 1, {
        orgId: current.orgId,
        planExpiresAt: ends,
      }),
    );
    const purchased = await workspace({ provisionOnly: true });
    await deliver(
      "invoice.paid",
      grantInvoice(purchased.customer, proPrice, 1, {
        orgId: purchased.orgId,
        planExpiresAt: ends,
      }),
    );
    await runs.grantProEntitlement(purchased.admin, {
      stripeTransport: "http",
      customerId: purchased.customer,
    });
    await expect(legacy.status()).resolves.toMatchObject({
      tier: "team",
      subscriptionStatus: "invoice_grant",
    });
    await expect(current.status()).resolves.toMatchObject({
      tier: "pro",
      subscriptionStatus: "invoice_grant",
    });
    await expect(purchased.status()).resolves.toMatchObject({
      tier: "pro",
      hasSubscription: true,
    });

    mockNow(Date.parse(ends) + 1000);
    const response = await accept(
      cron.reconcile({ headers: { authorization: `Bearer ${secret}` } }),
      [200],
    );
    expect(response.body.downgraded).toBe(2);
    for (const holder of [legacy, current]) {
      await expect(holder.status()).resolves.toMatchObject({
        tier: "limited-free-1",
        subscriptionStatus: "expired",
        hasSubscription: false,
      });
    }
    await expect(purchased.status()).resolves.toMatchObject({
      tier: "pro",
      hasSubscription: true,
      subscriptionStatus: "active",
    });
  });
});

describe("proactive billing", () => {
  const context = testContext();
  const { callbacks, session } = createUsageCompactionFixture(context);
  const { mockClassifier } = createRunEstimatesFixture(context);
  const firewall = createFirewallApi(context);
  it(
    "prices proactive runs at 0 credits via @preset/okou-proactive while enforcing credit checks on non-model paid tools",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      onTestFinished(() => {
        clearMockNow();
      });
      const bdd = createBddApi(context);
      const runs = createRunsApi(context);
      const chatCallbacks = createChatCallbacksApi(context);
      bdd.acceptStorageWrites();
      chatCallbacks.acceptChatObjectStorage();
      chatCallbacks.disableVapid();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      const cron = (
        await setupApp({
          context,
          routes: cronProactiveRoutes,
          isolatePg: true,
        })
      )(cronProactiveContract);
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-proactive-openrouter-key");
      mockEnv(
        "OKOU_DATA_ROUTER_URL",
        "https://router-proactive.example.test/mcp",
      );
      mockEnv("OKOU_DATA_TOKEN", "proactive-data-token");

      mockNow(Date.parse("2020-01-01T00:00:00Z"));
      const actor = bdd.user({ orgRole: "org:admin" });
      if (!actor.orgId) {
        throw new Error("Expected organization member");
      }
      const orgCreatedData = {
        id: actor.orgId,
        createdBy: actor.userId,
        createdAt: Date.parse("2020-01-01T00:00:00Z"),
      };
      context.mocks.clerk.verifyWebhook.mockResolvedValue({
        type: "organization.created",
        data: orgCreatedData,
      });
      const chats = createChatFilesBddApi(context);
      const [group] = await Promise.all([
        runs.configureRunnerGroup(),
        runs.ensurePersonalSubscriptionModel(actor),
        accept(
          setupApp({ context, routes: webhooksClerkRoutes })(
            webhookClerkContract,
          ).post({
            body: JSON.stringify({
              type: "organization.created",
              data: orgCreatedData,
            }),
            extraHeaders: {
              "svix-id": `msg_${randomUUID()}`,
              "svix-timestamp": String(Math.floor(now() / 1000)),
              "svix-signature": "v1,signed-by-clerk",
            },
          }),
          [200],
        ),
        createStore().set(
          seedOrgMembership$,
          { orgId: actor.orgId, userId: actor.userId, role: "admin" },
          context.signal,
        ),
      ]);

      const headers = session(actor);
      await accept(
        setupApp({ context, routes: onboardingCompleteRoutes })(
          onboardingCompleteContract,
        ).complete({
          headers,
          body: { timezone: "UTC" },
        }),
        [200],
      );
      const enabled = await accept(
        setupApp({ context, routes: morningBriefPreferenceRoutes })(
          morningBriefPreferenceContract,
        ).update({
          headers,
          body: { enabled: true },
        }),
        [200],
      );
      expect(enabled.body).toMatchObject({
        enabled: true,
        unavailableReason: null,
      });

      // Establish recent member activity so proactive dispatch considers the owner active
      const estimatePrompts = mockClassifier({ kind: "report" });
      await accept(
        chats.requestSendEvent(
          actor,
          {
            prompt: "Check active workspace status",
            clientEventId: randomUUID(),
            model: "claude-fable-5-1",
          },
          [201],
        ),
        [201],
      );
      await flushWaitUntilForTest();
      const activityRun = await runs.nextReceivedExecution(group);
      const telemetryApi = setupApp({
        context,
        routes: webhooksAgentHealthUsageTelemetryRoutes,
      })(runWebhookContract);
      // Drain starter onboarding usage-pack credits to 0 before proactive dispatch
      await accept(
        telemetryApi.usageEvent({
          headers: { authorization: `Bearer ${activityRun.sandboxToken}` },
          body: {
            runId: activityRun.runId,
            events: [
              {
                kind: "image",
                provider: "gpt-image-1",
                category: "output_image.low.standard",
                quantity: 500,
                idempotencyKey: randomUUID(),
              },
            ],
          },
        }),
        [200],
      );
      await callbacks.requestAgentComplete(
        {
          runId: activityRun.runId,
          exitCode: 0,
          completion: {},
        },
        { authorization: `Bearer ${activityRun.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      expect((await runs.readBillingStatus(actor)).credits).toBeLessThanOrEqual(
        0,
      );

      mockNow(Date.parse("2020-01-01T07:00:00Z"));
      await runs.registerDirectRunner(group);
      const cronRes = await accept(
        cron.dispatch({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      expect(cronRes.body.enqueued).toBeGreaterThanOrEqual(1);
      await accept(
        setupApp({ context, routes: cronCleanupSandboxesRoutes })(
          cronCleanupSandboxesContract,
        ).cleanup({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      await flushWaitUntilForTest();

      const claimed = await runs.nextReceivedExecution(group);

      // Neither the personal subscription nor the built-in brief is an Auto request.
      expect(estimatePrompts).toStrictEqual([]);
      const queue = await runs.readRunQueue(actor);
      expect(queue.body.runningTasks).toStrictEqual([]);
      expect(queue.body.concurrency).toMatchObject({
        active: 0,
        available: queue.body.concurrency.limit,
        memberUsage: [],
      });

      // 1. Sandbox JWT carries @preset/okou-proactive
      const claims = sandboxBillingClaimsSchema.parse(
        decodeSandboxClaims(claimed.sandboxToken),
      );
      expect(claims.modelBillable).toBeTruthy();
      expect(claims.modelUsageProvider).toBe(PROACTIVE_USAGE_PRICING_PROVIDER);

      // 2. At 0 credits, managed built-in OpenRouter model auth succeeds
      const managedSecret = MODEL_PROVIDER_TYPES[AUTO_RUN_PROVIDER].secretName;
      const modelAuth = await firewall.requestFirewallAuth(
        { authorization: `Bearer ${claimed.firewallToken}` },
        {
          authHeaders: {
            Authorization: `Bearer ${secretTemplate(managedSecret)}`,
          },
          firewallBillable: true,
        },
        [200],
      );
      expect(modelAuth.body).toMatchObject({
        resolvedSecrets: [managedSecret],
      });

      // 3. At 0 credits, non-model paid tools enforce credit checks (402) and Data Router stays forbidden on proactive runs (403)
      const billableToolAuth = await firewall.requestFirewallAuth(
        { authorization: `Bearer ${claimed.firewallToken}` },
        {
          authHeaders: {},
          firewallBillable: true,
        },
        [402],
      );
      expect(billableToolAuth.body).toMatchObject({
        error: { code: "INSUFFICIENT_CREDITS" },
      });

      const dataAuth = await firewall.requestFirewallAuth(
        { authorization: `Bearer ${claimed.firewallToken}` },
        {
          authHeaders: {
            Authorization: `Bearer ${secretTemplate("OKOU_DATA_TOKEN")}`,
          },
          firewallBillable: true,
        },
        [403],
      );
      expect(dataAuth.body).toMatchObject({
        error: { code: "FORBIDDEN" },
      });

      // 4. Reporting massive model token usage on the proactive run settles at 0 credits
      const balanceBeforeProactive = (await runs.readBillingStatus(actor))
        .credits;
      await accept(
        telemetryApi.usageEvent({
          headers: { authorization: `Bearer ${claimed.sandboxToken}` },
          body: {
            runId: claimed.runId,
            events: [
              {
                kind: "model",
                provider: "gpt-6-astra",
                category: "tokens.output",
                quantity: 500_000,
                idempotencyKey: randomUUID(),
              },
            ],
          },
        }),
        [200],
      );
      await callbacks.requestAgentComplete(
        {
          runId: claimed.runId,
          exitCode: 0,
          completion: {},
        },
        { authorization: `Bearer ${claimed.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      expect((await runs.readBillingStatus(actor)).credits).toBe(
        balanceBeforeProactive,
      );
    },
  );
});

describe("Morning Brief dispatch", () => {
  const context = testContext();
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });
  const { deliverOrganizationCreated, morningBrief } =
    createMorningBriefFixture(context);
  async function startMorningBriefWorkspace() {
    mockNow(Date.parse("2020-01-01T06:00:00Z"));
    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const chats = createChatFilesBddApi(context);
    const callbacks = createChatCallbacksApi(context);
    bdd.acceptStorageWrites();
    callbacks.acceptChatObjectStorage();
    callbacks.disableVapid();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-morning-brief-key");

    const actor = bdd.user({ orgRole: "org:admin" });
    if (!actor.orgId) {
      throw new Error("Expected organization member");
    }
    const member: Member = { orgId: actor.orgId, userId: actor.userId };
    const [group] = await Promise.all([
      runs.configureRunnerGroup({ registerRunner: false }),
      deliverOrganizationCreated(member),
      createStore().set(
        seedOrgMembership$,
        { ...member, role: "admin" },
        context.signal,
      ),
    ]);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );

    await accept(
      setupApp({ context, routes: onboardingCompleteRoutes })(
        onboardingCompleteContract,
      ).complete({
        headers,
        body: { timezone: "UTC" },
      }),
      [200],
    );
    const enabled = await accept(
      morningBrief().update({ headers, body: { enabled: true } }),
      [200],
    );
    expect(enabled.body).toMatchObject({
      enabled: true,
      unavailableReason: null,
    });

    async function sendPrompt(prompt: string) {
      const sent = await accept(
        chats.requestSendEvent(
          actor,
          { prompt, clientEventId: randomUUID(), model: null },
          [201],
        ),
        [201],
      );
      await flushWaitUntilForTest();
      if (!("threadId" in sent.body)) {
        throw new Error("Expected thread ID");
      }
      return sent.body.threadId;
    }
    mockNow(Date.parse("2020-01-01T06:59:58Z"));
    await runs.registerDirectRunner(group, { maxConcurrent: 3 });
    const visibleThreadId = await sendPrompt(
      "Morning status check for visible thread",
    );
    return { actor, chats, runs, group, visibleThreadId, member, sendPrompt };
  }

  async function dispatchMorningBrief() {
    mockNow(Date.parse("2020-01-01T07:00:00Z"));
    const cronRes = await accept(
      setupApp({ context, routes: cronProactiveRoutes })(
        cronProactiveContract,
      ).dispatch({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    expect(cronRes.body.enqueued).toBeGreaterThanOrEqual(1);
    await flushWaitUntilForTest();
  }

  it(
    "pf-346 keeps the hidden Morning Brief conversation out of chat search and the sidebar",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const operator = await setupApp({
        context,
        routes: [
          ...cronProactiveRoutes,
          ...cronProjectChatEventSearchRoutes,
          ...cronCompactChatThreadSnapshotsRoutes,
        ],
        isolatePg: true,
      });
      const cron = operator(cronCompactChatThreadSnapshotsContract);
      async function compact() {
        const response = await accept(
          cron.compact({
            headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
          }),
          [200],
        );
        return response.body;
      }
      const { actor, chats, member, visibleThreadId } =
        await startMorningBriefWorkspace();
      installSharedThreadStorage(context);
      const removed = await chats.createThread(actor, { model: null });
      await expect(compact()).resolves.toMatchObject({ scopes: 1 });
      await dispatchMorningBrief();
      await accept(
        operator(cronProjectChatEventSearchContract).project({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      createRouteMocks(context).clerk.session(
        member.userId,
        member.orgId,
        "org:admin",
      );
      const threadsApi = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      );
      const searchApi = setupApp({ context, routes: chatThreadRoutes })(
        chatSearchContract,
      );
      const metadataApi = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadMetadataContract,
      );
      const [snapshot, events, search] = await Promise.all([
        accept(threadsApi.snapshot({ headers }), [200]),
        accept(threadsApi.events({ headers, query: {} }), [200]),
        accept(
          searchApi.search({ headers, query: { keyword: "Morning" } }),
          [200],
        ),
      ]);

      const hiddenCreated = events.body.events.find((event) => {
        return event.kind === "created" && event.hidden === true;
      });
      expect(hiddenCreated).toBeDefined();
      if (!hiddenCreated) {
        throw new Error("Expected hidden Morning Brief created event");
      }
      const hiddenThreadId = hiddenCreated.chatThreadId;
      expect(hiddenThreadId).not.toBe(visibleThreadId);

      const hiddenMeta = await accept(
        metadataApi.get({
          headers,
          params: { id: hiddenThreadId },
        }),
        [200],
      );
      expect(hiddenMeta.body).toMatchObject({
        id: hiddenThreadId,
        title: "Morning Brief",
        hidden: true,
      });

      expect(snapshot.body.latestSeqId).toBeLessThan(hiddenCreated.seqId);
      const visibleCreatedIds = events.body.events
        .filter((event) => {
          return event.kind === "created" && event.hidden !== true;
        })
        .map((event) => {
          return event.chatThreadId;
        });
      expect(visibleCreatedIds).toContain(visibleThreadId);
      expect(visibleCreatedIds).not.toContain(hiddenThreadId);
      expect(
        events.body.events.filter((event) => {
          return (
            event.chatThreadId === hiddenThreadId &&
            event.kind === "sort_touched"
          );
        }),
      ).toStrictEqual([]);
      expect(
        search.body.results.some((result) => {
          return result.chatThreadId === hiddenThreadId;
        }),
      ).toBeFalsy();
      expect(
        search.body.results.some((result) => {
          return result.chatThreadId === visibleThreadId;
        }),
      ).toBeTruthy();

      // A quiet sidebar must stay replayable until compaction covers the
      // hidden creation and the visible changes, even after retention.
      await chats.deleteThread(actor, removed.id);
      const added = await chats.createThread(actor, {
        title: "Draft",
        model: null,
      });
      await chats.renameThread(actor, added.id, "Updated");
      await chats.requestSetThreadArchived(actor, added.id, true, [204]);
      await expect(compact()).resolves.toMatchObject({ scopes: 0 });
      clearMockNow();
      mockNow(now() + 8 * 24 * 60 * 60 * 1000);
      const result = await compact();
      expect(result.scopes).toBe(1);
      expect(result.eventsPruned).toBeGreaterThan(0);
      const { body } = await accept(threadsApi.snapshot({ headers }), [200]);
      if (!("url" in body) || body.latestSeqId === null) {
        throw new Error("Expected a compacted sidebar");
      }
      const response = await fetch(body.url);
      const archive = chatThreadSnapshotArchiveSchema.parse(
        JSON.parse(gunzipSync(await response.arrayBuffer()).toString("utf8")),
      );
      expect(
        archive.chatThreads
          .map(({ id }) => {
            return id;
          })
          .sort(),
      ).toStrictEqual(
        [
          ...visibleCreatedIds.filter((id) => {
            return id !== removed.id;
          }),
          added.id,
        ].sort(),
      );
      expect(archive.chatThreads).toContainEqual(
        expect.objectContaining({
          id: added.id,
          title: "Updated",
          archived: true,
        }),
      );
      await chats.requestThreadEvents(
        actor,
        { sinceSeqId: hiddenCreated.seqId },
        [410],
      );
      await chats.requestThreadEvents(
        actor,
        { sinceSeqId: body.latestSeqId },
        [200],
      );
    },
  );

  it(
    "runs Morning Brief past a full queue and persists its output without broadcasting chat updates",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const cleanupApi = (
        await setupApp({
          context,
          routes: cronCleanupSandboxesRoutes,
          isolatePg: true,
        })
      )(cronCleanupSandboxesContract);
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      const { actor, chats, runs, group, visibleThreadId, sendPrompt } =
        await startMorningBriefWorkspace();
      const visible = await runs.nextReceivedExecution(group);
      // The blocked user input is ahead of Morning Brief in the org queue.
      const waitingThreadId = await sendPrompt("Wait for workspace capacity");
      await dispatchMorningBrief();
      await accept(
        cleanupApi.cleanup({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      await flushWaitUntilForTest();

      const brief = await runs.nextReceivedExecution(group);
      expect(brief.runId).not.toBe(visible.runId);
      const blocked = await chats.listThreadEvents(actor, waitingThreadId);
      expect(
        blocked.events.some((event) => {
          return event.runId !== undefined;
        }),
      ).toBeFalsy();
      const queue = await runs.readRunQueue(actor);
      expect(queue.body.runningTasks).toMatchObject([{ runId: visible.runId }]);
      expect(queue.body.concurrency).toMatchObject({
        limit: 1,
        active: 1,
        available: 0,
      });

      const threads = await accept(
        setupApp({ context, routes: chatThreadRoutes })(
          chatThreadsContract,
        ).events({ headers, query: {} }),
        [200],
      );
      const hidden = threads.body.events.find((event) => {
        return event.kind === "created" && event.hidden;
      });
      if (!hidden) {
        throw new Error("Expected hidden Morning Brief");
      }
      const session = setupApp({
        context,
        routes: webhooksAgentSessionOutputRoutes,
      })(webhookSessionOutputContract);
      const events = setupApp({ context, routes: webhooksAgentEventsRoutes })(
        webhookEventsContract,
      );
      const complete = setupApp({
        context,
        routes: webhooksAgentCompleteRoutes,
      })(webhookCompleteContract);
      const text = "Daily briefing ready";
      for (const [run, threadId] of [
        [visible, visibleThreadId],
        [brief, hidden.chatThreadId],
      ] as const) {
        const { runId, sandboxToken } = run;
        const auth = { authorization: `Bearer ${sandboxToken}` };
        await accept(
          session.send({
            headers: auth,
            body: {
              runId,
              threadId,
              runEventId: randomUUID(),
              chunkIndex: 0,
              delta: text,
            },
          }),
          [204],
        );
        await accept(
          events.send({
            headers: auth,
            body: {
              runId,
              events: [
                {
                  type: "assistant",
                  sequenceNumber: 1,
                  message: { content: [{ type: "text", text }] },
                },
              ],
            },
          }),
          [200],
        );
        await accept(
          complete.complete({
            headers: auth,
            body: {
              runId,
              exitCode: 0,
              completion: {},
            },
          }),
          [200],
        );
        await flushWaitUntilForTest();
      }
      const history = await chats.listThreadEvents(actor, hidden.chatThreadId);
      expect(history.events).toContainEqual(
        expect.objectContaining({ runId: brief.runId, content: text }),
      );
      const topics = context.mocks.ably.publish.mock.calls.map(([topic]) => {
        return topic;
      });
      expect(topics).toContain(visible.runId);
      expect(topics).toContain(`chatThreadMessageCreated:${visibleThreadId}`);
      expect(topics).toContain(`chatThreadUsageChanged:${visibleThreadId}`);
      expect(topics).not.toContain(brief.runId);
      expect(topics).not.toContain(
        `chatThreadMessageCreated:${hidden.chatThreadId}`,
      );
      expect(topics).not.toContain(
        `chatThreadUsageChanged:${hidden.chatThreadId}`,
      );
    },
  );
});

describe("Nightly Learning", () => {
  const context = testContext();
  it(
    "publishes only the member's reflection and refreshes it in the next Learning run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const app = await setupApp({
        context,
        routes: [
          ...chatThreadRoutes,
          ...cronProactiveRoutes,
          ...feedRoutes,
          ...proactiveSuggestionsRoutes,
        ],
        isolatePg: true,
      });
      const headers = { authorization: "Bearer clerk-session" };
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
      const bdd = createBddApi(context);
      const chats = createChatFilesBddApi(context);
      const runs = createRunsApi(context);
      const callbacks = createWebhookCallbackApi(context);
      bdd.acceptStorageWrites();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-proactive-key");
      const owner = {
        orgId: `org_${randomUUID()}`,
        userId: `user_${randomUUID()}`,
      };
      const actor = bdd.user(owner);
      const group = await runs.configureRunnerGroup({ registerRunner: false });
      async function enable(member: Member) {
        await updateFeatureSwitchesForUser(context, member, {
          [FeatureSwitchKey.ForYouReflection]: true,
        });
        await accept(
          app(proactiveSuggestionsContract).update({
            headers,
            body: { enabled: true },
          }),
          [200],
        );
      }
      async function dispatch() {
        await accept(
          app(cronProactiveContract).dispatch({ headers: cronHeaders }),
          [200],
        );
      }
      async function readNote() {
        return (await accept(app(feedContract).reflection({ headers }), [200]))
          .body;
      }

      mockNow(Date.UTC(2025, 0, 1, 1, 59, 55));
      await bdd.bootstrapLimitedFreeOnboarding(actor, { timezone: "UTC" });
      await enable(owner);
      await expect(readNote()).resolves.toBeNull();

      async function takeRun(threadId: string) {
        await flushWaitUntilForTest();
        const matches = runs
          .unobservedDispatches(group)
          .filter(({ executionContext: run }) => {
            const id = run.subscriptionUsageIdentity;
            return (
              id.orgId === owner.orgId &&
              id.userId === owner.userId &&
              run.platformEnvironment.OKOU_CHAT_THREAD_ID === threadId
            );
          });
        if (matches.length !== 1 || !matches[0]) {
          throw new Error(
            `Expected one dispatch for ${threadId}, got ${matches.length}`,
          );
        }
        return runs.executionInput(matches[0].executionContext.runId);
      }

      // The nightly slot is anywhere in the first half hour after 02:00.
      // Releasing this member's chat slot admits their queued work only.
      async function nightlyRun(day: number) {
        mockNow(Date.UTC(2025, 0, day, 2, 30));
        await runs.registerDirectRunner(group, { maxConcurrent: 3 });
        const clientThreadId = randomUUID();
        await chats.requestSendEvent(
          actor,
          {
            clientThreadId,
            clientEventId: randomUUID(),
            model: null,
            prompt: "Review my priorities",
          },
          [201],
        );
        const activity = await takeRun(clientThreadId);
        await dispatch();
        await callbacks.requestAgentComplete(
          { runId: activity.runId, exitCode: 0, completion: {} },
          { authorization: `Bearer ${activity.sandboxToken}` },
          [200],
        );
        await flushWaitUntilForTest();
        const threads = await accept(
          app(chatThreadsContract).events({ headers, query: {} }),
          [200],
        );
        const learning = threads.body.events.find((event) => {
          return (
            event.kind === "created" &&
            event.hidden &&
            event.title === "Proactive Learning"
          );
        });
        if (!learning) {
          throw new Error("Expected the member's hidden Learning thread");
        }
        return takeRun(learning.chatThreadId);
      }

      async function publish(
        run: Awaited<ReturnType<typeof nightlyRun>>,
        content: string,
      ) {
        const auth = { authorization: `Bearer ${run.sandboxToken}` };
        const text = `Reviewed the profile. One source unavailable.\n\n<reflection>${content}</reflection>`;
        await callbacks.requestAgentEvents(
          {
            runId: run.runId,
            events: [
              {
                type: "assistant",
                sequenceNumber: 1,
                message: { content: [{ type: "text", text }] },
              },
              { type: "result", sequenceNumber: 2, result: text },
            ],
          },
          auth,
          [200],
        );
        await callbacks.requestAgentComplete(
          {
            runId: run.runId,
            exitCode: 0,
            lastEventSequence: 2,
            completion: {},
          },
          auth,
          [200],
        );
        await flushWaitUntilForTest();
        await dispatch();
        await expect(readNote()).resolves.toMatchObject({ content });
      }

      await bdd.updateUserLocale(actor, "zh-Hans");
      const first = await nightlyRun(1);
      expect(first.prompt).toContain("zh-Hans");
      const original =
        "You often ask who will read a report before choosing the format. I'll start there next time.";
      await publish(first, original);

      await bdd.updateUserLocale(actor, "ja-JP");
      const next = await nightlyRun(2);
      expect(next.prompt).toContain("ja-JP");
      expect(next.prompt).toContain(original);
      await publish(
        next,
        "You try a small change on real work before committing to it. I'll make the next trial easier to compare.",
      );

      for (const other of [
        { ...owner, orgId: `org_${randomUUID()}` },
        { ...owner, userId: `user_${randomUUID()}` },
      ]) {
        await enable(other);
        await expect(readNote()).resolves.toBeNull();
      }
      await updateFeatureSwitchesForUser(context, owner, {
        [FeatureSwitchKey.ForYouReflection]: false,
      });
      await expect(readNote()).resolves.toBeNull();
    },
  );
});

describe("Run credit budget", () => {
  const context = testContext();
  const fixture = createChatEventsFixture(context);

  async function prepare(
    plan: "Free" | "Pro" | "Team",
    settle: () => Promise<void>,
  ) {
    const actor = fixture.bdd.user();
    if (!actor.orgId) {
      throw new Error("Expected the actor's workspace");
    }
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    fixture.chatCallbacks.disableVapid();
    fixture.mockPiObjectStore();
    await fixture.api.configureRunnerGroup();
    let balance = 1000;
    if (plan !== "Free") {
      const entitlement = await fixture.api.grantProEntitlement(actor, {
        tier: plan === "Team" ? "team" : "pro",
        stripeTransport: "http",
      });
      balance = entitlement.credits;
    } else {
      await createBddApi(context).bootstrapLimitedFreeOnboarding(actor);
    }

    async function start(prompt: string) {
      const run = await fixture.sendChatRun(actor, { prompt, model: null });
      const { execution, sandboxHeaders } = await fixture.runExecution(
        run.runId,
      );
      async function spend(credits: number) {
        await fixture.webhooks.requestAgentUsageEvent(
          {
            runId: run.runId,
            events: [
              {
                idempotencyKey: randomUUID(),
                kind: "model",
                provider: "gpt-6-astra",
                category: "tokens.output",
                quantity: credits * 1000,
              },
            ],
          },
          sandboxHeaders,
          [200],
        );
        await settle();
        await flushWaitUntilForTest();
        const { input } = await fixture.api.nextSteerableInput(
          execution.sandboxToken,
          run.runId,
        );
        return input;
      }
      return { run, execution, sandboxHeaders, spend };
    }

    return { start, balance };
  }

  it("steers Pro and Team runs at 500 credits even when half the starting balance is higher", async () => {
    // The settlement cron can charge pending usage in any workspace.
    const cron = (
      await setupApp({
        context,
        routes: cronProcessUsageEventsRoutes,
        isolatePg: true,
      })
    )(cronProcessUsageEventsContract);
    const settle = async () => {
      await accept(
        cron.process({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
    };
    for (const plan of ["Pro", "Team"] as const) {
      const { start, balance } = await prepare(plan, settle);
      const run = await start("Review a report");
      await expect(run.spend(balance - 501)).resolves.toBeNull();
      const warning = await run.spend(1);
      expect(warning?.prompt).toContain("Available credits are running low");
    }
  });

  it("steers once at half the starting balance and recalculates on the next run", async () => {
    const cron = (
      await setupApp({
        context,
        routes: cronProcessUsageEventsRoutes,
        isolatePg: true,
      })
    )(cronProcessUsageEventsContract);
    const { start } = await prepare("Free", async () => {
      await accept(
        cron.process({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
    });
    const first = await start("Research a portfolio");
    await expect(first.spend(499)).resolves.toBeNull();
    const warning = await first.spend(1);
    expect(warning?.prompt).toContain("Available credits are running low");
    if (!warning) {
      throw new Error("Expected a budget warning");
    }
    await fixture.api.declareSteeredInput(
      first.execution.sandboxToken,
      first.run.runId,
      warning.eventId,
    );
    await expect(first.spend(100)).resolves.toBeNull();
    await fixture.completeChatRunOk(first.run.runId, first.sandboxHeaders);

    // 400 credits remain. The new threshold is 200, even on the same account.
    const second = await start("Write a summary");
    await expect(second.spend(199)).resolves.toBeNull();
    expect((await second.spend(1))?.prompt).toContain(
      "Available credits are running low",
    );
  });
});
