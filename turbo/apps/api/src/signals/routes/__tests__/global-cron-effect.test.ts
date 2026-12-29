import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import {
  chatSearchContract,
  chatThreadDraftContract,
  chatThreadMetadataContract,
  chatThreadUsageContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { connectorCheckContract } from "@okouai/api-contracts/contracts/connector-check";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import {
  cronBrowserReconcileContract,
  cronCheckMailBouncesContract,
  cronCleanupSandboxesContract,
  cronCompactChatThreadSnapshotsContract,
  cronCompactUsageEventsContract,
  cronConnectorCatalogContract,
  cronExecuteWorkflowAutomationsContract,
  cronProcessBackgroundJobsContract,
  cronProcessUserExportsContract,
  cronProcessUsageEventsContract,
  cronProactiveContract,
  cronProjectChatEventSearchContract,
  cronPruneMemoryVersionsContract,
  cronReconcileBillingEntitlementsContract,
  cronRefreshCodexTokensContract,
  cronRetainChatEventsContract,
  cronRunEstimatesContract,
  cronSnapshotChatEventsContract,
} from "@okouai/api-contracts/contracts/cron";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { MCP_ELICITATION_MAX_INVOCATION_BYTES } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import {
  runnersBuiltinFirewallCatalogContract,
  runnersConnectorRuntimeSyncContract,
} from "@okouai/api-contracts/contracts/runners";
import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import { userExportContract } from "@okouai/api-contracts/contracts/user-export";
import {
  runWebhookContract,
  webhookClerkContract,
  webhookCompleteContract,
  webhookEventsContract,
  webhookNotionContract,
} from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  type WorkflowSchedule,
} from "@okouai/api-contracts/contracts/workflows";
import {
  MCP_ELICITATION_MAX_MESSAGE_LENGTH,
  parseElicitationActionUrlParts,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { AUTO_RUN_PROVIDER } from "@okouai/core/auto-run-model";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { escapeUTF8 } from "entities";
import { strFromU8, unzipSync } from "fflate";
import { DomUtils, parseDocument } from "htmlparser2";
import { HttpResponse, http } from "msw";
import { createHash, randomUUID } from "node:crypto";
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
import {
  captureCompletionPushes,
  workerHost,
} from "../../../__tests__/worker-host";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { MODEL_PROVIDER_TYPES } from "../../../lib/model-provider-config";
import {
  clearMockNow,
  mockNow,
  now,
  withMockNowForTest,
  withNowScopeForTest,
} from "../../../lib/time";
import { server } from "../../../mocks/server";
import { prepareIsolatedBaseline } from "../../../test-fixtures/case-database";
import { API_TEST_CONNECTOR_CATALOG } from "../../../test-fixtures/connector-catalog";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { createDeferredPromise, joinAll } from "../../utils";
import { auditEventsRoutes } from "../audit-events";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadUsageRoutes } from "../chat-threads-usage";
import { connectorCatalogRoutes } from "../connector-catalog";
import { connectorCheckRoutes } from "../connector-check";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { builtinConnectorsRoutes } from "../connectors";
import { cronBrowserReconcileRoutes } from "../cron-browser-reconcile";
import { cronCheckMailBouncesRoutes } from "../cron-check-mail-bounces";
import { cronCleanupSandboxesRoutes } from "../cron-cleanup-sandboxes";
import { cronCompactChatThreadSnapshotsRoutes } from "../cron-compact-chat-thread-snapshots";
import { cronCompactUsageEventsRoutes } from "../cron-compact-usage-events";
import { cronConnectorCatalogRoutes } from "../cron-connector-catalog";
import { cronExecuteWorkflowAutomationsRoutes } from "../cron-execute-workflow-automations";
import { cronProcessBackgroundJobsRoutes } from "../cron-process-background-jobs";
import { cronProcessUserExportsRoutes } from "../cron-process-user-exports";
import { cronProcessUsageEventsRoutes } from "../cron-process-usage-events";
import { cronProactiveRoutes } from "../cron-proactive";
import { cronProjectChatEventSearchRoutes } from "../cron-project-chat-event-search";
import { cronPruneMemoryVersionsRoutes } from "../cron-prune-memory-versions";
import { cronReconcileBillingEntitlementsRoutes } from "../cron-reconcile-billing-entitlements";
import { cronRetainChatEventsRoutes } from "../cron-retain-chat-events";
import { cronRunEstimatesRoutes } from "../cron-run-estimates";
import { cronSnapshotChatEventsRoutes } from "../cron-snapshot-chat-events";
import { feedRoutes } from "../feed";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { orgReadRoutes } from "../org-read";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { runnersRoutes } from "../runners";
import { usageRecordRoutes } from "../usage-record";
import { userExportRoutes } from "../user-export";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksAgentEventsRoutes } from "../webhooks-agent-events";
import { webhooksAgentHealthUsageRoutes } from "../webhooks-agent-health-usage";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { webhooksNotionRoutes } from "../webhooks-notion";
import { workflowAutomationsRoutes } from "../workflow-automations";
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
import { MINUTE, PROVIDER_URL, START } from "./helpers/browser-fixture";
import {
  createBrowserInvalidationFixture,
  recordBrowserInvalidations,
} from "./helpers/browser-invalidation-fixture";
import { createCatalogPublicationFixture } from "./helpers/catalog-publication-fixture";
import {
  createChatEventSnapshotFixture,
  downloadSnapshotRows,
} from "./helpers/chat-event-snapshot-fixture";
import {
  createChatEventsFixture,
  eventBackedContents,
  executionEnvironment,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { createCodexRefreshFixture } from "./helpers/codex-refresh-fixture";
import {
  configureDiscordApp,
  createDiscordExportHistory,
  mockDiscordMemberships,
} from "./helpers/discord";
import { installDurableUserExportStorage } from "./helpers/durable-user-export-storage";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import {
  CRON_HEADERS,
  REPORT_TYPE,
  bounceCheck,
  checked,
  deliveryStatus,
  gmailBounceThread,
} from "./helpers/mail-bounce";
import {
  createMorningBriefFixture,
  type Member,
} from "./helpers/morning-brief-fixture";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createApnsFixture, registerIosPush } from "./helpers/ios-push";
import { createWebPushProvider } from "./helpers/web-push";
import {
  configureDataReceipts,
  dataReceiptClient,
} from "./helpers/data-router-receipts";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import {
  createPublicRunnerMemory,
  memoryArchive,
} from "./helpers/public-runner-memory";
import { createRouteMocks } from "./helpers/route-test";
import { createRunCompletionFixture } from "./helpers/run-completion-fixture";
import { createRunEstimatesFixture } from "./helpers/run-estimates-fixture";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
import { createMcpWebApi } from "./helpers/mcp-web-api";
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
import { signedNotionEvent } from "./helpers/notion-webhook";
import { checkGmailForwarding } from "./helpers/gmail-forward";
import {
  setupCatalogReleases,
  workspaceCatalog,
} from "./helpers/workspace-catalog";
import { createWorkspaceToolsFixture } from "./helpers/workspace-tools";
import { connectorWhisper } from "./helpers/connector-inner-voice";
import { OPENROUTER_URL, openRouterTextResponse } from "./helpers/openrouter";

async function prepareGlobalCase({ task }: TestContext) {
  // Count collected tests so each parameter row uses one slot.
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

  // Restore only the fixed baseline. Each case still selects its own
  // database in setupApp before any business setup or request.
  await prepareIsolatedBaseline(onTestFinished);
}

beforeEach(prepareGlobalCase);

