import { randomUUID } from "node:crypto";
import { usageSubscriptionTokensContract } from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { afterEach, beforeEach, expect, onTestFinished, test } from "vitest";

import { useAxiomTelemetrySdkStub } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv, optionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { usageSubscriptionTokensRoutes } from "../usage-subscription-tokens";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const AXIOM_APL_URL = "https://us-east-1.aws.edge.axiom.co/v1/query/_apl";

const context = testContext();
const mocks = createRouteMocks(context);
const credentials = createRunExecutionCredentials(context, {
  preferences: false,
});
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function client() {
  return setupApp({ context, routes: usageSubscriptionTokensRoutes })(
    usageSubscriptionTokensContract,
  );
}

function createActor() {
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  mocks.clerk.session(actor.userId, actor.orgId, "org:member");
  return actor;
}

function axiomTabularResponse(
  rows: readonly {
    readonly bucket_time: string;
    readonly provider_type: string;
    readonly model: string;
    readonly speed: string;
    readonly service_tier: string;
    readonly input_tokens: number;
    readonly output_tokens: number;
    readonly cache_read_tokens: number;
    readonly cache_write_tokens: number;
    readonly requests: number;
  }[],
) {
  const fieldNames = [
    "bucket_time",
    "provider_type",
    "model",
    "speed",
    "service_tier",
    "input_tokens",
    "output_tokens",
    "cache_read_tokens",
    "cache_write_tokens",
    "requests",
  ] as const;

  return {
    tables: [
      {
        fields: fieldNames.map((name) => {
          return { name };
        }),
        columns: fieldNames.map((name) => {
          return rows.map((row) => {
            return row[name];
          });
        }),
      },
    ],
  };
}

beforeEach(() => {
  const previousAxiomToken = optionalEnv("AXIOM_USAGE_QUERY_TOKEN");
  mockOptionalEnv("AXIOM_USAGE_QUERY_TOKEN", "xaat-test-usage-query");
  onTestFinished(() => {
    mockOptionalEnv("AXIOM_USAGE_QUERY_TOKEN", previousAxiomToken);
  });
});

afterEach(() => {
  clearMockNow();
});

test("usage-subscription-tokens-001 returns 404 when the feature switch is disabled", async () => {
  createActor();

  const response = await accept(
    client().get({
      headers,
      query: { range: "today", tz: "Asia/Shanghai" },
    }),
    [404],
  );

  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(response.body.error.code).toBe("NOT_FOUND");
});

test("usage-subscription-tokens-002 fails fast with 503 when AXIOM_USAGE_QUERY_TOKEN is missing", async () => {
  const actor = createActor();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });
  mockOptionalEnv("AXIOM_USAGE_QUERY_TOKEN", undefined);

  const response = await accept(
    client().get({
      headers,
      query: { range: "today", tz: "UTC" },
    }),
    [503],
  );

  expect(response.body.error.code).toBe("NOT_CONFIGURED");
});

