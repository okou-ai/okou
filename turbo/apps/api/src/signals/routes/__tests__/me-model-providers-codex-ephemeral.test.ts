import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { runnersHeartbeatContract } from "@okouai/api-contracts/contracts/runners";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import {
  webhookSubscriptionUsageContract,
  type WebhookSubscriptionUsageRequest,
} from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { afterEach, describe, expect, it } from "vitest";
import type { infer as zInfer } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { featureSwitchesRoutes } from "../feature-switches";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersResetSubscriptionRoutes } from "../me-model-providers-reset-subscription";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { runnersRoutes } from "../runners";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createRouteMocks } from "./helpers/route-test";

type RunnerHeartbeatBody = zInfer<
  (typeof runnersHeartbeatContract.heartbeat)["body"]
>;

interface RegisteredRunner {
  readonly group: string;
  readonly runnerId: string;
  readonly runnerHostname: string;
  readonly url: string;
}

interface IncomingEphemeralRequest {
  readonly taskId: string;
  readonly workload: { readonly argv: readonly string[] };
  readonly egress?: {
    readonly rules: readonly Record<string, unknown>[];
    readonly observationToken?: string;
  };
}

interface EphemeralEgressSummary {
  readonly requests: readonly {
    readonly host: string;
    readonly method: string;
    readonly path: string;
    readonly status: number | null;
    readonly retryAfterSeconds?: number;
  }[];
  readonly requestsTruncated: boolean;
  readonly deniedCount: number;
}

const context = testContext();
const mocks = createRouteMocks(context);

const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const FIVE_HOURS = 5 * 60 * 60;
const WEEK = 7 * 24 * 60 * 60;
const DIRECT_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
const DIRECT_DETAILS_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
const DIRECT_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";

const routes = Object.freeze([
  ...featureSwitchesRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersResetSubscriptionRoutes,
  ...meModelProvidersUpsertRoutes,
  ...runnersRoutes,
  ...webhooksSubscriptionUsageRoutes,
]);