describe("Notion webhook enrollment", () => {
  const context = testContext();

  it("keeps the global Notion webhook key when another registration arrives", async () => {
    // The initial handshake owns the single active key across all workspaces.
    const client = (
      await setupApp({
        context,
        routes: webhooksNotionRoutes,
        isolatePg: true,
      })
    )(webhookNotionContract);
    const incumbent = randomUUID();
    const candidate = randomUUID();
    const candidateId = randomUUID();
    function register(token: string) {
      return client.post({
        body: JSON.stringify({ verification_token: token }),
      });
    }
    const first = await accept(register(incumbent), [200]);
    expect(first.body).toStrictEqual({
      success: true,
      kind: "verification",
      pending: 0,
      refreshed: 0,
      duplicates: 0,
    });
    await accept(register(randomUUID()), [401]);
    mockEnv("NOTION_WEBHOOK_STAGING_ID", candidateId);
    await accept(register(candidate), [200]);
    await accept(client.post(signedNotionEvent(candidate)), [401]);
    await accept(client.post(signedNotionEvent(incumbent)), [200]);

    mockEnv("NOTION_WEBHOOK_STAGING_ID", undefined);
    mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", candidateId);
    await accept(client.post(signedNotionEvent(incumbent)), [401]);
    await accept(client.post(signedNotionEvent(candidate)), [200]);
    mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", undefined);
    await accept(client.post(signedNotionEvent(incumbent)), [200]);
  });
});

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
        skipPersonalModel: true,
        stripeTransport: "http",
        clockTime: now,
        optionalEnvironmentNames: ["OKOU_DATA_ROUTER_URL", "OKOU_DATA_TOKEN"],
      });
      configureDataReceipts();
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
        routes: webhooksAgentHealthUsageRoutes,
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

      const receipts = await dataReceiptClient(context, exec1);
      const first = receipts.sign(randomUUID(), 3);
      const late = randomUUID();
      const second = receipts.sign(late, 4);
      await receipts.report(first, "runner");
      await receipts.report(receipts.sign(late, "pending"), "runner");
      await reportModelOutput(turn1.runId, exec1.sandboxToken, 10_000);
      await reportModelOutput(turn1.runId, exec1.sandboxToken, 20_000);
      await finishRun(turn1.runId, exec1.sandboxToken);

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
            totalCredits: 33,
          }),
        },
      ]);

      // Router can finish after the Run is gone. Only the late 4 credits
      // should be new, even if the first acknowledgment was lost.
      const billing = createRunsApi(context);
      const balance = (await billing.readBillingStatus(owner.actor)).credits;
      const usageCron = setupApp({
        context,
        routes: cronProcessUsageEventsRoutes,
      })(cronProcessUsageEventsContract);
      const settle = async () => {
        await accept(
          usageCron.process({
            headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
          }),
          [200],
        );
      };
      await receipts.report(first, "supplier");
      await receipts.report(second, "supplier");
      await settle();
      expect((await billing.readBillingStatus(owner.actor)).credits).toBe(
        balance - 4,
      );

      // Advance clock past the 4-day hot compaction window and compact
      mockNow(startAt + 5 * 24 * 60 * 60 * 1000);
      const compacted = await accept(
        compactApi.compact({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      expect(compacted.body.rawRowsDeleted).toBeGreaterThanOrEqual(4);
      await receipts.report(first, "supplier");
      await receipts.report(second, "supplier");
      await settle();
      expect((await billing.readBillingStatus(owner.actor)).credits).toBe(
        balance - 4,
      );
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
      expect(recordAfter.body.totalCredits).toBe(37);
      expect(recordAfter.body.rows).toStrictEqual([
        expect.objectContaining({
          threadId: turn1.threadId,
          tokens: 30_000,
          credits: 37,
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
    "compacts only expired unpriced usage and recovers only the completion push missed by Tail",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      onTestFinished(() => {
        clearMockNow();
      });
      // Both cron jobs can change other tenants' data.
      const app = await setupApp({
        context,
        routes: [
          ...cronCompactUsageEventsRoutes,
          ...cronProcessBackgroundJobsRoutes,
          ...chatThreadUsageRoutes,
          ...webhooksAgentHealthUsageRoutes,
        ],
        isolatePg: true,
      });
      const compactApi = app(cronCompactUsageEventsContract);
      const jobs = app(cronProcessBackgroundJobsContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
      const usageApi = app(chatThreadUsageContract);
      const telemetryApi = app(runWebhookContract);
      const host = workerHost();
      const trace = captureCompletionPushes();
      const web = await createWebPushProvider(context);
      const memberships = createStore();

      const setupBrowser = async () => {
        const owner = await publicChatActor(context, {
          skipPersonalModel: true,
          stripeTransport: "http",
          clockTime: now,
        });
        const browser = await web.subscribe(owner.actor);
        const { userId, orgId } = owner.actor;
        if (!orgId) {
          throw new Error("Expected a workspace member");
        }
        const identity = { userId, orgId };
        return { owner, identity, browser };
      };
      const settleUnpricedTurn = async (
        { owner, identity }: Awaited<ReturnType<typeof setupBrowser>>,
        prompt: string,
      ) => {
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
        const receipt = await host.request("/api/webhooks/run/complete", {
          method: "POST",
          headers: {
            authorization: `Bearer ${execution.sandboxToken}`,
            "content-type": "application/json",
          },
          body: JSON.stringify({
            runId: turn.runId,
            exitCode: 0,
            completion: {},
          }),
        });
        expect(receipt.status).toBe(200);
        await memberships.set(seedOrgMembership$, identity, context.signal);
        return {
          ...turn,
          actor: owner.actor,
          url: `${env("APP_URL")}/chats/${turn.threadId}`,
        };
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
      const first = await setupBrowser();
      const expired = await settleUnpricedTurn(
        first,
        "Unpriced usage past the window",
      );
      clearMockNow();
      const second = await setupBrowser();
      const recent = await settleUnpricedTurn(
        second,
        "Unpriced usage inside the window",
      );
      await expect(readTurnUsage(expired)).resolves.toStrictEqual(
        unpricedUsage(expired.runId),
      );
      await expect(readTurnUsage(recent)).resolves.toStrictEqual(
        unpricedUsage(recent.runId),
      );

      const compacted = await accept(
        compactApi.compact({ headers: cronHeaders }),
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

      // Hold cron's first push while Tail takes the second pending job.
      expect(first.browser.readPushUrls()).toStrictEqual([]);
      expect(second.browser.readPushUrls()).toStrictEqual([]);
      function recover() {
        return accept(jobs.process({ headers: cronHeaders, query: {} }), [200]);
      }
      const paused = first.browser.pauseNextResponse();
      const sweep = recover();
      await paused.received;
      await host.tail([trace]);
      paused.reply();
      expect((await sweep).body.processed).toBe(1);
      expect((await recover()).body.processed).toBe(0);
      expect(first.browser.readPushUrls()).toStrictEqual([expired.url]);
      expect(second.browser.readPushUrls()).toStrictEqual([recent.url]);

      // At the deadline the Web push may have been accepted while iOS is
      // still checking the session. Neither should hold the cron or retry.
      const interrupted = await settleUnpricedTurn(second, "Cron deadline");
      const sending = second.browser.pauseNextResponse();
      const apns = createApnsFixture(context);
      await registerIosPush(context, second.identity);
      const deadline = new AbortController();
      const bounded = setupApp({
        context,
        routes: cronProcessBackgroundJobsRoutes,
        signal: AbortSignal.any([context.signal, deadline.signal]),
        rethrowErrors: true,
      })(cronProcessBackgroundJobsContract);
      const checking = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      context.mocks.clerk.sessions.getSession.mockImplementationOnce(
        async (id) => {
          checking.resolve();
          await release.promise;
          return {
            id,
            userId: second.identity.userId,
            status: "active",
            expireAt: now() + 60_000,
          };
        },
      );
      const pending = bounded.process({ headers: cronHeaders, query: {} });
      await Promise.all([sending.received, checking.promise]);
      const timeout = new DOMException("Cron budget expired", "TimeoutError");
      deadline.abort(timeout);
      await expect(pending).rejects.toBe(timeout);
      sending.reply();
      release.resolve();
      await host.tail([trace]);
      expect((await recover()).body.processed).toBe(0);
      expect(apns.requests).toHaveLength(0);

      // A late sweep must discard an expired notification without sending it.
      await settleUnpricedTurn(first, "Missed notification");
      await withMockNowForTest(now() + 2 * 60 * 60 * 1000, async () => {
        expect((await recover()).body.processed).toBe(0);
        await host.tail([trace]);
      });
      expect(first.browser.readPushUrls()).toStrictEqual([expired.url]);
      expect(second.browser.readPushUrls()).toStrictEqual([
        recent.url,
        interrupted.url,
      ]);
    },
  );
});

describe("chat event snapshots", () => {
  const context = testContext();
  const mcp = createMcpWebApi(context);
  const {
    bdd,
    chat,
    headers,
    events,
    sendAuto,
    coldStartRows,
    withUnavailableR2Object,
  } = createChatEventSnapshotFixture(context);
  const { shares, signIn, threadWithMessage, setupVisibilityStorage } =
    createThreadSharingFixture(context);

  async function expectThreadReplay(
    owner: ApiTestUser,
    threadId: string,
    compact: () => Promise<{ scopes: number }>,
  ) {
    const title = '\uFEFF项目 "Updated" \\ 🌏';
    await chat.renameThread(owner, threadId, title);
    await expect(
      withMockNowForTest(now() + 8 * 24 * 60 * 60 * 1000, compact),
    ).resolves.toMatchObject({ scopes: 1 });
    const head = await chat.getThreadSnapshot(owner);
    if (head.latestSeqId === null) {
      throw new Error("Expected a compacted sidebar");
    }
    expect(head.chatThreads).toContainEqual(
      expect.objectContaining({ id: threadId, title }),
    );
    const stale = { sinceSeqId: 1 };
    const expired = await chat.requestThreadEvents(owner, stale, [410]);
    await chat.renameThread(owner, threadId, "After compaction");
    // A fresh change must stay in the tail across the next compaction tick.
    await expect(compact()).resolves.toMatchObject({ scopes: 0 });
    const cursor = { sinceSeqId: head.latestSeqId };
    const delta = await chat.requestThreadEvents(owner, cursor, [200]);
    if (delta.status !== 200) {
      throw new Error("Expected a valid cursor");
    }
    expect(delta.body.events).toMatchObject([
      { kind: "renamed", chatThreadId: threadId, title: "After compaction" },
    ]);
    const tail = delta.body.events.map(({ id, chatThreadId, ...event }) => {
      return { ...event, eventId: id, threadId: chatThreadId };
    });
    const token = mcp.authorize(owner)();
    const name = "get_chat_thread_list";
    const initial = await mcp.call(token, name);
    expect(initial.structuredContent).toStrictEqual({
      snapshot: {
        ...head,
        chatThreads: head.chatThreads.map(({ id, ...row }) => {
          return { ...row, threadId: id };
        }),
      },
      events: tail,
      hasMore: false,
    });
    expect(initial.content).toStrictEqual([
      { type: "text", text: JSON.stringify(initial.structuredContent) },
    ]);
    await expect(
      mcp.rpc(token, "tools/call", { name, arguments: {} }, false),
    ).resolves.toMatchObject({ result: initial });
    await expect(mcp.call(token, name, cursor)).resolves.toMatchObject({
      structuredContent: { snapshot: null, events: tail, hasMore: false },
    });
    await expect(mcp.call(token, name, stale)).resolves.toMatchObject({
      isError: true,
      structuredContent: expired.body,
    });
  }

  it("recovers unreadable chat snapshots after retention, replays the MCP sidebar and shares an archived message", async () => {
    const operator = await setupApp({
      context,
      routes: [
        ...cronProjectChatEventSearchRoutes,
        ...cronSnapshotChatEventsRoutes,
        ...cronRetainChatEventsRoutes,
        ...cronCompactChatThreadSnapshotsRoutes,
      ],
      isolatePg: true,
    });
    const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
    const project = () => {
      return accept(
        operator(cronProjectChatEventSearchContract).project({
          headers: cronHeaders,
        }),
        [200],
      );
    };
    const scan = async () => {
      const result = await accept(
        operator(cronSnapshotChatEventsContract).snapshot({
          headers: cronHeaders,
        }),
        [200],
      );
      return result.body;
    };
    const archive = async () => {
      await project();
      return scan();
    };

    setupVisibilityStorage();
    const owner = bdd.user();
    mockNow(now() - 31 * 24 * 60 * 60 * 1000);
    const source = await threadWithMessage(owner);
    const input = {
      prompt: "First message",
      clientEventId: randomUUID(),
      model: null,
    };
    await sendAuto(owner, { ...input, threadId: source.threadId });
    clearMockNow();

    const history = await coldStartRows(owner, source.threadId);
    const revoker = history.rows.find((row) => {
      return row.revokesEventId === input.clientEventId;
    });
    if (!revoker) {
      throw new Error("Expected an event superseding the original input");
    }
    const resumeAfterRevocation = () => {
      return events(owner).rows({
        headers,
        params: { threadId: source.threadId },
        query: { sinceSeqId: revoker.seqId, sinceEventId: revoker.id },
      });
    };
    const beforeArchive = await accept(resumeAfterRevocation(), [200]);
    expect(beforeArchive.body.rows[0]?.eventType).toBe("output.error");

    const { id: threadId } = await chat.createThread(owner, { model: null });
    await sendAuto(owner, { ...input, threadId });

    await sendAuto(owner, {
      threadId: source.threadId,
      prompt: "Follow-up",
      model: null,
    });
    await expect(archive()).resolves.toMatchObject({
      snapshots: 1,
      skippedFailedHeads: 0,
    });
    await expect(archive()).resolves.toMatchObject({ selectedCandidates: 0 });

    // Expire the cursor as soon as the archive covers it. The first sweep
    // can leave the revoker in place while removing the output after it.
    const archived = await accept(resumeAfterRevocation(), [410]);
    expect(archived.body.error.code).toBe("CHAT_EVENTS_EXPIRED");
    const retained = await accept(
      operator(cronRetainChatEventsContract).retain({ headers: cronHeaders }),
      [200],
    );
    expect(retained.body.deleted).toBeGreaterThan(0);
    const stale = await accept(resumeAfterRevocation(), [410]);
    expect(stale.body.error.code).toBe("CHAT_EVENTS_EXPIRED");
    const sourceSnapshot = () => {
      return accept(
        events(owner).snapshot({
          headers,
          params: { threadId: source.threadId },
        }),
        [200],
      );
    };
    const recovered = await sourceSnapshot();
    expect(recovered.body.lastSeqId).toBeGreaterThan(
      beforeArchive.body.cursor.lastSeqId,
    );
    await expect(
      chat.listThreadEventRows(owner, source.threadId, recovered.body),
    ).resolves.toStrictEqual([]);

    // Retention has reclaimed raw history. The old object is the only complete prefix.
    const prefix = await downloadSnapshotRows(recovered.body.url);
    await sendAuto(owner, {
      threadId: source.threadId,
      prompt: "After retention",
      model: null,
    });
    const pendingRows = await chat.listThreadEventRows(
      owner,
      source.threadId,
      recovered.body,
    );
    expect(pendingRows.length).toBeGreaterThan(0);
    await project();
    const unavailable = new Error(
      "get: Service temporarily unavailable (10043)",
    );
    const missingBucket = Object.assign(
      new Error("The specified bucket does not exist"),
      {
        name: "NoSuchBucket",
        $metadata: { httpStatusCode: 404, attempts: 1 },
      },
    );
    for (const [backend, failure, cause] of [
      ["r2", null, "not_found"],
      ["r2", unavailable, "upstream"],
      ["r2", new Error("Network connection lost."), "transport"],
      ["r2", new Error("get: Unrecognized provider error (99999)"), "unknown"],
      // The same text from the SDK is not evidence of a native binding error.
      ["sdk", unavailable, "unknown"],
      ["sdk", missingBucket, "bucket_not_found"],
    ] as const) {
      if (backend === "sdk") {
        context.mocks.s3.send.mockRejectedValueOnce(failure);
      }
      const pass =
        backend === "r2"
          ? await withUnavailableR2Object(failure, scan)
          : await scan();
      expect(pass).toMatchObject({
        snapshots: 0,
        archivedEvents: 0,
        skippedUnreadableHeads: 1,
      });
      expect(pass.downloadFailureCounts).toStrictEqual({ [cause]: 1 });
      expect((await sourceSnapshot()).body).toStrictEqual(recovered.body);
    }

    const resumed = await scan();
    expect(resumed).toMatchObject({
      scanWrapped: true,
      snapshots: 1,
      archivedEvents: pendingRows.length,
      skippedUnreadableHeads: 0,
    });
    expect(resumed.downloadFailureCounts).toStrictEqual({});
    const advanced = await sourceSnapshot();
    expect(advanced.body.lastEventId).toBe(pendingRows.at(-1)?.id);
    expect(advanced.body.lastSeqId).toBe(pendingRows.at(-1)?.seqId);
    await expect(
      downloadSnapshotRows(advanced.body.url),
    ).resolves.toStrictEqual([...prefix, ...pendingRows]);

    const snapshot = () => {
      return events(owner).snapshot({ headers, params: { threadId } });
    };
    const missing = await accept(snapshot(), [404]);
    expect(missing.body.error.code).toBe("CHAT_EVENT_SNAPSHOT_NOT_FOUND");

    // A single multiline message spans several decompressor blocks.
    await sendAuto(owner, {
      threadId,
      prompt: "New message\n🎾東京".repeat(6500),
      model: null,
    });
    const { first, rows } = await coldStartRows(owner, threadId);
    expect(first.seqId).toBeGreaterThan(1);
    await archive();
    const published = await accept(snapshot(), [200]);
    expect(published.body.lastEventId).toBe(rows.at(-1)?.id);
    expect(published.body.lastSeqId).toBe(rows.at(-1)?.seqId);
    await expect(
      chat.listThreadEventRows(owner, threadId, {
        lastSeqId: first.seqId,
        lastEventId: first.id,
      }),
    ).resolves.toStrictEqual(rows.slice(1));

    const expired = await accept(
      events(owner).rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: 0 },
      }),
      [410],
    );
    expect(expired.body.error.code).toBe("CHAT_EVENTS_EXPIRED");

    const nextId = randomUUID();
    await sendAuto(owner, {
      threadId,
      prompt: "After the snapshot",
      clientEventId: nextId,
      model: null,
    });
    const tail = await chat.listThreadEventRows(
      owner,
      threadId,
      published.body,
    );
    expect(tail[0]).toMatchObject({ id: nextId, eventType: "input.prompt" });

    // Retention has freed the original input ID. A client can now reuse it,
    // but the archived revoker must still address the original occurrence.
    await sendAuto(owner, {
      ...input,
      threadId: source.threadId,
      prompt: "Reused ID after retention",
    });
    await archive();
    const refreshed = await sourceSnapshot();
    const replay = await downloadSnapshotRows(refreshed.body.url);
    const original = history.rows.find((row) => {
      return row.id === input.clientEventId;
    });
    const previous = replay.find((row) => {
      return row.seqId === original?.seqId;
    });
    expect(previous).toMatchObject({
      eventType: "input.prompt",
      payload: original?.payload,
    });
    expect(
      replay.find((row) => {
        return row.id === revoker.id;
      })?.revokesEventId,
    ).toBe(previous?.id);
    const reused = replay.filter((row) => {
      return row.id === input.clientEventId;
    });
    expect(reused).toMatchObject([
      {
        eventType: "input.prompt",
        payload: expect.objectContaining({ userMessage: expect.anything() }),
      },
    ]);
    expect(reused[0]?.seqId).toBeGreaterThan(advanced.body.lastSeqId);

    const extended = await accept(snapshot(), [200]);
    expect(extended.body.lastEventId).toBe(tail.at(-1)?.id);
    expect(extended.body.lastSeqId).toBe(tail.at(-1)?.seqId);
    await expect(
      downloadSnapshotRows(extended.body.url),
    ).resolves.toStrictEqual([...rows, ...tail]);

    await expectThreadReplay(owner, threadId, async () => {
      const result = await accept(
        operator(cronCompactChatThreadSnapshotsContract).compact({
          headers: cronHeaders,
        }),
        [200],
      );
      return result.body;
    });

    // A missing ID forces an archive read. UUID casing must work as it does in SQL.
    const created = await accept(
      shares.create({
        headers: signIn(owner),
        params: { threadId: source.threadId.toUpperCase() },
        body: { eventIds: [source.eventId.toUpperCase(), randomUUID()] },
      }),
      [201],
    );
    const read = await accept(
      shares.get({ headers: signIn(null), params: { id: created.body.id } }),
      [200],
    );
    expect(read.body.messages).toMatchObject([{ content: source.content }]);
  });
});

describe("chat event search projection", () => {
  const context = testContext();
  const fixture = createChatEventsFixture(context);
  const bdd = createBddApi(context);

  it(
    "cron-project-chat-event-search-002 and run-lifecycle-chat-events.bdd-002 recover surviving input and authenticated assistant output after a search indexing delay",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      // Search projection scans and advances watermarks across every tenant.
      const operator = await setupApp({
        context,
        routes: [
          ...cronProjectChatEventSearchRoutes,
          ...chatThreadRoutes,
          ...webhooksAgentEventsRoutes,
        ],
        isolatePg: true,
      });
      const chatSearchClient = operator(chatSearchContract);
      const cronSearchClient = operator(cronProjectChatEventSearchContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
      const projectSearch = async () => {
        const response = await accept(
          cronSearchClient.project({ headers: cronHeaders }),
          [200],
        );
        return response.body;
      };

      function regularTickAfter(minutes: number) {
        const tick = new Date(now() + minutes * 60_000);
        if (tick.getUTCMinutes() === 0) {
          tick.setUTCMinutes(1);
        }
        return withMockNowForTest(tick, projectSearch);
      }

      const actor = bdd.user();
      fixture.api.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();
      await Promise.all([
        fixture.api.configureRunnerGroup(),
        bdd.bootstrapLimitedFreeOnboarding(actor),
      ]);
      const { threadId, runId } = await fixture.sendChatRun(actor, {
        prompt: "检查 API 更新",
        model: null,
      });

      function search(keyword: string) {
        return accept(
          chatSearchClient.search({
            headers: fixture.sessionHeaders(actor),
            query: { keyword },
          }),
          [200],
        );
      }

      const firstKeyword = `recallalpha${randomUUID().replaceAll("-", "").slice(0, 10)}`;
      const secondKeyword = `recallbeta${randomUUID().replaceAll("-", "").slice(0, 10)}`;
      const survivingPrompt = `🧪 新 API 更新 ${secondKeyword}`;
      const firstEventId = randomUUID();

      await fixture.chat.requestSendEvent(
        actor,
        {
          threadId,
          prompt: `Queued ${firstKeyword} message`,
          clientEventId: firstEventId,
        },
        [201],
      );
      await regularTickAfter(3);

      const beforeRevoke = await search(firstKeyword);
      expect(
        beforeRevoke.body.results.map((item) => {
          return item.chatThreadId;
        }),
      ).toStrictEqual([threadId]);

      await fixture.chat.requestSendEvent(
        actor,
        {
          threadId,
          revokesEventId: firstEventId,
        },
        [201],
      );
      await projectSearch();

      const afterRevoke = await search(firstKeyword);
      expect(afterRevoke.body.results).toStrictEqual([]);

      const secondEventId = randomUUID();
      await fixture.chat.requestSendEvent(
        actor,
        {
          threadId,
          prompt: `Queued again ${firstKeyword}`,
          clientEventId: secondEventId,
        },
        [201],
      );
      await projectSearch();

      await Promise.all([
        fixture.chat.requestSendEvent(
          actor,
          {
            threadId,
            revokesEventId: secondEventId,
          },
          [201],
        ),
        fixture.chat.requestSendEvent(
          actor,
          {
            threadId,
            prompt: survivingPrompt,
          },
          [201],
        ),
      ]);

      const webhookEventsClient = operator(webhookEventsContract);
      const execution = await fixture.api.executionInput(runId);

      await accept(
        webhookEventsClient.send({
          headers: { authorization: `Bearer ${execution.sandboxToken}` },
          body: {
            runId,
            events: [
              {
                type: "assistant",
                sequenceNumber: 1,
                message: {
                  content: [
                    {
                      type: "text",
                      text: "authenticated assistant output",
                    },
                  ],
                },
              },
            ],
          },
        }),
        [200],
      );

      const { events } = await fixture.chat.listThreadEvents(actor, threadId);
      const outputs = eventBackedContents(events, runId);
      expect(outputs).toHaveLength(1);
      expect(outputs[0]?.content).toBe("authenticated assistant output");

      // Miss the recent-event window after the last revoke and output.
      const beforeSweep = await regularTickAfter(6);
      expect(beforeSweep.threads).toBe(0);
      const sweep = new Date(now() + 7 * 60_000);
      sweep.setUTCMinutes(60, 0, 0);
      await withMockNowForTest(sweep, projectSearch);

      const [revoked, surviving, assistant] = await Promise.all([
        search(firstKeyword),
        search(secondKeyword),
        search("authenticated assistant output"),
      ]);
      expect(revoked.body.results).toStrictEqual([]);
      expect(
        surviving.body.results.map((item) => {
          return item.chatThreadId;
        }),
      ).toStrictEqual([threadId]);

      expect(assistant.body.results).toContainEqual(
        expect.objectContaining({
          chatThreadId: threadId,
          matchedMessage: expect.objectContaining({
            chatThreadId: threadId,
            role: "assistant",
            runId,
            content: "authenticated assistant output",
          }),
        }),
      );

      const [mixed, missingWord, single] = await Promise.all([
        search("新 api"),
        search("新 output"),
        search("新"),
      ]);
      expect(mixed.body.results).toMatchObject([
        {
          matchedMessage: { content: survivingPrompt },
          matchedRanges: [
            { start: 3, end: 4 },
            { start: 5, end: 8 },
          ],
        },
      ]);
      expect(missingWord.body.results).toStrictEqual([]);
      expect(single.body.results).toStrictEqual([]);
    },
  );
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
      mockClassifier({
        kind: "website",
        images: 3,
        researchComplexity: "invalid",
        productionComplexity: "medium",
      });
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
      expect(
        (await accept(cron.reconcile({ headers }), [200])).body.reconciled,
      ).toBe(1);
      expect(
        (await accept(cron.reconcile({ headers }), [200])).body.reconciled,
      ).toBe(0);

      // The launch estimate was 8–10 minutes and 345 credits.
      // Auto settled 10 model credits and 2 images at 42 credits each.
      mockNow(midnight + day + 17 * 60_000);
      const daily = (await accept(cron.calibrate({ headers }), [200])).body
        .dailyComplexity;
      const stats = {
        kind: "website",
        samples: 1,
        hits: 0,
        overruns: 0,
        secondsError: -480,
        absoluteSecondsError: 480,
        creditsError: -251,
        absoluteCreditsError: 251,
        creditsOverDouble: 0,
      };
      expect(daily.day).toBe(new Date(midnight).toISOString().slice(0, 10));
      expect(daily.groups).toMatchObject(
        steer
          ? []
          : [
              { ...stats, dimension: "research", level: null },
              { ...stats, dimension: "production", level: "medium" },
            ],
      );

      // The first instant of the oldest complete UTC day is still in scope.
      mockNow(midnight + 28 * day + 17 * 60_000);
      expect(
        (await accept(cron.calibrate({ headers }), [200])).body,
      ).toStrictEqual({
        success: true,
        samples,
        dailyComplexity: {
          day: new Date(midnight + 27 * day).toISOString().slice(0, 10),
          groups: [],
        },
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
        dailyComplexity: {
          day: new Date(midnight + 28 * day).toISOString().slice(0, 10),
          groups: [],
        },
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
        { estimatedSeconds: 540, estimatedCredits: 345 },
      ]);
    },
  );
});

describe("connector catalog preparation", () => {
  const context = testContext();
  const { headers, useCatalogR2Http } =
    createCatalogPublicationFixture(context);

  function createCatalogRunner() {
    const fixture = createChatEventsFixture(context);
    const runs = createRunsApi(context);
    const actor = fixture.bdd.user();
    const owner = publicRunOwner(context, actor);
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    fixture.chatCallbacks.disableVapid();

    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );

    async function launchRun(runnerGroup: string, prompt: string) {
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

    async function launchAndComplete(runnerGroup: string, prompt: string) {
      const execution = await launchRun(runnerGroup, prompt);
      await completeRun(execution);
      return execution;
    }

    return {
      fixture,
      runs,
      actor,
      owner,
      launchRun,
      completeRun,
      launchAndComplete,
    };
  }

  it(
    "cron-connector-catalog-011 preserves connector policies across repeated Runs, partial expansion, and catalog rotation",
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

      const {
        fixture,
        runs,
        actor,
        owner,
        launchRun,
        completeRun,
        launchAndComplete,
      } = createCatalogRunner();
      fixture.chatCallbacks.acceptChatObjectStorage();
      const catalogStorage = useCatalogR2Http();
      const ablyBatches = captureAblyBatchPublications(context);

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

      const rotationConnectors = API_TEST_CONNECTOR_CATALOG.connectors.filter(
        ({ slug }) => {
          return slug === "figma" || slug === "reap" || slug === "runtime";
        },
      );
      catalogStorage.registerRelease({
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: `20261205-${randomUUID().slice(0, 8)}`,
        connectors: rotationConnectors.filter(({ slug }) => {
          return slug !== "runtime";
        }),
      });
      const cron = setupApp({
        context,
        routes: cronConnectorCatalogRoutes,
      })(cronConnectorCatalogContract);
      const initialSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(initialSync.body.outcome).toBe("accepted");

      const firstExecution = await launchAndComplete(
        runnerGroup,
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
        runnerGroup,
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
        runnerGroup,
        "Run 3 on the same generation",
      );
      expect(thirdExecution.networkPolicies?.figma).toStrictEqual(
        secondExecution.networkPolicies?.figma,
      );
      expect(thirdExecution.networkPolicies?.reap).toStrictEqual(
        secondExecution.networkPolicies?.reap,
      );

      const rotatedVersion = `20261206-${randomUUID().slice(0, 8)}`;
      const rotatedFigmaSkillVersionId = createHash("sha256")
        .update(`figma-skill-${rotatedVersion}`)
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
      catalogStorage.registerRelease(rotatedArtifact);
      const rotatedSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(rotatedSync.body).toStrictEqual({
        outcome: "accepted",
        failureCode: null,
      });
      expect(ablyBatches).toStrictEqual([
        {
          channels: [`runner-group:${runnerGroup}`],
          messages: expect.arrayContaining([
            {
              name: "connector-runtime-sync",
              encoding: "json",
              data: {
                runId: thirdExecution.runId,
                target: { kind: "builtin", connectorSlug: "figma" },
              },
            },
            {
              name: "connector-runtime-sync",
              encoding: "json",
              data: {
                runId: thirdExecution.runId,
                target: { kind: "builtin", connectorSlug: "runtime" },
              },
            },
          ]),
        },
      ]);
      expect(ablyBatches[0]?.messages).toHaveLength(2);
      await completeRun(thirdExecution);

      const fourthExecution = await launchAndComplete(
        runnerGroup,
        "Run 4 immediately after catalog generation rotation",
      );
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
      const { fixture, runs, actor, owner, launchAndComplete } =
        createCatalogRunner();
      const ablyBatches = captureAblyBatchPublications(context);

      // Slack only supplies the custom permission bundle. Reap is the only
      // connected builtin and disappears when the second release goes live.
      const baseline = {
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: `20261206-${randomUUID().slice(0, 8)}`,
        connectors: API_TEST_CONNECTOR_CATALOG.connectors.filter(({ slug }) => {
          return slug === "slack" || slug === "reap";
        }),
      };
      const catalog = setupCatalogReleases(context, {
        baseline,
        candidate: {
          ...baseline,
          catalogVersion: `20261207-${randomUUID().slice(0, 8)}`,
          connectors: baseline.connectors.filter(({ slug }) => {
            return slug !== "reap";
          }),
        },
      });

      const [runnerGroup, customConnector] = await joinAll([
        runs.configureRunnerGroup(),
        owner.run(async () => {
          const connector = await fixture.connectors.createCustomConnector(
            actor,
            manualHttpCustomConnectorCreateBody({
              displayName: "Folded Slack Metadata Overlay",
              prefixTemplates: ["https://folded-slack.example.test/api"],
              permissionBundleRef: "builtin:slack@1",
            }),
          );
          await fixture.connectors.setCustomConnectorSecret(
            actor,
            connector.id,
            "folded-custom-slack-secret",
          );
          return connector;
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
        owner.run(() => {
          return fixture.bdd.provisionWorkspace(actor);
        }),
      ]);

      const initialSync = await catalog.sync();
      expect(initialSync.body.outcome).toBe("accepted");
      expect(ablyBatches).toStrictEqual([]);

      const firstExecution = await launchAndComplete(
        runnerGroup,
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

      const diagnostics = setupApp({ context, routes: connectorCheckRoutes })(
        connectorCheckContract,
      );
      async function checkReapBinding() {
        createRouteMocks(context).clerk.session(
          actor.userId,
          actor.orgId,
          actor.orgRole,
        );
        return (
          await accept(
            diagnostics.check({
              headers,
              body: { mode: "environment", environmentName: "REAP_API_KEY" },
            }),
            [200],
          )
        ).body;
      }
      await expect(checkReapBinding()).resolves.toMatchObject({
        outcome: "resolved",
        connector: { target: { kind: "builtin", connectorSlug: "reap" } },
      });

      catalog.restoreCandidate();
      const rotatedSync = await catalog.sync();
      expect(rotatedSync.body).toStrictEqual({
        outcome: "accepted",
        failureCode: null,
      });

      await expect(checkReapBinding()).resolves.toStrictEqual({
        outcome: "unknown-environment",
      });
      const secondExecution = await launchAndComplete(
        runnerGroup,
        "Run 2 after delisting Reap on rotated generation",
      );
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
        runnerGroup,
        "Run 3 with Reap still delisted",
      );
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

  async function checkAccountIsolation(
    workspace: Awaited<ReturnType<typeof prepareWorkspace>>,
  ) {
    // The new catalog no longer accepts this account's region. The other
    // accounts predate its required field names.
    const run = await startTools(workspace);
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
    const [results] = await joinAll([
      workspace.owner.run(() => {
        return workspace.runs.syncConnectorRuntime(run.runId, {
          targets: [...invalid, "gmail"].map((connectorSlug) => {
            return { kind: "builtin" as const, connectorSlug };
          }),
        });
      }),
      run.firewallGmail(undefined, [200]),
    ]);
    expect(
      results.map((item) => {
        return item.state;
      }),
    ).toStrictEqual(["absent", "absent", "absent", "available"]);
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: run.runId, exitCode: 0, completion: { storageOutputs: [] } },
      { authorization: "Bearer " + execution.sandboxToken },
      [200],
    );
    const outcome = await workspace.owner.run(() => {
      return workspace.runs.readThreadRunOutcome(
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

  it("cron-connector-catalog-013a isolates stale accounts after promotion", async () => {
    const catalog = (
      await setupApp({
        context,
        routes: connectorCatalogRoutes,
        isolatePg: true,
      })
    )(connectorCatalogContract);
    const setup = workspaceCatalog(context, {
      slugs: ["gmail", "jira", "figma", "datadog"],
    });
    const workspace = await prepareWorkspace("legacy-accounts");
    // Promote directly from the release that accepted the old keys and region.
    const release = await accept(catalog.release({ headers }), [200]);
    const baseline = release.body.catalog;
    if (!baseline) {
      throw new Error("Missing catalog for the legacy accounts");
    }
    setup.restoreCandidate();
    const promoted = await accept(
      setup.promote({ baselineHash: baseline.catalogDigest }),
      [200],
    );
    expect(promoted.body).toStrictEqual({ success: true });
    await checkAccountIsolation(workspace);
  });

  async function grantHttpTools() {
    const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
      connectorPermissionsContract,
    );
    const applied = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [
            { permission: "__unknown__", action: "allow" },
            { permission: "create_filter", action: "allow" },
            { permission: "messages.read", action: "allow" },
          ],
        },
      }),
      [200],
    );
    expect(applied.body.grants).toHaveLength(3);
    return applied.body.grants;
  }

  it("cron-connector-catalog-013a-permissions preserves member grants across failed, racing and successful promotions", async () => {
    const grants = (
      await setupApp({
        context,
        routes: connectorPermissionsRoutes,
        isolatePg: true,
      })
    )(connectorPermissionsContract);
    const setup = workspaceCatalog(context, {
      slugs: [
        "gmail",
        "google-drive",
        "google-calendar",
        "automatic-mcp-query",
        "notion",
      ],
    });
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const read = async () => {
      return (await accept(grants.get({ headers, query: target }), [200])).body;
    };
    expect((await setup.sync()).body.outcome).toBe("accepted");
    const bdd = createBddApi(context);
    const workflows = createWorkflowsBddApi(context);
    const actor = bdd.user();
    mockGmailConnectorOAuth();
    await workflows.connectConnector(actor, "gmail");
    const second = bdd.user({ orgId: actor.orgId });
    mockGmailConnectorOAuth({ subject: "other", email: "other@example.test" });
    await workflows.connectConnector(second, "gmail");
    const sessions = createRouteMocks(context).clerk;
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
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

    // Distinct HTTP grants in both workspaces must survive the same switch.
    const other = bdd.user();
    mockGmailConnectorOAuth({ subject: other.userId, email: other.email });
    await workflows.connectConnector(other, "gmail");
    const otherGrants = await grantHttpTools();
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
    const [serving, afterConflict] = await joinAll([release(), read()]);
    expect(serving).toMatchObject({
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogDigest: baselineHash,
    });
    expect(afterConflict.grants).toStrictEqual(httpGrants.body.grants);

    expect(
      (await accept(setup.promote({ baselineHash }), [200])).body,
    ).toStrictEqual({
      success: true,
    });
    await expect(release()).resolves.toMatchObject({
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogDigest: setup.catalogHash,
    });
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

    sessions.session(other.userId, other.orgId, other.orgRole);
    expect((await read()).grants).toStrictEqual(otherGrants);
    const reset = await accept(
      grants.apply({ headers, body: { target, mode: "replace", grants: [] } }),
      [200],
    );
    expect(reset.body.grants).toStrictEqual([]);
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    expect((await read()).grants).toStrictEqual(permanent.body.grants);
  });

  it("cron-connector-catalog-013a-renewal restores a pruned baseline, migrates HTTP grants and renews Run credentials", async () => {
    const catalog = (
      await setupApp({
        context,
        routes: connectorCatalogRoutes,
        isolatePg: true,
      })
    )(connectorCatalogContract);
    const setup = workspaceCatalog(context, { slugs: ["gmail"] });
    // Both HTTP releases keep Gmail's OAuth configuration. Only the
    // retention operator should see the historical clock.
    const [httpGrantOwner] = await joinAll([
      prepareWorkspace(),
      withMockNowForTest(now(), () => {
        return restorePrunedBaseline(setup);
      }),
    ]);
    const restored = await accept(
      catalog.get({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    expect(restored.body.connector.slug).toBe("gmail");
    await grantHttpTools();
    setup.restoreCandidate();
    await accept(setup.promote(), [200]);
    await checkCredentialRenewal(await startTools(httpGrantOwner), setup);
    clearMockNow();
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
    // All Runs must use the same promotion across mixed and Team workspaces.
    const mixed = await prepareWorkspace("mixed");
    const team = await prepareWorkspace("team");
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

    const mixedRun = await startTools(mixed);
    await checkRegionalFirewall(mixedRun);
    await checkMixedConnectors(mixedRun);
    clearMockNow();
    const directory = createConnectorBddApi(context);
    await directory.updateFeatureSwitches(team.actor, {
      _googleOAuthRemediation: true,
    });
    const reviewed = await startTools(team);
    expect(reviewed.execution.platformEnvironment.OKOU_WORKSPACE_MCP_ONLY).toBe(
      "1",
    );
    // Both members have the same published Gmail bundle. Only the member
    // outside remediation should receive it as an agent suggestion.
    server.use(
      http.post(OPENROUTER_URL, () => {
        return openRouterTextResponse('{"slugs":["gmail"]}');
      }),
    );
    for (const [run, skillAvailable] of [
      [mixedRun, true],
      [reviewed, false],
    ] as const) {
      const matches = await directory.searchConnectors(run.actor, "gmail");
      expect(matches.connectors).toContainEqual(
        expect.objectContaining({ slug: "gmail", skillAvailable }),
      );
      const hint = await connectorWhisper(context, {
        authorization: "Bearer " + run.execution.sandboxToken,
      });
      expect(hint).toContain("okou mcp list --json");
      expect(hint?.includes("include gmail")).toBe(skillAvailable);
    }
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

  it("cron-connector-catalog-013c enables native forward on catalog promotion and preserves member denials", async () => {
    const grants = (
      await setupApp({
        context,
        routes: connectorPermissionsRoutes,
        isolatePg: true,
      })
    )(connectorPermissionsContract);
    const catalog = workspaceCatalog(context, { gmailForward: true });
    expect((await catalog.sync()).body.outcome).toBe("accepted");
    const connectors = createConnectorBddApi(context);
    const denied = await prepareWorkspace();
    createRouteMocks(context).clerk.session(
      denied.actor.userId,
      denied.actor.orgId,
      denied.actor.orgRole,
    );
    await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [{ permission: "messages.send", action: "deny" }],
        },
      }),
      [200],
    );
    const allowed = await prepareWorkspace();
    catalog.restoreCandidate();
    await accept(catalog.promote(), [200]);
    const calls: unknown[] = [];
    server.use(
      http.post(
        "https://gmailmcp.googleapis.com/mcp/v1",
        async ({ request }) => {
          const { id, params } = (await request.json()) as {
            id: string;
            params: unknown;
          };
          calls.push(params);
          return HttpResponse.json({
            jsonrpc: "2.0",
            id,
            result: {
              resultType: "complete",
              content: [
                {
                  type: "text",
                  text: JSON.stringify({
                    id: "sent",
                    threadId: "sent-thread",
                    originalMessageId: "source",
                  }),
                },
              ],
            },
          });
        },
      ),
    );
    for (const workspace of [denied, allowed]) {
      await connectors.updateFeatureSwitches(workspace.actor, {
        _googleOAuthRemediation: true,
      });
      const run = await startTools(workspace);
      const gmail = run.connectors.find((item) => {
        return item.slug === "gmail";
      });
      expect(gmail?.toolPermissions?.allowed.includes("forward")).toBe(
        workspace === allowed,
      );
      const result = await accept(
        run.api.tools({
          headers: run.agent,
          body: {
            ...run.invoke,
            action: "forward",
            toolName: "forward",
            server: "gmail",
            arguments: { messageId: "source", to: ["reader@example.com"] },
          },
        }),
        [200, 404],
      );
      expect(result.status).toBe(workspace === allowed ? 200 : 404);
      if (workspace === allowed) {
        // This catalog still exposes MCP on the legacy gmail slug. The Run
        // must lose that access when the same account moves to the user client.
        const { actor } = workspace;
        const reconnected = await createGmailDraftFixture(context).connectGmail(
          actor,
          {
            reconnectId: run.invoke.connectionId,
            subject: actor.userId,
            email: actor.userId + "@example.test",
          },
        );
        expect(reconnected.connectionId).toBe(run.invoke.connectionId);
        const list = await accept(run.api.list({ headers: run.agent }), [200]);
        expect(list.body.connectors).not.toContainEqual(
          expect.objectContaining({ slug: "gmail" }),
        );
        await run.firewallGmail(undefined, [403]);
      }
    }
    expect(calls).toHaveLength(1);
    await checkGmailForwarding(context);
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
    const inventory = setupApp({ context, routes: runConnectorAccountRoutes })(
      runConnectorAccountsContract,
    );
    const expanded = await accept(
      inventory.list({ headers: agent, query: { include: "permissions" } }),
      [200],
    );
    const metadata = expanded.body.permissionMetadata;
    expect(metadata).toContainEqual(permissions);
    expect(
      metadata?.flatMap((detail) => {
        return detail.permissions.some(({ name }) => {
          return name === "create_filter";
        })
          ? [detail.connectorSlug]
          : [];
      }),
    ).toStrictEqual(["gmail"]);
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
    const [prior] = await joinAll([
      accept(grants.get({ headers, query: target }), [200]),
      checkGmailPolicy(initial),
      createFirewallApi(context).requestFirewallAuth(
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
      ),
    ]);
    expect(prior.body.grants).toHaveLength(3);
    expect(run.connectors).toContainEqual(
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
          access_token: "renewed-gmail-token",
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
    expect(refreshes).toStrictEqual([]);
    const [auth, approved] = await joinAll([
      run.firewallGmail(undefined, [200]),
      accept(grants.get({ headers, query: target }), [200]),
      checkGmailPolicy(initial),
    ]);
    expect(auth.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Bearer renewed-gmail-token" },
    });
    expect(refreshes).toStrictEqual(["gmail-refresh-token"]);
    expect(approved.body.grants).toStrictEqual([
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
    const [, reused] = await joinAll([
      checkGmailPolicy(initial),
      run.firewallGmail(undefined, [200]),
    ]);
    expect(reused.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Bearer renewed-gmail-token" },
    });
    expect(refreshes).toStrictEqual(["gmail-refresh-token"]);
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
    const grant = { slug: invoke.slug, toolName: invoke.toolName };
    for (const { requestId, actionUrl, source } of [
      atLimit.body,
      result.body,
    ]) {
      const parsed = parseElicitationActionUrlParts(
        new URL(actionUrl),
        actionUrl,
      );
      expect(parsed).toMatchObject({ requestId, threadId });
      expect(parsed?.payload).toStrictEqual({
        v: 1,
        confirmation: "member",
        ...(source === "okou" ? { grant } : {}),
      });
    }
    const form = await accept(api.toolForm({ headers, query }), [200]);
    if (!("token" in form.body)) {
      throw new Error("Expected an unanswered tool request");
    }
    expect(form.body.source).toBe("okou");
    expect(form.body.payload.grant).toStrictEqual(grant);
    expect(form.body.payload.message).toContain("all your accounts and chats");
    expect(JSON.stringify(form.body.payload)).not.toContain("review");
    expect(JSON.stringify(form.body.payload)).not.toContain(
      invoke.connectionId,
    );
    expect(form.body.payload.toolContext).toBeUndefined();
    const body = { ...query, token: form.body.token, grant };
    const approval = {
      ...body,
      answer: { action: "accept" as const, content: { duration: "always" } },
    };
    // Another tool can have exactly the same duration options.
    for (const other of [
      undefined,
      { ...grant, slug: "drive" },
      { ...grant, toolName: "create_label" },
    ]) {
      await accept(
        api.answerToolForm({ headers, body: { ...approval, grant: other } }),
        [409],
      );
    }
    await accept(
      api.answerToolForm({
        headers,
        body: {
          threadId,
          requestId: atLimit.body.requestId,
          token: questionForm.body.token,
          grant,
          answer: {
            action: "accept",
            content: { approval_choice: "ALLOW_ONCE" },
          },
        },
      }),
      [409],
    );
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
            grant: form.body.payload.grant,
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
    const expSoon = Math.floor((BASE_TIME + 4 * HOUR_MS) / 1000);
    const exp7Days = Math.floor((BASE_TIME + 7 * DAY_MS) / 1000);
    const revokedAccessToken = encodeJwt({
      exp: expSoon,
      jti: "at_blank_rt",
    });

    await connectCodexMember(app, {
      ...member,
      accountId,
      email: "blank-rt@example.test",
      accessToken: revokedAccessToken,
      refreshToken: "   ",
      expSeconds: expSoon,
    });

    // The blank token is handled before HTTP. Check the exact global totals
    // alongside a group that has two accounts but only one refresh attempt.
    const sharedRefreshToken = `rt_retry_${randomUUID()}`;
    const sharedAccountId = `acct_retry_${randomUUID()}`;
    const revokedRefreshToken = `rt_revoked_${randomUUID()}`;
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

describe("mail bounce checks", () => {
  const context = testContext();
  const {
    bdd,
    chats,
    mail,
    accounts,
    connectors,
    as,
    GMAIL,
    base64Url,
    mockGmail,
    gmailJson,
    connectGmail,
    gmailMember,
    linked,
    draftOf,
    send,
  } = createGmailDraftFixture(context);
  const MINUTE = 60_000;

  it("mail-086 reads each due email once across overlapping runs and leaves unstarted checks due", async () => {
    // Both drafts stay scheduled and a later shared cron would claim them.
    const { threadMessage } = gmailBounceThread("bounce-thread");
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
    const { actor, gmail, thread } = await gmailMember();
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

  it("mail-088 tracks bounces for the original email across Gmail access changes", async () => {
    // Other cron runs could claim this draft between the two bounces.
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
    const access = createChatConnectorAccessApi(context);
    const setRemediation = (enabled: boolean) => {
      return connectors.updateFeatureSwitches(actor, {
        _googleOAuthRemediation: enabled,
      });
    };
    await setRemediation(true);
    const mcp = await connectGmail(actor, {
      connectorSlug: "google-gmail-mcp",
    });
    const thread = await chats.createThread(actor, { model: null });
    const message = {
      threadId: "own-thread",
      toRecipients: ["ada@example.com"],
      ccRecipients: ["bob@example.com"],
    };
    const draft = { ...message, id: "own-draft", messageId: "own-revision" };
    const sent = { ...message, id: "own-sent" };
    const sends: unknown[] = [];
    server.use(
      http.post(
        "https://gmailmcp.googleapis.com/mcp/v1",
        async ({ request }) => {
          const { id, params } = (await request.json()) as {
            id: string;
            params: { name: string; arguments: unknown };
          };
          expect(request.headers.get("authorization")).toBe(
            "Bearer " + mcp.token,
          );
          if (params.name === "send_message") {
            sends.push(params.arguments);
          }
          const structuredContent = params.name === "get_draft" ? draft : sent;
          return HttpResponse.json({
            id,
            jsonrpc: "2.0",
            result: { structuredContent },
          });
        },
      ),
    );
    const { mailDraftId } = await linked(actor, thread.id, draft.id);
    await accept(
      mail.sendReviewedDraft({
        headers: as(actor),
        params: { mailDraftId },
        body: { messageId: draft.messageId },
      }),
      [200],
    );
    const grant = (authorizedConnectionId?: string) => {
      return mail.gmailBounceAccess({
        headers: as(actor),
        params: { mailDraftId },
        body: { sentMessageId: sent.id, authorizedConnectionId },
      });
    };
    const oauth = await connectGmail(actor);
    const tokens: (string | null)[] = [];
    const { threadMessage, bounceReport } = gmailBounceThread(sent.threadId);
    const laterReports: ReturnType<typeof threadMessage>[] = [];
    const sentId = "<own-sent@mail.gmail.com>";
    const laterId = "<later-sent@mail.gmail.com>";
    server.use(
      http.get(`${GMAIL}/threads/${sent.threadId}`, ({ request }) => {
        tokens.push(request.headers.get("authorization"));
        return HttpResponse.json({
          id: sent.threadId,
          messages: [
            threadMessage(sent.id, ["SENT"], start, {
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
            ...laterReports,
          ],
        });
      }),
      http.get(`${GMAIL}/messages/:id`, ({ params }) => {
        if (params.id !== "dsn-later" && params.id !== "dsn-ada") {
          return undefined;
        }
        return HttpResponse.json(
          bounceReport(params.id, {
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

    await setRemediation(false);
    await accept(grant(), [404]);
    await setRemediation(true);
    const gmail = { kind: "builtin", connectorSlug: "gmail" } as const;
    expect((await accept(grant(), [200])).body.kind).toBe("ready");
    await access.applyPermissions(actor, {
      target: gmail,
      mode: "patch",
      grants: [{ permission: "threads.read", action: "deny" }],
    });
    await accept(grant(), [404]);
    mockNow(start + 10 * MINUTE);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, skipped: 1 }),
    );
    await access.applyPermissions(actor, {
      target: gmail,
      mode: "replace",
      grants: [],
    });

    // The OAuth fixture returns invalid_grant when the first token expires.
    mockNow(start + 60 * MINUTE);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, failed: 1 }),
    );
    expect((await accept(grant(), [200])).body).toStrictEqual({
      kind: "connect",
      email: "sender@example.com",
      account: { intent: "reconnect", connectionId: oauth.connectionId },
    });
    await accept(
      accounts.delete({
        headers: as(actor),
        params: { connectionId: oauth.connectionId },
        body: { target: gmail },
      }),
      [200],
    );
    expect((await accept(grant(), [200])).body).toStrictEqual({
      kind: "connect",
      email: "sender@example.com",
      account: { intent: "add" },
    });
    // Restore access just before the six-hour check. Neither missed check is replayed.
    mockNow(start + (6 * 60 - 1) * MINUTE);
    const restored = await connectGmail(actor);
    expect((await accept(grant(restored.connectionId), [200])).body.kind).toBe(
      "ready",
    );
    await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    expect(tokens).toStrictEqual(["Bearer " + oauth.token]);

    laterReports.push(
      threadMessage("dsn-ada", ["INBOX"], start + 2 * 60 * MINUTE, {
        "Content-Type": REPORT_TYPE,
        "In-Reply-To": sentId,
      }),
    );
    mockNow(start + 6 * 60 * MINUTE);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, bounced: 1 }),
    );
    await accept(grant(), [404]);
    mockNow(start + 24 * 60 * MINUTE);
    await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    expect(tokens).toStrictEqual([
      "Bearer " + oauth.token,
      "Bearer " + restored.token,
    ]);
    expect(sends).toStrictEqual([{ draftId: draft.id }]);
  });
});

describe("user export publication", () => {
  const context = testContext();

  function signIn(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }

  it(
    "user-export-publication-002, user-export-publication-003 and discord-oauth-export-001 publish one private ZIP for concurrent requests",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      // Cleanup and claims span every user's exports, but storage belongs to this case.
      const app = await setupApp({
        context,
        routes: [...userExportRoutes, ...cronProcessUserExportsRoutes],
        isolatePg: true,
      });
      configureDiscordApp();
      const exportsApi = app(userExportContract);
      const cron = app(cronProcessUserExportsContract);
      const emails: unknown[] = [];
      context.mocks.resend.send.mockImplementation((email) => {
        emails.push(email);
        return Promise.resolve({
          data: { id: `email-${randomUUID()}` },
          error: null,
        });
      });

      const memory = createPublicRunnerMemory(context, {
        orgRole: "org:member",
      });
      await memory.run(async () => {
        await memory.initializeNative();
        memory.installObjects();
        const orgId = requireOrgId(memory.actor);
        const owner = { ...memory.actor, orgId };
        const peer = {
          ...memory.bdd.user({ orgId, orgRole: "org:member" }),
          orgId,
        };
        const outsider = memory.bdd.user({ orgRole: "org:member" });
        const started = await memory.startExecution(
          "Save the approved account notes",
        );
        const note = "A private note from the real Runner.";
        const candidate = await memory.prepare(started, [
          { path: "notes.md", content: note },
        ]);
        await memory.webhooks.requestAgentStorageCommit(
          {
            runId: started.run.runId,
            storageId: started.memory.storageId,
            parentVersionId: started.memory.versionId,
            versionId: candidate.versionId,
            files: candidate.files,
          },
          started.headers,
          [200],
        );

        const storage = installDurableUserExportStorage(context, {
          prefixes: [""],
        });
        for (const [key, bytes] of memory.objects) {
          storage.seedObject(key, bytes);
        }
        const instruction = "Summarize the exported workflow inputs.";
        const { threadId } = started.run;
        const [workflowId] = await Promise.all([
          createWorkflowsBddApi(context).createWorkflow(owner, {
            name: "exported-workflow",
            visibility: "private",
            instruction,
          }),
          createChatFilesBddApi(context).renameThread(
            owner,
            threadId,
            "Exported conversation",
          ),
        ]);

        const draftUserMessage = {
          version: 1 as const,
          parts: [
            { type: "text" as const, text: "Follow up on the account notes" },
          ],
        };
        await createChatFilesBddApi(context).patchThread(owner, threadId, {
          draftUserMessage,
          draftAttachments: null,
        });

        mockDiscordMemberships(context, [owner, peer]);
        const own = await createDiscordExportHistory(context, owner);
        const other = await createDiscordExportHistory(context, peer);

        context.mocks.clerk.users.getUser.mockResolvedValue({
          id: owner.userId,
          primaryEmailAddressId: "primary",
          emailAddresses: [{ id: "primary", emailAddress: owner.email }],
        });
        const headers = signIn(owner);
        const [first, second] = await Promise.all([
          accept(exportsApi.post({ headers, body: undefined }), [202]),
          accept(exportsApi.post({ headers, body: undefined }), [202]),
        ]);
        expect(second.body.jobId).toBe(first.body.jobId);
        await accept(
          cron.process({
            headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
          }),
          [200],
        );
        expect(emails).toMatchObject([
          { subject: "Your data export is ready" },
        ]);

        const status = await accept(
          exportsApi.get({ headers: signIn(owner) }),
          [200],
        );
        expect(status.body.job).toMatchObject({
          id: first.body.jobId,
          status: "completed",
          error: null,
        });
        const downloadUrl = status.body.job?.downloadUrl;
        if (!downloadUrl) {
          throw new Error("The completed export has no download URL");
        }
        const files = unzipSync(storage.download(downloadUrl));
        function jsonEntry(path: string): unknown {
          const bytes = files[path];
          if (!bytes) {
            throw new Error(`The export has no ${path}`);
          }
          return JSON.parse(strFromU8(bytes));
        }
        expect(jsonEntry(`workflows/${workflowId}.json`)).toMatchObject({
          instruction,
        });
        expect(jsonEntry(`chat-threads/${threadId}.json`)).toMatchObject({
          title: "Exported conversation",
          draftUserMessage,
        });
        const key = `memory/${orgId}/${started.memory.storageId}/archive.tar.gz`;
        expect(files[key]).toStrictEqual(
          new Uint8Array(memoryArchive("notes.md", note)),
        );

        function discordEntries(kind: string) {
          return Object.keys(files)
            .filter((path) => {
              return (
                path.startsWith(`integrations/discord/${kind}/`) &&
                path.endsWith(".json")
              );
            })
            .map(jsonEntry);
        }
        expect(discordEntries("oauth-attempts")).toStrictEqual([
          expect.objectContaining({
            orgId,
            userId: owner.userId,
            guildId: own.binding.guildId,
            phase: "verified",
          }),
        ]);
        expect(discordEntries("personal-consents")).toStrictEqual([
          expect.objectContaining({
            orgId,
            userId: owner.userId,
            guildId: own.binding.guildId,
            discordUserId: own.binding.discordUserId,
          }),
        ]);

        const fullArchiveText = Object.entries(files)
          .map(([path, bytes]) => {
            return `${path}\n${strFromU8(bytes)}`;
          })
          .join("\n");
        for (const token of [
          peer.userId,
          other.binding.discordUserId,
          other.binding.guildId,
          other.pending.state,
          own.completionToken,
          own.pending.completionToken,
          own.pending.approvalProof,
          other.completionToken,
          other.pending.completionToken,
          other.pending.approvalProof,
          "completionTokenHash",
          "approvalProofHash",
        ]) {
          expect(fullArchiveText).not.toContain(token);
        }

        for (const viewer of [peer, outsider]) {
          const result = await accept(
            exportsApi.get({ headers: signIn(viewer) }),
            [200],
          );
          expect(result.body.job).toBeNull();
        }
        const again = await accept(
          exportsApi.post({ headers: signIn(owner), body: undefined }),
          [429],
        );
        expect(again.body.error.code).toBe("RATE_LIMITED");
      });
    },
  );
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
        expect(warmed).toHaveLength(1);
      });
    },
  );
});

describe("RUN-03: run lifecycle completion, cancellation, and runner authentication", () => {
  const context = testContext();
  const {
    CLAUDE_MODEL,
    SESSION_HEADERS: headers,
    webhooksAgentCompleteApi,
    enableDebugRun,
    sandboxHeaders,
    setupNativeRunMember,
  } = createRunCompletionFixture(context);

  it(
    "recalls a paused one-time schedule on edit and preserves loop outcomes and a stale Run timeout after late completion",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      // Both the workflow poller and sandbox cleanup can advance other tenants' Runs.
      const app = await setupApp({
        context,
        routes: [
          ...cronCleanupSandboxesRoutes,
          ...cronExecuteWorkflowAutomationsRoutes,
          ...workflowAutomationsRoutes,
        ],
        isolatePg: true,
      });
      const cronCleanupSandboxesApi = app(cronCleanupSandboxesContract);
      const scheduler = app(cronExecuteWorkflowAutomationsContract);
      const automations = app(workflowAutomationsContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
      function tick() {
        return accept(scheduler.execute({ headers: cronHeaders }), [200]);
      }
      function atMinute(minute: number) {
        mockNow(Date.UTC(2019, 0, 1, 12, minute));
      }

      atMinute(0);
      const setup = await setupNativeRunMember();
      const { actor, runner } = setup;
      const workflows = createWorkflowsBddApi(context);
      const workflowId = await workflows.createWorkflow(actor, {
        name: `schedule-${randomUUID()}`,
        visibility: "private",
        instruction: "Summarize the latest changes.",
      });
      async function addSchedule(schedule: WorkflowSchedule) {
        const { body } = await accept(
          automations.create({
            headers,
            params: { workflowId },
            body: { schedule },
          }),
          [201],
        );
        return { id: body.id };
      }
      async function pendingInput(threadId: string, createdAt: string) {
        const events = await workflows.readThreadEvents(threadId);
        const revoked = revokedChatEventIds(events);
        const pending = events.filter((event) => {
          return (
            event.eventType === "input.automation" && !revoked.has(event.id)
          );
        });
        expect(pending).toMatchObject([{ createdAt }]);
        const [queued] = pending;
        if (!queued) {
          throw new Error("Expected a scheduled input behind the active Run");
        }
        return queued;
      }

      const loop = { type: "loop", intervalSeconds: 300 } as const;
      const startedLoop = await addSchedule(loop);
      await tick();
      const scheduled = runner.nextAccepted(0);
      atMinute(1);
      await setup.cancelRun(scheduled.runId);
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(scheduled.sandboxToken),
          body: { runId: scheduled.runId, exitCode: 1, error: "Run cancelled" },
        }),
        [200],
      );
      const triggeredAt = "2019-01-01T12:00:00.000Z";
      const cancelled = { triggeredAt, status: "cancelled", started: true };
      await expect(
        workflows.readAutomation(startedLoop.id),
      ).resolves.toMatchObject({
        lastOccurrence: cancelled,
        lastRunAt: triggeredAt,
        nextRunAt: "2019-01-01T12:06:00.000Z",
      });
      atMinute(2);
      await runner.register();
      const manual = await accept(
        automations.run({ headers, params: startedLoop }),
        [201],
      );
      const manualRun = runner.nextAccepted(1);

      // Pausing leaves the input queued behind the manual Run. Editing recalls it.
      const once = {
        type: "once",
        atTime: "2019-01-01T12:03:00.000Z",
        timezone: "UTC",
      } as const;
      const oneTime = await addSchedule(once);
      atMinute(3);
      await tick();
      await accept(automations.disable({ headers, params: oneTime }), [200]);
      const queuedOnce = await pendingInput(
        manual.body.chatThreadId,
        once.atTime,
      );
      atMinute(4);
      const newTime = "2019-01-01T12:30:00.000Z";
      const rescheduled = await accept(
        automations.update({
          headers,
          params: oneTime,
          body: { schedule: { ...once, atTime: newTime } },
        }),
        [200],
      );
      expect(rescheduled.body).toMatchObject({
        enabled: false,
        nextRunAt: null,
      });
      await expect(
        workflows.readThreadEvents(manual.body.chatThreadId),
      ).resolves.toContainEqual(
        expect.objectContaining({
          eventType: "control.revoke",
          revokesEventId: queuedOnce.id,
        }),
      );
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(manualRun.sandboxToken),
          body: { runId: manualRun.runId, exitCode: 0, completion: {} },
        }),
        [200],
      );
      const reenabled = await accept(
        automations.enable({ headers, params: oneTime }),
        [200],
      );
      expect(reenabled.body).toMatchObject({
        enabled: true,
        nextRunAt: newTime,
      });
      const afterManual = {
        lastOccurrence: cancelled,
        lastRunAt: "2019-01-01T12:02:00.000Z",
        nextRunAt: "2019-01-01T12:09:00.000Z",
      };
      await expect(
        workflows.readAutomation(startedLoop.id),
      ).resolves.toMatchObject(afterManual);

      // The second loop queues behind a Run in the same workflow thread.
      const queuedLoop = await addSchedule(loop);
      await enableDebugRun(setup.actor);
      const launched = await setup.launchChatRun({
        threadId: manual.body.chatThreadId,
        prompt: "A Run whose Runner stops sending heartbeats",
        model: CLAUDE_MODEL,
      });
      expect(launched.execution).toMatchObject({
        cliAgentType: "claude-code",
        modelUsageProvider: CLAUDE_MODEL,
        debugRun: true,
      });
      atMinute(5);
      await runner.register();
      await tick();
      const queued = await pendingInput(
        launched.threadId,
        "2019-01-01T12:05:00.000Z",
      );
      atMinute(6);
      await createChatFilesBddApi(context).requestSendEvent(
        actor,
        { threadId: launched.threadId, revokesEventId: queued.id },
        [201],
      );
      const recalled = {
        triggeredAt: "2019-01-01T12:05:00.000Z",
        status: "cancelled",
        started: false,
      };
      await expect(
        workflows.readAutomation(queuedLoop.id),
      ).resolves.toMatchObject({
        lastRunAt: null,
        lastOccurrence: recalled,
        nextRunAt: "2019-01-01T12:11:00.000Z",
      });
      await accept(automations.disable({ headers, params: queuedLoop }), [200]);
      atMinute(7);
      const enabled = await accept(
        automations.enable({ headers, params: queuedLoop }),
        [200],
      );
      expect(enabled.body).toMatchObject({
        lastRunAt: null,
        lastOccurrence: recalled,
        nextRunAt: "2019-01-01T12:10:00.000Z",
      });
      const edited = await accept(
        automations.update({
          headers,
          params: queuedLoop,
          body: { schedule: { type: "loop", intervalSeconds: 600 } },
        }),
        [200],
      );
      const afterEdit = {
        lastRunAt: null,
        schedule: { type: "loop", intervalSeconds: 600 },
        nextRunAt: "2019-01-01T12:15:00.000Z",
      };
      expect(edited.body).toMatchObject(afterEdit);

      atMinute(10);
      const cleanup = await accept(
        cronCleanupSandboxesApi.cleanup({ headers: cronHeaders }),
        [200],
      );
      expect(cleanup.body.results).toContainEqual(
        expect.objectContaining({ runId: launched.runId, status: "cleaned" }),
      );
      launched.trackedEntry.done = true;

      const terminal = await setup.terminalEvents(launched);
      expect(terminal).toMatchObject([
        { eventType: "run.failed", failureReason: "unknown" },
      ]);
      const late = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(launched.execution.sandboxToken),
          body: { runId: launched.runId, exitCode: 1 },
        }),
        [200],
      );
      await expect(
        setup.readRunOutcome(launched.threadId, launched.runId),
      ).resolves.toMatchObject({
        status: "failed",
        failureReason: "unknown",
      });
      expect(late.body).toStrictEqual({ success: true, status: "failed" });
      await expect(setup.terminalEvents(launched)).resolves.toStrictEqual(
        terminal,
      );
      await expect(
        workflows.readAutomation(startedLoop.id),
      ).resolves.toMatchObject(afterManual);
      await expect(
        workflows.readAutomation(queuedLoop.id),
      ).resolves.toMatchObject(afterEdit);
    },
  );
});