test("usage-subscription-tokens-003 aggregates today's subscription token usage into 24 hourly buckets", async () => {
  mockNow(new Date("2026-12-09T11:20:00.000Z"));
  const actor = createActor();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });

  // Use the deployed dataset name in APL while stubbing telemetry writes.
  useAxiomTelemetrySdkStub();
  let capturedApl = "";
  let capturedAuth = "";
  let capturedFormat: string | null = null;
  server.use(
    http.post(AXIOM_APL_URL, async ({ request }) => {
      capturedAuth = request.headers.get("authorization") ?? "";
      capturedFormat = new URL(request.url).searchParams.get("format");
      const body = (await request.json()) as { apl: string };
      capturedApl = body.apl;
      return HttpResponse.json(
        axiomTabularResponse([
          {
            // 10:15 Asia/Shanghai
            bucket_time: "2026-12-09T02:15:00Z",
            provider_type: "codex-oauth-token",
            model: "gpt-6.2-sol",
            speed: "",
            service_tier: "",
            input_tokens: 10_000,
            output_tokens: 2000,
            cache_read_tokens: 80_000,
            cache_write_tokens: 0,
            requests: 4,
          },
          {
            // 10:45 Asia/Shanghai (merges into same 10:00 bucket)
            bucket_time: "2026-12-09T02:45:00Z",
            provider_type: "claude-code-oauth-token",
            model: "claude-opus-5-5-20261001",
            speed: "fast",
            service_tier: "",
            input_tokens: 5000,
            output_tokens: 1500,
            cache_read_tokens: 20_000,
            cache_write_tokens: 3500,
            requests: 2,
          },
        ]),
      );
    }),
  );

  const response = await accept(
    client().get({
      headers,
      query: { range: "today", tz: "Asia/Shanghai" },
    }),
    [200],
  );

  expect(capturedAuth).toBe("Bearer xaat-test-usage-query");
  expect(capturedFormat).toBe("tabular");
  expect(capturedApl).toContain("['vm0-subscription-llm-usage-dev']");
  expect(capturedApl).toContain(actor.orgId);
  expect(capturedApl).toContain(actor.userId);
  expect(capturedApl).toContain("bin(_time, 15m)");

  expect(response.body.granularity).toBe("hour");
  expect(response.body.timezone).toBe("Asia/Shanghai");
  expect(response.body.buckets).toHaveLength(24);
  expect(response.body.totals).toStrictEqual({
    totalTokens: 122_000,
    inputTokens: 15_000,
    outputTokens: 3500,
    cacheReadTokens: 100_000,
    cacheWriteTokens: 3500,
    requests: 6,
  });

  expect(response.body.models).toStrictEqual([
    {
      modelKey: "gpt-6.2-sol",
      label: "GPT 6.2 Sol",
      totalTokens: 92_000,
      inputTokens: 10_000,
      outputTokens: 2000,
      cacheReadTokens: 80_000,
      cacheWriteTokens: 0,
      requests: 4,
    },
    {
      modelKey: "claude-opus-5-5::fast",
      label: "Claude Opus 5.5 (Fast)",
      totalTokens: 30_000,
      inputTokens: 5000,
      outputTokens: 1500,
      cacheReadTokens: 20_000,
      cacheWriteTokens: 3500,
      requests: 2,
    },
  ]);

  const bucket10 = response.body.buckets.find((bucket) => {
    return bucket.bucketKey === "2026-12-09T10:00";
  });
  expect(bucket10?.label).toBe("10:00");
  expect(bucket10?.totalTokens).toBe(122_000);
  expect(
    bucket10?.byModel.map((m) => {
      return m.modelKey;
    }),
  ).toStrictEqual(["gpt-6.2-sol", "claude-opus-5-5::fast"]);
});

test("usage-subscription-tokens-004 aggregates 7d range into daily buckets", async () => {
  mockNow(new Date("2026-12-09T11:20:00.000Z"));
  const actor = createActor();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });

  server.use(
    http.post(AXIOM_APL_URL, () => {
      return HttpResponse.json(
        axiomTabularResponse([
          {
            bucket_time: "2026-12-08T04:00:00Z",
            provider_type: "antigravity",
            model: "google/gemini-4-neon-preview",
            speed: "",
            service_tier: "",
            input_tokens: 4000,
            output_tokens: 1000,
            cache_read_tokens: 15_000,
            cache_write_tokens: 0,
            requests: 3,
          },
          {
            bucket_time: "2026-12-09T04:00:00Z",
            provider_type: "antigravity",
            model: "google/gemini-4-neon-preview",
            speed: "",
            service_tier: "",
            input_tokens: 6000,
            output_tokens: 2000,
            cache_read_tokens: 22_000,
            cache_write_tokens: 0,
            requests: 5,
          },
        ]),
      );
    }),
  );

  const response = await accept(
    client().get({
      headers,
      query: { range: "7d", tz: "Asia/Shanghai" },
    }),
    [200],
  );

  expect(response.body.granularity).toBe("day");
  expect(response.body.totals.totalTokens).toBe(50_000);
  expect(response.body.models).toHaveLength(1);
  expect(response.body.models[0]?.label).toBe("Gemini 4 Neon");
  expect(
    response.body.buckets.find((b) => {
      return b.bucketKey === "2026-12-08";
    })?.totalTokens,
  ).toBe(20_000);
  expect(
    response.body.buckets.find((b) => {
      return b.bucketKey === "2026-12-09";
    })?.totalTokens,
  ).toBe(30_000);
});