function officialRunnerHeaders() {
  return {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
}

function jwt(payload: Record<string, unknown>): string {
  return `${Buffer.from('{"alg":"RS256","typ":"JWT"}').toString("base64url")}.${Buffer.from(JSON.stringify(payload)).toString("base64url")}.signature`;
}

function codexAuthJson(options: {
  readonly accountId: string;
  readonly accessToken?: string;
  readonly email?: string;
  readonly workspaceName?: string;
  readonly planType?: string;
}) {
  const accessToken =
    options.accessToken ??
    jwt({
      exp: Math.floor(now() / 1000) + 7200,
      jti: randomUUID(),
    });
  const idToken = jwt({
    email: options.email ?? `${options.accountId}@example.com`,
    "https://api.openai.com/auth": {
      chatgpt_account_id: options.accountId,
      chatgpt_plan_type: options.planType ?? "plus",
      ...(options.workspaceName
        ? { chatgpt_workspace_name: options.workspaceName }
        : {}),
    },
  });
  return JSON.stringify({
    tokens: {
      access_token: accessToken,
      refresh_token: `refresh-${randomUUID()}`,
      account_id: options.accountId,
      id_token: idToken,
    },
  });
}

function makeChatgptUsageJson(
  options: {
    readonly usedPercent?: number;
    readonly planType?: string;
    readonly availableCount?: number | null;
  } = {},
): string {
  const usedPercent = options.usedPercent ?? 25;
  const availableCount =
    options.availableCount === undefined ? 2 : options.availableCount;
  return JSON.stringify({
    plan_type: options.planType ?? "pro",
    rate_limit: {
      primary_window: {
        used_percent: usedPercent,
        limit_window_seconds: FIVE_HOURS,
        reset_at: Math.floor((now() + 3_600_000) / 1000),
      },
      secondary_window: {
        used_percent: 40,
        limit_window_seconds: WEEK,
        reset_at: Math.floor((now() + 3 * 24 * 3_600_000) / 1000),
      },
    },
    credits: { balance: "15", unlimited: false },
    ...(availableCount === null
      ? {}
      : { rate_limit_reset_credits: { available_count: availableCount } }),
  });
}

function makeChatgptDetailsJson(nextExpiresAt: string | null): string {
  return JSON.stringify({
    credits: nextExpiresAt
      ? [{ status: "available", expires_at: nextExpiresAt }]
      : [],
  });
}

async function postEphemeralWebhook(
  token: string,
  body: WebhookSubscriptionUsageRequest,
) {
  const res = await accept(
    setupApp({ context, routes })(webhookSubscriptionUsageContract).publish({
      headers: { authorization: `Bearer ${token}` },
      body,
    }),
    [200],
  );
  return res.body;
}

function makeEphemeralResponse(
  taskId: string,
  options: {
    readonly excludeDetails?: boolean;
    readonly stdout?: string;
    readonly status?: "completed" | "timed_out" | "failed";
    readonly exitCode?: number | null;
    readonly egress?: EphemeralEgressSummary | null;
  } = {},
) {
  const excludeDetails = options.excludeDetails ?? false;
  const defaultEgress: EphemeralEgressSummary = {
    requests: excludeDetails
      ? [
          {
            host: "chatgpt.com",
            method: "GET",
            path: "/backend-api/wham/usage",
            status: 200,
          },
        ]
      : [
          {
            host: "chatgpt.com",
            method: "GET",
            path: "/backend-api/wham/usage",
            status: 200,
          },
          {
            host: "chatgpt.com",
            method: "GET",
            path: "/backend-api/wham/rate-limit-reset-credits",
            status: 200,
          },
        ],
    requestsTruncated: false,
    deniedCount: 0,
  };

  return {
    taskId,
    status: options.status ?? "completed",
    exitCode: options.exitCode === undefined ? 0 : options.exitCode,
    stdout: options.stdout ?? "",
    stderr: "",
    stdoutTruncated: false,
    stderrTruncated: false,
    files: [],
    egress: options.egress === undefined ? defaultEgress : options.egress,
  };
}

async function simulateSuccessfulEphemeralTask(
  req: IncomingEphemeralRequest,
  options: {
    readonly usedPercent?: number;
    readonly planType?: string;
    readonly availableCount?: number | null;
    readonly excludeDetails?: boolean;
    readonly nextExpiresAt?: string | null;
    readonly reverseWebhookOrder?: boolean;
    readonly sendDetailsWebhook?: boolean;
    readonly egress?: EphemeralEgressSummary | null;
  } = {},
) {
  const excludeDetails =
    options.excludeDetails ??
    req.workload.argv.includes("--exclude-reset-credit-details");
  const token = req.egress?.observationToken;
  expect(token).toMatch(/^vm0_sub_usage_/u);

  const nextExpiresAt =
    options.nextExpiresAt === undefined
      ? excludeDetails
        ? null
        : new Date(now() + 7_200_000).toISOString()
      : options.nextExpiresAt;
  const shouldSendDetails = options.sendDetailsWebhook ?? !excludeDetails;

  const usageWebhook: WebhookSubscriptionUsageRequest = {
    endpoint: "usage",
    observedAtMs: now(),
    httpStatus: 200,
    responseBody: makeChatgptUsageJson({
      usedPercent: options.usedPercent,
      planType: options.planType,
      availableCount: options.availableCount,
    }),
  };
  const detailsWebhook: WebhookSubscriptionUsageRequest = {
    endpoint: "reset_credit_details",
    observedAtMs: now(),
    httpStatus: 200,
    responseBody: makeChatgptDetailsJson(nextExpiresAt),
  };

  if (options.reverseWebhookOrder && shouldSendDetails) {
    await expect(
      postEphemeralWebhook(token!, detailsWebhook),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(
      postEphemeralWebhook(token!, usageWebhook),
    ).resolves.toStrictEqual({ status: "published" });
  } else {
    await expect(
      postEphemeralWebhook(token!, usageWebhook),
    ).resolves.toStrictEqual({ status: "published" });
    if (shouldSendDetails) {
      await expect(
        postEphemeralWebhook(token!, detailsWebhook),
      ).resolves.toStrictEqual({ status: "published" });
    }
  }

  return makeEphemeralResponse(req.taskId, {
    excludeDetails,
    egress: options.egress,
  });
}

function deferred<T = void>() {
  return createDeferredPromise<T>(context.signal);
}

async function registerRunner(options: {
  readonly group: string;
  readonly runnerId?: string;
  readonly runnerHostname?: string;
  readonly snapshotGeneration?: number;
  readonly snapshotSequence?: number;
  readonly saturated?: boolean;
  readonly mode?: RunnerHeartbeatBody["mode"];
  readonly ingressServiceActive?: boolean;
}): Promise<RegisteredRunner> {
  const runnerId = options.runnerId ?? randomUUID();
  const runnerHostname =
    options.runnerHostname ??
    `ephemeral-${randomUUID().slice(0, 8)}.runner.vm0.ai`;
  const saturated = options.saturated ?? true;

  await accept(
    setupApp({ context, routes })(runnersHeartbeatContract).heartbeat({
      headers: officialRunnerHeaders(),
      body: {
        runnerId,
        runnerHostname,
        group: options.group,
        snapshotGeneration: options.snapshotGeneration ?? 5,
        snapshotSequence: options.snapshotSequence ?? 10,
        totalVcpu: 8,
        totalMemoryMb: 16_384,
        maxConcurrent: 4,
        allocatedVcpu: saturated ? 8 : 0,
        allocatedMemoryMb: saturated ? 16_384 : 0,
        runningCount: saturated ? 4 : 0,
        admittableProfiles: saturated ? [] : ["vm0/default"],
        heldSandboxStates: [],
        heldHomeStates: [],
        activeReuseProducers: [],
        mode: options.mode ?? "running",
        ingressServiceActive: options.ingressServiceActive ?? true,
      },
    }),
    [200],
  );

  return {
    group: options.group,
    runnerId,
    runnerHostname,
    url: `https://${runnerHostname}/runners/${runnerId}/control/ephemeral-tasks`,
  };
}

async function setupOfficialRunner(group?: string): Promise<RegisteredRunner> {
  const resolvedGroup =
    group ?? `vm0/codex-ephemeral-${randomUUID().slice(0, 8)}`;
  mockOptionalEnv("RUNNER_DEFAULT_GROUP", resolvedGroup);
  return await registerRunner({ group: resolvedGroup, saturated: true });
}

function blockDirectChatgpt() {
  const counter = { calls: 0 };
  server.use(
    http.get(DIRECT_USAGE_URL, () => {
      counter.calls += 1;
      return HttpResponse.json({}, { status: 500 });
    }),
    http.get(DIRECT_DETAILS_URL, () => {
      counter.calls += 1;
      return HttpResponse.json({}, { status: 500 });
    }),
  );
  return counter;
}

async function connectCodexAccountViaDeviceAuth(
  actor: ApiTestUser,
  accountId: string,
): Promise<string> {
  mockCodexDeviceAuthProvider({ accountId });
  const device = createAuthDeviceApiActions(context);
  const started = await device.requestCodexStart(actor, "personal", [200], {
    mode: "add",
  });
  if (started.status !== 200) {
    throw new Error("Expected Codex device auth to start");
  }
  const completed = await device.requestCodexComplete(
    actor,
    started.body.sessionToken,
    [200],
  );
  if (!("status" in completed.body) || completed.body.status !== "complete") {
    throw new Error("Expected Codex device auth to complete");
  }
  return completed.body.provider.id;
}

function readExternalAccountIdFromBody(body: {
  readonly workload: { readonly argv: readonly string[] };
}): string {
  const index = body.workload.argv.indexOf("--account-id");
  return body.workload.argv[index + 1] ?? "unknown";
}

describe("Codex ephemeral subscription usage routes", () => {
  afterEach(() => {
    clearMockNow();
  });

  async function setupMember(enableEphemeral: boolean) {
    const actor = createBddApi(context).user({
      orgId: `org_eph_${randomUUID()}`,
    });
    const session = () => {
      mocks.clerk.session(actor.userId, actor.orgId);
    };
    session();
    const app = (signal?: AbortSignal) => {
      return setupApp({ context, routes, signal });
    };
    if (enableEphemeral) {
      await accept(
        app()(featureSwitchesContract).update({
          headers,
          body: {
            switches: {
              [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
            },
          },
        }),
        [200],
      );
    }
    return {
      actor,
      userId: actor.userId,
      orgId: actor.orgId,
      session,
      main: (signal?: AbortSignal) => {
        session();
        return app(signal)(personalModelProvidersMainContract);
      },
      byType: (signal?: AbortSignal) => {
        session();
        return app(signal)(personalModelProvidersByTypeContract);
      },
      thirdParty: (signal?: AbortSignal) => {
        session();
        return app(signal)(thirdPartySubscriptionsMainContract);
      },
      accountById: (signal?: AbortSignal) => {
        session();
        return app(signal)(personalModelProviderAccountsByIdContract);
      },
      subscriptionById: (signal?: AbortSignal) => {
        session();
        return app(signal)(personalSubscriptionsContract);
      },
    };
  }

  it("selects saturated official runners, deduplicates hostnames to newest, and skips draining, inactive, stale, or other-group hosts", async () => {
    const start = Date.UTC(2030, 5, 1, 12, 0, 0);
    const group = `vm0/ephemeral-sel-${randomUUID().slice(0, 8)}`;
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);

    // Register a stale runner 240s in the past (beyond 180s freshness window).
    mockNow(start - 240_000);
    const stale = await registerRunner({ group });

    // Register older duplicate-hostname runner 5s before newest.
    const dupHost = `dup-${randomUUID().slice(0, 8)}.runner.vm0.ai`;
    mockNow(start - 5000);
    const olderDup = await registerRunner({
      group,
      runnerHostname: dupHost,
      snapshotGeneration: 2,
    });

    // At current time: register excluded hosts plus one healthy saturated host.
    mockNow(start);
    const draining = await registerRunner({ group, mode: "draining" });
    const inactive = await registerRunner({
      group,
      ingressServiceActive: false,
    });
    const otherGroup = await registerRunner({
      group: `vm0/other-${randomUUID().slice(0, 8)}`,
    });
    const saturated = await registerRunner({ group, saturated: true });

    const excludedCalls: string[] = [];
    const registerExcluded = (runner: RegisteredRunner, label: string) => {
      return http.post(runner.url, () => {
        excludedCalls.push(label);
        return HttpResponse.json({}, { status: 500 });
      });
    };

    let saturatedCalls = 0;
    const direct = blockDirectChatgpt();
    server.use(
      registerExcluded(stale, "stale"),
      registerExcluded(draining, "draining"),
      registerExcluded(inactive, "inactive"),
      registerExcluded(otherGroup, "otherGroup"),
      http.post(saturated.url, async ({ request }) => {
        saturatedCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, { usedPercent: 18 }),
        );
      }),
    );

    // Replace olderDup with a newer registration on the same hostname in a separate group.
    const dupGroup = `vm0/ephemeral-dup-${randomUUID().slice(0, 8)}`;
    mockNow(start - 5000);
    const olderInDupGroup = await registerRunner({
      group: dupGroup,
      runnerHostname: dupHost,
      snapshotGeneration: 2,
    });
    mockNow(start);
    const newestInDupGroup = await registerRunner({
      group: dupGroup,
      runnerHostname: dupHost,
      snapshotGeneration: 3,
    });

    await registerRunner({
      group,
      runnerId: olderDup.runnerId,
      runnerHostname: dupHost,
      snapshotGeneration: 3,
      mode: "draining",
    });

    const member = await setupMember(true);
    const created = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-select" }),
          },
        },
      }),
      [201],
    );
    expect(saturatedCalls).toBe(1);
    expect(excludedCalls).toStrictEqual([]);
    expect(direct.calls).toBe(0);
    expect(created.body.provider.subscriptionUsage?.fiveHour?.usedPercent).toBe(
      18,
    );

    // Switch to dupGroup and verify duplicate hostname resolves strictly to newest runnerId.
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", dupGroup);
    let newestCalls = 0;
    server.use(
      registerExcluded(olderInDupGroup, "olderDup"),
      http.post(newestInDupGroup.url, async ({ request }) => {
        newestCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, { usedPercent: 27 }),
        );
      }),
    );

    const refreshed = await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(newestCalls).toBe(1);
    expect(excludedCalls).toStrictEqual([]);
    expect(direct.calls).toBe(0);
    expect(
      refreshed.body.modelProviders[0]?.subscriptionUsage?.fiveHour
        ?.usedPercent,
    ).toBe(27);
  });

  it("contacts zero runners and zero direct endpoints when RUNNER_DEFAULT_GROUP is unset/non-official or credentials are invalid", async () => {
    const runner = await setupOfficialRunner();
    const direct = blockDirectChatgpt();
    let runnerCalls = 0;
    server.use(
      http.post(runner.url, () => {
        runnerCalls += 1;
        return HttpResponse.json({}, { status: 500 });
      }),
    );

    const member = await setupMember(true);

    // 1) Non-official RUNNER_DEFAULT_GROUP -> binding persists without runner or direct calls.
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", "customer/custom-group");
    const nonOfficial = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-guard-1" }),
          },
        },
      }),
      [201],
    );
    expect(nonOfficial.body.provider.subscriptionUsage).toBeNull();

    // 2) Unset RUNNER_DEFAULT_GROUP -> still zero calls.
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", undefined);
    await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );

    // 3) Valid official group, but malformed accountId (contains space) -> rejected before dispatch.
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", runner.group);
    const badAccount = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "bad account id" }),
          },
        },
      }),
      [200, 201],
    );
    expect(badAccount.body.provider.subscriptionUsage).toBeNull();

    // 4) Valid official group, but malformed accessToken (contains CRLF) -> rejected before dispatch.
    const badToken = `${jwt({ exp: Math.floor(now() / 1000) + 7200 })}\r\ninjected`;
    const badTokenRes = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({
              accountId: "acct-valid-token-check",
              accessToken: badToken,
            }),
          },
        },
      }),
      [200, 201],
    );
    expect(badTokenRes.body.provider.subscriptionUsage).toBeNull();

    // 5) Oversized accessToken exceeding the Runner header budget after "Bearer " prefix -> rejected before dispatch.
    const baseToken = jwt({ exp: Math.floor(now() / 1000) + 7200 });
    const oversizedToken = `${baseToken}${"a".repeat(8192 - "Bearer ".length + 1 - baseToken.length)}`;
    expect(Buffer.byteLength(oversizedToken, "utf8")).toBe(
      8192 - "Bearer ".length + 1,
    );
    const oversizedRes = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({
              accountId: "acct-oversized-token-check",
              accessToken: oversizedToken,
            }),
          },
        },
      }),
      [200, 201],
    );
    expect(oversizedRes.body.provider.subscriptionUsage).toBeNull();

    expect(runnerCalls).toBe(0);
    expect(direct.calls).toBe(0);
  });

  it("sends exact-path egress rules and observationToken, handles reverse webhook order, serves warm hits across routes, and excludes reset-credit details while expiry is warm", async () => {
    const start = Date.UTC(2030, 5, 2, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    const futureExpiry = new Date(start + 7_200_000).toISOString();
    const accessToken = jwt({
      exp: Math.floor(start / 1000) + 7200,
      jti: randomUUID(),
    });
    const seenBodies: IncomingEphemeralRequest[] = [];
    let ephemeralCalls = 0;

    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        seenBodies.push(body);
        const excluded = body.workload.argv.includes(
          "--exclude-reset-credit-details",
        );
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, {
            usedPercent: ephemeralCalls * 10,
            excludeDetails: excluded,
            nextExpiresAt: excluded ? null : futureExpiry,
            // Exercise reverse webhook arrival order (details before usage) on the cold bind!
            reverseWebhookOrder: ephemeralCalls === 1,
          }),
        );
      }),
    );

    // 1) Auth-JSON paste persists workspaceName and triggers one cold ephemeral probe.
    const created = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({
              accountId: "acct-primary",
              accessToken,
              email: "member@example.com",
              workspaceName: "Preserved Workspace",
            }),
          },
        },
      }),
      [201],
    );
    expect(direct.calls).toBe(0);
    expect(ephemeralCalls).toBe(1);
    expect(created.body.provider.workspaceName).toBe("Preserved Workspace");
    expect(created.body.provider.accountEmail).toBe("member@example.com");
    expect(created.body.provider.planType).toBe("pro");
    expect(created.body.provider.subscriptionCredits).toStrictEqual({
      balance: 15,
      unlimited: false,
    });
    expect(created.body.provider.subscriptionResetCredits).toBe(2);
    expect(created.body.provider.subscriptionResetCreditsNextExpiresAt).toBe(
      futureExpiry,
    );
    expect(created.body.provider.subscriptionUsage?.fiveHour?.usedPercent).toBe(
      10,
    );
    expect(seenBodies[0]).toMatchObject({
      limits: { timeoutMs: 18_000 },
      workload: {
        argv: [
          "/usr/local/bin/guest-agent",
          "subscription-usage",
          "codex",
          "--account-id",
          "acct-primary",
          "--timeout-ms",
          "14000",
        ],
      },
      egress: {
        observationToken: expect.stringMatching(/^vm0_sub_usage_/u),
        rules: [
          {
            scheme: "https",
            host: "chatgpt.com",
            methods: ["GET"],
            exactPaths: ["/backend-api/wham/usage"],
            injectHeaders: {
              authorization: `Bearer ${accessToken}`,
              "chatgpt-account-id": "acct-primary",
            },
            stripHeaders: ["cookie"],
          },
          {
            scheme: "https",
            host: "chatgpt.com",
            methods: ["GET"],
            exactPaths: ["/backend-api/wham/rate-limit-reset-credits"],
            injectHeaders: {
              authorization: `Bearer ${accessToken}`,
              "chatgpt-account-id": "acct-primary",
            },
            stripHeaders: ["cookie"],
          },
        ],
      },
      capture: {
        stdoutMaxBytes: 0,
        stderrMaxBytes: 0,
      },
    });

    // 2) Warm cache hits across both list routes launch zero ephemeral tasks.
    const listed = await accept(member.main().list({ headers }), [200]);
    const thirdPartyListed = await accept(
      member.thirdParty().list({ headers }),
      [200],
    );
    expect(ephemeralCalls).toBe(1);
    expect(direct.calls).toBe(0);
    expect(listed.body.modelProviders[0]?.workspaceName).toBe(
      "Preserved Workspace",
    );
    expect(
      thirdPartyListed.body.subscriptions[0]?.subscriptionUsage?.fiveHour
        ?.usedPercent,
    ).toBe(10);

    // 3) Explicit refresh=true within 5m excludes reset-credit details and preserves cached expiry.
    const forced = await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(ephemeralCalls).toBe(2);
    expect(
      forced.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(20);
    expect(
      forced.body.modelProviders[0]?.subscriptionResetCreditsNextExpiresAt,
    ).toBe(futureExpiry);
    expect(seenBodies[1]).toMatchObject({
      workload: {
        argv: [
          "/usr/local/bin/guest-agent",
          "subscription-usage",
          "codex",
          "--account-id",
          "acct-primary",
          "--exclude-reset-credit-details",
          "--timeout-ms",
          "14000",
        ],
      },
      egress: {
        observationToken: expect.stringMatching(/^vm0_sub_usage_/u),
        rules: [
          {
            scheme: "https",
            host: "chatgpt.com",
            methods: ["GET"],
            exactPaths: ["/backend-api/wham/usage"],
          },
        ],
      },
    });

    // 4) Single-account detail read forces a fresh ephemeral task while keeping details excluded.
    const detail = await accept(
      member.subscriptionById().get({
        headers,
        params: { id: created.body.provider.id },
      }),
      [200],
    );
    expect(ephemeralCalls).toBe(3);
    expect(detail.body.subscriptionUsage?.fiveHour?.usedPercent).toBe(30);
    expect(detail.body.subscriptionResetCreditsNextExpiresAt).toBe(
      futureExpiry,
    );
    expect(direct.calls).toBe(0);
  });

  it("retries pre-admission 409/429/503 once on a second host, never retries 400/401/404/413/500, and never falls back to direct calls", async () => {
    const group = `vm0/ephemeral-retry-${randomUUID().slice(0, 8)}`;
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
    const hostA = await registerRunner({
      group,
      runnerHostname: `a-${randomUUID().slice(0, 8)}.runner.vm0.ai`,
    });
    const hostB = await registerRunner({
      group,
      runnerHostname: `b-${randomUUID().slice(0, 8)}.runner.vm0.ai`,
    });
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    // Seed binding while both runners reject so cache starts empty.
    server.use(
      http.post(hostA.url, () => {
        return HttpResponse.json({ error: "busy" }, { status: 503 });
      }),
      http.post(hostB.url, () => {
        return HttpResponse.json({ error: "busy" }, { status: 503 });
      }),
    );
    await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-retry" }),
          },
        },
      }),
      [201],
    );

    const seenHosts: string[] = [];
    const seenTaskIds: string[] = [];
    const mountPair = (
      firstStatus: number,
      secondStatus: number,
      usedPercent: number,
    ) => {
      seenHosts.length = 0;
      seenTaskIds.length = 0;
      const handle = async (hostname: string, request: Request) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        seenHosts.push(hostname);
        seenTaskIds.push(body.taskId);
        const status = seenHosts.length === 1 ? firstStatus : secondStatus;
        if (status !== 200) {
          return HttpResponse.json({ error: "rejected" }, { status });
        }
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, { usedPercent }),
        );
      };
      server.use(
        http.post(hostA.url, ({ request }) => {
          return handle(hostA.runnerHostname, request);
        }),
        http.post(hostB.url, ({ request }) => {
          return handle(hostB.runnerHostname, request);
        }),
      );
    };

    for (const [idx, retryableStatus] of [409, 429, 503].entries()) {
      const expectedPercent = 40 + idx * 5;
      mountPair(retryableStatus, 200, expectedPercent);
      const listed = await accept(
        member.main().list({ headers, query: { refresh: "true" } }),
        [200],
      );
      expect(seenHosts).toHaveLength(2);
      expect(seenHosts[0]).not.toBe(seenHosts[1]);
      expect(seenTaskIds[0]).not.toBe(seenTaskIds[1]);
      expect(
        listed.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
      ).toBe(expectedPercent);
    }

    for (const nonRetryableStatus of [400, 401, 404, 413, 500]) {
      mountPair(nonRetryableStatus, 200, 99);
      const listed = await accept(
        member.main().list({ headers, query: { refresh: "true" } }),
        [200],
      );
      expect(seenHosts).toHaveLength(1);
      // Forced refresh fails without retrying the second host.
      expect(listed.body.modelProviders[0]?.subscriptionUsage).toBeNull();
    }
    // Cached 50% value from the last successful refresh remains preserved for warm reads.
    const warmAfterFailedForce = await accept(
      member.main().list({ headers }),
      [200],
    );
    expect(
      warmAfterFailedForce.body.modelProviders[0]?.subscriptionUsage?.fiveHour
        ?.usedPercent,
    ).toBe(50);

    expect(direct.calls).toBe(0);
  });

  it("rejects malformed, truncated, missing-webhook, empty-body, or disallowed-details observations without caching or falling back", async () => {
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    server.use(
      http.post(runner.url, () => {
        return HttpResponse.json({ error: "offline" }, { status: 503 });
      }),
    );
    await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-strict" }),
          },
        },
      }),
      [201],
    );

    const invalidCases: readonly {
      readonly name: string;
      readonly run: (
        req: IncomingEphemeralRequest,
      ) => Record<string, unknown> | Promise<Record<string, unknown>>;
    }[] = [
      {
        name: "mismatched taskId",
        run: () => {
          return makeEphemeralResponse(randomUUID());
        },
      },
      {
        name: "timed_out status",
        run: (req) => {
          return makeEphemeralResponse(req.taskId, {
            status: "timed_out",
            exitCode: null,
          });
        },
      },
      {
        name: "requestsTruncated",
        run: (req) => {
          return makeEphemeralResponse(req.taskId, {
            egress: {
              requests: [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 200,
                },
              ],
              requestsTruncated: true,
              deniedCount: 0,
            },
          });
        },
      },
      {
        name: "200 usage response without MITM webhook delivery",
        run: (req) => {
          return makeEphemeralResponse(req.taskId, {
            egress: {
              requests: [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 200,
                },
              ],
              requestsTruncated: false,
              deniedCount: 0,
            },
          });
        },
      },
      {
        name: "empty JSON body posted to webhook",
        run: async (req) => {
          const token = req.egress?.observationToken;
          await expect(
            postEphemeralWebhook(token!, {
              endpoint: "usage",
              observedAtMs: now(),
              httpStatus: 200,
              responseBody: "{}",
            }),
          ).resolves.toStrictEqual({ status: "ignored" });
          return makeEphemeralResponse(req.taskId, {
            egress: {
              requests: [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 200,
                },
              ],
              requestsTruncated: false,
              deniedCount: 0,
            },
          });
        },
      },
      {
        name: "exitCode 1 without upstream 4xx/5xx error",
        run: (req) => {
          return makeEphemeralResponse(req.taskId, {
            exitCode: 1,
          });
        },
      },
      {
        name: "completed task without host-observed usage 200 even if guest writes stdout",
        run: (req) => {
          return makeEphemeralResponse(req.taskId, {
            stdout: "unexpected guest stdout",
            egress: {
              requests: [],
              requestsTruncated: false,
              deniedCount: 0,
            },
          });
        },
      },
    ];

    for (const testCase of invalidCases) {
      server.use(
        http.post(runner.url, async ({ request }) => {
          const body = (await request.json()) as IncomingEphemeralRequest;
          return HttpResponse.json(await testCase.run(body));
        }),
      );
      const listed = await accept(
        member.main().list({ headers, query: { refresh: "true" } }),
        [200],
      );
      expect(
        listed.body.modelProviders[0]?.subscriptionUsage,
        testCase.name,
      ).toBeNull();
    }

    // Seed a warm reset-credit expiry so the next forced refresh sets allowDetails=false,
    // then verify the webhook rejects reset_credit_details and task validation rejects excluded egress.
    const warmExpiry = new Date(now() + 7_200_000).toISOString();
    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, {
            usedPercent: 33,
            excludeDetails: false,
            nextExpiresAt: warmExpiry,
          }),
        );
      }),
    );
    const warmed = await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(
      warmed.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(33);
    expect(
      warmed.body.modelProviders[0]?.subscriptionResetCreditsNextExpiresAt,
    ).toBe(warmExpiry);

    let sawExcludeFlag = false;
    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        sawExcludeFlag = body.workload.argv.includes(
          "--exclude-reset-credit-details",
        );
        const token = body.egress?.observationToken;
        // Token carries allowDetails=false, so a reset_credit_details webhook must be ignored.
        await expect(
          postEphemeralWebhook(token!, {
            endpoint: "reset_credit_details",
            observedAtMs: now(),
            httpStatus: 200,
            responseBody: makeChatgptDetailsJson(
              new Date(now() + 1_000_000).toISOString(),
            ),
          }),
        ).resolves.toStrictEqual({ status: "ignored" });
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            excludeDetails: false,
          }),
        );
      }),
    );
    const rejectedExcluded = await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(sawExcludeFlag).toBeTruthy();
    expect(
      rejectedExcluded.body.modelProviders[0]?.subscriptionUsage,
    ).toBeNull();
    // Original warm expiry remains intact after rejected details webhook.
    const warmAfterRejected = await accept(
      member.main().list({ headers }),
      [200],
    );
    expect(
      warmAfterRejected.body.modelProviders[0]
        ?.subscriptionResetCreditsNextExpiresAt,
    ).toBe(warmExpiry);
    expect(direct.calls).toBe(0);
  });

  it("coordinates 429 Retry-After, paired-401 cooldowns, consume/rebind invalidation, and zero-count expiry revocation", async () => {
    const start = Date.UTC(2030, 5, 3, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    let seenArgv: readonly string[] = [];
    const mountTaskHandler = (
      respond: (
        req: IncomingEphemeralRequest,
        excluded: boolean,
      ) => Promise<Record<string, unknown>>,
    ) => {
      server.use(
        http.post(runner.url, async ({ request }) => {
          const body = (await request.json()) as IncomingEphemeralRequest;
          seenArgv = body.workload.argv;
          return HttpResponse.json(
            await respond(
              body,
              body.workload.argv.includes("--exclude-reset-credit-details"),
            ),
          );
        }),
      );
    };

    // 1) Details returns 429 Retry-After: 120 while usage succeeds -> usage cached, cooldown active.
    mountTaskHandler(async (req, excluded) => {
      return await simulateSuccessfulEphemeralTask(req, {
        availableCount: 2,
        excludeDetails: excluded,
        sendDetailsWebhook: false,
        egress: {
          requests: excluded
            ? [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 200,
                },
              ]
            : [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 200,
                },
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/rate-limit-reset-credits",
                  status: 429,
                  retryAfterSeconds: 120,
                },
              ],
          requestsTruncated: false,
          deniedCount: 0,
        },
      });
    });

    const created = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-rl" }),
          },
        },
      }),
      [201],
    );
    expect(created.body.provider.subscriptionResetCredits).toBe(2);
    expect(
      created.body.provider.subscriptionResetCreditsNextExpiresAt,
    ).toBeNull();
    expect(seenArgv).not.toContain("--exclude-reset-credit-details");

    // 2) 90s later: within 120s Retry-After cooldown -> details excluded.
    mockNow(start + 90_000);
    await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(seenArgv).toContain("--exclude-reset-credit-details");

    // 3) 121s later: cooldown expired -> paired 401 failure sets 60s details cooldown.
    mockNow(start + 121_000);
    mountTaskHandler(async (req) => {
      const token = req.egress?.observationToken;
      await expect(
        postEphemeralWebhook(token!, {
          endpoint: "usage",
          observedAtMs: now(),
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      return makeEphemeralResponse(req.taskId, {
        exitCode: 1,
        egress: {
          requests: [
            {
              host: "chatgpt.com",
              method: "GET",
              path: "/backend-api/wham/usage",
              status: 401,
            },
            {
              host: "chatgpt.com",
              method: "GET",
              path: "/backend-api/wham/rate-limit-reset-credits",
              status: 401,
            },
          ],
          requestsTruncated: false,
          deniedCount: 0,
        },
      });
    });
    await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(seenArgv).not.toContain("--exclude-reset-credit-details");

    // 4) 10s after paired 401: details cooldown is active even though probe errored.
    mockNow(start + 131_000);
    const freshExpiry = new Date(start + 7_200_000).toISOString();
    mountTaskHandler(async (req, excluded) => {
      return await simulateSuccessfulEphemeralTask(req, {
        availableCount: 2,
        excludeDetails: excluded,
        nextExpiresAt: excluded ? null : freshExpiry,
      });
    });
    await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(seenArgv).toContain("--exclude-reset-credit-details");

    // 5) Re-binding the account invalidates cooldown immediately -> details fetched.
    const rebound = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-rl" }),
          },
        },
      }),
      [200],
    );
    expect(seenArgv).not.toContain("--exclude-reset-credit-details");
    expect(rebound.body.provider.subscriptionResetCreditsNextExpiresAt).toBe(
      freshExpiry,
    );

    // 6) Consuming a reset credit invalidates warm expiry -> next refresh fetches details again.
    server.use(
      http.post(DIRECT_CONSUME_URL, () => {
        return HttpResponse.error();
      }),
    );
    await member.byType().resetSubscriptionUsage({
      headers,
      params: { type: "codex-oauth-token" },
      body: { idempotencyKey: randomUUID() },
    });
    const postConsumeExpiry = new Date(start + 10_800_000).toISOString();
    mountTaskHandler(async (req, excluded) => {
      return await simulateSuccessfulEphemeralTask(req, {
        availableCount: 1,
        excludeDetails: excluded,
        nextExpiresAt: excluded ? null : postConsumeExpiry,
      });
    });
    const afterConsume = await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(seenArgv).not.toContain("--exclude-reset-credit-details");
    expect(
      afterConsume.body.modelProviders[0]
        ?.subscriptionResetCreditsNextExpiresAt,
    ).toBe(postConsumeExpiry);

    // 7) Usage returning availableCount === 0 revokes warm expiry -> subsequent probe re-fetches.
    mountTaskHandler(async (req, excluded) => {
      return await simulateSuccessfulEphemeralTask(req, {
        availableCount: 0,
        excludeDetails: excluded,
        nextExpiresAt: null,
      });
    });
    const zeroCount = await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(seenArgv).toContain("--exclude-reset-credit-details");
    expect(
      zeroCount.body.modelProviders[0]?.subscriptionResetCreditsNextExpiresAt,
    ).toBeNull();

    mountTaskHandler(async (req, excluded) => {
      return await simulateSuccessfulEphemeralTask(req, {
        availableCount: 1,
        excludeDetails: excluded,
        nextExpiresAt: excluded ? null : postConsumeExpiry,
      });
    });
    await accept(
      member.main().list({ headers, query: { refresh: "true" } }),
      [200],
    );
    expect(seenArgv).not.toContain("--exclude-reset-credit-details");
    expect(direct.calls).toBe(0);
  });

  it("backs off automatic list reads via usageRetryAfterMs after an ephemeral 401", async () => {
    const start = Date.UTC(2030, 5, 4, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    let ephemeralCalls = 0;
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        const token = body.egress?.observationToken;
        await expect(
          postEphemeralWebhook(token!, {
            endpoint: "usage",
            observedAtMs: now(),
            httpStatus: 401,
          }),
        ).resolves.toStrictEqual({ status: "auth_rejected" });
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            exitCode: 1,
            egress: {
              requests: [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 401,
                },
              ],
              requestsTruncated: false,
              deniedCount: 0,
            },
          }),
        );
      }),
    );

    // Initial bind hits ephemeral 401 -> persists account and arms usageRetryAfterMs.
    const created = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-401-backoff" }),
          },
        },
      }),
      [201],
    );
    expect(created.body.provider.subscriptionUsage).toBeNull();
    expect(ephemeralCalls).toBe(1);

    // Even with an empty usage cache 10m later, automatic list must not re-dispatch.
    mockNow(start + 10 * 60_000);
    await accept(member.main().list({ headers }), [200]);
    expect(ephemeralCalls).toBe(1);
    expect(direct.calls).toBe(0);
  });

  it("ignores guest exit failure when host egress did not observe 401", async () => {
    const start = Date.UTC(2030, 5, 4, 15, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    let ephemeralCalls = 0;
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            exitCode: 1,
            stdout: "unexpected guest error output",
            egress: {
              requests: [
                {
                  host: "chatgpt.com",
                  method: "GET",
                  path: "/backend-api/wham/usage",
                  status: 200,
                },
              ],
              requestsTruncated: false,
              deniedCount: 0,
            },
          }),
        );
      }),
    );

    const created = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-spoof-401" }),
          },
        },
      }),
      [201],
    );
    expect(created.body.provider.subscriptionUsage).toBeNull();
    expect(ephemeralCalls).toBe(1);

    // Without a host-observed 401, usageRetryAfterMs must NOT be armed:
    // the very next automatic list immediately retries and caches the real snapshot.
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, { usedPercent: 22 }),
        );
      }),
    );
    const nextList = await accept(member.main().list({ headers }), [200]);
    expect(ephemeralCalls).toBe(2);
    expect(
      nextList.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(22);
    expect(direct.calls).toBe(0);
  });

  it("coalesces concurrent refreshes into one ephemeral task and never falls back to direct ChatGPT calls on failure", async () => {
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    let ephemeralCalls = 0;
    const gate = deferred<void>();
    const started = deferred<void>();

    // First bind while runner is unavailable -> binding still succeeds (201) with zero direct calls.
    server.use(
      http.post(runner.url, () => {
        ephemeralCalls += 1;
        return HttpResponse.json({ error: "busy" }, { status: 503 });
      }),
    );

    const created = await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-join" }),
          },
        },
      }),
      [201],
    );
    expect(created.body.created).toBeTruthy();
    expect(ephemeralCalls).toBe(1);
    expect(direct.calls).toBe(0);

    // Now make runner succeed behind a gate and fire two concurrent list misses.
    ephemeralCalls = 0;
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        started.resolve();
        await gate.promise;
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, { usedPercent: 55 }),
        );
      }),
    );

    const req1 = member.main().list({ headers });
    await started.promise;
    const req2 = member.main().list({ headers });
    gate.resolve();

    const [res1, res2] = await Promise.all([
      accept(req1, [200]),
      accept(req2, [200]),
    ]);
    expect(ephemeralCalls).toBe(1);
    expect(direct.calls).toBe(0);
    expect(
      res1.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(55);
    expect(
      res2.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(55);
  });

  it("returns fresh quota and details to a forced caller joining between ephemeral usage webhook and finalization", async () => {
    const start = Date.UTC(2030, 5, 5, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    // Seed two Codex accounts while runner is unavailable so both IDs exist.
    server.use(
      http.post(runner.url, () => {
        return HttpResponse.json({ error: "busy" }, { status: 503 });
      }),
    );
    const firstId = await connectCodexAccountViaDeviceAuth(
      member.actor,
      "acct-mid-join-1",
    );
    const secondId = await connectCodexAccountViaDeviceAuth(
      member.actor,
      "acct-mid-join-2",
    );

    const futureExpiry = new Date(start + 7_200_000).toISOString();
    const usagePublished = deferred<void>();
    const releaseDetailsAndFinish = deferred<void>();
    const dispatched: string[] = [];

    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        const externalId = readExternalAccountIdFromBody(body);
        dispatched.push(externalId);
        if (externalId === "acct-mid-join-1") {
          const token = body.egress?.observationToken;
          expect(token).toMatch(/^vm0_sub_usage_/u);

          await expect(
            postEphemeralWebhook(token!, {
              endpoint: "usage",
              observedAtMs: now(),
              httpStatus: 200,
              responseBody: makeChatgptUsageJson({
                usedPercent: 88,
                availableCount: 2,
              }),
            }),
          ).resolves.toStrictEqual({ status: "published" });
          usagePublished.resolve();

          await releaseDetailsAndFinish.promise;
          await expect(
            postEphemeralWebhook(token!, {
              endpoint: "reset_credit_details",
              observedAtMs: now(),
              httpStatus: 200,
              responseBody: makeChatgptDetailsJson(futureExpiry),
            }),
          ).resolves.toStrictEqual({ status: "published" });

          return HttpResponse.json(makeEphemeralResponse(body.taskId));
        }
        // Dispatching acct-mid-join-2 proves the concurrent forced list already
        // read acct-mid-join-1's mid-flight row (after usage webhook, before finalize).
        releaseDetailsAndFinish.resolve();
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, {
            usedPercent: 12,
            availableCount: 0,
            nextExpiresAt: null,
          }),
        );
      }),
    );

    const firstDetail = member.subscriptionById().get({
      headers,
      params: { id: firstId },
    });
    await usagePublished.promise;

    const forcedList = member.main().list({
      headers,
      query: { refresh: "true" },
    });

    const [detailRes, listRes] = await Promise.all([
      accept(firstDetail, [200]),
      accept(forcedList, [200]),
    ]);
    expect(dispatched).toStrictEqual(["acct-mid-join-1", "acct-mid-join-2"]);
    expect(direct.calls).toBe(0);
    expect(detailRes.body.subscriptionUsage?.fiveHour?.usedPercent).toBe(88);
    expect(detailRes.body.subscriptionResetCreditsNextExpiresAt).toBe(
      futureExpiry,
    );
    const listedFirst = listRes.body.modelProviders.find((provider) => {
      return provider.id === firstId;
    });
    const listedSecond = listRes.body.modelProviders.find((provider) => {
      return provider.id === secondId;
    });
    expect(listedFirst?.subscriptionUsage?.fiveHour?.usedPercent).toBe(88);
    expect(listedFirst?.subscriptionResetCreditsNextExpiresAt).toBe(
      futureExpiry,
    );
    expect(listedSecond?.subscriptionUsage?.fiveHour?.usedPercent).toBe(12);
  });

  it("bounds 3+ due Codex accounts to concurrency 2 active-first while preserving response order", async () => {
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    // Bind three distinct Codex accounts via device-auth while runner is unavailable
    // (verifies device-auth inherits persist-first + empty cache).
    server.use(
      http.post(runner.url, () => {
        return HttpResponse.json({ error: "unavailable" }, { status: 503 });
      }),
    );

    const accountIds = ["acct-one", "acct-two", "acct-three"] as const;
    const createdIds: string[] = [];
    for (const accountId of accountIds) {
      createdIds.push(
        await connectCodexAccountViaDeviceAuth(member.actor, accountId),
      );
    }

    // Activate the third account explicitly so it must be dispatched first.
    await accept(
      member.accountById().activate({
        headers,
        params: { id: createdIds[2]! },
      }),
      [200],
    );

    let inFlight = 0;
    let maxInFlight = 0;
    const dispatchedAccounts: string[] = [];
    const gates = new Map<string, ReturnType<typeof deferred<void>>>();
    const firstTwoStarted = deferred<void>();

    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        const externalId = readExternalAccountIdFromBody(body);
        dispatchedAccounts.push(externalId);
        inFlight += 1;
        maxInFlight = Math.max(maxInFlight, inFlight);
        if (dispatchedAccounts.length === 2) {
          firstTwoStarted.resolve();
        }
        const slotGate = deferred<void>();
        gates.set(externalId, slotGate);
        if (dispatchedAccounts.length <= 2) {
          await slotGate.promise;
        }
        inFlight -= 1;
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, {
            usedPercent:
              externalId === "acct-three"
                ? 30
                : externalId === "acct-one"
                  ? 10
                  : 20,
          }),
        );
      }),
    );

    const listPromise = member.main().list({ headers });
    await firstTwoStarted.promise;

    expect(maxInFlight).toBe(2);
    expect(dispatchedAccounts).toHaveLength(2);
    expect(new Set(dispatchedAccounts)).toStrictEqual(
      new Set(["acct-three", "acct-one"]),
    );

    for (const slotGate of gates.values()) {
      slotGate.resolve();
    }

    const listed = await accept(listPromise, [200]);
    expect(maxInFlight).toBe(2);
    expect(dispatchedAccounts).toHaveLength(3);
    expect(direct.calls).toBe(0);
    expect(
      listed.body.modelProviders.map((provider) => {
        return {
          id: provider.id,
          isActive: provider.isActive,
          usedPercent: provider.subscriptionUsage?.fiveHour?.usedPercent,
        };
      }),
    ).toStrictEqual([
      { id: createdIds[2], isActive: true, usedPercent: 30 },
      { id: createdIds[0], isActive: false, usedPercent: 10 },
      { id: createdIds[1], isActive: false, usedPercent: 20 },
    ]);
  });

  it("aborts 3-account bounded refresh cleanly without claiming or locking the queued third account", async () => {
    const runner = await setupOfficialRunner();
    const member = await setupMember(true);
    const direct = blockDirectChatgpt();

    server.use(
      http.post(runner.url, () => {
        return HttpResponse.json({ error: "unavailable" }, { status: 503 });
      }),
    );

    const accountIds = [
      "acct-abort-1",
      "acct-abort-2",
      "acct-abort-3",
    ] as const;
    const createdIds: string[] = [];
    for (const accountId of accountIds) {
      createdIds.push(
        await connectCodexAccountViaDeviceAuth(member.actor, accountId),
      );
    }

    await accept(
      member.accountById().activate({
        headers,
        params: { id: createdIds[2]! },
      }),
      [200],
    );

    const dispatchedAccounts: string[] = [];
    const firstTwoStarted = deferred<void>();
    const release = deferred<void>();

    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        const externalId = readExternalAccountIdFromBody(body);
        dispatchedAccounts.push(externalId);
        if (dispatchedAccounts.length === 2) {
          firstTwoStarted.resolve();
        }
        await release.promise;
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, { excludeDetails: false }),
        );
      }),
    );

    const controller = new AbortController();
    member.session();
    const abortableClient = setupApp({
      context,
      routes,
      signal: AbortSignal.any([context.signal, controller.signal]),
      rethrowErrors: true,
    })(personalModelProvidersMainContract);

    const pending = settleIncludingAbort(abortableClient.list({ headers }));
    await firstTwoStarted.promise;

    expect(dispatchedAccounts).toHaveLength(2);
    expect(new Set(dispatchedAccounts)).toStrictEqual(
      new Set(["acct-abort-3", "acct-abort-1"]),
    );

    const reason = new DOMException("Caller aborted", "AbortError");
    controller.abort(reason);
    release.resolve();

    await expect(pending).resolves.toStrictEqual({ ok: false, error: reason });
    expect(new Set(dispatchedAccounts)).toStrictEqual(
      new Set(["acct-abort-3", "acct-abort-1"]),
    );
    expect(dispatchedAccounts).toHaveLength(2);

    // Immediately list again: if the 3rd account had a dangling pendingRead claim,
    // it would not be claimed and refreshed immediately.
    const followUpDispatches: string[] = [];
    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        const externalId = readExternalAccountIdFromBody(body);
        followUpDispatches.push(externalId);
        return HttpResponse.json(
          await simulateSuccessfulEphemeralTask(body, { usedPercent: 66 }),
        );
      }),
    );
    const followUp = await accept(member.main().list({ headers }), [200]);
    expect(followUpDispatches).toContain("acct-abort-2");
    expect(
      followUp.body.modelProviders.find((provider) => {
        return provider.id === createdIds[1];
      })?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(66);
    expect(direct.calls).toBe(0);
  });

  it("keeps direct ChatGPT path unchanged when the rollout switch is off", async () => {
    const runner = await setupOfficialRunner();
    const member = await setupMember(false);

    let directUsageCalls = 0;
    let ephemeralCalls = 0;
    server.use(
      http.get(DIRECT_USAGE_URL, () => {
        directUsageCalls += 1;
        return HttpResponse.json({
          plan_type: "plus",
          rate_limit: {
            primary_window: {
              used_percent: 15,
              limit_window_seconds: FIVE_HOURS,
              reset_at: Math.floor(now() / 1000) + 3600,
            },
          },
        });
      }),
      http.get(DIRECT_DETAILS_URL, () => {
        return HttpResponse.json({ credits: [] });
      }),
      http.post(runner.url, () => {
        ephemeralCalls += 1;
        return HttpResponse.json({}, { status: 500 });
      }),
    );

    await accept(
      member.main().upsert({
        headers,
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: codexAuthJson({ accountId: "acct-direct" }),
          },
        },
      }),
      [201],
    );
    const listed = await accept(member.main().list({ headers }), [200]);
    expect(ephemeralCalls).toBe(0);
    expect(directUsageCalls).toBeGreaterThanOrEqual(1);
    expect(
      listed.body.modelProviders[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(15);
  });
});
