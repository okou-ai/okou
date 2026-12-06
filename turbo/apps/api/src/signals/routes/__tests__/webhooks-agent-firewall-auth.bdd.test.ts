import { randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  builtinConnectorAutomaticContract,
  builtinConnectorOauthDeviceAuthSessionContract,
  builtinConnectorOauthStartContract,
} from "@okouai/api-contracts/contracts/connectors";
import { builtinConnectorsSlugCallbackContract } from "@okouai/api-contracts/contracts/connectors-slug-callback";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { logsByIdContract } from "@okouai/api-contracts/contracts/logs";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { runsCancelContract } from "@okouai/api-contracts/contracts/run-routes";
import { runnerDispatchEnvelopeSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  runnersHeartbeatContract,
  type ExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import {
  runWebhookContract,
  webhookClerkContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv, optionalEnv } from "../../../lib/env";
import { mockNow, now, nowDate, withMockNowForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { chatEventsRoutes } from "../chat-events";
import { connectorAccountRoutes } from "../connector-accounts";
import { builtinConnectorsRoutes } from "../connectors";
import { builtinConnectorsAutomaticRoutes } from "../connectors-automatic";
import { builtinConnectorsOauthDeviceAuthRoutes } from "../connectors-oauth-device-auth";
import { builtinConnectorsSlugCallbackRoutes } from "../connectors-slug-callback";
import { featureSwitchesRoutes } from "../feature-switches";
import { logsRoutes } from "../logs";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { runnersRoutes } from "../runners";
import { runsCancelRoutes } from "../runs-cancel";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksAgentFirewallAuthRoutes } from "../webhooks-agent-firewall-auth";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { webhooksStripeRoutes } from "../webhooks-stripe";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  makeCodexAuthJson,
  mockCodexDeviceAuthProvider,
  mockClaudeCodeTokenEndpoint,
} from "./helpers/api-bdd-auth-device";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import {
  createConnectorBddApi,
  mockAutomaticMcpOAuthProvider,
  mockTestOAuthAuthCodeProvider,
  mockTestOAuthDeviceConnectorProvider,
} from "./helpers/api-bdd-connectors";
import {
  basicTemplate,
  createFirewallApi,
  secretTemplate,
  varTemplate,
} from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { mockClerkUsers } from "./helpers/clerk-users";
import { createPublicFirewallConnections } from "./helpers/public-firewall-connections";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chatCallbacks = createChatCallbacksApi(context);
const webhooks = createWebhookCallbackApi(context);
const routeMocks = createRouteMocks(context);

const SESSION_HEADERS = Object.freeze({
  authorization: "Bearer clerk-session",
});
const CLAUDE_MODEL = "claude-fable-5-1";
const TEST_OAUTH_TOKEN_URL =
  "http://localhost:3000/api/test/oauth-provider/token";
const AUTOMATIC_MCP_ENDPOINT = "https://automatic-mcp.example.test/server";
const TEST_OAUTH_TARGET = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "test-oauth" as const,
});
const TEST_OAUTH_DEVICE_TARGET = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "test-oauth-device" as const,
});
const AUTOMATIC_MCP_TARGET = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "automatic-mcp-oauth" as const,
});

const app = setupApp({
  context,
  baseUrl: "https://api.okou.ai",
  routes: [
    ...builtinConnectorsRoutes,
    ...builtinConnectorsAutomaticRoutes,
    ...builtinConnectorsOauthDeviceAuthRoutes,
    ...builtinConnectorsSlugCallbackRoutes,
    ...chatEventsRoutes,
    ...connectorAccountRoutes,
    ...featureSwitchesRoutes,
    ...meModelProvidersUpsertRoutes,
    ...runnersRoutes,
    ...logsRoutes,
    ...runsCancelRoutes,
    ...webhooksAgentCompleteRoutes,
    ...webhooksAgentFirewallAuthRoutes,
    ...webhooksClerkRoutes,
    ...webhooksStripeRoutes,
  ],
});

const automaticApi = app(builtinConnectorAutomaticContract);
const chatEventsApi = app(chatEventsContract);
const connectorAccountsApi = app(connectorAccountsContract);
const deviceAuthApi = app(builtinConnectorOauthDeviceAuthSessionContract);
const featureSwitchesApi = app(featureSwitchesContract);
const oauthCallbackApi = app(builtinConnectorsSlugCallbackContract);
const oauthStartApi = app(builtinConnectorOauthStartContract);
const personalModelProvidersApi = app(personalModelProvidersMainContract);
const runnersHeartbeatApi = app(runnersHeartbeatContract);
const logsByIdApi = app(logsByIdContract);
const runsCancelApi = app(runsCancelContract);
const agentCompleteApi = app(webhookCompleteContract);
const firewallAuthApi = app(runWebhookContract);
const clerkWebhookApi = app(webhookClerkContract);

function bearerHeaders(token: string) {
  return { authorization: `Bearer ${token}` };
}

function signIn(actor: ApiTestUser) {
  routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  const emailId = `email_${actor.userId}`;
  mockClerkUsers(context, [
    {
      id: actor.userId,
      emailAddresses: [{ id: emailId, emailAddress: actor.email }],
      primaryEmailAddressId: emailId,
      firstName: "BDD",
      lastName: "Firewall",
    },
  ]);
  const memberships = actor.orgId
    ? [
        {
          id: `membership-${actor.userId}-${actor.orgId}`,
          createdAt: Date.parse("2020-01-01T00:00:00.000Z"),
          role: actor.orgRole ?? "org:admin",
          organization: { id: actor.orgId },
          publicUserData: { userId: actor.userId },
        },
      ]
    : [];
  context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
    data: memberships,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    { data: memberships },
  );
  return SESSION_HEADERS;
}

function testOAuthFirewallBody(sourceId: string, forceRefresh?: boolean) {
  return {
    authHeaders: {
      Authorization: `Bearer ${secretTemplate("TEST_OAUTH_TOKEN")}`,
    },
    secretConnectorMap: {
      TEST_OAUTH_TOKEN: "test-oauth",
    },
    secretConnectorMetadataMap: {
      TEST_OAUTH_TOKEN: {
        sourceType: "connector" as const,
        sourceId,
      },
    },
    ...(forceRefresh === undefined ? {} : { forceRefresh }),
  };
}

function testOAuthDeviceFirewallBody(sourceId: string) {
  return {
    authHeaders: {
      Authorization: `Bearer ${secretTemplate("TEST_OAUTH_DEVICE_TOKEN")}`,
    },
    secretConnectorMap: {
      TEST_OAUTH_DEVICE_TOKEN: "test-oauth-device",
    },
    secretConnectorMetadataMap: {
      TEST_OAUTH_DEVICE_TOKEN: {
        sourceType: "connector" as const,
        sourceId,
      },
    },
  };
}

interface TrackedRun {
  readonly runId: string;
  readonly sandboxToken: string;
  done: boolean;
}