test("usage-subscription-tokens-005 returns an empty null period for a free org billingPeriod without querying Axiom", async () => {
  const actor = createActor();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });

  let axiomCalled = false;
  server.use(
    http.post(AXIOM_APL_URL, () => {
      axiomCalled = true;
      return HttpResponse.json({ tables: [] });
    }),
  );

  const response = await accept(
    client().get({
      headers,
      query: { range: "billingPeriod", tz: "UTC" },
    }),
    [200],
  );

  expect(axiomCalled).toBeFalsy();
  expect(response.body.period).toBeNull();
  expect(response.body.granularity).toBe("day");
  expect(response.body.models).toStrictEqual([]);
  expect(response.body.buckets).toStrictEqual([]);
});

test("usage-subscription-tokens-006 fails fast with 503 when Axiom returns an upstream error", async () => {
  const actor = createActor();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });

  server.use(
    http.post(AXIOM_APL_URL, () => {
      return HttpResponse.json(
        { message: "upstream failure" },
        { status: 500 },
      );
    }),
  );

  const response = await accept(
    client().get({
      headers,
      query: { range: "today", tz: "UTC" },
    }),
    [503],
  );

  expect(response.body.error.code).toBe("PROVIDER_UNAVAILABLE");
});

test("usage-subscription-tokens-007 rejects an invalid timezone with 400", async () => {
  const actor = createActor();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });

  const response = await accept(
    client().get({
      headers,
      query: { range: "today", tz: "Mars/Olympus" },
    }),
    [400],
  );

  expect(response.body.error.code).toBe("BAD_REQUEST");
});

test("usage-subscription-tokens-008 scopes CLI usage to the Run member and workspace", async () => {
  mockNow(new Date("2026-12-09T11:20:00.000Z"));
  const actor = { ...createActor(), orgRole: "org:member" } as const;
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });

  const { token, sandboxToken } = await credentials.forActor(actor);
  const query = { range: "7d", tz: "UTC" } as const;
  const agentHeaders = { authorization: `Bearer ${token}` };
  let queryText = "";
  server.use(
    http.post(AXIOM_APL_URL, async ({ request }) => {
      queryText = await request.text();
      return HttpResponse.json(
        axiomTabularResponse([
          {
            bucket_time: "2026-12-09T04:00:00Z",
            provider_type: "grok",
            model: "grok-4.7",
            speed: "",
            service_tier: "",
            input_tokens: 10,
            output_tokens: 4,
            cache_read_tokens: 2,
            cache_write_tokens: 0,
            requests: 1,
          },
        ]),
      );
    }),
  );
  const denied = await accept(
    client().get({
      headers: { authorization: `Bearer ${sandboxToken}` },
      query,
    }),
    [403],
  );
  expect(denied.body.error.message).toContain("subscription-usage:read");

  const response = await accept(
    client().get({ headers: agentHeaders, query }),
    [200],
  );
  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(queryText).toContain(actor.userId);
  expect(queryText).toContain(actor.orgId);
  expect(response.body.granularity).toBe("day");
  expect(response.body.models).toMatchObject([
    { modelKey: "grok-4.7", label: "Grok 4.7", totalTokens: 16, requests: 1 },
  ]);
  expect(response.body.totals.totalTokens).toBe(16);
  expect(response.body.buckets.at(-1)?.totalTokens).toBe(16);

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: false,
  });
  const disabled = await accept(
    client().get({ headers: agentHeaders, query }),
    [404],
  );
  expect(disabled.body.error.code).toBe("NOT_FOUND");
});

test("usage-subscription-tokens-009 a Run started outside the rollout cannot read usage after opt-in", async () => {
  const actor = { ...createActor(), orgRole: "org:member" } as const;
  const { token } = await credentials.forActor(actor);
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.UsageSubscriptionTokens]: true,
  });
  const denied = await accept(
    client().get({
      headers: { authorization: `Bearer ${token}` },
      query: { range: "today", tz: "UTC" },
    }),
    [403],
  );
  expect(denied.body.error.message).toContain("subscription-usage:read");
});