describe("browser window reconciliation", () => {
  const context = testContext();
  const { fixtures, activeInstance, activeWindow, invalidations } =
    createBrowserInvalidationFixture(context);
  beforeEach(() => {
    mockNow(START);
  });

  it(
    "bounds live probe concurrency and sweep budget, isolates due invalidation from shared socket failures, and recovers on subsequent sweeps",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const cronApp = await setupApp({
        context,
        routes: cronBrowserReconcileRoutes,
        isolatePg: true,
      });
      const cron = cronApp(cronBrowserReconcileContract);

      const { batches, browserInvalidationReply } =
        recordBrowserInvalidations();
      const firstOwner = await fixtures.fixture(fixtures.profileProvider(), {
        browserInvalidationReply,
      });
      const expiredChat = await firstOwner.start();
      const keptChat = await firstOwner.start();
      mockNow(START);
      const { instanceId: firstInstance, primaryWindowId } = activeWindow(
        await fixtures.open(expiredChat),
      );
      expect(activeInstance(await fixtures.open(keptChat))).toBe(firstInstance);

      const secondOwner = await fixtures.fixture(fixtures.profileProvider());
      const liveChatA = await secondOwner.start();
      const liveChatB = await secondOwner.start();
      mockNow(START + 1);
      const openedLiveA = await fixtures.open(liveChatA);
      const secondInstance = activeInstance(openedLiveA);
      const openedLiveB = await fixtures.open(liveChatB);
      expect(activeInstance(openedLiveB)).toBe(secondInstance);
      if (openedLiveA.status !== "active" || openedLiveB.status !== "active") {
        throw new Error("Expected active Browser windows");
      }
      const liveWindowB = openedLiveB.window.primaryWindowId;

      const thirdRunner = recordBrowserInvalidations(() => {
        return thirdRunner.batches.length === 1
          ? new HttpResponse(null, { status: 409 })
          : HttpResponse.json({ unresolvedRunIds: [] });
      });
      const thirdOwner = await fixtures.fixture(fixtures.profileProvider(), {
        browserInvalidationReply: thirdRunner.browserInvalidationReply,
      });
      const thirdChat = await thirdOwner.start();
      mockNow(START + 2);
      const thirdInstance = activeInstance(await fixtures.open(thirdChat));

      async function viewAs(
        owner: typeof firstOwner,
        chat: typeof expiredChat,
      ) {
        createRouteMocks(context).clerk.session(
          owner.featureActor.userId,
          owner.featureActor.orgId,
        );
        return await fixtures.view(chat);
      }

      async function renewAs(
        owner: typeof firstOwner,
        chat: typeof expiredChat,
      ) {
        createRouteMocks(context).clerk.session(
          owner.featureActor.userId,
          owner.featureActor.orgId,
        );
        return await fixtures.renew(chat);
      }

      const secondSessionId = [...secondOwner.provider.sessionIds][0];
      if (!secondSessionId) {
        throw new Error("Expected second Browser provider session");
      }

      // Sweep 1: 2 concurrent live probes, 15s budget defers thirdInstance,
      // and a shared 15s timeout on firstInstance preserves both of its windows.
      const firstWithheld = createDeferredPromise<void>(context.signal);
      const secondStarted = createDeferredPromise<void>(context.signal);
      const releaseSecond = createDeferredPromise<void>(context.signal);
      const secondClosed = createDeferredPromise<void>(context.signal);
      let latestDeadline: AbortController | undefined;
      let firstWindowDeadline: AbortController | undefined;
      let firstWithheldCount = 0;
      firstOwner.provider.native.windowReply = "withhold";
      firstOwner.provider.native.onWithheldReply = () => {
        firstWindowDeadline = latestDeadline;
        firstWithheldCount += 1;
        if (firstWithheldCount === 2) {
          firstWithheld.resolve();
        }
      };
      let secondStartedOnce = false;
      secondOwner.provider.native.beforeNativeWindowReply = async () => {
        if (!secondStartedOnce) {
          secondStartedOnce = true;
          secondStarted.resolve();
        }
        await releaseSecond.promise;
      };
      secondOwner.provider.native.onSocketClose = () => {
        secondClosed.resolve();
      };
      server.use(
        http.get(`${PROVIDER_URL}/browsers/${secondSessionId}`, async () => {
          await firstWithheld.promise;
        }),
      );

      const firstSweep = await withNowScopeForTest(
        async () => {
          const pending = accept(
            cron.reconcile({
              headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
            }),
            [200],
          );
          await joinAll([firstWithheld.promise, secondStarted.promise]);
          expect(
            thirdOwner.provider.native.commands.filter((command) => {
              return command.method === "Browser.getWindowBounds";
            }),
          ).toHaveLength(0);

          mockNow(START + 1000 + 15_000);
          releaseSecond.resolve();
          await secondClosed.promise;

          if (!firstWindowDeadline) {
            throw new Error("Expected first Browser window deadline");
          }
          firstWindowDeadline.abort(
            new DOMException("Provider timed out", "TimeoutError"),
          );
          return await pending;
        },
        {
          value: START + 1000,
          startDeadline(milliseconds) {
            expect(milliseconds).toBe(15_000);
            const controller = new AbortController();
            latestDeadline = controller;
            return controller.signal;
          },
        },
      );

      expect(firstSweep.body).toMatchObject({
        checked: 4,
        stopped: 0,
        errors: 2,
      });
      expect(
        thirdOwner.provider.native.commands.filter((command) => {
          return command.method === "Browser.getWindowBounds";
        }),
      ).toHaveLength(0);
      expect(activeInstance(await viewAs(firstOwner, expiredChat))).toBe(
        firstInstance,
      );
      expect(activeInstance(await viewAs(firstOwner, keptChat))).toBe(
        firstInstance,
      );
      expect(activeInstance(await viewAs(secondOwner, liveChatA))).toBe(
        secondInstance,
      );
      expect(activeInstance(await viewAs(secondOwner, liveChatB))).toBe(
        secondInstance,
      );
      expect(activeInstance(await viewAs(thirdOwner, thirdChat))).toBe(
        thirdInstance,
      );

      // Sweep 2: deferred thirdInstance is checked and timed-out firstInstance recovers.
      firstOwner.provider.native.windowReply = "reply";
      firstOwner.provider.native.onWithheldReply = undefined;
      secondOwner.provider.native.beforeNativeWindowReply = undefined;
      secondOwner.provider.native.onSocketClose = undefined;
      mockNow(START + MINUTE);

      const secondSweep = await accept(
        cron.reconcile({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      expect(secondSweep.body).toMatchObject({
        checked: 5,
        stopped: 0,
        errors: 0,
      });
      expect(
        thirdOwner.provider.native.commands.filter((command) => {
          return command.method === "Browser.getWindowBounds";
        }),
      ).toHaveLength(1);

      // Sweep 3: due retirement invalidates only the expired chat before closing
      // its native window, isolated from a partial abnormal socket close (1011)
      // on secondInstance's shared CDP health connection.
      mockNow(START + 9 * MINUTE);
      expect(activeInstance(await renewAs(firstOwner, keptChat))).toBe(
        firstInstance,
      );
      expect(activeInstance(await renewAs(secondOwner, liveChatA))).toBe(
        secondInstance,
      );
      expect(activeInstance(await renewAs(secondOwner, liveChatB))).toBe(
        secondInstance,
      );
      expect(activeInstance(await renewAs(thirdOwner, thirdChat))).toBe(
        thirdInstance,
      );

      const invalidationsBeforeClose: (typeof batches)[] = [];
      firstOwner.provider.native.beforeCloseWindowReply = () => {
        invalidationsBeforeClose.push([...batches]);
      };

      let liveSocket: Pick<WebSocket, "close"> | undefined;
      const liveSocketClosed = new AbortController();
      const liveAReplied = createDeferredPromise<void>(context.signal);
      const liveBWaiting = createDeferredPromise<void>(context.signal);
      const holdLiveB = createDeferredPromise<void>(
        AbortSignal.any([context.signal, liveSocketClosed.signal]),
      );
      secondOwner.provider.native.onSocketConnection = (socket) => {
        liveSocket = socket;
      };
      secondOwner.provider.native.beforeNativeWindowReply = async (
        windowId,
      ) => {
        if (windowId === liveWindowB) {
          liveBWaiting.resolve();
          await holdLiveB.promise;
        }
      };
      secondOwner.provider.native.afterWindowBoundsReply = () => {
        secondOwner.provider.native.afterWindowBoundsReply = undefined;
        liveAReplied.resolve();
      };
      secondOwner.provider.native.onSocketClose = () => {
        if (!liveSocketClosed.signal.aborted) {
          liveSocketClosed.abort(
            new DOMException("Live CDP socket closed", "AbortError"),
          );
        }
      };

      mockNow(START + 11 * MINUTE);
      const partialCloseSweep = await (async () => {
        const pending = accept(
          cron.reconcile({
            headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
          }),
          [200],
        );
        await joinAll([liveAReplied.promise, liveBWaiting.promise]);
        liveSocket?.close(1011);
        return await pending;
      })();

      expect(partialCloseSweep.body).toMatchObject({
        checked: 5,
        stopped: 0,
        errors: 1,
      });
      const expiredNotice = {
        runIds: [expiredChat.runId],
        instanceId: firstInstance,
        primaryWindowId,
      };
      expect(invalidationsBeforeClose).toStrictEqual([[expiredNotice]]);
      expect(batches).toStrictEqual([expiredNotice]);
      expect(invalidations()).toStrictEqual([]);
      expect((await viewAs(firstOwner, expiredChat)).status).toBe("suspended");
      expect(activeInstance(await viewAs(firstOwner, keptChat))).toBe(
        firstInstance,
      );
      expect(activeInstance(await viewAs(secondOwner, liveChatA))).toBe(
        secondInstance,
      );
      expect(activeInstance(await viewAs(secondOwner, liveChatB))).toBe(
        secondInstance,
      );
      expect(activeInstance(await viewAs(thirdOwner, thirdChat))).toBe(
        thirdInstance,
      );

      // Sweep 4: secondInstance recovers cleanly on the next sweep.
      firstOwner.provider.native.beforeCloseWindowReply = undefined;
      secondOwner.provider.native.onSocketConnection = undefined;
      secondOwner.provider.native.beforeNativeWindowReply = undefined;
      secondOwner.provider.native.afterWindowBoundsReply = undefined;
      secondOwner.provider.native.onSocketClose = undefined;
      mockNow(START + 12 * MINUTE);

      const recoverySweep = await accept(
        cron.reconcile({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      expect(recoverySweep.body).toMatchObject({
        checked: 4,
        stopped: 0,
        errors: 0,
      });
      expect(activeInstance(await viewAs(firstOwner, keptChat))).toBe(
        firstInstance,
      );
      expect(activeInstance(await viewAs(secondOwner, liveChatA))).toBe(
        secondInstance,
      );
      expect(activeInstance(await viewAs(secondOwner, liveChatB))).toBe(
        secondInstance,
      );
      expect(activeInstance(await viewAs(thirdOwner, thirdChat))).toBe(
        thirdInstance,
      );

      // Sweep 5: a failed provider-gone notice is counted even when the
      // subsequent stop successfully notifies the same instance.
      for (const id of thirdOwner.provider.sessionIds) {
        thirdOwner.provider.sessionIds.delete(id);
        thirdOwner.provider.stoppedSessionIds.add(id);
      }
      thirdOwner.provider.native.targets.clear();
      const gone = await accept(
        cron.reconcile({
          headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
        }),
        [200],
      );
      expect(gone.body).toMatchObject({ errors: 1, stopped: 1 });
      const notice = { runIds: [thirdChat.runId], instanceId: thirdInstance };
      expect(thirdRunner.batches).toStrictEqual([notice, notice]);
      expect(invalidations()).toStrictEqual([]);
      expect((await viewAs(thirdOwner, thirdChat)).status).toBe("suspended");
    },
  );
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
    const paid = await runs.grantProEntitlement(purchased.admin, {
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
    server.use(
      http.get(
        ({ request }) => {
          const query = new URL(request.url).searchParams;
          const type = query.get("type");
          return (
            request.url.startsWith("https://api.stripe.com/v1/events?") &&
            query.get("delivery_success") === "false" &&
            (type === "checkout.session.completed" ||
              type === "checkout.session.async_payment_succeeded" ||
              type === "invoice.paid")
          );
        },
        () => {
          return HttpResponse.json({ data: [], has_more: false });
        },
      ),
      http.get(
        ({ request }) => {
          const query = new URL(request.url).searchParams;
          return (
            request.url.startsWith("https://api.stripe.com/v1/invoices?") &&
            query.get("subscription") === paid.subscriptionId &&
            query.get("status") === "paid"
          );
        },
        () => {
          return HttpResponse.json({
            data: [{ ...paid.invoice, status: "paid" }],
            has_more: false,
          });
        },
      ),
    );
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
      async function sendManualMessage() {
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
      }
      await sendManualMessage();
      const activityRun = await runs.nextReceivedExecution(group);
      const telemetryApi = setupApp({
        context,
        routes: webhooksAgentHealthUsageRoutes,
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

      expect((await runs.readBillingStatus(actor)).credits).toBeLessThanOrEqual(
        0,
      );

      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
      async function dispatch() {
        return (await accept(cron.dispatch({ headers: cronHeaders }), [200]))
          .body;
      }
      async function takeProactiveRun() {
        await runs.registerDirectRunner(group);
        await accept(
          setupApp({ context, routes: cronCleanupSandboxesRoutes })(
            cronCleanupSandboxesContract,
          ).cleanup({ headers: cronHeaders }),
          [200],
        );
        return runs.nextReceivedExecution(group);
      }

      mockNow(Date.parse("2020-01-01T07:00:00Z"));
      expect((await dispatch()).enqueued).toBeGreaterThanOrEqual(1);
      const claimed = await takeProactiveRun();

      // Neither the personal subscription nor the built-in brief is an Auto request.
      expect(estimatePrompts).toStrictEqual([]);
      const queue = await runs.readRunQueue(actor);
      expect(queue.body.runningTasks).toStrictEqual([]);
      expect(queue.body.concurrency).toMatchObject({
        active: 0,
        available: queue.body.concurrency.limit,
        memberUsage: [],
      });

      // The Runner and the billing claims must agree on the proactive preset.
      expect(claimed.piModelConfig).toMatchObject({
        provider: "openrouter",
        model: "@preset/okou-proactive",
      });
      const claims = sandboxBillingClaimsSchema.parse(
        decodeSandboxClaims(claimed.sandboxToken),
      );
      expect(claims.modelBillable).toBeTruthy();
      expect(claims.modelUsageProvider).toBe("@preset/okou-proactive");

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
      async function completeProactiveRun(run: typeof claimed) {
        await callbacks.requestAgentComplete(
          { runId: run.runId, exitCode: 0, completion: {} },
          { authorization: `Bearer ${run.sandboxToken}` },
          [200],
        );
      }
      await completeProactiveRun(claimed);

      expect((await runs.readBillingStatus(actor)).credits).toBe(
        balanceBeforeProactive,
      );

      // At zero credits, platform-paid Suggestions still follow the owner's activity.
      await accept(
        setupApp({ context, routes: proactiveSuggestionsRoutes })(
          proactiveSuggestionsContract,
        ).update({ headers, body: { enabled: true } }),
        [200],
      );
      mockNow(Date.parse("2020-01-01T08:00:00Z"));
      await expect(dispatch()).resolves.toMatchObject({ enqueued: 1 });
      const first = await takeProactiveRun();
      expect(first.prompt).toContain(
        "Discovery window (UTC): from 2019-12-31T08:00:00.000Z inclusive to 2020-01-01T08:00:00.000Z exclusive",
      );
      await completeProactiveRun(first);

      // The last manual message was at midnight. A background run must not restore hourly checks.
      mockNow(Date.parse("2020-01-01T11:00:00Z"));
      await expect(dispatch()).resolves.toMatchObject({
        enqueued: 0,
        inactive: 1,
      });
      mockNow(Date.parse("2020-01-01T12:00:00Z"));
      await expect(dispatch()).resolves.toMatchObject({ enqueued: 1 });
      const next = await takeProactiveRun();
      expect(next.prompt).toContain(
        "Discovery window (UTC): from 2020-01-01T07:45:00.000Z inclusive to 2020-01-01T12:00:00.000Z exclusive",
      );
      await completeProactiveRun(next);
      expect((await runs.readBillingStatus(actor)).credits).toBe(
        balanceBeforeProactive,
      );

      // A manual message restores hourly checks at the next slot.
      mockNow(Date.parse("2020-01-01T12:05:00Z"));
      await sendManualMessage();
      mockNow(Date.parse("2020-01-01T13:00:00Z"));
      await expect(dispatch()).resolves.toMatchObject({ enqueued: 1 });
    },
  );
});

describe("Morning Brief dispatch", () => {
  const context = testContext();
  const callbacks = createChatCallbacksApi(context);
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });
  const { deliverOrganizationCreated, morningBrief } =
    createMorningBriefFixture(context);
  async function startMorningBriefWorkspace() {
    mockNow(Date.parse("2020-01-01T06:00:00Z"));
    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const chats = createChatFilesBddApi(context);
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
      const drafts = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadDraftContract,
      );
      await accept(
        drafts.saveComposer({
          headers,
          params: { id: added.id },
          body: {
            draftUserMessage: {
              version: 1,
              parts: [{ type: "text", text: "Continue writing" }],
            },
          },
        }),
        [204],
      );
      await chats.renameThread(actor, added.id, "Updated");
      await chats.requestSetThreadArchived(actor, added.id, true, [204]);
      clearMockNow();
      mockNow(now() + 8 * 24 * 60 * 60 * 1000);
      const result = await compact();
      expect(result.scopes).toBe(1);
      expect(result.eventsPruned).toBeGreaterThan(0);
      const archive = await chats.getThreadSnapshot(actor);
      if (archive.latestSeqId === null) {
        throw new Error("Expected a compacted sidebar");
      }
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
          hasDraft: true,
          renamedAt: expect.stringMatching(/\.\d{3}Z$/u),
          sortAt: expect.stringMatching(/\.\d{3}Z$/u),
          computerUseHostId: null,
          cloudBrowserEnabled: true,
        }),
      );
      await chats.requestThreadEvents(
        actor,
        { sinceSeqId: hiddenCreated.seqId },
        [410],
      );
      await chats.requestThreadEvents(
        actor,
        { sinceSeqId: archive.latestSeqId },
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

      const brief = await runs.nextReceivedExecution(group);
      expect(brief.runId).not.toBe(visible.runId);
      expect(visible.sessionOutputPublisher?.channel).toBe(
        `run-output:${actor.userId}:${actor.orgId}:${visible.runId}`,
      );
      expect(visible.sessionOutputPublisher?.threadId).toBe(visibleThreadId);
      expect(brief.featureFlags?.skipSuggestionHints).toBeTruthy();
      expect(brief.featureFlags?.skipSessionOutput).toBeTruthy();
      expect(brief.sessionOutputPublisher).toBeUndefined();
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
      const events = setupApp({ context, routes: webhooksAgentEventsRoutes })(
        webhookEventsContract,
      );
      const complete = setupApp({
        context,
        routes: webhooksAgentCompleteRoutes,
      })(webhookCompleteContract);
      callbacks.enableVapid();
      await callbacks.registerPushSubscription(actor);
      const visibleText = "Visible status ready";
      const briefText = "Daily briefing ready";
      const completionInputs: string[] = [];
      callbacks.mockOpenRouterCompletions((request) => {
        for (const { content } of request.messages) {
          completionInputs.push(content);
        }
        // The queued prompt also requests a structured run estimate.
        return request.response_format
          ? JSON.stringify({ kind: "none" })
          : "Status ready";
      });
      for (const [run, text] of [
        [visible, visibleText],
        [brief, briefText],
      ] as const) {
        const { runId, sandboxToken } = run;
        const auth = { authorization: `Bearer ${sandboxToken}` };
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
              lastEventSequence: 1,
              completion: {},
            },
          }),
          [200],
        );
      }
      expect(completionInputs).toContainEqual(
        expect.stringContaining(visibleText),
      );
      expect(completionInputs).not.toContainEqual(
        expect.stringContaining(briefText),
      );
      expect(
        context.mocks.webpush.sendNotification,
      ).toHaveBeenCalledExactlyOnceWith(
        expect.any(Object),
        expect.stringContaining(`/chats/${visibleThreadId}`),
        expect.any(Object),
      );
      const history = await chats.listThreadEvents(actor, hidden.chatThreadId);
      expect(history.events).toContainEqual(
        expect.objectContaining({ runId: brief.runId, content: briefText }),
      );
      const topics = context.mocks.ably.publish.mock.calls.map(([topic]) => {
        return topic;
      });
      expect(topics).toContain(`chatThreadMessageCreated:${visibleThreadId}`);
      expect(topics).toContain(`chatThreadUsageChanged:${visibleThreadId}`);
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
    "shows only the marked Learning note to the opted-in member",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
        return (
          await accept(
            app(cronProactiveContract).dispatch({ headers: cronHeaders }),
            [200],
          )
        ).body;
      }
      async function readNote() {
        return (await accept(app(feedContract).reflection({ headers }), [200]))
          .body;
      }

      mockNow(Date.UTC(2025, 0, 1, 1, 59, 55));
      await bdd.bootstrapLimitedFreeOnboarding(actor, { timezone: "UTC" });
      await enable(owner);

      mockNow(Date.UTC(2025, 0, 1, 2, 29, 50));
      const group = await runs.configureRunnerGroup({ maxConcurrent: 3 });

      function takeRun(threadId: string) {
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
      // Learning runs in the first half hour after 02:00 local time.
      mockNow(Date.UTC(2025, 0, 1, 2, 30));
      await dispatch();
      // Release this member's slot to pick up their queued work.
      await callbacks.requestAgentComplete(
        { runId: activity.runId, exitCode: 0, completion: {} },
        { authorization: `Bearer ${activity.sandboxToken}` },
        [200],
      );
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
      const run = await takeRun(learning.chatThreadId);
      expect(run.piModelConfig?.model).toBe("@preset/okou-proactive");
      const content =
        "You often ask who will read a report before choosing the format. I'll start there next time.";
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
      await dispatch();
      await expect(readNote()).resolves.toMatchObject({ content });

      // Let the first Suggestions slot pass for every owner minute. Its outstanding
      // occurrence leaves only Learning eligible on the following local dates.
      mockNow(Date.UTC(2025, 0, 1, 2, 59, 55));
      await dispatch();
      for (const day of [2, 3]) {
        mockNow(Date.UTC(2025, 0, day, 2, 30));
        await expect(dispatch()).resolves.toMatchObject({
          enqueued: 0,
          inactive: 1,
        });
      }
      mockNow(Date.UTC(2025, 0, 4, 2, 30));
      await expect(dispatch()).resolves.toMatchObject({ enqueued: 1 });
      await expect(readNote()).resolves.toMatchObject({ content });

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
    expect(warning?.innerVoice).toBeTruthy();
    expect(warning?.prompt).toContain("Okou Inner Voice.");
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