function createFirewallRunHarness(
  options: {
    readonly proTier?: boolean;
    /** Pro period end relative to now; defaults to 30 days ahead. */
    readonly proPeriodEndOffsetMs?: number;
  } = {},
) {
  const actor = bdd.user({ orgRole: "org:admin" });
  if (!actor.orgId) {
    throw new Error("Expected a workspace actor with an orgId");
  }
  const orgId: string = actor.orgId;
  // #52077: the workspace owns its Stripe customer from creation.
  const proSubscription = {
    customerId: apiTestStripeCustomerId(orgId),
    subscriptionId: generatedStripeSubscriptionId(),
  };
  const group = `vm0/fw-${randomUUID().slice(0, 8)}`;
  const runnerId = randomUUID();
  const hostname = `runner-${runnerId}.okou.app`;
  const acceptedOrder: string[] = [];
  const acceptedByRunId = new Map<string, ExecutionContext>();
  const trackedRuns: TrackedRun[] = [];
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const kmsKey = env("SECRETS_KMS_KEY_ID");

  mockEnv("APP_URL", "https://app.okou.ai");
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
  chatCallbacks.acceptChatObjectStorage();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  chatCallbacks.disableVapid();
  mockClaudeCodeTokenEndpoint();

  server.use(
    http.post(
      `https://${hostname}/runners/${runnerId}/control/runs/:runId/dispatch`,
      async ({ request, params }) => {
        const encoding = request.headers.get("content-encoding");
        const rawBytes = Buffer.from(await request.arrayBuffer());
        const text =
          encoding === "gzip"
            ? gunzipSync(rawBytes).toString("utf8")
            : rawBytes.toString("utf8");
        const envelope = runnerDispatchEnvelopeSchema.parse(JSON.parse(text));
        if (
          envelope.runnerId !== runnerId ||
          envelope.executionContext.runId !== params.runId
        ) {
          throw new Error("Unexpected direct Runner dispatch identity");
        }
        acceptedByRunId.set(
          envelope.executionContext.runId,
          envelope.executionContext,
        );
        acceptedOrder.push(envelope.executionContext.runId);
        return HttpResponse.json({
          runnerId,
          heartbeatGeneration: 1,
          runId: envelope.executionContext.runId,
          disposition: "accepted",
        });
      },
    ),
  );

  let lastClockMs = now();

  onTestFinished(async () => {
    const previousGroup = optionalEnv("RUNNER_DEFAULT_GROUP");
    mockEnv("R2_USER_STORAGES_BUCKET_NAME", bucket);
    mockEnv("SECRETS_KMS_KEY_ID", kmsKey);
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
    context.mocks.ably.publish.mockResolvedValue(undefined);
    const cleaned = await withMockNowForTest(lastClockMs, async () => {
      return await settleIncludingAbort(async () => {
        await flushWaitUntilForTest();
        const active = trackedRuns.filter((entry) => {
          return !entry.done;
        });
        if (active.length > 0) {
          signIn(actor);
          for (const entry of active) {
            const current = await accept(
              logsByIdApi.getById({
                headers: SESSION_HEADERS,
                params: { id: entry.runId },
              }),
              [200],
            );
            if (
              ["queued", "pending", "running"].includes(current.body.status)
            ) {
              await accept(
                runsCancelApi.cancel({
                  headers: SESSION_HEADERS,
                  params: { id: entry.runId },
                }),
                [200],
              );
            }
            if (
              !["completed", "failed", "timeout"].includes(current.body.status)
            ) {
              await accept(
                agentCompleteApi.complete({
                  headers: bearerHeaders(entry.sandboxToken),
                  body: {
                    runId: entry.runId,
                    exitCode: 137,
                    error: "Run cancelled by test cleanup",
                  },
                }),
                [200],
              );
            }
            entry.done = true;
          }
        }
        await flushWaitUntilForTest();
      });
    });
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", previousGroup);
    if (!cleaned.ok) {
      throw cleaned.error;
    }
  });

  async function registerRunner(): Promise<void> {
    lastClockMs = now();
    await accept(
      runnersHeartbeatApi.heartbeat({
        headers: {
          authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
        },
        body: {
          runnerId,
          runnerHostname: hostname,
          group,
          snapshotGeneration: 1,
          snapshotSequence: 1,
          totalVcpu: 16,
          totalMemoryMb: 32_768,
          maxConcurrent: 4,
          allocatedVcpu: 0,
          allocatedMemoryMb: 0,
          runningCount: 0,
          admittableProfiles: ["vm0/default"],
          heldSandboxStates: [],
          heldHomeStates: [],
          activeReuseProducers: [],
          mode: "running",
          ingressServiceActive: true,
        },
      }),
      [200],
    );
  }

  async function provisionMember(): Promise<void> {
    webhooks.configureClerkWebhookSecret();
    webhooks.verifyNextClerkWebhook({
      type: "organization.created",
      data: { id: orgId, created_by: actor.userId, created_at: now() },
    });
    await accept(clerkWebhookApi.post({ body: "{}", extraHeaders: {} }), [200]);
    await flushWaitUntilForTest();

    const tasks: Promise<unknown>[] = [
      accept(
        featureSwitchesApi.update({
          headers: signIn(actor),
          body: {
            switches: { [FeatureSwitchKey.TestOauthConnector]: true },
          },
        }),
        [200],
      ),
      accept(
        personalModelProvidersApi.upsert({
          headers: signIn(actor),
          body: {
            type: "claude-code-oauth-token",
            secret: `claude-token-${randomUUID()}`,
          },
        }),
        [201],
      ),
    ];
    if (options.proTier) {
      const periodEnd = nowDate();
      periodEnd.setTime(
        now() + (options.proPeriodEndOffsetMs ?? 30 * 24 * 60 * 60 * 1000),
      );
      tasks.push(
        postSubscriptionInvoicePaid(context.signal, {
          orgId,
          userId: actor.userId,
          tier: "pro",
          customerId: proSubscription.customerId,
          subscriptionId: proSubscription.subscriptionId,
          currentPeriodEnd: periodEnd,
        }),
      );
    }
    await Promise.all(tasks);
  }

  async function connectTestOAuth(args: {
    readonly accessToken: string;
    readonly refreshToken: string;
    readonly expiresIn: number;
    readonly scope?: string;
    /** Reconnects this connection instead of adding an account. */
    readonly reconnect?: string;
    readonly providerUserId?: string;
  }): Promise<string> {
    mockTestOAuthAuthCodeProvider({
      accessToken: args.accessToken,
      refreshToken: args.refreshToken,
      expiresIn: args.expiresIn,
      scope: args.scope ?? "read",
      userId:
        args.providerUserId ?? `test-oauth-user-${randomUUID().slice(0, 8)}`,
      username: "bdd-test-oauth",
      email: "bdd-test-oauth@example.test",
    });
    const started = await accept(
      oauthStartApi.start({
        headers: signIn(actor),
        params: { connectorSlug: "test-oauth" },
        body: {
          authMethod: "oauth",
          account: args.reconnect
            ? { intent: "reconnect", connectionId: args.reconnect }
            : { intent: "add" },
        },
      }),
      [200],
    );
    const state = new URL(started.body.authorizationUrl).searchParams.get(
      "state",
    );
    if (!state) {
      throw new Error("Expected state from test-oauth OAuth start");
    }
    const callback = await accept(
      oauthCallbackApi.callback({
        params: { connectorSlug: "test-oauth" },
        query: {
          code: `code-${randomUUID()}`,
          state,
          responseMode: "json",
        },
      }),
      [200],
    );
    if (callback.body.status !== "success") {
      throw new Error("Expected test-oauth callback to succeed");
    }
    const listed = await accept(
      connectorAccountsApi.connections({
        headers: signIn(actor),
        query: TEST_OAUTH_TARGET,
      }),
      [200],
    );
    const conn = listed.body.connections[0];
    if (!conn) {
      throw new Error("Expected connected test-oauth account");
    }
    return conn.id;
  }

  async function connectAutomaticMcp(issuer: string): Promise<string> {
    const started = await accept(
      automaticApi.start({
        headers: signIn(actor),
        params: { connectorSlug: "automatic-mcp-oauth" },
        body: { authMethod: "smart-connect", account: { intent: "add" } },
      }),
      [200],
    );
    if (started.body.result !== "authorization") {
      throw new Error("Expected authorization handoff for automatic-mcp-oauth");
    }
    const state = new URL(started.body.authorizationUrl).searchParams.get(
      "state",
    );
    if (!state) {
      throw new Error("Expected state from automatic-mcp-oauth start");
    }
    const completed = await accept(
      automaticApi.callback({
        query: {
          code: `auto-code-${randomUUID()}`,
          state,
          iss: issuer,
          responseMode: "json",
        },
      }),
      [200],
    );
    if (completed.body.status !== "success") {
      throw new Error(
        `Expected automatic-mcp-oauth callback to succeed, got ${JSON.stringify(completed.body)}`,
      );
    }
    const listed = await accept(
      connectorAccountsApi.connections({
        headers: signIn(actor),
        query: AUTOMATIC_MCP_TARGET,
      }),
      [200],
    );
    const conn = listed.body.connections[0];
    if (!conn) {
      throw new Error("Expected connected automatic-mcp-oauth account");
    }
    return conn.id;
  }

  async function connectTestOAuthDevice(args: {
    readonly accessToken: string;
    /** Omitted when the provider issues a token without an expiry. */
    readonly expiresIn?: number;
  }): Promise<string> {
    mockTestOAuthDeviceConnectorProvider();
    server.use(
      http.post(TEST_OAUTH_TOKEN_URL, async ({ request }) => {
        const body = new URLSearchParams(await request.text());
        if (
          body.get("grant_type") !==
          "urn:ietf:params:oauth:grant-type:device_code"
        ) {
          throw new Error(
            "Expected device_code grant during test-oauth-device",
          );
        }
        return HttpResponse.json({
          access_token: args.accessToken,
          ...(args.expiresIn === undefined
            ? {}
            : { expires_in: args.expiresIn }),
          token_type: "Bearer",
          scope: "read",
        });
      }),
    );
    const started = await accept(
      deviceAuthApi.create({
        headers: signIn(actor),
        params: { connectorSlug: "test-oauth-device" },
        body: { authMethod: "oauth", account: { intent: "add" } },
      }),
      [200],
    );
    const polled = await accept(
      deviceAuthApi.poll({
        headers: signIn(actor),
        params: {
          connectorSlug: "test-oauth-device",
          sessionId: started.body.sessionId,
        },
        body: { sessionToken: started.body.sessionToken },
      }),
      [200],
    );
    if (polled.body.status !== "complete") {
      throw new Error("Expected test-oauth-device poll to complete");
    }
    return polled.body.connectionId;
  }

  async function launchRun(prompt: string, model: string = CLAUDE_MODEL) {
    lastClockMs = now();
    const before = acceptedOrder.length;
    await accept(
      chatEventsApi.send({
        headers: signIn(actor),
        body: {
          prompt,
          model,
          hasTextContent: true,
          clientEventId: randomUUID(),
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: prompt }],
          },
        },
      }),
      [201],
    );
    await flushWaitUntilForTest();
    const runId = acceptedOrder[before];
    if (!runId) {
      throw new Error("Expected direct Runner dispatch");
    }
    const execution = acceptedByRunId.get(runId);
    if (!execution) {
      throw new Error(`Missing execution context for ${runId}`);
    }
    const trackedEntry: TrackedRun = {
      runId,
      sandboxToken: execution.sandboxToken,
      done: false,
    };
    trackedRuns.push(trackedEntry);
    return { runId, execution, trackedEntry };
  }

  return {
    actor,
    proSubscription,
    registerRunner,
    provisionMember,
    connectTestOAuth,
    connectAutomaticMcp,
    connectTestOAuthDevice,
    launchRun,
  };
}

