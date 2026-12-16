import { randomUUID } from "node:crypto";
import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { runnersHeartbeatContract } from "@okouai/api-contracts/contracts/runners";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import type { infer as zInfer } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { featureSwitchesRoutes } from "../feature-switches";
import { claudeCodeDeviceAuthRoutes } from "../model-provider-device-auth";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { runnersRoutes } from "../runners";
import { createRouteMocks } from "./helpers/route-test";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";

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
  readonly limits: { readonly timeoutMs: number };
  readonly workload: { readonly argv: readonly string[] };
  readonly egress?: {
    readonly rules: readonly Record<string, unknown>[];
  };
  readonly capture: {
    readonly stdoutMaxBytes: number;
    readonly stderrMaxBytes: number;
  };
}

interface EphemeralEgressObservation {
  readonly host: string;
  readonly method: string;
  readonly path: string;
  readonly status: number | null;
  readonly responseBody?: string;
  readonly responseBodyTruncated?: boolean;
}

interface EphemeralEgressSummary {
  readonly requests: readonly EphemeralEgressObservation[];
  readonly requestsTruncated: boolean;
  readonly deniedCount: number;
}

const context = testContext();
const mocks = createRouteMocks(context);

const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const ANTHROPIC_HOST = "api.anthropic.com";
const CLAUDE_USAGE_PATH = "/api/oauth/usage";
const DIRECT_CLAUDE_TOKEN_URL = "https://platform.claude.com/v1/oauth/token";
const DIRECT_CLAUDE_PROFILE_URL = "https://api.anthropic.com/api/oauth/profile";
const DIRECT_CLAUDE_USAGE_URL = "https://api.anthropic.com/api/oauth/usage";
const AUTH_RETRY_AFTER_MS = 60 * 60 * 1000;

const routes = Object.freeze([
  ...claudeCodeDeviceAuthRoutes,
  ...featureSwitchesRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProviderAccountRoutes,
  ...runnersRoutes,
]);

