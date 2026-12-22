import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import guestRequests from "../../../../../../../crates/guest-agent/src/heartbeat/subscription_usage/requests.json";
import {
  captureShippedCliUsageRequests,
  createCodexUsageBody,
  DUMMY_AGY_ACCESS_TOKEN,
  DUMMY_CLAUDE_ACCESS_TOKEN,
  DUMMY_CODEX_ACCESS_TOKEN,
  DUMMY_CODEX_ACCOUNT_ID,
  DUMMY_CODEX_IDEMPOTENCY_KEY,
  normalizeWireRequest,
  PARITY_STATIC_RESPONSES,
  readCliVersions,
  syntheticCodexIdToken,
  type CapturedWireRequest,
} from "../../../../scripts/subscription-usage-cli-capture.mjs";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meThirdPartySubscriptionsListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes = Object.freeze([
  ...meModelProvidersUpsertRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProviderAccountRoutes,
  ...antigravityDeviceAuthRoutes,
]);

// MSW treats ":name" in a path string as a route parameter, so match the exact
// Cloud Code method URLs with regular expressions.
const LOAD_CODE_ASSIST_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const RETRIEVE_USER_QUOTA_SUMMARY_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;

const GOOGLE_OAUTH_SCOPES = [
  "https://www.googleapis.com/auth/cloud-platform",
  "https://www.googleapis.com/auth/userinfo.email",
  "https://www.googleapis.com/auth/userinfo.profile",
  "https://www.googleapis.com/auth/cclog",
  "https://www.googleapis.com/auth/experimentsandconfigs",
  "https://www.googleapis.com/auth/aicode",
].join(" ");

function parityStaticBody(key: string): Record<string, unknown> {
  const body = PARITY_STATIC_RESPONSES.get(key);
  if (!body) {
    throw new Error(`Missing parity fixture for ${key}`);
  }
  return body;
}

async function captureMswRequest(
  request: Request,
): Promise<CapturedWireRequest> {
  const parsedUrl = new URL(request.url);
  const capturedHeaders: Record<string, string> = {};
  for (const [key, value] of request.headers.entries()) {
    capturedHeaders[key.toLowerCase()] = value;
  }
  const rawBody =
    request.method === "GET" || request.method === "HEAD"
      ? ""
      : await request.text();
  return {
    method: request.method,
    url: `${parsedUrl.origin}${parsedUrl.pathname}${parsedUrl.search}`,
    pathname: parsedUrl.pathname,
    host: parsedUrl.host,
    headers: capturedHeaders,
    rawBody,
  };
}

function findCaptured(
  records: readonly CapturedWireRequest[],
  method: string,
  url: string,
  label: string,
  allowMultiple: boolean,
): readonly CapturedWireRequest[] {
  const matches = records.filter((record) => {
    return record.method === method && record.url === url;
  });
  const summary = JSON.stringify(
    records.map((item) => {
      return `${item.method} ${item.url}`;
    }),
  );
  if (allowMultiple) {
    expect(
      matches.length,
      `Expected at least 1 ${label} request for ${method} ${url}. Captured: ${summary}`,
    ).toBeGreaterThanOrEqual(1);
  } else {
    expect(
      matches,
      `Expected exactly 1 ${label} request for ${method} ${url}. Captured: ${summary}`,
    ).toHaveLength(1);
  }
  return matches;
}