describe("FW-2: template resolution without connector refresh", () => {
  /** A funded member's running thread Run, presenting its firewall token. */
  async function runningRunHeaders(prompt: string) {
    mockEnv("OKOU_DATA_TOKEN", "test-data-token");
    mockEnv("OKOU_DATA_ROUTER_URL", "https://data-router.example.test/");
    const harness = createFirewallRunHarness();
    await harness.provisionMember();
    await harness.registerRunner();
    const launched = await harness.launchRun(prompt);
    return bearerHeaders(launched.execution.firewallToken);
  }

  it(
    "webhooks-agent-firewall-auth.bdd-002 resolves variable and basic auth header templates",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const headers = await runningRunHeaders("Resolve header templates");

      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: {
            authHeaders: {
              "X-Tenant": varTemplate("TENANT"),
              "X-Basic": basicTemplate(
                "secrets.OKOU_DATA_TOKEN",
                "vars.BASIC_PASS",
              ),
              "X-Literal-Basic": basicTemplate('"alice"', '"literal-pass"'),
              "X-Shared": `${secretTemplate("OKOU_DATA_TOKEN")}:${varTemplate("OKOU_DATA_TOKEN")}`,
            },
            vars: {
              TENANT: "tenant-1",
              BASIC_PASS: "var-pass",
              OKOU_DATA_TOKEN: "var-shared",
            },
          },
        }),
        [200],
      );

      const basic = (value: string) => {
        return `Basic ${Buffer.from(value).toString("base64")}`;
      };
      expect(response.body.headers).toMatchObject({
        "X-Tenant": "tenant-1",
        "X-Basic": basic("test-data-token:var-pass"),
        "X-Literal-Basic": basic("alice:literal-pass"),
        "X-Shared": "test-data-token:var-shared",
      });
      expect(response.body.refreshedConnectors).toStrictEqual([]);
      expect(response.body.refreshedSecrets).toStrictEqual([]);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-003 resolves secret templates in the base URL and query",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const headers = await runningRunHeaders(
        "Resolve base and query templates",
      );

      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: {
            authHeaders: {},
            authBase: `https://api.example.test/${secretTemplate("OKOU_DATA_TOKEN")}`,
            authQuery: { token: secretTemplate("OKOU_DATA_TOKEN") },
          },
        }),
        [200],
      );

      expect(response.body).toMatchObject({
        base: "https://api.example.test/test-data-token",
        query: { token: "test-data-token" },
        expiresAt: null,
        refreshedConnectors: [],
        refreshedSecrets: [],
        resolvedSecrets: ["OKOU_DATA_TOKEN"],
      });
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-004 reports unresolvable template references as connector-not-configured",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const headers = await runningRunHeaders("Reference a missing secret");

      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: {
            authHeaders: {
              Authorization: `Bearer ${secretTemplate("NEVER_SET")}`,
            },
            secretConnectorMap: {},
          },
        }),
        [424],
      );

      expect(response.body.error.code).toBe("CONNECTOR_NOT_CONFIGURED");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-059 reports a never-connected builtin connector as not configured",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const headers = await runningRunHeaders(
        "Call Notion without a connection",
      );

      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: {
            authHeaders: {
              Authorization: `Bearer ${secretTemplate("NOTION_TOKEN")}`,
            },
            secretConnectorMap: { NOTION_TOKEN: "notion" },
          },
        }),
        [424],
      );

      expect(response.body.error.code).toBe("CONNECTOR_NOT_CONFIGURED");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-072 resolves AWS SigV4 credential templates from variables",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const headers = await runningRunHeaders("Sign an AWS request");

      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: {
            authHeaders: {},
            authAwsSigv4: {
              accessKeyId: varTemplate("AWS_ACCESS_KEY_ID"),
              secretAccessKey: varTemplate("AWS_SECRET_ACCESS_KEY"),
              sessionToken: varTemplate("AWS_SESSION_TOKEN"),
            },
            vars: {
              AWS_ACCESS_KEY_ID: "access-key-id",
              AWS_SECRET_ACCESS_KEY: "secret-access-key",
              AWS_SESSION_TOKEN: "session-token",
            },
          },
        }),
        [200],
      );

      expect(response.body).toMatchObject({
        headers: {},
        awsSigv4: {
          accessKeyId: "access-key-id",
          secretAccessKey: "secret-access-key",
          sessionToken: "session-token",
        },
        resolvedSecrets: [],
        expiresAt: null,
      });
    },
  );
});

describe("FW-3: billable firewall lease", () => {
  /** A funded Pro member's running thread Run. */
  async function proRun(proPeriodEndOffsetMs?: number) {
    const harness = createFirewallRunHarness({
      proTier: true,
      proPeriodEndOffsetMs,
    });
    await harness.provisionMember();
    await harness.registerRunner();
    const launched = await harness.launchRun("Lease billable firewall auth");
    return {
      harness,
      launched,
      headers: bearerHeaders(launched.execution.firewallToken),
    };
  }

  /** Stripe reports a change to the member's Pro subscription. */
  async function subscriptionChanged(
    harness: ReturnType<typeof createFirewallRunHarness>,
    type: "customer.subscription.deleted" | "customer.subscription.updated",
    status: "canceled",
  ) {
    webhooks.configureStripeBillingEnv();
    const { customerId, subscriptionId } = harness.proSubscription;
    context.mocks.stripe.customers.retrieve.mockResolvedValue({
      id: customerId,
      metadata: { orgId: harness.actor.orgId },
    });
    await webhooks.postStripeEvent(
      {
        id: `evt_${randomUUID()}`,
        type,
        created: Math.floor(now() / 1000),
        data: {
          object: {
            id: subscriptionId,
            customer: customerId,
            status,
            metadata: {},
            cancel_at_period_end: false,
            cancel_at: null,
            schedule: null,
            trial_end: null,
            items: { data: [{ price: { id: "price_bdd_pro" } }] },
          },
        },
      },
      [200],
    );
    await flushWaitUntilForTest();
  }

  async function billableAuth<S extends 200 | 402>(
    headers: ReturnType<typeof bearerHeaders>,
    status: S,
  ) {
    return await accept(
      firewallAuthApi.firewallAuth({
        headers,
        body: { authHeaders: {}, firewallBillable: true },
      }),
      [status],
    );
  }

  /** expiresAt is in epoch seconds. */
  function expectThirtySecondLease(expiresAt: number | null) {
    const ahead = (expiresAt ?? 0) - Math.floor(now() / 1000);
    expect(ahead).toBeGreaterThanOrEqual(25);
    expect(ahead).toBeLessThanOrEqual(35);
  }

  /** The member cancels the Run and the sandbox reports completion. */
  async function finishRun(
    harness: ReturnType<typeof createFirewallRunHarness>,
    launched: Awaited<ReturnType<typeof proRun>>["launched"],
  ) {
    await accept(
      runsCancelApi.cancel({
        headers: signIn(harness.actor),
        params: { id: launched.runId },
      }),
      [200],
    );
    await accept(
      agentCompleteApi.complete({
        headers: bearerHeaders(launched.execution.sandboxToken),
        body: { runId: launched.runId, exitCode: 137 },
      }),
      [200],
    );
    launched.trackedEntry.done = true;
    await flushWaitUntilForTest();
  }

  it(
    "webhooks-agent-firewall-auth.bdd-007 leases billable auth for limited-free-1 workspaces with spendable credits",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, headers } = await proRun();
      await subscriptionChanged(
        harness,
        "customer.subscription.deleted",
        "canceled",
      );
      await expect(
        runs.readBillingStatus(harness.actor),
      ).resolves.toMatchObject({
        tier: "limited-free-1",
        status: "active",
        credits: 20_000,
      });

      const response = await billableAuth(headers, 200);

      expectThirtySecondLease(response.body.expiresAt);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-008 denies billable auth for suspended workspaces even with credits",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, headers } = await proRun();
      await subscriptionChanged(
        harness,
        "customer.subscription.updated",
        "canceled",
      );
      await expect(
        runs.readBillingStatus(harness.actor),
      ).resolves.toMatchObject({
        tier: "pro",
        status: "suspended",
        credits: 20_000,
      });

      const response = await billableAuth(headers, 402);

      expect(response.body.error.code).toBe("INSUFFICIENT_CREDITS");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-012 continues billable firewall auth after subscription deletion when credits remain",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, launched, headers } = await proRun();
      await billableAuth(headers, 200);

      await subscriptionChanged(
        harness,
        "customer.subscription.deleted",
        "canceled",
      );
      const afterDeletion = await billableAuth(headers, 200);

      await expect(
        runs.readBillingStatus(harness.actor),
      ).resolves.toMatchObject({
        tier: "limited-free-1",
        subscriptionStatus: "canceled",
      });
      expectThirtySecondLease(afterDeletion.body.expiresAt);
      await finishRun(harness, launched);
    },
  );
  it(
    "webhooks-agent-firewall-auth.bdd-013 denies billable firewall auth after the Pro credit expiry",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createFirewallRunHarness();
      await harness.registerRunner();
      await runs.grantProEntitlement(harness.actor, {
        periodEndUnix: Math.floor(now() / 1000) - 60 * 86_400,
      });
      await runs.ensurePersonalSubscriptionModel(harness.actor, {
        model: CLAUDE_MODEL,
      });
      await expect(
        runs.readBillingStatus(harness.actor),
      ).resolves.toMatchObject({ tier: "pro", credits: 0 });
      const launched = await harness.launchRun(
        "Try a billable firewall operation with expired credits",
      );
      const denied = await billableAuth(
        bearerHeaders(launched.execution.firewallToken),
        402,
      );
      expect(denied.body.error.code).toBe("INSUFFICIENT_CREDITS");
      await finishRun(harness, launched);
    },
  );
});

