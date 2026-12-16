import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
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
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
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
const CLOUD_CODE_HOST = "daily-cloudcode-pa.googleapis.com";
const LOAD_CODE_ASSIST_PATH = "/v1internal:loadCodeAssist";
const QUOTA_SUMMARY_PATH = "/v1internal:retrieveUserQuotaSummary";
const DIRECT_LOAD_CODE_ASSIST =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const DIRECT_QUOTA_SUMMARY =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;
const AUTH_RETRY_AFTER_MS = 60 * 60 * 1000;

const routes = Object.freeze([
  ...antigravityDeviceAuthRoutes,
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
    `agy-eph-${randomUUID().slice(0, 8)}.runner.vm0.ai`;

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
    group ?? `vm0/antigravity-ephemeral-${randomUUID().slice(0, 8)}`;
  mockOptionalEnv("RUNNER_DEFAULT_GROUP", resolvedGroup);
  return await registerRunner({ group: resolvedGroup });
}

function makeLoadBody(tier: { readonly id: string; readonly name: string }) {
  return JSON.stringify({
    cloudaicompanionProject: "agy-project-1",
    currentTier: { id: "standard-tier", name: "Standard" },
    paidTier: tier,
  });
}

function makeQuotaBody(options: {
  readonly remainingFraction: number;
  readonly resetTime: string;
  readonly window?: "5h" | "7d";
}) {
  return JSON.stringify({
    groups: [
      {
        displayName: "Gemini",
        buckets: [
          {
            bucketId: "gemini-primary",
            window: options.window ?? "5h",
            remainingFraction: options.remainingFraction,
            resetTime: options.resetTime,
          },
        ],
      },
    ],
  });
}

function makeEphemeralResponse(
  taskId: string,
  options: {
    readonly loadBody?: string;
    readonly quotaBody?: string;
    readonly status?: "completed" | "timed_out" | "failed";
    readonly exitCode?: number | null;
    readonly egress?: EphemeralEgressSummary;
  } = {},
) {
  const resetTime = new Date(now() + 3 * 3_600_000).toISOString();
  const egress: EphemeralEgressSummary = options.egress ?? {
    requests: [
      {
        host: CLOUD_CODE_HOST,
        method: "POST",
        path: LOAD_CODE_ASSIST_PATH,
        status: 200,
        responseBody:
          options.loadBody ??
          makeLoadBody({ id: "g1-pro-tier", name: "Google AI Pro" }),
      },
      {
        host: CLOUD_CODE_HOST,
        method: "POST",
        path: QUOTA_SUMMARY_PATH,
        status: 200,
        responseBody:
          options.quotaBody ??
          makeQuotaBody({ remainingFraction: 0.6, resetTime }),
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

function extractInjectedAuth(req: IncomingEphemeralRequest): string {
  const firstRule = req.egress?.rules[0] as
    | { readonly injectHeaders?: { readonly authorization?: string } }
    | undefined;
  return firstRule?.injectHeaders?.authorization ?? "";
}

function mockGoogleOAuth(
  options: {
    readonly googleId?: string;
    readonly email?: string;
    readonly initialAccessToken?: string;
  } = {},
) {
  const googleId = options.googleId ?? "4242";
  const email = options.email ?? "pilot@gmail.com";
  const initialToken =
    options.initialAccessToken ?? "test-google-sign-in-access";
  const refreshRequests: URLSearchParams[] = [];
  let revokeRefreshGrant = false;
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") === "refresh_token") {
        refreshRequests.push(form);
        if (revokeRefreshGrant) {
          return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
        }
        return HttpResponse.json({
          access_token: `test-google-refreshed-access-${refreshRequests.length}`,
          expires_in: 3599,
          token_type: "Bearer",
        });
      }
      return HttpResponse.json({
        access_token: initialToken,
        refresh_token: `test-google-refresh-${googleId}`,
        expires_in: 3599,
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/aicode",
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
      return HttpResponse.json({ id: googleId, email });
    }),
  );
  return {
    refreshRequests,
    revokeGrant() {
      revokeRefreshGrant = true;
    },
  };
}

function blockDirectCloudCode() {
  const counter = { calls: 0 };
  server.use(
    http.post(DIRECT_LOAD_CODE_ASSIST, () => {
      counter.calls += 1;
      return HttpResponse.json({ error: "direct_blocked" }, { status: 500 });
    }),
    http.post(DIRECT_QUOTA_SUMMARY, () => {
      counter.calls += 1;
      return HttpResponse.json({ error: "direct_blocked" }, { status: 500 });
    }),
  );
  return counter;
}

async function setupStaffMember(options: {
  readonly enableAntigravityEphemeral: boolean;
}) {
  const userId = `user_agy_eph_${randomUUID().slice(0, 8)}`;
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
          [FeatureSwitchKey.GeminiAntigravity]: true,
          [FeatureSwitchKey.SandboxSubscriptionUsage]:
            options.enableAntigravityEphemeral,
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
      const api = app()(antigravityDeviceAuthContract);
      const started = await accept(
        api.start({
          headers,
          body: signInOptions ?? {},
        }),
        [200],
      );
      const state =
        new URL(started.body.browserUrl).searchParams.get("state") ?? "";
      const redirect = new URL("http://localhost:51121/oauth-callback");
      redirect.searchParams.set("state", state);
      redirect.searchParams.set("code", `4/0Aea-${randomUUID().slice(0, 8)}`);
      const completed = await accept(
        api.complete({
          headers,
          body: {
            sessionToken: started.body.sessionToken,
            authorizationCode: redirect.toString(),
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
        return row.type === "antigravity";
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
        return row.type === "antigravity";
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

describe("Antigravity ephemeral subscription usage routes", () => {
  beforeEach(() => {
    mockSecretKmsHttp();
    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-client-secret");
  });

  afterEach(() => {
    clearMockNow();
  });

  it("sends the exact 5-rule read-only EphemeralTask contract, enforces the 2s sign-in budget, selects non-truncated repeats, and serves warm hits", async () => {
    const start = Date.UTC(2030, 8, 1, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupStaffMember({ enableAntigravityEphemeral: true });
    mockGoogleOAuth();
    const direct = blockDirectCloudCode();

    const resetAt = new Date(start + 3 * 3_600_000).toISOString();
    const seenRequests: IncomingEphemeralRequest[] = [];
    server.use(
      http.post(runner.url, async ({ request }) => {
        const body = (await request.json()) as IncomingEphemeralRequest;
        seenRequests.push(body);
        if (seenRequests.length === 1) {
          // Sign-in: verify repeated loadCodeAssist / retrieveUserQuotaSummary where
          // a later repeat is truncated still picks the earlier non-truncated 200 body.
          return HttpResponse.json(
            makeEphemeralResponse(body.taskId, {
              egress: {
                requests: [
                  {
                    host: CLOUD_CODE_HOST,
                    method: "POST",
                    path: LOAD_CODE_ASSIST_PATH,
                    status: 200,
                    responseBody: makeLoadBody({
                      id: "g1-pro-tier",
                      name: "Google AI Pro",
                    }),
                  },
                  {
                    host: CLOUD_CODE_HOST,
                    method: "POST",
                    path: LOAD_CODE_ASSIST_PATH,
                    status: 200,
                    responseBodyTruncated: true,
                  },
                  {
                    host: CLOUD_CODE_HOST,
                    method: "POST",
                    path: QUOTA_SUMMARY_PATH,
                    status: 200,
                    responseBody: JSON.stringify({
                      groups: [
                        {
                          displayName: "Gemini",
                          buckets: [
                            {
                              bucketId: "gemini-5h-tight",
                              window: "5h",
                              remainingFraction: 0.4,
                              resetTime: resetAt,
                            },
                            {
                              bucketId: "gemini-5h-disabled",
                              window: "5h",
                              remainingFraction: 0,
                              disabled: true,
                              resetTime: resetAt,
                            },
                          ],
                        },
                        {
                          displayName: "Claude & GPT",
                          buckets: [
                            {
                              bucketId: "claude-5h",
                              window: "5h",
                              remainingFraction: 0,
                              resetTime: resetAt,
                            },
                          ],
                        },
                        {
                          displayName: "Gemini Argon Preview",
                          buckets: [
                            {
                              bucketId: "argon-5h",
                              window: "5h",
                              remainingFraction: 0.1,
                              resetTime: resetAt,
                            },
                          ],
                        },
                      ],
                    }),
                  },
                  {
                    host: CLOUD_CODE_HOST,
                    method: "POST",
                    path: QUOTA_SUMMARY_PATH,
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
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            loadBody: makeLoadBody({
              id: "g1-ultra-tier",
              name: "Google AI Ultra",
            }),
            quotaBody: makeQuotaBody({
              remainingFraction: 0.75,
              resetTime: resetAt,
            }),
          }),
        );
      }),
    );

    // 1. Sign-in uses scaled tight timeouts within the 2s budget and persists plan+quota atomically.
    const created = await member.completeSignIn();
    expect(direct.calls).toBe(0);
    expect(seenRequests).toHaveLength(1);
    expect(created).toMatchObject({
      type: "antigravity",
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: resetAt,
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

    // 2. Warm cache hits across both list routes launch zero ephemeral tasks.
    const providers = await member.listProviders();
    const thirdParty = await member.listThirdParty();
    expect(seenRequests).toHaveLength(1);
    expect(direct.calls).toBe(0);
    expect(providers[0]).toMatchObject({
      planType: "pro",
      subscriptionUsage: {
        fiveHour: { usedPercent: 60, remainingPercent: 40, resetAt },
        weekly: null,
      },
    });
    expect(thirdParty[0]?.subscriptionUsage?.fiveHour?.usedPercent).toBe(60);

    // 3. Explicit refresh=true uses standard 18s/14s timeouts and exact 5 read-only egress rules.
    const refreshed = await member.listProviders(true);
    expect(seenRequests).toHaveLength(2);
    expect(direct.calls).toBe(0);
    expect(refreshed[0]).toMatchObject({
      planType: "ultra",
      subscriptionUsage: {
        fiveHour: { usedPercent: 25, remainingPercent: 75 },
      },
    });
    expect(seenRequests[1]).toMatchObject({
      limits: { timeoutMs: 18_000 },
      workload: {
        argv: [
          "/usr/local/bin/guest-agent",
          "subscription-usage",
          "antigravity",
          "--timeout-ms",
          "14000",
        ],
      },
      egress: {
        rules: [
          {
            scheme: "https",
            host: CLOUD_CODE_HOST,
            methods: ["POST"],
            exactPaths: [LOAD_CODE_ASSIST_PATH],
            injectHeaders: {
              authorization: "Bearer test-google-sign-in-access",
            },
            stripHeaders: ["cookie"],
            captureResponseBody: true,
          },
          {
            scheme: "https",
            host: CLOUD_CODE_HOST,
            methods: ["POST"],
            exactPaths: [QUOTA_SUMMARY_PATH],
            injectHeaders: {
              authorization: "Bearer test-google-sign-in-access",
            },
            stripHeaders: ["cookie"],
            captureResponseBody: true,
          },
          {
            scheme: "https",
            host: CLOUD_CODE_HOST,
            methods: ["POST"],
            exactPaths: ["/v1internal:fetchAvailableModels"],
            injectHeaders: {
              authorization: "Bearer test-google-sign-in-access",
            },
            stripHeaders: ["cookie"],
          },
          {
            scheme: "https",
            host: CLOUD_CODE_HOST,
            methods: ["POST"],
            exactPaths: ["/v1internal:fetchUserInfo"],
            injectHeaders: {
              authorization: "Bearer test-google-sign-in-access",
            },
            stripHeaders: ["cookie"],
          },
          {
            scheme: "https",
            host: "www.googleapis.com",
            methods: ["GET"],
            exactPaths: ["/oauth2/v2/userinfo"],
            injectHeaders: {
              authorization: "Bearer test-google-sign-in-access",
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
    expect(seenRequests[1]?.egress?.rules[2]).not.toHaveProperty(
      "captureResponseBody",
    );
    expect(seenRequests[1]?.egress?.rules[3]).not.toHaveProperty(
      "captureResponseBody",
    );
    expect(seenRequests[1]?.egress?.rules[4]).not.toHaveProperty(
      "captureResponseBody",
    );
  });

  it("forces a single OAuth token refresh on host-observed 401 and surfaces needsReconnect on invalid_grant", async () => {
    const start = Date.UTC(2030, 8, 2, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupStaffMember({ enableAntigravityEphemeral: true });
    const google = mockGoogleOAuth();
    const direct = blockDirectCloudCode();

    let minGeneration = 0;
    let ephemeralCalls = 0;
    let rejectOnUserinfo = false;
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        const auth = extractInjectedAuth(body);
        let gen = 0;
        const match = /^Bearer test-google-refreshed-access-(\d+)$/.exec(auth);
        if (match) {
          gen = Number(match[1]);
        }
        if (gen < minGeneration) {
          return HttpResponse.json(
            makeEphemeralResponse(body.taskId, {
              exitCode: 1,
              egress: {
                requests: [
                  rejectOnUserinfo
                    ? {
                        host: "www.googleapis.com",
                        method: "GET",
                        path: "/oauth2/v2/userinfo",
                        status: 401,
                      }
                    : {
                        host: CLOUD_CODE_HOST,
                        method: "POST",
                        path: LOAD_CODE_ASSIST_PATH,
                        status: 401,
                        responseBody: JSON.stringify({
                          error: "unauthenticated",
                        }),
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
            quotaBody: makeQuotaBody({
              remainingFraction: 0.7,
              resetTime: new Date(now() + 3_600_000).toISOString(),
            }),
          }),
        );
      }),
    );

    await member.completeSignIn();
    expect(google.refreshRequests).toHaveLength(0);
    expect(ephemeralCalls).toBe(1);

    // Cached token revoked early -> host-observed 401 on Cloud Code triggers one forced OAuth refresh and recovers.
    minGeneration = 1;
    const recovered = await member.listProviders(true);
    expect(direct.calls).toBe(0);
    expect(google.refreshRequests).toHaveLength(1);
    expect(ephemeralCalls).toBe(3);
    expect(recovered[0]).toMatchObject({
      planType: "pro",
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 30 } },
    });

    // Host-observed 401 on allowlisted /oauth2/v2/userinfo before loadCodeAssist also triggers one forced refresh.
    minGeneration = 2;
    rejectOnUserinfo = true;
    const recoveredFromUserinfo = await member.listProviders(true);
    expect(direct.calls).toBe(0);
    expect(google.refreshRequests).toHaveLength(2);
    expect(ephemeralCalls).toBe(5);
    expect(recoveredFromUserinfo[0]).toMatchObject({
      planType: "pro",
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 30 } },
    });

    // Revoking refresh grant too immediately surfaces needsReconnect with invalid_grant.
    minGeneration = 3;
    rejectOnUserinfo = false;
    google.revokeGrant();
    const revoked = await member.listProviders(true);
    expect(google.refreshRequests).toHaveLength(3);
    expect(revoked[0]).toMatchObject({
      needsReconnect: true,
      lastRefreshErrorCode: "invalid_grant",
    });
  });

  it("arms 60m cooldown on host-observed 403 with zero extra token refresh, bypasses on explicit refresh=true, and preserves verified plan on unrecognized tier", async () => {
    const start = Date.UTC(2030, 8, 3, 12, 0, 0);
    mockNow(start);
    const runner = await setupOfficialRunner();
    const member = await setupStaffMember({ enableAntigravityEphemeral: true });
    const google = mockGoogleOAuth();
    const direct = blockDirectCloudCode();

    let mode: "ok" | "forbidden" | "mystery_tier" = "ok";
    let ephemeralCalls = 0;
    server.use(
      http.post(runner.url, async ({ request }) => {
        ephemeralCalls += 1;
        const body = (await request.json()) as IncomingEphemeralRequest;
        if (mode === "forbidden") {
          return HttpResponse.json(
            makeEphemeralResponse(body.taskId, {
              exitCode: 1,
              egress: {
                requests: [
                  {
                    host: CLOUD_CODE_HOST,
                    method: "POST",
                    path: LOAD_CODE_ASSIST_PATH,
                    status: 200,
                    responseBody: makeLoadBody({
                      id: "g1-pro-tier",
                      name: "Google AI Pro",
                    }),
                  },
                  {
                    host: CLOUD_CODE_HOST,
                    method: "POST",
                    path: QUOTA_SUMMARY_PATH,
                    status: 403,
                    responseBody: JSON.stringify({
                      error: {
                        code: 403,
                        status: "PERMISSION_DENIED",
                        details: [
                          {
                            "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                            reason: "SUBSCRIPTION_REQUIRED",
                          },
                        ],
                      },
                    }),
                  },
                ],
                requestsTruncated: false,
                deniedCount: 0,
              },
            }),
          );
        }
        if (mode === "mystery_tier") {
          return HttpResponse.json(
            makeEphemeralResponse(body.taskId, {
              loadBody: makeLoadBody({
                id: "mystery-tier",
                name: "Mystery Tier",
              }),
              quotaBody: makeQuotaBody({
                remainingFraction: 0.85,
                resetTime: new Date(now() + 3_600_000).toISOString(),
              }),
            }),
          );
        }
        return HttpResponse.json(
          makeEphemeralResponse(body.taskId, {
            quotaBody: makeQuotaBody({
              remainingFraction: 0.5,
              resetTime: new Date(now() + 3_600_000).toISOString(),
            }),
          }),
        );
      }),
    );

    const created = await member.completeSignIn();
    expect(created.planType).toBe("pro");
    expect(ephemeralCalls).toBe(1);

    // 403 after TTL arms 60m cooldown with zero extra OAuth token refreshes.
    mode = "forbidden";
    mockNow(start + 6 * 60_000);
    await registerRunner({
      group: runner.group,
      runnerId: runner.runnerId,
      runnerHostname: runner.runnerHostname,
      snapshotSequence: 11,
    });
    await member.listProviders();
    expect(ephemeralCalls).toBe(2);
    expect(google.refreshRequests).toHaveLength(0);

    // During cooldown, routine list calls do NOT launch EphemeralTasks.
    mockNow(start + 15 * 60_000);
    await member.listProviders();
    await member.listThirdParty();
    expect(ephemeralCalls).toBe(2);
    expect(direct.calls).toBe(0);

    // Explicit refresh=true bypasses cooldown; unrecognized tier preserves verified "pro" plan.
    mode = "mystery_tier";
    await registerRunner({
      group: runner.group,
      runnerId: runner.runnerId,
      runnerHostname: runner.runnerHostname,
      snapshotSequence: 12,
    });
    const recovered = await member.getSubscription(created.id);
    expect(ephemeralCalls).toBe(3);
    expect(recovered).toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 15 } },
    });

    // Sign-in 403 arms 60m cooldown without failing sign-in, and expires after 60m.
    mode = "forbidden";
    mockGoogleOAuth({ googleId: "9999", email: "second@gmail.com" });
    const second = await member.completeSignIn({ mode: "add" });
    expect(second.accountEmail).toBe("second@gmail.com");
    expect(ephemeralCalls).toBe(4);
    await member.listProviders();
    expect(ephemeralCalls).toBe(4);

    mode = "ok";
    mockNow(start + 15 * 60_000 + AUTH_RETRY_AFTER_MS + 1000);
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
      subscriptionUsage: { fiveHour: { usedPercent: 50 } },
    });
  });

  it("retries pre-admission runner errors (503), coalesces overlapping refreshes, handles sign-in fallback cleanly, and rolls back instantaneously when disabled", async () => {
    const start = Date.UTC(2030, 8, 4, 12, 0, 0);
    mockNow(start);
    const group = `vm0/agy-retry-${randomUUID().slice(0, 8)}`;
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
    const runnerA = await registerRunner({ group });
    const runnerB = await registerRunner({ group });
    const member = await setupStaffMember({ enableAntigravityEphemeral: true });
    mockGoogleOAuth();

    let directCalls = 0;
    let allowDirect = false;
    server.use(
      http.post(DIRECT_LOAD_CODE_ASSIST, () => {
        directCalls += 1;
        if (!allowDirect) {
          return HttpResponse.json({}, { status: 500 });
        }
        return HttpResponse.json({
          cloudaicompanionProject: "agy-direct",
          paidTier: { id: "free-tier", name: "Free" },
        });
      }),
      http.post(DIRECT_QUOTA_SUMMARY, () => {
        directCalls += 1;
        if (!allowDirect) {
          return HttpResponse.json({}, { status: 500 });
        }
        return HttpResponse.json({
          groups: [
            {
              displayName: "Gemini",
              buckets: [
                {
                  bucketId: "gemini-direct",
                  window: "5h",
                  remainingFraction: 0.2,
                  resetTime: new Date(now() + 3_600_000).toISOString(),
                },
              ],
            },
          ],
        });
      }),
    );

    // 1. Both runners unavailable during sign-in -> sign-in succeeds cleanly without leaking pendingRead.
    server.use(
      http.post(runnerA.url, () => {
        return HttpResponse.json({}, { status: 503 });
      }),
      http.post(runnerB.url, () => {
        return HttpResponse.json({}, { status: 503 });
      }),
    );
    const created = await member.completeSignIn();
    expect(created.planType).toBeNull();
    expect(directCalls).toBe(0);

    // 2. One runner returns 503 (pre-admission retryable), the second succeeds; concurrent list coalesces into 1 launch.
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
            quotaBody: makeQuotaBody({
              remainingFraction: 0.65,
              resetTime: new Date(now() + 3_600_000).toISOString(),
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
      throw new Error("Expected coalesced list reads to settle cleanly");
    }
    expect(healthyHits).toBe(1);
    expect(firstSettled.value[0]?.planType).toBe("pro");
    expect(
      secondSettled.value[0]?.subscriptionUsage?.fiveHour?.usedPercent,
    ).toBe(35);

    // 3. Disabling _sandboxSubscriptionUsage rolls back immediately to direct Cloud Code reads.
    await member.setSwitches({
      [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
    });
    allowDirect = true;
    const rolledBack = await member.listProviders(true);
    expect(healthyHits).toBe(1);
    expect(directCalls).toBe(2);
    expect(rolledBack[0]).toMatchObject({
      planType: "free",
      subscriptionUsage: { fiveHour: { usedPercent: 80 } },
    });
  });
});
