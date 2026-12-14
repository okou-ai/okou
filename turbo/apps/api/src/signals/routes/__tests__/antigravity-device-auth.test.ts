import { createHash, randomUUID } from "node:crypto";

import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES } from "@okouai/api-contracts/validators/antigravity-device-auth";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

const TOKEN_URL = "https://oauth2.googleapis.com/token";
const USERINFO_URL = "https://www.googleapis.com/oauth2/v1/userinfo";
const REDIRECT_URI = "http://localhost:51121/oauth-callback";
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
// Members are unique per case; the staff organization identity only selects
// the production staff gate, so one hash-colliding org serves the file.
const staffOrgId = createUniqueStaffOrgIdFixture();

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function configureClient(): { clientId: string; clientSecret: string } {
  const clientId = `client-${randomUUID()}.apps.googleusercontent.com`;
  const clientSecret = `secret-${randomUUID()}`;
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", clientId);
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", clientSecret);
  return { clientId, clientSecret };
}

async function optedInStaffMember(): Promise<Member> {
  const member = {
    userId: `user_${randomUUID()}`,
    orgId: staffOrgId,
  };
  await updateFeatureSwitchesForUser(context, member, {
    [FeatureSwitchKey.GeminiAntigravity]: true,
  });
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  return member;
}

function deviceAuthClient() {
  return setupApp({ context, routes: antigravityDeviceAuthRoutes })(
    antigravityDeviceAuthContract,
  );
}

interface GoogleReceipts {
  readonly exchanges: URLSearchParams[];
  readonly lookups: string[];
  readonly planLookups: string[];
  readonly resetTime: string;
}

const GRANTED_SCOPES = Object.freeze([
  "https://www.googleapis.com/auth/cloud-platform",
  "https://www.googleapis.com/auth/aicode",
]);

const LOAD_CODE_ASSIST_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const RETRIEVE_USER_QUOTA_SUMMARY_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;

function googleAccount(
  email: string,
  grantedScopes: readonly string[] = GRANTED_SCOPES,
): GoogleReceipts {
  const receipts: GoogleReceipts = {
    exchanges: [],
    lookups: [],
    planLookups: [],
    resetTime: new Date(now() + 3_600_000).toISOString(),
  };
  server.use(
    http.post(TOKEN_URL, async ({ request }) => {
      receipts.exchanges.push(new URLSearchParams(await request.text()));
      return HttpResponse.json({
        access_token: "google-access-token",
        refresh_token: "google-refresh-token",
        expires_in: 3600,
        scope: grantedScopes.join(" "),
      });
    }),
    http.get(USERINFO_URL, ({ request }) => {
      receipts.lookups.push(request.headers.get("authorization") ?? "");
      return HttpResponse.json({ id: "google-user-1", email });
    }),
    http.post(LOAD_CODE_ASSIST_URL, ({ request }) => {
      receipts.planLookups.push(request.headers.get("authorization") ?? "");
      return HttpResponse.json({
        cloudaicompanionProject: "default-cloud-project",
        currentTier: { id: "free-tier", name: "Free" },
      });
    }),
    http.post(RETRIEVE_USER_QUOTA_SUMMARY_URL, () => {
      return HttpResponse.json({
        groups: [
          {
            displayName: "Gemini",
            buckets: [
              {
                bucketId: "gemini-5h",
                window: "5h",
                remainingFraction: 0.75,
                resetTime: receipts.resetTime,
              },
            ],
          },
        ],
      });
    }),
  );
  return receipts;
}

function redirectAddress(params: Record<string, string>): string {
  const url = new URL(REDIRECT_URI);
  for (const [key, value] of Object.entries(params)) {
    url.searchParams.set(key, value);
  }
  return url.toString();
}

async function completeGoogleSignIn(modelProviderId?: string) {
  const api = deviceAuthClient();
  const started = await accept(
    api.start({
      headers,
      body: modelProviderId ? { mode: "reconnect", modelProviderId } : {},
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
        authorizationCode: redirectAddress({ state, code: randomUUID() }),
      },
    }),
    [200],
  );
  return completed.body.provider;
}