describe("FW-4: Automatic MCP OAuth refresh failures", () => {
  /** A running Run with an Automatic-auth MCP connector registered by CIMD. */
  async function automaticMcpRun(refresh: (attempt: number) => Response) {
    const harness = createFirewallRunHarness();
    const provider = mockAutomaticMcpOAuthProvider(context, {
      registration: "cimd",
      endpoint: AUTOMATIC_MCP_ENDPOINT,
      challengeScope: null,
      metadataScopes: [],
      initialExpiresIn: 3600,
    });
    const grants: { grantType: string; resource: string | null }[] = [];
    server.use(
      http.post(`${provider.issuer}/token`, async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        const grantType = form.get("grant_type") ?? "";
        grants.push({ grantType, resource: form.get("resource") });
        if (grantType === "refresh_token") {
          return refresh(
            grants.filter((grant) => {
              return grant.grantType === "refresh_token";
            }).length,
          );
        }
        return HttpResponse.json({
          access_token: "automatic-initial-access-token",
          refresh_token: "automatic-refresh-token",
          token_type: "Bearer",
          expires_in: 3600,
        });
      }),
    );
    await Promise.all([harness.provisionMember(), harness.registerRunner()]);
    const connectionId = await harness.connectAutomaticMcp(provider.issuer);
    const launched = await harness.launchRun("Refresh the Automatic MCP token");
    const headers = bearerHeaders(launched.execution.firewallToken);

    async function auth<S extends 200 | 502>(forceRefresh: boolean, status: S) {
      return await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: {
            authHeaders: {
              Authorization: `Bearer ${secretTemplate("MCP_ACCESS_TOKEN")}`,
            },
            matchedFirewall: {
              name: "automatic-mcp-oauth",
              apiId: "api-0",
              base: AUTOMATIC_MCP_ENDPOINT,
              connectorSlug: "automatic-mcp-oauth",
              sourceId: connectionId,
              routingVariables: {},
            },
            forceRefresh,
          },
        }),
        [status],
      );
    }

    async function connectionStatus() {
      const listed = await accept(
        connectorAccountsApi.connections({
          headers: signIn(harness.actor),
          query: AUTOMATIC_MCP_TARGET,
        }),
        [200],
      );
      return listed.body.connections.find((connection) => {
        return connection.id === connectionId;
      })?.connectionStatus;
    }

    return { grants, auth, connectionStatus };
  }

  it(
    "webhooks-agent-firewall-auth.bdd-022 classifies Automatic MCP OAuth invalid_grant refresh failures",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const run = await automaticMcpRun(() => {
        return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
      });

      const first = await run.auth(true, 502);
      expect(first.body.error).toMatchObject({
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "reconnect_required",
      });
      expect(first.body.error.connectors).toHaveLength(1);
      await expect(run.connectionStatus()).resolves.toBe("reconnect-required");
      expect(
        run.grants.map((grant) => {
          return grant.grantType;
        }),
      ).toStrictEqual(["authorization_code", "refresh_token"]);

      for (const forceRefresh of [false, true]) {
        const repeat = await run.auth(forceRefresh, 502);
        expect(repeat.body.error).toMatchObject({
          failureReason: "reconnect_required",
        });
      }
      // The repeats answer from the stored reconnect state without the provider.
      expect(run.grants).toHaveLength(2);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-023 classifies Automatic MCP OAuth temporarily_unavailable refresh failures",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const run = await automaticMcpRun((attempt) => {
        if (attempt === 1) {
          return HttpResponse.json(
            { error: "temporarily_unavailable" },
            { status: 503 },
          );
        }
        return HttpResponse.json({
          access_token: "automatic-refreshed-access-token",
          refresh_token: "automatic-rotated-refresh-token",
          token_type: "Bearer",
          expires_in: 3600,
        });
      });

      const first = await run.auth(true, 502);
      expect(first.body.error).toMatchObject({
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "upstream_provider",
      });
      await expect(run.connectionStatus()).resolves.toBe("connected");

      const repeat = await run.auth(true, 200);
      expect(repeat.body.headers.Authorization).toBe(
        "Bearer automatic-refreshed-access-token",
      );
      // Automatic MCP refreshes are not reported as connector refreshes (see -025).
      expect(repeat.body.refreshedConnectors).toStrictEqual([]);
      expect(run.grants[2]).toStrictEqual({
        grantType: "refresh_token",
        resource: AUTOMATIC_MCP_ENDPOINT,
      });
    },
  );
  it(
    "webhooks-agent-firewall-auth.bdd-024 retires both Automatic MCP DCR connections and begins a new registration",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const provider = mockAutomaticMcpOAuthProvider(context, {
        registration: "dcr",
        initialExpiresIn: 3600,
        refreshError: "invalid_client",
      });
      const harness = createFirewallRunHarness();
      await Promise.all([harness.provisionMember(), harness.registerRunner()]);
      const connectors = createConnectorBddApi(context);
      const connector = await connectors.createCustomConnector(harness.actor, {
        kind: "mcp",
        displayName: "DCR refresh",
        endpoint: provider.endpoint,
        transport: "streamable-http",
        fields: [],
        headerInjections: [],
        queryInjections: [],
        authMode: "automatic",
      });
      for (const name of ["First", "Second"]) {
        const authorization = await connectors.startCustomConnectorOAuth2(
          harness.actor,
          connector.id,
          {
            intent: "add",
            displayName: name,
          },
        );
        const state = new URL(authorization).searchParams.get("state");
        if (!state) {
          throw new Error("Expected OAuth state for the DCR connection");
        }
        await connectors.completeCustomConnectorOAuth2Callback({
          code: randomUUID(),
          state,
          iss: provider.issuer,
        });
      }

      const [account] = await connectors.listCustomConnectorAccounts(
        harness.actor,
        connector.id,
      );
      if (!account) {
        throw new Error("Expected linked DCR accounts");
      }
      const launched = await harness.launchRun("Resolve DCR account");
      const name = "custom_connector_" + connector.id.replaceAll("-", "");
      const alias =
        "CUSTOM_" +
        connector.id.replaceAll("-", "") +
        "_S___OAUTH_ACCESS_TOKEN";
      const result = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: {
            authHeaders: { Authorization: "Bearer " + secretTemplate(alias) },
            matchedFirewall: {
              name,
              apiId: name + ":0",
              customConnectorId: connector.id,
              sourceId: account.id,
              routingVariables: {},
            },
            forceRefresh: true,
          },
        }),
        [502],
      );
      expect(result.body.error).toMatchObject({
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "reconnect_required",
        connectors: [connector.id],
      });
      expect(
        provider.tokenBodies.map((body) => {
          return body.get("grant_type");
        }),
      ).toStrictEqual([
        "authorization_code",
        "authorization_code",
        "refresh_token",
      ]);
      await expect(
        connectors.listCustomConnectorAccounts(harness.actor, connector.id),
      ).resolves.toMatchObject([
        { connectionStatus: "reconnect-required" },
        { connectionStatus: "reconnect-required" },
      ]);
      await connectors.startCustomConnectorOAuth2(harness.actor, connector.id, {
        intent: "reconnect",
        connectionId: account.id,
      });
      expect(provider.registrationBodies).toHaveLength(2);
    },
  );
});

describe("FW-5: Test OAuth invalid_grant classification", () => {
  /** A running Run whose Test OAuth refresh is rejected with invalid_grant. */
  async function invalidGrantRun(errorSubtype?: string) {
    const harness = createFirewallRunHarness();
    const providerUserId = `test-oauth-user-${randomUUID().slice(0, 8)}`;
    await Promise.all([harness.provisionMember(), harness.registerRunner()]);
    const connectionId = await harness.connectTestOAuth({
      accessToken: "initial-access",
      refreshToken: "original-refresh",
      expiresIn: 3600,
      providerUserId,
    });
    const launched = await harness.launchRun("Refresh Test OAuth");
    const headers = bearerHeaders(launched.execution.firewallToken);
    const refreshTokens: string[] = [];
    let provider: "reject" | "recover" = "reject";
    const refreshHandler = http.post(
      TEST_OAUTH_TOKEN_URL,
      async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        refreshTokens.push(form.get("refresh_token") ?? "");
        if (form.get("refresh_token") === "replacement-refresh") {
          return HttpResponse.json({
            access_token: "reconnected-access",
            refresh_token: "replacement-refresh",
            token_type: "Bearer",
            expires_in: 3600,
          });
        }
        if (provider === "recover") {
          return HttpResponse.json({
            access_token: "recovered-without-reconnect",
            refresh_token: "original-refresh",
            token_type: "Bearer",
            expires_in: 3600,
          });
        }
        return HttpResponse.json(
          {
            error: "invalid_grant",
            ...(errorSubtype ? { error_subtype: errorSubtype } : {}),
          },
          { status: 400 },
        );
      },
    );
    server.use(refreshHandler);

    async function auth<S extends 200 | 502>(forceRefresh: boolean, status: S) {
      return await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: testOAuthFirewallBody(connectionId, forceRefresh),
        }),
        [status],
      );
    }

    async function account() {
      const listed = await accept(
        connectorAccountsApi.connections({
          headers: signIn(harness.actor),
          query: TEST_OAUTH_TARGET,
        }),
        [200],
      );
      return listed.body.connections.find((connection) => {
        return connection.id === connectionId;
      });
    }

    async function reconnect() {
      await harness.connectTestOAuth({
        accessToken: "reconnect-callback-access",
        refreshToken: "replacement-refresh",
        expiresIn: 3600,
        reconnect: connectionId,
        providerUserId,
      });
      server.use(refreshHandler);
    }

    return {
      auth,
      account,
      reconnect,
      refreshTokens,
      recover: () => {
        provider = "recover";
      },
    };
  }

  async function expectClassification(
    errorSubtype: string | undefined,
    reason: "authorization_expired_or_revoked" | "provider_session_expired",
  ) {
    const run = await invalidGrantRun(errorSubtype);

    for (const forceRefresh of [true, false, true]) {
      const failed = await run.auth(forceRefresh, 502);
      expect(failed.body.error).toMatchObject({
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "reconnect_required",
        connectors: ["test-oauth"],
      });
    }
    expect(run.refreshTokens).toHaveLength(3);
    await expect(run.account()).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: reason,
    });

    run.recover();
    const recovered = await run.auth(true, 200);
    expect(recovered.body.headers.Authorization).toBe(
      "Bearer recovered-without-reconnect",
    );
    await expect(run.account()).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });

    await run.reconnect();
    await expect(run.account()).resolves.toMatchObject({
      connectionStatus: "connected",
    });
    const reconnected = await run.auth(true, 200);
    expect(reconnected.body.headers.Authorization).toBe(
      "Bearer reconnected-access",
    );
    expect(run.refreshTokens.at(-1)).toBe("replacement-refresh");
  }

  it(
    "webhooks-agent-firewall-auth.bdd-028 classifies a Test OAuth invalid_grant without a subtype as expired or revoked",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectClassification(undefined, "authorization_expired_or_revoked"),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-029 classifies a Test OAuth invalid_rapt refresh as an expired provider session",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectClassification("invalid_rapt", "provider_session_expired"),
      ).resolves.toBeUndefined();
    },
  );
});