describe("subscription usage CLI wire parity", () => {
  it("installed CLIs match pinned versions in crates/runner/scripts/build-template.sh", async () => {
    const { pinned, installed } = await readCliVersions();
    expect(installed.codex).toBe(`codex-cli ${pinned.codexCliVersion}`);
    expect(
      installed.claude.startsWith(`${pinned.claudeCodeVersion} `) ||
        installed.claude === pinned.claudeCodeVersion,
      `Expected claude --version to match ${pinned.claudeCodeVersion}, got: ${installed.claude}`,
    ).toBeTruthy();
    expect(installed.agy).toBe(pinned.agyVersion);
  });

  it(
    "sends API route subscription usage requests matching shipped Codex, Claude Code, and Antigravity CLIs on the wire",
    { timeout: 60_000 },
    async () => {
      const { pinned, codexCliRaw, codexGuestRaw, claudeCliRaw, agyCliRaw } =
        await captureShippedCliUsageRequests(context.signal);

      // The Guest HTTP test compares its loopback capture to the same four
      // records. Include every matching CLI request, even repeated AGY calls.
      const guestCliRecords = [...claudeCliRaw, ...codexGuestRaw, ...agyCliRaw];
      for (const request of guestRequests) {
        const expected = {
          ...request,
          headers: {
            ...request.headers,
            "user-agent": request.headers["user-agent"]
              .replace("parity-claude-version", pinned.claudeCodeVersion)
              .replace("parity-codex-version", pinned.codexCliVersion)
              .replace("parity-agy-version", pinned.agyVersion),
          },
        };
        const matches = findCaptured(
          guestCliRecords,
          expected.method,
          expected.url,
          "Guest CLI",
          expected.method === "POST",
        );
        for (const match of matches) {
          expect(normalizeWireRequest(match)).toStrictEqual(expected);
        }
      }

      mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "parity-agy-client");
      mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "parity-agy-secret");

      const actor = {
        orgId: createUniqueStaffOrgIdFixture(),
        userId: `user_cli_parity_${randomUUID().slice(0, 8)}`,
      };
      await updateFeatureSwitchesForUser(context, actor, {
        [FeatureSwitchKey.GeminiAntigravity]: true,
      });
      mocks.clerk.session(actor.userId, actor.orgId);

      const apiRaw: CapturedWireRequest[] = [];
      const recordAndReply = async (
        request: Request,
        body: Record<string, unknown>,
      ) => {
        apiRaw.push(await captureMswRequest(request));
        return HttpResponse.json(body);
      };

      server.use(
        http.get(
          "https://chatgpt.com/backend-api/wham/usage",
          ({ request }) => {
            return recordAndReply(
              request,
              createCodexUsageBody(Math.floor(now() / 1000)),
            );
          },
        ),
        http.get(
          "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
          ({ request }) => {
            return recordAndReply(
              request,
              parityStaticBody(
                "GET https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
              ),
            );
          },
        ),
        http.post(
          "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
          ({ request }) => {
            return recordAndReply(
              request,
              parityStaticBody(
                "POST https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
              ),
            );
          },
        ),
        http.get(
          "https://api.anthropic.com/api/oauth/profile",
          ({ request }) => {
            return recordAndReply(
              request,
              parityStaticBody(
                "GET https://api.anthropic.com/api/oauth/profile",
              ),
            );
          },
        ),
        http.post(LOAD_CODE_ASSIST_URL, ({ request }) => {
          return recordAndReply(
            request,
            parityStaticBody(
              "POST https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            ),
          );
        }),
        http.post(RETRIEVE_USER_QUOTA_SUMMARY_URL, ({ request }) => {
          return recordAndReply(
            request,
            parityStaticBody(
              "POST https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary",
            ),
          );
        }),
        http.post(
          "https://oauth2.googleapis.com/token",
          async ({ request }) => {
            const form = new URLSearchParams(await request.text());
            if (form.get("grant_type") === "refresh_token") {
              return HttpResponse.json({
                access_token: DUMMY_AGY_ACCESS_TOKEN,
                expires_in: 3599,
                token_type: "Bearer",
              });
            }
            return HttpResponse.json({
              access_token: DUMMY_AGY_ACCESS_TOKEN,
              refresh_token: "parity-agy-refresh-token",
              expires_in: 3599,
              token_type: "Bearer",
              scope: GOOGLE_OAUTH_SCOPES,
            });
          },
        ),
        http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
          return HttpResponse.json({
            id: "parity-google-user",
            email: "parity@example.com",
          });
        }),
      );

      const app = setupApp({ context, routes });

      // 1. Codex connect (GET /wham/usage + GET /wham/rate-limit-reset-credits)
      const codexCreated = await accept(
        app(personalModelProvidersMainContract).upsert({
          headers,
          body: {
            type: "codex-oauth-token",
            authMethod: "auth_json",
            secrets: {
              CODEX_AUTH_JSON: JSON.stringify({
                tokens: {
                  access_token: DUMMY_CODEX_ACCESS_TOKEN,
                  refresh_token: "parity-codex-refresh-token",
                  account_id: DUMMY_CODEX_ACCOUNT_ID,
                  id_token: syntheticCodexIdToken(),
                },
              }),
            },
          },
        }),
        [201],
      );
      expect(codexCreated.body.provider.planType).toBe("plus");

      // 2. Codex reset-credit consumption (POST /wham/rate-limit-reset-credits/consume)
      const consumed = await accept(
        app(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
          headers,
          params: { id: codexCreated.body.provider.id },
          body: { idempotencyKey: DUMMY_CODEX_IDEMPOTENCY_KEY },
        }),
        [200],
      );
      expect(consumed.body).toMatchObject({ outcome: "reset" });

      // 3. Claude Code connect (GET /api/oauth/profile)
      const claudeCreated = await accept(
        app(personalModelProvidersMainContract).upsert({
          headers,
          body: {
            type: "claude-code-oauth-token",
            secret: DUMMY_CLAUDE_ACCESS_TOKEN,
          },
        }),
        [201],
      );
      expect(claudeCreated.body.provider.planType).toBe("max");

      // 4. Antigravity connect (POST /v1internal:loadCodeAssist + retrieveUserQuotaSummary)
      const agyStarted = await accept(
        app(antigravityDeviceAuthContract).start({
          headers,
          body: {},
        }),
        [200],
      );
      const agyRedirect = new URL("http://localhost:51121/oauth-callback");
      agyRedirect.searchParams.set(
        "state",
        new URL(agyStarted.body.browserUrl).searchParams.get("state") ?? "",
      );
      agyRedirect.searchParams.set("code", "4/0AeaYSHB-parity-code");
      const agyCompleted = await accept(
        app(antigravityDeviceAuthContract).complete({
          headers,
          body: {
            sessionToken: agyStarted.body.sessionToken,
            authorizationCode: agyRedirect.toString(),
          },
        }),
        [200],
      );
      expect(agyCompleted.body).toMatchObject({ status: "complete" });

      // 5. Refresh Codex and Antigravity alongside the connected Claude profile.
      const refreshed = await accept(
        app(thirdPartySubscriptionsMainContract).list({
          headers,
          query: { refresh: "true" },
        }),
        [200],
      );
      expect(refreshed.body.subscriptions).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            id: codexCreated.body.provider.id,
            planType: "plus",
            subscriptionResetCredits: 2,
            subscriptionResetCreditsNextExpiresAt: "2099-01-01T00:00:00.000Z",
            subscriptionUsage: expect.objectContaining({
              fiveHour: expect.objectContaining({ usedPercent: 12 }),
            }),
          }),
          expect.objectContaining({
            id: claudeCreated.body.provider.id,
            planType: "max",
            subscriptionUsage: null,
          }),
          expect.objectContaining({
            type: "antigravity",
            planType: "pro",
            subscriptionUsage: expect.objectContaining({
              fiveHour: expect.objectContaining({ usedPercent: 25 }),
            }),
          }),
        ]),
      );

      const endpoints = [
        {
          label: "Codex usage",
          method: "GET",
          url: "https://chatgpt.com/backend-api/wham/usage",
          cliRecords: codexCliRaw,
          allowMultipleCli: false,
          allowMultipleApi: true,
        },
        {
          label: "Codex reset credits",
          method: "GET",
          url: "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
          cliRecords: codexCliRaw,
          allowMultipleCli: false,
          allowMultipleApi: true,
        },
        {
          label: "Codex reset credit consume",
          method: "POST",
          url: "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
          cliRecords: codexCliRaw,
          allowMultipleCli: false,
          allowMultipleApi: false,
        },
        {
          label: "Claude Code profile",
          method: "GET",
          url: "https://api.anthropic.com/api/oauth/profile",
          cliRecords: claudeCliRaw,
          allowMultipleCli: false,
          allowMultipleApi: false,
        },
        {
          label: "Antigravity loadCodeAssist",
          method: "POST",
          url: "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
          cliRecords: agyCliRaw,
          allowMultipleCli: true,
          allowMultipleApi: true,
        },
        {
          label: "Antigravity retrieveUserQuotaSummary",
          method: "POST",
          url: "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary",
          cliRecords: agyCliRaw,
          allowMultipleCli: true,
          allowMultipleApi: true,
        },
      ] as const;

      let matchedApiCount = 0;
      for (const endpoint of endpoints) {
        const cliRequests = findCaptured(
          endpoint.cliRecords,
          endpoint.method,
          endpoint.url,
          `${endpoint.label} CLI`,
          endpoint.allowMultipleCli,
        ).map(normalizeWireRequest);
        const apiRequests = findCaptured(
          apiRaw,
          endpoint.method,
          endpoint.url,
          `${endpoint.label} API`,
          endpoint.allowMultipleApi,
        ).map(normalizeWireRequest);
        matchedApiCount += apiRequests.length;

        for (const apiRequest of apiRequests) {
          for (const cliRequest of cliRequests) {
            expect(
              apiRequest,
              `Wire parity mismatch for ${endpoint.label} (${endpoint.method} ${endpoint.url})`,
            ).toStrictEqual(cliRequest);
          }
        }
      }

      expect(apiRaw).toHaveLength(matchedApiCount);
    },
  );
});