describe("Antigravity Google sign-in", () => {
  it("antigravity-device-auth-001 is offered to staff by default with a configured client", async () => {
    configureClient();
    const api = deviceAuthClient();
    const staffMember = { userId: `user_${randomUUID()}`, orgId: staffOrgId };

    createRouteMocks(context).clerk.session(staffMember.userId, staffOrgId);
    const started = await accept(api.start({ headers, body: {} }), [200]);
    expect(started.body.status).toBe("pending");

    mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", undefined);
    createRouteMocks(context).clerk.session(staffMember.userId, staffOrgId);
    const unconfigured = await accept(api.start({ headers, body: {} }), [503]);
    expect(unconfigured.body.error.code).toBe(
      "ANTIGRAVITY_DEVICE_AUTH_UNAVAILABLE",
    );
  });

  it("antigravity-device-auth-002 connects the Google account from the pasted redirect address", async () => {
    const { clientId, clientSecret } = configureClient();
    const member = await optedInStaffMember();
    const receipts = googleAccount("Member@Gmail.com");
    const api = deviceAuthClient();
    const started = await accept(api.start({ headers, body: {} }), [200]);
    const browserUrl = new URL(started.body.browserUrl);
    expect(`${browserUrl.origin}${browserUrl.pathname}`).toBe(
      "https://accounts.google.com/o/oauth2/v2/auth",
    );
    const params = browserUrl.searchParams;
    expect(params.get("client_id")).toBe(clientId);
    expect(params.get("redirect_uri")).toBe(REDIRECT_URI);
    expect(params.get("response_type")).toBe("code");
    expect(params.get("access_type")).toBe("offline");
    expect(params.get("prompt")).toBe("consent");
    expect(params.get("code_challenge_method")).toBe("S256");
    expect(params.get("scope")?.split(" ")).toContain(
      "https://www.googleapis.com/auth/cloud-platform",
    );
    const state = params.get("state");
    const challenge = params.get("code_challenge");
    expect(state).toBeTruthy();
    expect(challenge).toBeTruthy();

    await updateFeatureSwitchesForUser(context, member, {
      [FeatureSwitchKey.GeminiAntigravity]: false,
    });
    await accept(api.start({ headers, body: { mode: "add" } }), [404]);

    const pasted = `  ${redirectAddress({ state: state ?? "", code: "auth-code-1" })}  `;
    const completed = await accept(
      api.complete({
        headers,
        body: {
          sessionToken: started.body.sessionToken,
          authorizationCode: pasted,
        },
      }),
      [200],
    );
    expect(completed.body.status).toBe("complete");
    expect(completed.body.created).toBeTruthy();
    expect(completed.body.provider).toMatchObject({
      type: "antigravity",
      isActive: true,
      accountEmail: "member@gmail.com",
      planType: "free",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: receipts.resetTime,
    });

    // Later plan and quota reads may refresh the token; the sign-in itself
    // exchanges the pasted authorization code.
    const exchange = receipts.exchanges.find((candidate) => {
      return candidate.get("grant_type") === "authorization_code";
    });
    expect(exchange?.get("code")).toBe("auth-code-1");
    expect(exchange?.get("grant_type")).toBe("authorization_code");
    expect(exchange?.get("redirect_uri")).toBe(REDIRECT_URI);
    expect(exchange?.get("client_id")).toBe(clientId);
    expect(exchange?.get("client_secret")).toBe(clientSecret);
    const verifier = exchange?.get("code_verifier") ?? "";
    expect(createHash("sha256").update(verifier).digest("base64url")).toBe(
      challenge,
    );
    expect(receipts.lookups).toContain("Bearer google-access-token");

    createRouteMocks(context).clerk.session(member.userId, member.orgId);
    const listed = await accept(
      setupApp({ context, routes: meModelProvidersListRoutes })(
        personalModelProvidersMainContract,
      ).list({ headers }),
      [200],
    );
    const provider = listed.body.modelProviders.find((candidate) => {
      return candidate.id === completed.body.provider.id;
    });
    expect(provider).toMatchObject({
      type: "antigravity",
      accountEmail: "member@gmail.com",
      planType: "free",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: receipts.resetTime,
    });
    expect(JSON.stringify(listed.body)).not.toContain("google-refresh-token");
    expect(receipts.planLookups).toStrictEqual(["Bearer google-access-token"]);
    expect(
      receipts.exchanges.filter((candidate) => {
        return candidate.get("grant_type") === "refresh_token";
      }),
    ).toHaveLength(0);

    const replay = await accept(
      api.complete({
        headers,
        body: {
          sessionToken: started.body.sessionToken,
          authorizationCode: pasted,
        },
      }),
      [400],
    );
    expect(replay.body.error.code).toBe(
      ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.SESSION_ENDED,
    );
    expect(replay.body.error.message).toBe("Sign-in is not pending");
    const relisted = await accept(
      setupApp({ context, routes: meModelProvidersListRoutes })(
        personalModelProvidersMainContract,
      ).list({ headers }),
      [200],
    );
    expect(
      relisted.body.modelProviders.filter((candidate) => {
        return candidate.type === "antigravity";
      }),
    ).toHaveLength(1);
  });

  it("antigravity-device-auth-003 keeps the sign-in pending when another sign-in's address is pasted", async () => {
    configureClient();
    await optedInStaffMember();
    const receipts = googleAccount(`member-${randomUUID()}@gmail.com`);
    const api = deviceAuthClient();

    const started = await accept(api.start({ headers, body: {} }), [200]);
    const state =
      new URL(started.body.browserUrl).searchParams.get("state") ?? "";
    const sessionToken = started.body.sessionToken;

    for (const foreign of [
      redirectAddress({ state: "another-sign-in", code: "auth-code-2" }),
      redirectAddress({ code: "auth-code-2" }),
    ]) {
      const rejected = await accept(
        api.complete({
          headers,
          body: { sessionToken, authorizationCode: foreign },
        }),
        [400],
      );
      expect(rejected.body.error.code).toBe("BAD_REQUEST");
      expect(rejected.body.error.message).toBe(
        "The pasted address belongs to another sign-in",
      );
    }
    const denied = await accept(
      api.complete({
        headers,
        body: {
          sessionToken,
          authorizationCode: redirectAddress({
            state,
            error: "access_denied",
          }),
        },
      }),
      [400],
    );
    expect(denied.body.error.code).toBe("BAD_REQUEST");
    expect(denied.body.error.message).toBe(
      "Google sign-in was not approved: access_denied",
    );
    expect(receipts.exchanges).toHaveLength(0);

    await accept(
      api.complete({
        headers,
        body: {
          sessionToken,
          authorizationCode: redirectAddress({ state, code: "auth-code-2" }),
        },
      }),
      [200],
    );
    expect(receipts.exchanges).toHaveLength(1);
  });

  it("pf-336 rejects a Google grant without the AI Code scope and keeps no Antigravity account", async () => {
    configureClient();
    await optedInStaffMember();
    const receipts = googleAccount(`member-${randomUUID()}@gmail.com`, [
      "https://www.googleapis.com/auth/cloud-platform",
    ]);
    const api = deviceAuthClient();
    const started = await accept(api.start({ headers, body: {} }), [200]);
    const state =
      new URL(started.body.browserUrl).searchParams.get("state") ?? "";

    const rejected = await accept(
      api.complete({
        headers,
        body: {
          sessionToken: started.body.sessionToken,
          authorizationCode: redirectAddress({ state, code: "auth-code-3" }),
        },
      }),
      [503],
    );
    const listed = await accept(
      setupApp({ context, routes: meModelProvidersListRoutes })(
        personalModelProvidersMainContract,
      ).list({ headers }),
      [200],
    );

    expect(rejected.body.error.message).toBe(
      "Google did not grant Antigravity access. Sign in again and allow every requested permission.",
    );
    expect(receipts.exchanges).toHaveLength(1);
    expect(listed.body.modelProviders).toStrictEqual([]);
  });

  it("acknowledges a retried cancellation and rejects the later Google redirect", async () => {
    configureClient();
    await optedInStaffMember();
    const api = deviceAuthClient();
    const receipts = googleAccount("member@gmail.com");
    const started = await accept(api.start({ headers, body: {} }), [200]);
    const { sessionToken, browserUrl } = started.body;
    const state = new URL(browserUrl).searchParams.get("state") ?? "";
    const cancel = { headers, body: { sessionToken } };
    await accept(api.cancel(cancel), [200]);
    const retry = await accept(api.cancel(cancel), [200]);
    expect(retry.body).toStrictEqual({ status: "cancelled" });

    const ended = await accept(
      api.complete({
        headers,
        body: {
          sessionToken,
          authorizationCode: redirectAddress({ state, code: "cancelled" }),
        },
      }),
      [400],
    );
    expect(ended.body.error.code).toBe(
      ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.SESSION_ENDED,
    );
    expect(receipts.exchanges).toHaveLength(0);
  });

  it("reports session_ended when completing an expired sign-in session", async () => {
    configureClient();
    await optedInStaffMember();
    const receipts = googleAccount(`member-${randomUUID()}@gmail.com`);
    const api = deviceAuthClient();
    const startTime = Date.parse("2026-12-05T10:00:00Z");
    mockNow(startTime);

    const started = await accept(api.start({ headers, body: {} }), [200]);
    const state =
      new URL(started.body.browserUrl).searchParams.get("state") ?? "";
    mockNow(startTime + started.body.expiresIn * 1000);

    const expired = await accept(
      api.complete({
        headers,
        body: {
          sessionToken: started.body.sessionToken,
          authorizationCode: redirectAddress({ state, code: "auth-code-4" }),
        },
      }),
      [400],
    );

    expect(expired.body.error.code).toBe(
      ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.SESSION_ENDED,
    );
    expect(expired.body.error.message).toBe("Sign-in expired. Start again.");
    expect(receipts.exchanges).toHaveLength(0);
  });

  it("finishes sign-in when the optional Cloud Code quota request stalls", async () => {
    configureClient();
    await optedInStaffMember();
    const email = `member-${randomUUID()}@gmail.com`;
    googleAccount(email);

    const deadline = new AbortController();
    const timeout = new DOMException(
      "Cloud Code quota deadline",
      "TimeoutError",
    );
    context.mocks.abortSignal.timeout.mockImplementation((milliseconds) => {
      if (milliseconds !== 2000) {
        return undefined;
      }
      context.mocks.abortSignal.timeout.mockReset();
      return deadline.signal;
    });
    let quotaSignal: AbortSignal | undefined;
    server.use(
      http.post(RETRIEVE_USER_QUOTA_SUMMARY_URL, ({ request }) => {
        quotaSignal = request.signal;
        deadline.abort(timeout);
        return HttpResponse.json({ groups: [] });
      }),
    );
    await expect(completeGoogleSignIn()).resolves.toMatchObject({
      accountEmail: email,
      isActive: true,
    });
    expect(quotaSignal?.reason).toBe(timeout);
  });

  it("keeps the last known plan only for the same Google identity when Cloud Code is unavailable", async () => {
    configureClient();
    await optedInStaffMember();
    const receipts = googleAccount(`member-${randomUUID()}@gmail.com`);
    const original = await completeGoogleSignIn();
    const knownPlan = {
      planType: "free",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: receipts.resetTime,
    };
    expect(original).toMatchObject(knownPlan);
    server.use(
      http.post(LOAD_CODE_ASSIST_URL, () => {
        return HttpResponse.json(
          { error: "service_unavailable" },
          { status: 500 },
        );
      }),
    );
    await expect(completeGoogleSignIn(original.id)).resolves.toMatchObject({
      id: original.id,
      ...knownPlan,
    });

    server.use(
      http.get(USERINFO_URL, () => {
        return HttpResponse.json({
          id: "different-google-id",
          email: "other@gmail.com",
        });
      }),
    );
    await expect(completeGoogleSignIn(original.id)).resolves.toMatchObject({
      accountEmail: "other@gmail.com",
      isActive: true,
      planType: null,
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
    });
  });
});