describe("FW-6: Test OAuth token resolution", () => {
  async function readyRunHarness() {
    const harness = createFirewallRunHarness();
    await Promise.all([harness.provisionMember(), harness.registerRunner()]);
    return harness;
  }

  function authorizeConnectorSecret(
    alias: string,
    slug: "lark" | "test-oauth" | "google-ads",
    sourceId: string,
  ) {
    return {
      authHeaders: { Authorization: `Bearer ${secretTemplate(alias)}` },
      secretConnectorMap: { [alias]: slug },
      secretConnectorMetadataMap: {
        [alias]: { sourceType: "connector" as const, sourceId },
      },
    };
  }

  /** A running Run with a Test OAuth account connected at the start time. */
  async function testOAuthRun(token: {
    readonly accessToken: string;
    readonly refreshToken: string;
    readonly expiresIn: number;
  }) {
    const startMs = Date.parse("2026-06-01T12:00:00.000Z");
    mockNow(startMs);
    const harness = createFirewallRunHarness();
    await Promise.all([harness.provisionMember(), harness.registerRunner()]);
    const connectionId = await harness.connectTestOAuth(token);
    const launched = await harness.launchRun("Resolve Test OAuth");
    const headers = bearerHeaders(launched.execution.firewallToken);

    async function auth<S extends 200 | 502>(
      status: S,
      forceRefresh?: boolean,
    ) {
      return await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: testOAuthFirewallBody(connectionId, forceRefresh),
        }),
        [status],
      );
    }

    /** The provider's refresh endpoint answers with this response. */
    function refreshWith(response: () => Response) {
      server.use(
        http.post(TEST_OAUTH_TOKEN_URL, () => {
          return response();
        }),
      );
    }

    async function connectionStatus() {
      const listed = await accept(
        connectorAccountsApi.connections({
          headers: signIn(harness.actor),
          query: TEST_OAUTH_TARGET,
        }),
        [200],
      );
      return listed.body.connections.find((connection) => {
        return connection.id === connectionId;
      })?.connectionStatus;
    }

    return { startMs, harness, auth, refreshWith, connectionStatus };
  }

  function freshToken(accessToken: string) {
    return () => {
      return HttpResponse.json({
        access_token: accessToken,
        refresh_token: "rotated-refresh",
        token_type: "Bearer",
        expires_in: 3600,
      });
    };
  }

  /** expiresAt is in epoch seconds; the stored hour keeps a minute of margin. */
  function expectHourLease(expiresAt: number | null) {
    const ahead = (expiresAt ?? 0) - Math.floor(now() / 1000);
    expect(ahead).toBeGreaterThanOrEqual(3535);
    expect(ahead).toBeLessThanOrEqual(3545);
  }

  it(
    "webhooks-agent-firewall-auth.bdd-021 force-refreshes a still-valid Test OAuth token",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const run = await testOAuthRun({
        accessToken: "valid-access",
        refreshToken: "valid-refresh",
        expiresIn: 3600,
      });
      run.refreshWith(freshToken("forced-access"));

      const response = await run.auth(200, true);

      expect(response.body.headers.Authorization).toBe("Bearer forced-access");
      expect(response.body.refreshedConnectors).toStrictEqual(["test-oauth"]);
      expectHourLease(response.body.expiresAt);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-026 serves a stored valid Test OAuth token without refreshing",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const run = await testOAuthRun({
        accessToken: "db-access",
        refreshToken: "db-refresh",
        expiresIn: 3600,
      });

      const response = await run.auth(200);

      expect(response.body.headers.Authorization).toBe("Bearer db-access");
      expect(response.body.refreshedConnectors).toStrictEqual([]);
      expectHourLease(response.body.expiresAt);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-032 retries an expired Test OAuth token after a provider outage",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const run = await testOAuthRun({
        accessToken: "expiring-access",
        refreshToken: "outage-refresh",
        expiresIn: 60,
      });
      mockNow(run.startMs + 120_000);
      run.refreshWith(() => {
        return new HttpResponse(null, { status: 500 });
      });

      const outage = await run.auth(502);
      expect(outage.body.error).toMatchObject({
        failureReason: "upstream_provider",
      });

      run.refreshWith(freshToken("after-outage"));
      const recovered = await run.auth(200);
      expect(recovered.body.headers.Authorization).toBe("Bearer after-outage");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-049 requires reconnecting an expired Test OAuth token stored without a refresh token",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const run = await testOAuthRun({
        accessToken: "no-refresh-access",
        refreshToken: "",
        expiresIn: 60,
      });
      mockNow(run.startMs + 120_000);

      for (let attempt = 0; attempt < 2; attempt += 1) {
        const failed = await run.auth(502);
        expect(failed.body.error).toMatchObject({
          code: "TOKEN_REFRESH_FAILED",
          failureReason: "reconnect_required",
          connectors: ["test-oauth"],
        });
      }
      await expect(run.connectionStatus()).resolves.toBe("reconnect-required");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-058 serves a Test OAuth Device token stored without an expiry",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createFirewallRunHarness();
      await Promise.all([harness.provisionMember(), harness.registerRunner()]);
      const connectionId = await harness.connectTestOAuthDevice({
        accessToken: "no-expiry-device",
      });
      const launched = await harness.launchRun("Resolve a device token");

      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: testOAuthDeviceFirewallBody(connectionId),
        }),
        [200],
      );

      expect(response.body.headers.Authorization).toBe(
        "Bearer no-expiry-device",
      );
      expect(response.body.refreshedConnectors).toStrictEqual([]);
      expect(response.body.expiresAt).toBeNull();
    },
  );
  it(
    "webhooks-agent-firewall-auth.bdd-005 keeps pinned Jira routing and reads live auth variables",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = await readyRunHarness();
      const connectors = createConnectorBddApi(context);
      const run = await harness.launchRun("Resolve Jira routing");
      const account = await connectors.connectManualGrant(
        harness.actor,
        "jira",
        "api-token",
        {
          apiToken: "current-jira-token",
          domain: "current.atlassian.net",
          email: "current@example.test",
        },
      );
      const headers = bearerHeaders(run.execution.firewallToken);
      const body = {
        authHeaders: {
          "X-Domain": varTemplate("JIRA_DOMAIN"),
          "X-Email": varTemplate("JIRA_EMAIL"),
        },
        vars: {
          JIRA_DOMAIN: "run-start.atlassian.net",
          JIRA_EMAIL: "run-start@example.test",
        },
        matchedFirewall: {
          name: "jira",
          apiId: "jira:0",
          connectorSlug: "jira" as const,
          sourceId: account.id,
          routingVariables: { JIRA_DOMAIN: "run-start.atlassian.net" },
        },
      };
      const live = await accept(
        firewallAuthApi.firewallAuth({ headers, body }),
        [200],
      );
      expect(live.body.headers).toStrictEqual({
        "X-Domain": "run-start.atlassian.net",
        "X-Email": "current@example.test",
      });

      await connectors.deleteBuiltinConnectorAccount(
        harness.actor,
        "jira",
        account.id,
      );
      const disconnected = await accept(
        firewallAuthApi.firewallAuth({ headers, body }),
        [424],
      );
      expect(disconnected.body.error.code).toBe("CONNECTOR_NOT_CONFIGURED");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-051 classifies malformed and failing Lark token responses",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = await readyRunHarness();
      const run = await harness.launchRun("Resolve Lark token");
      const account = await createConnectorBddApi(context).connectManualGrant(
        harness.actor,
        "lark",
        "api-token",
        {
          appId: "lark-app-id",
          appSecret: "lark-app-secret",
        },
      );
      const headers = bearerHeaders(run.execution.firewallToken);
      const body = authorizeConnectorSecret("LARK_TOKEN", "lark", account.id);

      for (const respond of [
        () => {
          return HttpResponse.json({ code: 0, msg: "ok" });
        },
        () => {
          return new HttpResponse(null, { status: 500 });
        },
      ]) {
        server.use(
          http.post(
            "https://open.larksuite.com/open-apis/auth/v3/tenant_access_token/internal",
            respond,
          ),
        );
        const failure = await accept(
          firewallAuthApi.firewallAuth({ headers, body }),
          [502],
        );
        expect(failure.body.error).toMatchObject({
          code: "TOKEN_REFRESH_FAILED",
          failureReason: "upstream_provider",
          connectors: ["lark"],
        });
      }
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-052 refreshes a mapped OAuth input and serves the stored output",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = await readyRunHarness();
      const run = await harness.launchRun("Refresh mapped OAuth");
      const connections = createPublicFirewallConnections(context);
      await connections.testOAuth(
        harness.actor,
        {
          accessToken: "expired-api-access",
          refreshToken: "api-refresh",
          expiresIn: -60,
        },
        "api",
      );
      const [account] = await createConnectorBddApi(
        context,
      ).listBuiltinConnectorAccounts(harness.actor, "test-oauth");
      if (!account) {
        throw new Error("Expected the mapped OAuth account");
      }
      server.use(
        http.post(TEST_OAUTH_TOKEN_URL, freshToken("fresh-api-access")),
      );
      const headers = bearerHeaders(run.execution.firewallToken);
      const body = authorizeConnectorSecret(
        "TEST_OAUTH_TOKEN",
        "test-oauth",
        account.id,
      );

      const refreshed = await accept(
        firewallAuthApi.firewallAuth({ headers, body }),
        [200],
      );
      expect(refreshed.body).toMatchObject({
        headers: { Authorization: "Bearer fresh-api-access" },
        refreshedConnectors: ["test-oauth"],
        refreshedSecrets: ["TEST_OAUTH_TOKEN"],
      });
      const stored = await accept(
        firewallAuthApi.firewallAuth({ headers, body }),
        [200],
      );
      expect(stored.body).toMatchObject({
        headers: { Authorization: "Bearer fresh-api-access" },
        refreshedConnectors: [],
      });
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-056 resolves manual OAuth inputs through synchronous refresh",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = await readyRunHarness();
      const run = await harness.launchRun("Resolve manual grant");
      const account = await createConnectorBddApi(context).connectManualGrant(
        harness.actor,
        "test-oauth",
        "api-token",
        {
          apiToken: "manual-secret",
          inputVariable: "manual-var",
          tenantId: "tenant-x",
        },
      );
      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(run.execution.firewallToken),
          body: authorizeConnectorSecret(
            "TEST_OAUTH_API_TOKEN",
            "test-oauth",
            account.id,
          ),
        }),
        [200],
      );
      expect(response.body).toMatchObject({
        headers: {
          Authorization:
            "Bearer fresh-test-oauth-api-token:manual-secret:manual-var",
        },
        refreshedConnectors: ["test-oauth"],
      });
      expect(response.body.expiresAt).toBeGreaterThanOrEqual(
        Math.floor(now() / 1000) + 3500,
      );
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-069 reads the current platform secret together with the Google Ads token",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = await readyRunHarness();
      const run = await harness.launchRun("Resolve Google Ads headers");
      await createPublicFirewallConnections(context).googleOAuth(
        harness.actor,
        "google-ads",
        {
          accessToken: "google-ads-access",
          expiresIn: 3600,
        },
      );
      const [account] = await createConnectorBddApi(
        context,
      ).listBuiltinConnectorAccounts(harness.actor, "google-ads");
      if (!account) {
        throw new Error("Expected the Google Ads account");
      }
      mockOptionalEnv("GOOGLE_ADS_DEVELOPER_TOKEN", "developer-token-current");
      const accountSecret = authorizeConnectorSecret(
        "GOOGLE_ADS_TOKEN",
        "google-ads",
        account.id,
      );
      const response = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(run.execution.firewallToken),
          body: {
            authHeaders: {
              ...accountSecret.authHeaders,
              "developer-token": secretTemplate("GOOGLE_ADS_DEVELOPER_TOKEN"),
            },
            secretConnectorMap: {
              ...accountSecret.secretConnectorMap,
              GOOGLE_ADS_DEVELOPER_TOKEN: "google-ads",
            },
            secretConnectorMetadataMap: {
              ...accountSecret.secretConnectorMetadataMap,
              GOOGLE_ADS_DEVELOPER_TOKEN: { sourceType: "platform-secret" },
            },
          },
        }),
        [200],
      );
      expect(response.body.headers).toStrictEqual({
        Authorization: "Bearer google-ads-access",
        "developer-token": "developer-token-current",
      });
      expect(response.body.resolvedSecrets).toStrictEqual([
        "GOOGLE_ADS_DEVELOPER_TOKEN",
        "GOOGLE_ADS_TOKEN",
      ]);
    },
  );
});