function officialRunnerHeaders() {
  return {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
}

function app(signal?: AbortSignal) {
  return setupApp({ context, routes, signal });
}

async function registerRunner(options: {
  readonly group: string;
  readonly runnerId?: string;
  readonly runnerHostname?: string;
  readonly snapshotGeneration?: number;
  readonly snapshotSequence?: number;
  readonly mode?: RunnerHeartbeatBody["mode"];
}): Promise<RegisteredRunner> {
  const runnerId = options.runnerId ?? randomUUID();
  const runnerHostname =
    options.runnerHostname ??
    `claude-eph-${randomUUID().slice(0, 8)}.runner.vm0.ai`;

  await accept(
    app()(runnersHeartbeatContract).heartbeat({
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
        allocatedVcpu: 8,
        allocatedMemoryMb: 16_384,
        runningCount: 4,
        admittableProfiles: [],
        heldSandboxStates: [],
        heldHomeStates: [],
        activeReuseProducers: [],
        mode: options.mode ?? "running",
        ingressServiceActive: true,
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
    group ?? `vm0/claude-ephemeral-${randomUUID().slice(0, 8)}`;
  mockOptionalEnv("RUNNER_DEFAULT_GROUP", resolvedGroup);
  return await registerRunner({ group: resolvedGroup });
}

function makeStructuredClaudeUsageBody(options: {
  readonly sessionPercent: number;
  readonly weeklyPercent: number;
  readonly fiveHourResetAt: string;
  readonly weeklyResetAt: string;
  readonly modelPercent?: number;
}): string {
  return JSON.stringify({
    five_hour: {
      utilization: options.sessionPercent,
      resets_at: options.fiveHourResetAt,
    },
    seven_day: {
      utilization: options.weeklyPercent,
      resets_at: options.weeklyResetAt,
    },
    limits: [
      {
        kind: "session",
        percent: options.sessionPercent,
        resets_at: options.fiveHourResetAt,
      },
      {
        kind: "weekly_all",
        percent: options.weeklyPercent,
        resets_at: options.weeklyResetAt,
      },
      ...(options.modelPercent === undefined
        ? []
        : [
            {
              kind: "weekly_scoped",
              is_active: false,
              percent: options.modelPercent,
              resets_at: options.weeklyResetAt,
              scope: {
                model: {
                  id: "claude-opus-5",
                  display_name: "Opus",
                },
              },
            },
          ]),
    ],
  });
}

function makeEphemeralResponse(
  taskId: string,
  options: {
    readonly usageBody?: string;
    readonly status?: "completed" | "timed_out" | "failed";
    readonly exitCode?: number | null;
    readonly egress?: EphemeralEgressSummary;
  } = {},
) {
  const fiveHourResetAt = new Date(now() + 3 * 3_600_000).toISOString();
  const weeklyResetAt = new Date(now() + 4 * 24 * 3_600_000).toISOString();
  const egress: EphemeralEgressSummary = options.egress ?? {
    requests: [
      {
        host: ANTHROPIC_HOST,
        method: "GET",
        path: CLAUDE_USAGE_PATH,
        status: 200,
        responseBody:
          options.usageBody ??
          makeStructuredClaudeUsageBody({
            sessionPercent: 25,
            weeklyPercent: 40,
            fiveHourResetAt,
            weeklyResetAt,
          }),
      },
    ],
    requestsTruncated: false,
    deniedCount: 0,
  };
  return {
    taskId,
    status: options.status ?? "completed",
    exitCode: options.exitCode === undefined ? 0 : options.exitCode,
    stdout: "",
    stderr: "",
    stdoutTruncated: false,
    stderrTruncated: false,
    files: [],
    egress,
  };
}

function mockClaudeOAuthAndProfile(
  options: {
    readonly accessToken?: string;
    readonly accountUuid?: string;
    readonly orgUuid?: string;
    readonly email?: string;
    readonly orgName?: string;
    readonly organizationType?: string;
    readonly rateLimitTier?: string;
    readonly hasClaudePro?: boolean;
  } = {},
) {
  const accessToken =
    options.accessToken ?? `sk-ant-oat01-${randomUUID().slice(0, 8)}`;
  const profileCalls = { count: 0 };
  const directUsageCalls = { count: 0 };
  let directUsageResponder: (() => Response) | null = null;

  server.use(
    http.post(DIRECT_CLAUDE_TOKEN_URL, () => {
      return HttpResponse.json({ access_token: accessToken });
    }),
    http.get(DIRECT_CLAUDE_PROFILE_URL, () => {
      profileCalls.count += 1;
      return HttpResponse.json({
        account: {
          uuid: options.accountUuid ?? "acct-uuid-1",
          email: options.email ?? "ultra@example.com",
          has_claude_max: options.organizationType === "claude_max",
          has_claude_pro: options.hasClaudePro ?? false,
        },
        organization: {
          uuid: options.orgUuid ?? "org-uuid-1",
          name: options.orgName ?? "Ultra Workspace",
          organization_type: options.organizationType ?? "claude_max",
          rate_limit_tier: options.rateLimitTier ?? "default_claude_max_20x",
        },
      });
    }),
    http.get(DIRECT_CLAUDE_USAGE_URL, () => {
      directUsageCalls.count += 1;
      if (directUsageResponder) {
        return directUsageResponder();
      }
      return HttpResponse.json({ error: "direct_blocked" }, { status: 500 });
    }),
  );

  return {
    accessToken,
    profileCalls,
    directUsageCalls,
    allowDirectUsage(body: Record<string, unknown>) {
      directUsageResponder = () => {
        return HttpResponse.json(body);
      };
    },
  };
}

async function setupMember(options: {
  readonly enableSandboxSubscriptionUsage: boolean;
}) {
  const userId = `user_claude_eph_${randomUUID().slice(0, 8)}`;
  const orgId = createUniqueStaffOrgIdFixture();
  const session = () => {
    mocks.clerk.session(userId, orgId);
  };
  session();
  await accept(
    app()(featureSwitchesContract).update({
      headers,
      body: {
        switches: {
          [FeatureSwitchKey.SandboxSubscriptionUsage]:
            options.enableSandboxSubscriptionUsage,
        },
      },
    }),
    [200],
  );
  return {
    userId,
    orgId,
    session,
    setSwitches: async (switches: Record<string, boolean>) => {
      session();
      await accept(
        app()(featureSwitchesContract).update({
          headers,
          body: { switches },
        }),
        [200],
      );
    },
    completeSignIn: async (signInOptions?: {
      readonly mode?: "add" | "reconnect";
      readonly modelProviderId?: string;
    }) => {
      session();
      const api = app()(claudeCodeDeviceAuthContract);
      const started = await accept(
        api.start({
          headers,
          body: { scope: "personal", ...signInOptions },
        }),
        [200],
      );
      const state =
        new URL(started.body.browserUrl).searchParams.get("state") ?? "";
      const completed = await accept(
        api.complete({
          headers,
          body: {
            sessionToken: started.body.sessionToken,
            authorizationCode: `claude-code-${randomUUID().slice(0, 8)}#${state}`,
          },
        }),
        [200],
      );
      return completed.body.provider;
    },
    listProviders: async (refresh = false) => {
      session();
      const res = await accept(
        app()(personalModelProvidersMainContract).list({
          headers,
          ...(refresh ? { query: { refresh: "true" as const } } : {}),
        }),
        [200],
      );
      return res.body.modelProviders.filter((row) => {
        return row.type === "claude-code-oauth-token";
      });
    },
    listThirdParty: async (refresh = false) => {
      session();
      const res = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers,
          ...(refresh ? { query: { refresh: "true" as const } } : {}),
        }),
        [200],
      );
      return res.body.subscriptions.filter((row) => {
        return row.type === "claude-code-oauth-token";
      });
    },
    getSubscription: async (id: string) => {
      session();
      const res = await accept(
        app()(personalSubscriptionsContract).get({
          headers,
          params: { id },
        }),
        [200],
      );
      return res.body;
    },
  };
}

describe("Claude Code ephemeral subscription usage routes", () => {
  beforeEach(() => {
    mockSecretKmsHttp();
    mockOptionalEnv("CLAUDE_CODE_OAUTH_CLIENT_ID", "claude-client.example");
  });

  afterEach(() => {
    clearMockNow();
  });

  it("pairs binding profile verification with bounded-2s EphemeralTask, serves warm hits, and preserves verified ultra plan across routine ephemeral refreshes with zero profile calls", async () => {
    const start = Date.UTC(2030, 9, 1, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember({ enableSandboxSubscriptionUsage: true });
    const oauth = mockClaudeOAuthAndProfile({
      accessToken: "sk-ant-oat01-ultra-token",
      email: "ultra@example.com",
      orgName: "Ultra Workspace",
      organizationType: "claude_max",
      rateLimitTier: "default_claude_max_20x",
    });

    const fiveHourResetAt = new Date(start + 3 * 3_600_000).toISOString();
    const weeklyResetAt = new Date(start + 5 * 24 * 3_600_000).toISOString();
    const seenRequests: IncomingEphemeralRequest[] = [];
    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        seenRequests.push(body);
        if (seenRequests.length === 1) {
          // Binding: verify non-truncated earlier observation wins over truncated later repeat.
          return HttpResponse.json(
            makeEphemeralResponse(body.taskId, {
              egress: {
                requests: [
                  {
                    host: ANTHROPIC_HOST,
                    method: "GET",
                    path: CLAUDE_USAGE_PATH,
                    status: 200,
                    responseBody: makeStructuredClaudeUsageBody({
                      sessionPercent: 0,
                      weeklyPercent: 12,
                      fiveHourResetAt,
                      weeklyResetAt,
                      modelPercent: 30,
                    }),
                  },
                  {
                    host: ANTHROPIC_HOST,
                    method: "GET",
                    path: CLAUDE_USAGE_PATH,
                    status: 200,
                    responseBodyTruncated: true,
                  },
                ],
                requestsTruncated: false,
                deniedCount: 0,
              },
            }),
          );
        }
        // Routine refresh: legacy-only payload with 0% five-hour window.
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            usageBody: JSON.stringify({
              five_hour: { utilization: 0, resets_at: null },
              seven_day: { utilization: 55, resets_at: weeklyResetAt },
            }),
          }),
        );
      }),
    );

    // 1. Binding verifies ultra plan from /api/oauth/profile and warms quota via bounded 2s EphemeralTask.
    const created = await member.completeSignIn();
    expect(oauth.profileCalls.count).toBe(1);
    expect(oauth.directUsageCalls.count).toBe(0);
    expect(seenRequests).toHaveLength(1);
    expect(created).toMatchObject({
      type: "claude-code-oauth-token",
      accountEmail: "ultra@example.com",
      workspaceName: "Ultra Workspace",
      planType: "ultra",
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: weeklyResetAt,
    });

    const signInReq = seenRequests[0];
    expect(signInReq?.limits.timeoutMs).toBeLessThanOrEqual(1800);
    const signInGuestTimeout = Number(
      signInReq?.workload.argv[
        (signInReq.workload.argv.indexOf("--timeout-ms") ?? -1) + 1
      ],
    );
    expect(signInGuestTimeout).toBeGreaterThanOrEqual(1000);
    expect(signInGuestTimeout).toBeLessThanOrEqual(1550);

    // 2. Immediate list reads hit warm cache with zero extra EphemeralTask or profile calls.
    const providers = await member.listProviders();
    const thirdParty = await member.listThirdParty();
    expect(seenRequests).toHaveLength(1);
    expect(oauth.profileCalls.count).toBe(1);
    expect(oauth.directUsageCalls.count).toBe(0);
    expect(providers[0]).toMatchObject({
      accountEmail: "ultra@example.com",
      workspaceName: "Ultra Workspace",
      planType: "ultra",
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 0,
          remainingPercent: 100,
          resetAt: fiveHourResetAt,
        },
        weekly: {
          usedPercent: 12,
          remainingPercent: 88,
          resetAt: weeklyResetAt,
        },
        modelWindows: [
          {
            key: "claude-opus-5",
            label: "Opus",
            usedPercent: 30,
            remainingPercent: 70,
            resetAt: weeklyResetAt,
          },
        ],
      },
    });
    expect(thirdParty[0]?.planType).toBe("ultra");

    // 3. Routine explicit refresh=true launches exact 1-rule EphemeralTask, makes ZERO /api/oauth/profile calls,
    //    and preserves verified planType ("ultra"), accountEmail, and workspaceName.
    const refreshed = await member.listProviders(true);
    expect(seenRequests).toHaveLength(2);
    expect(oauth.profileCalls.count).toBe(1);
    expect(oauth.directUsageCalls.count).toBe(0);
    expect(refreshed[0]).toMatchObject({
      accountEmail: "ultra@example.com",
      workspaceName: "Ultra Workspace",
      planType: "ultra",
      subscriptionUsage: {
        fiveHour: { usedPercent: 0, remainingPercent: 100, resetAt: null },
        weekly: {
          usedPercent: 55,
          remainingPercent: 45,
          resetAt: weeklyResetAt,
        },
      },
    });
    expect(seenRequests[1]).toStrictEqual({
      taskId: expect.any(String),
      limits: { timeoutMs: 18_000 },
      workload: {
        argv: [
          "/usr/local/bin/guest-agent",
          "subscription-usage",
          "claude",
          "--timeout-ms",
          "14000",
        ],
      },
      egress: {
        rules: [
          {
            scheme: "https",
            host: ANTHROPIC_HOST,
            methods: ["GET"],
            exactPaths: [CLAUDE_USAGE_PATH],
            injectHeaders: {
              authorization: "Bearer sk-ant-oat01-ultra-token",
            },
            stripHeaders: ["cookie"],
            captureResponseBody: true,
          },
        ],
      },
      capture: {
        stdoutMaxBytes: 0,
        stderrMaxBytes: 0,
      },
    });
  });

  it("arms 60m cooldown on host-observed 401 and 403 even when guest exits 0, preserves verified planType and cached quota, and bypasses on explicit refresh", async () => {
    const start = Date.UTC(2030, 9, 2, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupMember({ enableSandboxSubscriptionUsage: true });
    mockClaudeOAuthAndProfile({
      accessToken: "sk-ant-oat01-max-token",
      accountUuid: "acct-max-1",
      orgUuid: "org-max-1",
      email: "max@example.com",
      orgName: "Max Org",
      organizationType: "claude_max",
      rateLimitTier: "default_claude_max_5x",
    });

    let mode: "ok" | "401_exit0" | "403_exit0" = "ok";
    let ephemeralCalls = 0;
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        if (mode === "401_exit0" || mode === "403_exit0") {
          return HttpResponse.json(
            makeEphemeralResponse(body.taskId, {
              exitCode: 0,
              egress: {
                requests: [
                  {
                    host: ANTHROPIC_HOST,
                    method: "GET",
                    path: CLAUDE_USAGE_PATH,
                    status: mode === "401_exit0" ? 401 : 403,
                    responseBody: JSON.stringify({ error: "auth_rejected" }),
                  },
                ],
                requestsTruncated: false,
                deniedCount: 0,
              },
            }),
          );
        }
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            usageBody: makeStructuredClaudeUsageBody({
              sessionPercent: 42,
              weeklyPercent: 18,
              fiveHourResetAt: new Date(now() + 3_600_000).toISOString(),
              weeklyResetAt: new Date(now() + 4 * 24 * 3_600_000).toISOString(),
            }),
          }),
        );
      }),
    );

    const created = await member.completeSignIn();
    expect(created.planType).toBe("max");
    expect(ephemeralCalls).toBe(1);

    // Host-observed 401 with exitCode=0 after TTL arms 60m cooldown while preserving verified "max" plan.
    mode = "401_exit0";
    mockNow(start + 6 * 60_000);
    await registerRunner({
      group: runner.group,
      runnerId: runner.runnerId,
      runnerHostname: runner.runnerHostname,
      snapshotSequence: 11,
    });
    const after401 = await member.listProviders();
    expect(ephemeralCalls).toBe(2);
    expect(after401[0]).toMatchObject({
      planType: "max",
      needsReconnect: false,
    });

    // Routine list during cooldown launches ZERO ephemeral tasks.
    mockNow(start + 20 * 60_000);
    await member.listProviders();
    await member.listThirdParty();
    expect(ephemeralCalls).toBe(2);

    // Explicit detail/refresh bypasses cooldown and recovers while preserving "max".
    mode = "ok";
    await registerRunner({
      group: runner.group,
      runnerId: runner.runnerId,
      runnerHostname: runner.runnerHostname,
      snapshotSequence: 12,
    });
    const recovered = await member.getSubscription(created.id);
    expect(ephemeralCalls).toBe(3);
    expect(recovered).toMatchObject({
      planType: "max",
      subscriptionUsage: { fiveHour: { usedPercent: 42 } },
    });

    // Sign-in host-observed 403 preserves verified "pro" plan, arms 60m cooldown, and expires after 60m.
    mode = "403_exit0";
    mockClaudeOAuthAndProfile({
      accessToken: "sk-ant-oat01-pro-token",
      accountUuid: "acct-pro-2",
      orgUuid: "org-pro-2",
      email: "pro@example.com",
      orgName: "Pro Workspace",
      organizationType: "claude_pro",
      rateLimitTier: "default_claude_pro",
      hasClaudePro: true,
    });
    const second = await member.completeSignIn({ mode: "add" });
    expect(second).toMatchObject({
      accountEmail: "pro@example.com",
      planType: "pro",
    });
    expect(ephemeralCalls).toBe(4);
    await member.listProviders();
    expect(ephemeralCalls).toBe(4);

    mode = "ok";
    mockNow(start + 20 * 60_000 + AUTH_RETRY_AFTER_MS + 1000);
    await registerRunner({
      group: runner.group,
      runnerId: runner.runnerId,
      runnerHostname: runner.runnerHostname,
      snapshotSequence: 13,
    });
    const afterCooldown = await member.listProviders();
    expect(ephemeralCalls).toBe(6);
    expect(
      afterCooldown.find((row) => {
        return row.id === second.id;
      }),
    ).toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 42 } },
    });
  });

  it("handles transient upstream/malformed/truncated/missing-200 failures without arming cooldown, coalesces overlapping reads, and rolls back immediately when disabled", async () => {
    const start = Date.UTC(2030, 9, 3, 12, 0, 0);
    mockNow(start);
    const group = `vm0/claude-fail-${randomUUID().slice(0, 8)}`;
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
    const runnerA = await registerRunner({ group });
    const runnerB = await registerRunner({ group });
    const member = await setupMember({ enableSandboxSubscriptionUsage: true });
    const oauth = mockClaudeOAuthAndProfile({
      accessToken: "sk-ant-oat01-fail-token",
      accountUuid: "acct-fail-1",
      orgUuid: "org-fail-1",
      email: "fail@example.com",
      orgName: "Fail Org",
      organizationType: "claude_max",
      rateLimitTier: "default_claude_max_20x",
    });

    // 1. Both runners unavailable during binding -> binding still succeeds with verified ultra plan.
    server.use(
      http.post(runnerA.url, () => {
        return HttpResponse.json({}, { status: 503 });
      }),
      http.post(runnerB.url, () => {
        return HttpResponse.json({}, { status: 503 });
      }),
    );
    const created = await member.completeSignIn();
    expect(created).toMatchObject({
      planType: "ultra",
      accountEmail: "fail@example.com",
    });
    expect(oauth.directUsageCalls.count).toBe(0);

    // 2. Non-auth failures (429, 500, empty {}, malformed JSON, truncated body, missing 200, timed_out)
    //    do NOT arm 60m cooldown and preserve verified ultra plan.
    const failurePayloads: readonly ((
      taskId: string,
    ) => ReturnType<typeof makeEphemeralResponse>)[] = [
      (taskId) => {
        return makeEphemeralResponse(taskId, {
          exitCode: 0,
          egress: {
            requests: [
              {
                host: ANTHROPIC_HOST,
                method: "GET",
                path: CLAUDE_USAGE_PATH,
                status: 429,
                responseBody: '{"error":"rate_limited"}',
              },
            ],
            requestsTruncated: false,
            deniedCount: 0,
          },
        });
      },
      (taskId) => {
        return makeEphemeralResponse(taskId, {
          exitCode: 0,
          egress: {
            requests: [
              {
                host: ANTHROPIC_HOST,
                method: "GET",
                path: CLAUDE_USAGE_PATH,
                status: 500,
                responseBody: "internal error",
              },
            ],
            requestsTruncated: false,
            deniedCount: 0,
          },
        });
      },
      (taskId) => {
        return makeEphemeralResponse(taskId, { usageBody: "{}" });
      },
      (taskId) => {
        return makeEphemeralResponse(taskId, { usageBody: "not-json" });
      },
      (taskId) => {
        return makeEphemeralResponse(taskId, {
          egress: {
            requests: [
              {
                host: ANTHROPIC_HOST,
                method: "GET",
                path: CLAUDE_USAGE_PATH,
                status: 200,
                responseBody: "{}",
                responseBodyTruncated: true,
              },
            ],
            requestsTruncated: false,
            deniedCount: 0,
          },
        });
      },
      (taskId) => {
        return makeEphemeralResponse(taskId, {
          exitCode: 0,
          egress: {
            requests: [],
            requestsTruncated: false,
            deniedCount: 0,
          },
        });
      },
      (taskId) => {
        return makeEphemeralResponse(taskId, {
          status: "timed_out",
          exitCode: null,
        });
      },
    ];

    let currentFailure:
      ((taskId: string) => Record<string, unknown>) | undefined;
    let attempts = 0;
    server.use(
      http.post(runnerA.url, () => {
        return HttpResponse.json({}, { status: 503 });
      }),
      http.post(runnerB.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        attempts += 1;
        return HttpResponse.json(
          currentFailure
            ? currentFailure(body.taskId)
            : makeEphemeralResponse(body.taskId),
        );
      }),
    );

    for (const makeResp of failurePayloads) {
      currentFailure = makeResp;
      const listed = await member.listProviders();
      expect(listed[0]).toMatchObject({
        planType: "ultra",
        subscriptionUsage: null,
      });
    }
    expect(attempts).toBe(failurePayloads.length);

    // 3. Coalesced overlapping list requests launch only 1 EphemeralTask on the healthy runner.
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    let healthyHits = 0;
    server.use(
      http.post(runnerA.url, () => {
        return HttpResponse.json({}, { status: 503 });
      }),
      http.post(runnerB.url, async ({ request }) => {
        healthyHits += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        entered.resolve();
        await release.promise;
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            usageBody: makeStructuredClaudeUsageBody({
              sessionPercent: 33,
              weeklyPercent: 22,
              fiveHourResetAt: new Date(now() + 3_600_000).toISOString(),
              weeklyResetAt: new Date(now() + 4 * 24 * 3_600_000).toISOString(),
            }),
          }),
        );
      }),
    );

    const firstList = member.listProviders();
    await entered.promise;
    const secondList = member.listThirdParty();
    release.resolve();
    const [firstSettled, secondSettled] = await Promise.all([
      settleIncludingAbort(firstList),
      settleIncludingAbort(secondList),
    ]);
    if (!firstSettled.ok || !secondSettled.ok) {
      throw new Error("Expected coalesced Claude list reads to settle cleanly");
    }
    expect(healthyHits).toBe(1);
    expect(firstSettled.value[0]?.planType).toBe("ultra");
    expect(
      secondSettled.value[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(33);

    // 4. Disabling _sandboxSubscriptionUsage immediately rolls back to direct /api/oauth/profile + /api/oauth/usage.
    await member.setSwitches({
      [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
    });
    oauth.allowDirectUsage({
      five_hour: {
        utilization: 77,
        resets_at: new Date(now() + 3_600_000).toISOString(),
      },
      seven_day: {
        utilization: 66,
        resets_at: new Date(now() + 4 * 24 * 3_600_000).toISOString(),
      },
    });
    const rolledBack = await member.listProviders(true);
    expect(healthyHits).toBe(1);
    expect(oauth.directUsageCalls.count).toBe(1);
    expect(rolledBack[0]).toMatchObject({
      planType: "ultra",
      subscriptionUsage: { fiveHour: { usedPercent: 77 } },
    });
  });
});