describe("FW-9: Codex model provider firewall", () => {
  async function connectExpiredCodex(actor: ApiTestUser, suffix: string) {
    const { providerId } = await runs.createPersonalModelProvider(actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: {
        CODEX_AUTH_JSON: makeCodexAuthJson({
          accessToken: "stale-chatgpt-token",
          refreshToken: `chatgpt-refresh-${suffix}`,
          accountId: `codex-account-${suffix}`,
          idTokenExpiresAt: Math.floor(now() / 1000) - 60,
        }),
      },
    });
    return providerId;
  }

  async function codexRun() {
    const harness = createFirewallRunHarness();
    await Promise.all([harness.provisionMember(), harness.registerRunner()]);
    const launched = await harness.launchRun(
      "Resolve the personal Codex token",
    );
    return {
      actor: harness.actor,
      headers: bearerHeaders(launched.execution.firewallToken),
    };
  }

  async function reconnectCodexAccount(
    actor: ApiTestUser,
    providerId: string,
    accountId: string,
  ): Promise<string> {
    const authDevice = createAuthDeviceApiActions(context);
    const reconnected = mockCodexDeviceAuthProvider({
      accountId,
      accessTokenExpiresAt: Math.floor(now() / 1000) + 7200,
    });
    const started = await authDevice.requestCodexStart(
      actor,
      "personal",
      [200],
      { mode: "reconnect", modelProviderId: providerId },
    );
    if (started.status !== 200) {
      throw new Error("Expected Codex reconnect to start");
    }
    await authDevice.requestCodexComplete(
      actor,
      started.body.sessionToken,
      [200],
    );
    const accessToken = reconnected.oauthTokenResponses[0]?.access_token;
    if (!accessToken) {
      throw new Error("Expected reconnected Codex access token");
    }
    return accessToken;
  }

  function tokenBody(alias: string, sourceUserId: string, sourceId?: string) {
    return {
      authHeaders: { Authorization: `Bearer ${secretTemplate(alias)}` },
      secretConnectorMap: { [alias]: "codex-oauth-token" },
      secretConnectorMetadataMap: {
        [alias]: {
          sourceType: "model-provider" as const,
          sourceUserId,
          sourceId,
          metadataKey: "codex-oauth-token",
        },
      },
    };
  }

  it(
    "webhooks-agent-firewall-auth.bdd-060 refreshes and serves only the owned Codex account",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers } = await codexRun();
      const providerId = await connectExpiredCodex(actor, "owned");
      createFirewallApi(context).mockCodexTokenRefresh(() => {
        return HttpResponse.json({
          access_token: "fresh-chatgpt-token",
          refresh_token: "rotated-chatgpt-refresh",
          expires_in: 3600,
        });
      });
      const body = tokenBody("CHATGPT_ACCESS_TOKEN", actor.userId, providerId);
      const refresh = await accept(
        firewallAuthApi.firewallAuth({ headers, body }),
        [200],
      );
      expect(refresh.body).toMatchObject({
        headers: { Authorization: "Bearer fresh-chatgpt-token" },
        refreshedConnectors: ["codex-oauth-token"],
        refreshedSecrets: ["CHATGPT_ACCESS_TOKEN"],
      });
      const cached = await accept(
        firewallAuthApi.firewallAuth({ headers, body }),
        [200],
      );
      expect(cached.body).toMatchObject({
        headers: { Authorization: "Bearer fresh-chatgpt-token" },
        refreshedConnectors: [],
      });
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-062 rejects foreign and incomplete Codex sources and unknown aliases",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers } = await codexRun();
      const providerId = await connectExpiredCodex(actor, "pinned");
      const crossUser = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: tokenBody("CHATGPT_ACCESS_TOKEN", bdd.user().userId),
        }),
        [403],
      );
      expect(crossUser.body).not.toHaveProperty("headers");

      const unknown = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: tokenBody("CHATGPT_REFRESH_TOKEN", actor.userId, providerId),
        }),
        [424],
      );
      expect(unknown.body.error.code).toBe("CONNECTOR_NOT_CONFIGURED");

      const missingAccount = await accept(
        firewallAuthApi.firewallAuth({
          headers,
          body: tokenBody("CHATGPT_ACCESS_TOKEN", actor.userId),
        }),
        [403],
      );
      expect(missingAccount.body).toMatchObject({
        error: { code: "FORBIDDEN" },
      });
      expect(missingAccount.body).not.toHaveProperty("headers");
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-066 stops retrying terminal ChatGPT refresh errors",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers } = await codexRun();
      const firewall = createFirewallApi(context);
      for (const code of [
        "refresh_token_reused",
        "refresh_token_expired",
        "refresh_token_invalidated",
      ]) {
        const providerId = await connectExpiredCodex(actor, code);
        let refreshes = 0;
        firewall.mockCodexTokenRefresh(() => {
          refreshes += 1;
          return HttpResponse.json(
            { error: { code, message: code } },
            { status: 401 },
          );
        });
        const body = tokenBody(
          "CHATGPT_ACCESS_TOKEN",
          actor.userId,
          providerId,
        );
        for (let attempt = 0; attempt < 3; attempt += 1) {
          const failure = await accept(
            firewallAuthApi.firewallAuth({ headers, body }),
            [502],
          );
          expect(failure.body.error).toMatchObject({
            code: "TOKEN_REFRESH_FAILED",
            failureReason: "reconnect_required",
            connectors: ["codex-oauth-token"],
          });
        }
        expect(refreshes).toBe(1);
      }
    },
  );
  it(
    "webhooks-agent-firewall-auth.bdd-067 retains an exact Codex account failure until the account reconnects",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fw = createFirewallApi(context);
      const authDevice = createAuthDeviceApiActions(context);
      const support = createAuthDeviceSupportApi(context);
      const { actor, headers } = await codexRun();
      const accounts: string[] = [];
      for (const accountId of ["expired-account", "healthy-account"]) {
        mockCodexDeviceAuthProvider({
          accountId,
          accessTokenExpiresAt:
            Math.floor(now() / 1000) +
            (accountId === "expired-account" ? -60 : 7200),
        });
        const started = await authDevice.requestCodexStart(
          actor,
          "personal",
          [200],
          { mode: "add" },
        );
        if (started.status !== 200) {
          throw new Error("Expected Codex account connection to start");
        }
        const completed = await authDevice.requestCodexComplete(
          actor,
          started.body.sessionToken,
          [200],
        );
        if (
          !("status" in completed.body) ||
          completed.body.status !== "complete"
        ) {
          throw new Error("Expected Codex account connection to complete");
        }
        accounts.push(completed.body.provider.id);
      }
      const [expiredAccountId, healthyAccountId] = accounts;
      if (!expiredAccountId || !healthyAccountId) {
        throw new Error("Expected both concrete accounts");
      }
      await support.activatePersonalModelProviderAccount(
        actor,
        healthyAccountId,
      );
      let refreshCalls = 0;
      fw.mockCodexTokenRefresh(() => {
        refreshCalls += 1;
        return HttpResponse.json(
          { error: { code: "refresh_token_reused", message: "reused token" } },
          { status: 401 },
        );
      });
      const body = tokenBody(
        "CHATGPT_ACCESS_TOKEN",
        actor.userId,
        expiredAccountId,
      );
      for (let attempt = 0; attempt < 2; attempt += 1) {
        const failed = await fw.requestFirewallAuth(headers, body, [502]);
        expect(failed.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            failureReason: "reconnect_required",
          },
        });
      }
      expect(refreshCalls).toBe(1);
      const failedAccounts = await support.listPersonalModelProviders(
        actor,
        [200],
      );
      expect(failedAccounts.body).toMatchObject({
        modelProviders: expect.arrayContaining([
          expect.objectContaining({
            id: expiredAccountId,
            needsReconnect: true,
            lastRefreshErrorCode: "refresh_token_reused",
          }),
          expect.objectContaining({
            id: healthyAccountId,
            isActive: true,
            needsReconnect: false,
            lastRefreshErrorCode: null,
          }),
        ]),
      });

      const reconnected = mockCodexDeviceAuthProvider({
        accountId: "expired-account",
      });
      const started = await authDevice.requestCodexStart(
        actor,
        "personal",
        [200],
        {
          mode: "reconnect",
          modelProviderId: expiredAccountId,
        },
      );
      if (started.status !== 200) {
        throw new Error("Expected exact Codex account reconnect to start");
      }
      await authDevice.requestCodexComplete(
        actor,
        started.body.sessionToken,
        [200],
      );
      const recoveredAccounts = await support.listPersonalModelProviders(
        actor,
        [200],
      );
      expect(recoveredAccounts.body).toMatchObject({
        modelProviders: expect.arrayContaining([
          expect.objectContaining({
            id: expiredAccountId,
            needsReconnect: false,
            lastRefreshErrorCode: null,
          }),
        ]),
      });
      const resolved = await fw.requestFirewallAuth(headers, body, [200]);
      expect(resolved.body).toMatchObject({
        headers: {
          Authorization: `Bearer ${reconnected.oauthTokenResponses[0]?.access_token}`,
        },
        refreshedConnectors: [],
      });
      expect(reconnected.oauthToken).toHaveLength(1);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-073 enforces a 15s Codex refresh deadline without retrying or marking reconnect",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fw = createFirewallApi(context);
      const support = createAuthDeviceSupportApi(context);
      const { actor, headers } = await codexRun();
      const providerId = await connectExpiredCodex(actor, "timeout");
      let refreshCalls = 0;
      let timeoutDeadline: AbortController | undefined;
      context.mocks.abortSignal.timeout.mockImplementation((milliseconds) => {
        if (milliseconds !== 15_000) {
          return undefined;
        }
        timeoutDeadline = new AbortController();
        return timeoutDeadline.signal;
      });
      server.use(
        http.post("https://auth.openai.com/oauth/token", ({ request }) => {
          refreshCalls += 1;
          const deadline = timeoutDeadline;
          timeoutDeadline = undefined;
          context.mocks.abortSignal.timeout.mockReset();
          deadline?.abort(
            new DOMException("Codex refresh deadline", "TimeoutError"),
          );
          expect(request.signal.aborted).toBeTruthy();
          return HttpResponse.json({
            access_token: "must-not-succeed-after-timeout",
            refresh_token: "must-not-rotate-after-timeout",
            expires_in: 3600,
          });
        }),
      );

      const body = tokenBody("CHATGPT_ACCESS_TOKEN", actor.userId, providerId);
      const failed = await fw.requestFirewallAuth(headers, body, [502]);
      context.mocks.abortSignal.timeout.mockReset();
      expect(failed.body).toMatchObject({
        error: {
          code: "TOKEN_REFRESH_FAILED",
          connectors: ["codex-oauth-token"],
          failureReason: "upstream_provider",
        },
      });
      expect(refreshCalls).toBe(1);

      const listed = await support.listPersonalModelProviders(actor, [200]);
      expect(listed.body).toMatchObject({
        modelProviders: expect.arrayContaining([
          expect.objectContaining({
            id: providerId,
            needsReconnect: false,
            lastRefreshErrorCode: null,
          }),
        ]),
      });
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-074 protects a concurrent Codex reconnect from stale refresh persistence and rejection",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fw = createFirewallApi(context);
      const support = createAuthDeviceSupportApi(context);
      const { actor, headers } = await codexRun();

      // 1. Stale terminal rejection during an overlapping reconnect must not mark needsReconnect.
      const rejectProviderId = await connectExpiredCodex(actor, "race-reject");
      const rejectEntered = createDeferredPromise<void>(context.signal);
      const rejectRelease = createDeferredPromise<void>(context.signal);
      fw.mockCodexTokenRefresh(async () => {
        rejectEntered.resolve();
        await rejectRelease.promise;
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_reused",
              message: "stale grant rejected",
            },
          },
          { status: 401 },
        );
      });
      const rejectBody = tokenBody(
        "CHATGPT_ACCESS_TOKEN",
        actor.userId,
        rejectProviderId,
      );
      const pendingReject = fw.requestFirewallAuth(headers, rejectBody, [200]);
      await rejectEntered.promise;
      const reconnectedTokenAfterReject = await reconnectCodexAccount(
        actor,
        rejectProviderId,
        "codex-account-race-reject",
      );
      rejectRelease.resolve();
      const rejectResolved = await pendingReject;
      expect(rejectResolved.body).toMatchObject({
        headers: { Authorization: `Bearer ${reconnectedTokenAfterReject}` },
        refreshedConnectors: [],
      });
      const listedAfterReject = await support.listPersonalModelProviders(
        actor,
        [200],
      );
      expect(listedAfterReject.body).toMatchObject({
        modelProviders: expect.arrayContaining([
          expect.objectContaining({
            id: rejectProviderId,
            needsReconnect: false,
            lastRefreshErrorCode: null,
          }),
        ]),
      });

      // 2. Stale successful refresh during an overlapping reconnect must not overwrite the new token.
      const successProviderId = await connectExpiredCodex(
        actor,
        "race-success",
      );
      const successEntered = createDeferredPromise<void>(context.signal);
      const successRelease = createDeferredPromise<void>(context.signal);
      fw.mockCodexTokenRefresh(async () => {
        successEntered.resolve();
        await successRelease.promise;
        return HttpResponse.json({
          access_token: "stale-refreshed-chatgpt-token",
          refresh_token: "stale-rotated-chatgpt-refresh",
          expires_in: 3600,
        });
      });
      const successBody = tokenBody(
        "CHATGPT_ACCESS_TOKEN",
        actor.userId,
        successProviderId,
      );
      const pendingSuccess = fw.requestFirewallAuth(
        headers,
        successBody,
        [200],
      );
      await successEntered.promise;
      const reconnectedTokenAfterSuccess = await reconnectCodexAccount(
        actor,
        successProviderId,
        "codex-account-race-success",
      );
      successRelease.resolve();
      const successResolved = await pendingSuccess;
      expect(successResolved.body).toMatchObject({
        headers: { Authorization: `Bearer ${reconnectedTokenAfterSuccess}` },
        refreshedConnectors: [],
      });
      const followUp = await fw.requestFirewallAuth(
        headers,
        successBody,
        [200],
      );
      expect(followUp.body).toMatchObject({
        headers: { Authorization: `Bearer ${reconnectedTokenAfterSuccess}` },
        refreshedConnectors: [],
      });

      const listedAfterSuccess = await support.listPersonalModelProviders(
        actor,
        [200],
      );
      expect(listedAfterSuccess.body).toMatchObject({
        modelProviders: expect.arrayContaining([
          expect.objectContaining({
            id: successProviderId,
            needsReconnect: false,
            lastRefreshErrorCode: null,
          }),
        ]),
      });
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-075 keeps disconnected retained Codex runs working without Settings realtime broadcasts",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fw = createFirewallApi(context);
      const support = createAuthDeviceSupportApi(context);
      const harness = createFirewallRunHarness({ proTier: true });
      await Promise.all([harness.provisionMember(), harness.registerRunner()]);
      const providerId = await connectExpiredCodex(harness.actor, "retained");
      const launched = await harness.launchRun(
        "Keep retained Codex run active across disconnect",
        "gpt-6-luna",
      );
      const headers = bearerHeaders(launched.execution.firewallToken);
      const body = tokenBody(
        "CHATGPT_ACCESS_TOKEN",
        harness.actor.userId,
        providerId,
      );

      await support.deletePersonalModelProviderAccount(
        harness.actor,
        providerId,
      );
      await flushWaitUntilForTest();
      const realtimeCountAfterDelete = channelsPublishedTo(
        context.mocks,
        "runModelsChanged",
      ).length;

      let refreshAttempt = 0;
      fw.mockCodexTokenRefresh(() => {
        refreshAttempt += 1;
        if (refreshAttempt === 1) {
          return HttpResponse.json({
            access_token: "retained-fresh-chatgpt-token",
            refresh_token: "retained-rotated-chatgpt-refresh",
            expires_in: 3600,
          });
        }
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_reused",
              message: "retained token revoked",
            },
          },
          { status: 401 },
        );
      });

      const refreshed = await fw.requestFirewallAuth(headers, body, [200]);
      await flushWaitUntilForTest();
      expect(refreshed.body).toMatchObject({
        headers: { Authorization: "Bearer retained-fresh-chatgpt-token" },
        refreshedConnectors: ["codex-oauth-token"],
      });
      expect(
        channelsPublishedTo(context.mocks, "runModelsChanged"),
      ).toHaveLength(realtimeCountAfterDelete);

      // Force a terminal rejection on the disconnected retained account:
      // cached access token is cleared and no Settings realtime broadcast fires.
      const rejected = await fw.requestFirewallAuth(
        headers,
        { ...body, forceRefresh: true },
        [502],
      );
      await flushWaitUntilForTest();
      expect(rejected.body).toMatchObject({
        error: {
          code: "TOKEN_REFRESH_FAILED",
          connectors: ["codex-oauth-token"],
          failureReason: "reconnect_required",
        },
      });
      expect(
        channelsPublishedTo(context.mocks, "runModelsChanged"),
      ).toHaveLength(realtimeCountAfterDelete);

      // Subsequent non-forced lookup sees cleared access token + needsReconnect without re-calling upstream.
      const persisted = await fw.requestFirewallAuth(headers, body, [502]);
      expect(persisted.body).toMatchObject({
        error: {
          code: "TOKEN_REFRESH_FAILED",
          connectors: ["codex-oauth-token"],
          failureReason: "reconnect_required",
        },
      });
      expect(refreshAttempt).toBe(2);
    },
  );
});

describe("webhooks-agent-firewall-auth.bdd", () => {
  it(
    "webhooks-agent-firewall-auth.bdd-025 maintains authoritative and unknown OAuth grants across refresh",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createFirewallRunHarness({ proTier: true });
      const { actor } = harness;
      const autoProvider = mockAutomaticMcpOAuthProvider(context, {
        registration: "cimd",
        endpoint: AUTOMATIC_MCP_ENDPOINT,
        challengeScope: null,
        metadataScopes: [],
        initialExpiresIn: 3600,
      });
      const automaticGrantTypes: string[] = [];
      server.use(
        http.post(`${autoProvider.issuer}/token`, async ({ request }) => {
          const form = new URLSearchParams(await request.text());
          const grantType = form.get("grant_type") ?? "";
          automaticGrantTypes.push(grantType);
          if (grantType === "refresh_token") {
            return HttpResponse.json({
              access_token: "automatic-refreshed-access-token",
              refresh_token: "automatic-rotated-refresh-token",
              token_type: "Bearer",
              expires_in: 3600,
            });
          }
          return HttpResponse.json({
            access_token: "automatic-initial-access-token",
            refresh_token: "automatic-refresh-token",
            token_type: "Bearer",
            expires_in: 3600,
          });
        }),
      );

      await Promise.all([harness.provisionMember(), harness.registerRunner()]);
      const [autoConnectionId, testOAuthConnectionId] = await Promise.all([
        harness.connectAutomaticMcp(autoProvider.issuer),
        harness.connectTestOAuth({
          accessToken: "initial-wide-access",
          refreshToken: "initial-refresh-token",
          expiresIn: 3600,
          scope: "read provider-added",
        }),
      ]);

      const launched = await harness.launchRun(
        "Verify authoritative and unknown OAuth grant scopes across refresh",
      );

      expect(launched.execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining({
          kind: "builtin",
          connectorSlug: "automatic-mcp-oauth",
          sourceId: autoConnectionId,
        }),
      );
      expect(launched.execution.firewalls).toContainEqual(
        expect.objectContaining({
          kind: "builtin",
          name: "automatic-mcp-oauth",
        }),
      );

      let testOAuthRefreshCount = 0;
      server.use(
        http.post(TEST_OAUTH_TOKEN_URL, async ({ request }) => {
          const form = new URLSearchParams(await request.text());
          if (form.get("grant_type") !== "refresh_token") {
            throw new Error("Expected refresh_token grant for test-oauth");
          }
          testOAuthRefreshCount += 1;
          if (testOAuthRefreshCount === 1) {
            return HttpResponse.json({
              access_token: "narrow-scoped-access",
              refresh_token: "rotated-refresh-1",
              expires_in: 3600,
              token_type: "Bearer",
              scope: "provider-added",
            });
          }
          return HttpResponse.json({
            access_token: "omitted-scope-access",
            refresh_token: "rotated-refresh-2",
            expires_in: 3600,
            token_type: "Bearer",
          });
        }),
      );

      const firstRefresh = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: testOAuthFirewallBody(testOAuthConnectionId, true),
        }),
        [200],
      );
      expect(firstRefresh.body.headers.Authorization).toBe(
        "Bearer narrow-scoped-access",
      );

      const [accountAfterFirst, scopeDiffAfterFirst] = await Promise.all([
        accept(
          connectorAccountsApi.connection({
            headers: signIn(actor),
            params: { connectionId: testOAuthConnectionId },
            query: TEST_OAUTH_TARGET,
          }),
          [200],
        ),
        accept(
          connectorAccountsApi.scopeDiff({
            headers: signIn(actor),
            params: { connectionId: testOAuthConnectionId },
            query: { connectorSlug: "test-oauth" },
          }),
          [200],
        ),
      ]);
      expect(accountAfterFirst.body).toMatchObject({
        connectionStatus: "connected",
        oauthScopes: ["provider-added"],
      });
      expect(scopeDiffAfterFirst.body).toMatchObject({
        currentScopes: ["read"],
        storedScopes: ["read"],
        addedScopes: [],
        removedScopes: [],
      });

      const secondRefresh = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: testOAuthFirewallBody(testOAuthConnectionId, true),
        }),
        [200],
      );
      expect(secondRefresh.body.headers.Authorization).toBe(
        "Bearer omitted-scope-access",
      );

      const accountAfterSecond = await accept(
        connectorAccountsApi.connection({
          headers: signIn(actor),
          params: { connectionId: testOAuthConnectionId },
          query: TEST_OAUTH_TARGET,
        }),
        [200],
      );
      expect(accountAfterSecond.body.oauthScopes).toStrictEqual([
        "provider-added",
      ]);

      const automaticRefresh = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: {
            authHeaders: {
              Authorization: `Bearer ${secretTemplate("MCP_ACCESS_TOKEN")}`,
            },
            matchedFirewall: {
              name: "automatic-mcp-oauth",
              apiId: "api-0",
              base: AUTOMATIC_MCP_ENDPOINT,
              connectorSlug: "automatic-mcp-oauth",
              sourceId: autoConnectionId,
              routingVariables: {},
            },
            forceRefresh: true,
          },
        }),
        [200],
      );
      expect(automaticRefresh.body.headers.Authorization).toBe(
        "Bearer automatic-refreshed-access-token",
      );
      expect(automaticRefresh.body.refreshedConnectors).toStrictEqual([]);
      expect(automaticGrantTypes).toStrictEqual([
        "authorization_code",
        "refresh_token",
      ]);

      const automaticAccount = await accept(
        connectorAccountsApi.connection({
          headers: signIn(actor),
          params: { connectionId: autoConnectionId },
          query: AUTOMATIC_MCP_TARGET,
        }),
        [200],
      );
      expect(automaticAccount.body.oauthScopes).toBeNull();
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-057 requires reconnect for expired static tokens and syncs current ones",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startMs = Date.parse("2026-06-01T12:00:00.000Z");
      mockNow(startMs);
      const harness = createFirewallRunHarness();
      const { actor } = harness;

      await harness.provisionMember();
      const firstConnectionId = await harness.connectTestOAuthDevice({
        accessToken: "expired-device-token",
        expiresIn: 3600,
      });

      mockNow(startMs + 3_660_000);
      await harness.registerRunner();
      const launched = await harness.launchRun(
        "Verify expired static device token requires reconnect and new token resolves",
      );

      const expiredResponse = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: testOAuthDeviceFirewallBody(firstConnectionId),
        }),
        [502],
      );
      expect(expiredResponse.body.error).toMatchObject({
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "reconnect_required",
        connectors: ["test-oauth-device"],
      });

      await accept(
        connectorAccountsApi.delete({
          headers: signIn(actor),
          params: { connectionId: firstConnectionId },
          body: { target: TEST_OAUTH_DEVICE_TARGET },
        }),
        [200],
      );
      const secondConnectionId = await harness.connectTestOAuthDevice({
        accessToken: "current-device",
        expiresIn: 3600,
      });

      const currentResponse = await accept(
        firewallAuthApi.firewallAuth({
          headers: bearerHeaders(launched.execution.firewallToken),
          body: testOAuthDeviceFirewallBody(secondConnectionId),
        }),
        [200],
      );
      expect(currentResponse.body.headers.Authorization).toBe(
        "Bearer current-device",
      );
      expect(currentResponse.body.refreshedConnectors).toStrictEqual([]);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-053 rejects a completed run before connector refresh",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startMs = Date.parse("2026-06-01T12:00:00.000Z");
      mockNow(startMs);
      const harness = createFirewallRunHarness({ proTier: true });
      const { actor } = harness;

      await harness.provisionMember();
      const connectionId = await harness.connectTestOAuth({
        accessToken: "expired-before-complete",
        refreshToken: "refresh-should-not-run",
        expiresIn: 60,
      });

      mockNow(startMs + 120_000);
      await harness.registerRunner();
      const launched = await harness.launchRun(
        "Complete run before testing terminal firewall rejection",
      );

      let refreshCalls = 0;
      server.use(
        http.post(TEST_OAUTH_TOKEN_URL, () => {
          refreshCalls += 1;
          return HttpResponse.json({
            access_token: "unexpected-refresh",
            expires_in: 3600,
            token_type: "Bearer",
          });
        }),
      );

      await accept(
        agentCompleteApi.complete({
          headers: bearerHeaders(launched.execution.sandboxToken),
          body: {
            runId: launched.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: `completed-session-${launched.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
              storageOutputs: [],
            },
          },
        }),
        [200],
      );
      launched.trackedEntry.done = true;
      await flushWaitUntilForTest();

      const [runAfterComplete, rejectedAuth] = await Promise.all([
        accept(
          logsByIdApi.getById({
            headers: signIn(actor),
            params: { id: launched.runId },
          }),
          [200],
        ),
        accept(
          firewallAuthApi.firewallAuth({
            headers: bearerHeaders(launched.execution.firewallToken),
            body: testOAuthFirewallBody(connectionId),
          }),
          [403],
        ),
      ]);

      expect(runAfterComplete.body.status).toBe("completed");
      expect(rejectedAuth.body.error.code).toBe("FORBIDDEN");
      expect(refreshCalls).toBe(0);
    },
  );

  it(
    "webhooks-agent-firewall-auth.bdd-055 rejects a cancelled run before connector refresh",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startMs = Date.parse("2026-06-01T12:00:00.000Z");
      mockNow(startMs);
      const harness = createFirewallRunHarness({ proTier: true });
      const { actor } = harness;

      await harness.provisionMember();
      const connectionId = await harness.connectTestOAuth({
        accessToken: "expired-before-cancel",
        refreshToken: "refresh-should-not-run",
        expiresIn: 60,
      });

      mockNow(startMs + 120_000);
      await harness.registerRunner();
      const launched = await harness.launchRun(
        "Cancel run before testing terminal firewall rejection",
      );

      let refreshCalls = 0;
      server.use(
        http.post(TEST_OAUTH_TOKEN_URL, () => {
          refreshCalls += 1;
          return HttpResponse.json({
            access_token: "unexpected-refresh",
            expires_in: 3600,
            token_type: "Bearer",
          });
        }),
      );

      await accept(
        runsCancelApi.cancel({
          headers: signIn(actor),
          params: { id: launched.runId },
        }),
        [200],
      );

      const [runAfterCancel, rejectedAuth] = await Promise.all([
        accept(
          logsByIdApi.getById({
            headers: signIn(actor),
            params: { id: launched.runId },
          }),
          [200],
        ),
        accept(
          firewallAuthApi.firewallAuth({
            headers: bearerHeaders(launched.execution.firewallToken),
            body: testOAuthFirewallBody(connectionId),
          }),
          [403],
        ),
      ]);

      expect(runAfterCancel.body.status).toBe("cancelled");
      expect(rejectedAuth.body.error.code).toBe("FORBIDDEN");
      expect(refreshCalls).toBe(0);
    },
  );

  it("webhooks-agent-firewall-auth.bdd-001 rejects missing and malformed firewall auth requests", async () => {
    const [missingHeader, malformedBearer] = await Promise.all([
      accept(
        firewallAuthApi.firewallAuth({
          headers: {},
          body: { authHeaders: {} },
        }),
        [401],
      ),
      accept(
        firewallAuthApi.firewallAuth({
          headers: { authorization: "Bearer junk" },
          body: { authHeaders: {} },
        }),
        [401],
      ),
    ]);

    expect(missingHeader.body.error.code).toBe("UNAUTHORIZED");
    expect(malformedBearer.body.error.code).toBe("UNAUTHORIZED");
  });
});
