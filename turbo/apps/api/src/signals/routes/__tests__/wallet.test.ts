import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { createHash, randomUUID } from "node:crypto";
import {
  walletCallbackContract,
  walletContract,
  walletSpendCredentialsSchema,
  walletUserContract,
  type WalletCreateSpend,
} from "@okouai/api-contracts/contracts/wallet";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { walletRoutes } from "../wallet";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
async function openWalletAction(
  headers: { authorization: string },
  url: string,
) {
  const path = new URL(url);
  expect(path.pathname + path.search).toMatch(/^\/actions\/[0-9a-f-]{36}$/u);
  const params = { actionId: path.pathname.slice("/actions/".length) };
  const actions = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const preview = await accept(actions.get({ headers, params }), [200]);
  expect(preview.body.status).toBe("pending");
  const result = await accept(
    actions.decide({ headers, params, body: { choice: "open" } }),
    [202],
  );
  return result.body.url;
}

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

describe("Link wallet settings", () => {
  it("wallet-014 reports the permissions returned by a credential refresh", async () => {
    const userId = `user_${randomUUID()}`;
    const orgId = `org_${randomUUID()}`;
    createRouteMocks(context).clerk.session(userId, orgId);
    mockEnv("LINK_OAUTH_CLIENT_ID", "link-client-id");
    mockEnv("LINK_OAUTH_CLIENT_SECRET", "link-client-secret");
    mockEnv("LINK_STRIPE_PUBLISHABLE_KEY", "pk_test_link");

    server.use(
      http.post("https://login.link.com/auth/token", async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        if (form.get("grant_type") === "refresh_token") {
          return HttpResponse.json({
            access_token: "link-refreshed-access",
            refresh_token: "link-refreshed-refresh",
            expires_in: 3600,
            scope: "userinfo:read",
            token_type: "Bearer",
          });
        }
        return HttpResponse.json({
          access_token: "link-initial-access",
          refresh_token: "link-initial-refresh",
          expires_in: 30,
          scope: "payment_methods.agentic userinfo:read",
          authorization_details: [
            { type: "source", actions: ["read_link_transactions"] },
          ],
          token_type: "Bearer",
        });
      }),
    );

    const app = setupApp({ context, routes: walletRoutes });
    const started = await accept(
      app(walletUserContract).connect({ headers, body: {} }),
      [200],
    );
    const state = new URL(started.body.url).searchParams.get("state");
    if (!state) {
      throw new Error("Expected state parameter in Link authorization URL");
    }

    await accept(
      app(walletCallbackContract).callback({
        headers,
        query: { state, code: "link-auth-code" },
      }),
      [200],
    );

    const status = await accept(
      app(walletUserContract).status({ headers }),
      [200],
    );
    expect(status.body.connected).toBeTruthy();
    expect(status.body.authorization.sourceActions).toStrictEqual([]);
    expect(status.body.authorization.capabilities).toMatchObject({
      payments: false,
      paymentMethods: false,
      transactions: false,
    });

    await accept(
      app(walletUserContract).activity({ headers, query: {} }),
      [403],
    );
  });
});

const LINK_ENV_NAMES = Object.freeze([
  "LINK_OAUTH_CLIENT_ID",
  "LINK_OAUTH_CLIENT_SECRET",
  "LINK_STRIPE_PUBLISHABLE_KEY",
]);
const DEFAULT_SPEND_CONTEXT =
  "Purchase two hardcover engineering reference books from Example Books for the team library with standard shipping.";
const FULL_GRANT_SCOPE =
  "payment_methods.agentic userinfo:read financial_insights.transactions.read";
const DEFAULT_SOURCE_ACTIONS = Object.freeze([
  Object.freeze({
    type: "source",
    actions: Object.freeze(["read_link_transactions"]),
  }),
]);
const FULL_CARD_FIXTURE = Object.freeze({
  brand: "visa",
  number: "4111111111114242",
  cvc: "987",
  exp_month: 12,
  exp_year: 2030,
  billing_address: Object.freeze({
    name: "Ada Lovelace",
    line1: "742 Evergreen Terrace",
    city: "Springfield",
    state: "IL",
    postal_code: "62704",
    country: "US",
  }),
});

const FORBIDDEN_CREDENTIAL_KEYS: readonly string[] = Object.freeze([
  "card",
  "cvc",
  "securityCode",
  "security_code",
  "cardNumber",
  "card_number",
  "number",
  "pan",
  "billingAddress",
  "billing_address",
  "accessToken",
  "access_token",
  "refreshToken",
  "refresh_token",
  "sharedPaymentToken",
  "shared_payment_token",
  "clientSecret",
  "client_secret",
]);

const VOLATILE_IDENTIFIER_KEYS: readonly string[] = Object.freeze([
  "id",
  "spendRequestId",
  "approvalUrl",
  "createdAt",
  "updatedAt",
  "expiresAt",
  "approvedAt",
]);

function assertNoLeakedCardCredentials(value: unknown): void {
  const forbiddenKeys = new Set(FORBIDDEN_CREDENTIAL_KEYS);
  const volatileKeys = new Set(VOLATILE_IDENTIFIER_KEYS);
  const stack: unknown[] = [value];
  const nonVolatileStrings: string[] = [];
  while (stack.length > 0) {
    const current = stack.pop();
    if (Array.isArray(current)) {
      stack.push(...current);
      continue;
    }
    if (current !== null && typeof current === "object") {
      for (const [key, entry] of Object.entries(current)) {
        expect(forbiddenKeys.has(key)).toBeFalsy();
        if (volatileKeys.has(key)) {
          continue;
        }
        if (typeof entry === "string") {
          nonVolatileStrings.push(entry);
        } else {
          stack.push(entry);
        }
      }
    }
  }
  const serialized = JSON.stringify(value);
  expect(serialized).not.toContain(FULL_CARD_FIXTURE.number);
  // A leaked CVC is its own token. Random UUIDs, diagnostic references and
  // timestamps can contain the same digits inside a longer token.
  const stringsWithCvcToken = nonVolatileStrings.filter((entry) => {
    return entry.split(/[^\w-]+/).includes(FULL_CARD_FIXTURE.cvc);
  });
  expect(stringsWithCvcToken).toStrictEqual([]);
}

function configureLinkEnv(): void {
  mockEnv("LINK_OAUTH_CLIENT_ID", "link-client-id");
  mockEnv("LINK_OAUTH_CLIENT_SECRET", "link-client-secret");
  mockEnv("LINK_STRIPE_PUBLISHABLE_KEY", "pk_test_link");
}

function walletClients() {
  const app = setupApp({ context, routes: walletRoutes });
  return {
    wallet: app(walletContract),
    user: app(walletUserContract),
    callback: app(walletCallbackContract),
    raw: setupRawAppRequest({ context, routes: walletRoutes }),
  };
}

function sessionHeadersFor(
  actor: Pick<ApiTestUser, "userId" | "orgId" | "orgRole">,
) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole ?? "org:member",
  );
  return headers;
}

function isoOffset(offsetMs: number): string {
  const date = nowDate();
  date.setTime(now() + offsetMs);
  return date.toISOString();
}

function extractOAuthState(url: string): string {
  const state = new URL(url).searchParams.get("state");
  if (!state) {
    throw new Error("Expected state parameter in Link authorization URL");
  }
  return state;
}

function spendPayload(
  overrides: Partial<WalletCreateSpend> = {},
): WalletCreateSpend {
  return {
    intentId: randomUUID(),
    amount: 3500,
    currency: "usd",
    merchantName: "Example Books",
    merchantUrl: "https://books.example.test/order/1",
    context: DEFAULT_SPEND_CONTEXT,
    test: true,
    ...overrides,
  };
}

const SPEND_RUN_TAG = randomUUID().slice(0, 8);

function spendId(base: string): string {
  return `${base}_${SPEND_RUN_TAG}`;
}

function linkSpendFixture(
  id: string,
  input: WalletCreateSpend,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    id,
    status: "pending_approval",
    amount: input.amount,
    currency: input.currency,
    merchant_name: input.merchantName,
    merchant_url: input.merchantUrl,
    approval_url: `https://app.link.com/activity/approve/${id}`,
    created_at: isoOffset(0),
    updated_at: isoOffset(0),
    ...overrides,
  };
}

function walletChangedCalls() {
  return context.mocks.ably.publish.mock.calls.filter((call) => {
    return call[0] === "wallet:changed";
  });
}

function mockStandardLinkOAuth(
  options: {
    readonly initialAccessToken?: string;
    readonly initialRefreshToken?: string;
    readonly initialExpiresIn?: number;
    readonly initialScope?: string;
    readonly includeSourceActions?: boolean;
    readonly refreshedAccessToken?: string;
    readonly refreshedRefreshToken?: string;
    readonly refreshedScope?: string;
    readonly onExchange?: (form: URLSearchParams) => void;
    readonly onRefresh?: (form: URLSearchParams) => Response | undefined;
    readonly onRevoke?: (form: URLSearchParams) => Response | undefined;
  } = {},
): void {
  const sourceActions =
    options.includeSourceActions === false ? undefined : DEFAULT_SOURCE_ACTIONS;
  server.use(
    http.post("https://login.link.com/auth/token", async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") === "refresh_token") {
        const custom = options.onRefresh?.(form);
        if (custom) {
          return custom;
        }
        return HttpResponse.json({
          access_token: options.refreshedAccessToken ?? "link-refreshed-access",
          refresh_token:
            options.refreshedRefreshToken ?? "link-refreshed-refresh",
          expires_in: 3600,
          scope: options.refreshedScope ?? FULL_GRANT_SCOPE,
          ...(sourceActions ? { authorization_details: sourceActions } : {}),
          token_type: "Bearer",
        });
      }
      options.onExchange?.(form);
      return HttpResponse.json({
        access_token: options.initialAccessToken ?? "link-initial-access",
        refresh_token: options.initialRefreshToken ?? "link-initial-refresh",
        expires_in: options.initialExpiresIn ?? 3600,
        scope: options.initialScope ?? FULL_GRANT_SCOPE,
        ...(sourceActions ? { authorization_details: sourceActions } : {}),
        token_type: "Bearer",
      });
    }),
    http.post("https://login.link.com/auth/revoke", async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      const custom = options.onRevoke?.(form);
      if (custom) {
        return custom;
      }
      return new HttpResponse(null, { status: 200 });
    }),
  );
}

async function startInteractiveWalletRun(
  options: { readonly clockTime?: number } = {},
) {
  configureLinkEnv();
  const owned = await publicChatActor(context, {
    clockTime: options.clockTime,
    optionalEnvironmentNames: LINK_ENV_NAMES,
  });
  const chat = createChatFilesBddApi(context);
  const started = await owned.run(async () => {
    const sent = await chat.sendAndLaunch(owned.actor, {
      model: owned.model,
      prompt: "Help me complete this Link wallet action",
    });
    const execution = await owned.executionInput(sent.runId);
    return { ...sent, execution };
  });
  return {
    owned,
    actor: owned.actor,
    orgId: requireOrgId(owned.actor),
    runId: started.runId,
    threadId: started.threadId,
    runHeaders: {
      authorization: `Bearer ${okouTokenFromExecution(started.execution)}`,
    },
  };
}

async function connectWalletViaRun(
  runHeaders: { readonly authorization: string },
  actor: Pick<ApiTestUser, "userId" | "orgId" | "orgRole">,
  clients: ReturnType<typeof walletClients>,
) {
  const started = await accept(
    clients.wallet.connect({ headers: runHeaders, body: {} }),
    [200],
  );
  const target = await openWalletAction(
    sessionHeadersFor(actor),
    started.body.url,
  );
  const state = extractOAuthState(target);
  const completed = await accept(
    clients.callback.callback({
      headers: sessionHeadersFor(actor),
      query: { state, code: "link-auth-code" },
    }),
    [200],
  );
  return { url: target, state, completed: completed.body };
}

describe("Link wallet Run flows", () => {
  it(
    "wallet-066 rejects run tokens on settings endpoints",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const member = await startInteractiveWalletRun();
      const clients = walletClients();

      const results = await Promise.all([
        accept(clients.user.status({ headers: member.runHeaders }), [403]),
        accept(
          clients.user.connect({ headers: member.runHeaders, body: {} }),
          [403],
        ),
        accept(
          clients.user.disconnect({ headers: member.runHeaders, body: {} }),
          [403],
        ),
        accept(
          clients.user.transactions({ headers: member.runHeaders, query: {} }),
          [403],
        ),
        accept(
          clients.user.paymentMethods({
            headers: member.runHeaders,
            query: {},
          }),
          [403],
        ),
      ]);
      expect(
        results.map((response) => {
          return response.status;
        }),
      ).toStrictEqual([403, 403, 403, 403, 403]);
    },
  );

  it(
    "wallet-002 accepts hosted PKCE consent after 20 minutes, binds the callback to the session owner, and consumes state once",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startTime = now();
      mockNow(startTime);
      onTestFinished(() => {
        clearMockNow();
      });

      let capturedVerifier: string | null = null;
      mockStandardLinkOAuth({
        onExchange: (form) => {
          capturedVerifier = form.get("code_verifier");
        },
      });
      const member = await startInteractiveWalletRun({ clockTime: startTime });
      const peer = createBddApi(context).user();
      const clients = walletClients();

      const started = await accept(
        clients.wallet.connect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const consentUrl = new URL(
        await openWalletAction(
          sessionHeadersFor(member.actor),
          started.body.url,
        ),
      );
      expect(consentUrl.origin).toBe("https://login.link.com");
      expect(consentUrl.searchParams.get("code_challenge_method")).toBe("S256");
      const codeChallenge = consentUrl.searchParams.get("code_challenge");
      expect(codeChallenge).toBeTruthy();
      expect(consentUrl.searchParams.get("redirect_uri")).toMatch(
        /\/connectors\/link\/callback$/,
      );
      expect(consentUrl.searchParams.get("scope")).toBe(
        "payment_methods.agentic userinfo:read",
      );
      expect(consentUrl.searchParams.get("client_secret")).toBeNull();

      const state = extractOAuthState(consentUrl.href);
      const pendingStatus = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state },
        }),
        [200],
      );
      expect(pendingStatus.body).toStrictEqual({ status: "pending" });

      await accept(
        clients.user.connectStatus({
          headers: member.runHeaders,
          body: { state },
        }),
        [403],
      );

      const peerStatus = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(peer),
          body: { state },
        }),
        [200],
      );
      expect(peerStatus.body).toStrictEqual({ status: "unavailable" });

      const changedBeforeCallback = walletChangedCalls().length;
      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(peer),
          query: { state, code: "peer-auth-code" },
        }),
        [400],
      );
      expect(walletChangedCalls()).toHaveLength(changedBeforeCallback);

      mockNow(startTime + 20 * 60_000);
      const completed = await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: { state, code: "member-auth-code" },
        }),
        [200],
      );
      expect(completed.body).toStrictEqual({
        status: "success",
        username: null,
      });
      expect(capturedVerifier).toBeTruthy();
      const computedChallenge = createHash("sha256")
        .update(capturedVerifier ?? "")
        .digest("base64url");
      expect(computedChallenge).toBe(codeChallenge);

      const publishedAfterCallback = walletChangedCalls().slice(
        changedBeforeCallback,
      );
      expect(publishedAfterCallback).toHaveLength(1);
      expect(publishedAfterCallback[0]?.[1]).toStrictEqual({
        orgId: member.orgId,
      });
      expect(
        context.mocks.ably.channelGet.mock.calls.some((call) => {
          return (
            call[0] ===
            `user-org:${member.actor.userId}:${member.actor.orgId}:member`
          );
        }),
      ).toBeTruthy();

      const firstAuthorized = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state },
        }),
        [200],
      );
      const secondAuthorized = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state },
        }),
        [200],
      );
      expect(firstAuthorized.body.status).toBe("authorized");
      expect(secondAuthorized.body).toStrictEqual(firstAuthorized.body);

      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: { state, code: "replayed-code" },
        }),
        [400],
      );

      const walletStatus = await accept(
        clients.wallet.status({ headers: member.runHeaders }),
        [200],
      );
      expect(walletStatus.body).toMatchObject({
        connected: true,
        nextAction: "create_spend",
        checkoutAvailable: false,
      });
    },
  );

  it(
    "wallet-003 denies declined and expired OAuth requests and unrecognized scopes",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startTime = now();
      mockNow(startTime);
      onTestFinished(() => {
        clearMockNow();
      });

      mockStandardLinkOAuth({
        initialScope: "unrecognized:read",
        includeSourceActions: false,
      });
      const member = await startInteractiveWalletRun({ clockTime: startTime });
      const clients = walletClients();
      const baselineChanges = walletChangedCalls().length;

      const first = await accept(
        clients.wallet.connect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const firstState = extractOAuthState(
        await openWalletAction(sessionHeadersFor(member.actor), first.body.url),
      );
      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: { state: firstState, code: "code-unrecognized" },
        }),
        [403],
      );
      const firstStatus = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: firstState },
        }),
        [200],
      );
      expect(firstStatus.body).toStrictEqual({ status: "failed" });

      const second = await accept(
        clients.wallet.connect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const secondState = extractOAuthState(
        await openWalletAction(
          sessionHeadersFor(member.actor),
          second.body.url,
        ),
      );
      const declined = await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: { state: secondState, error: "access_denied" },
        }),
        [200],
      );
      expect(declined.body.status).toBe("error");
      const secondStatus = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: secondState },
        }),
        [200],
      );
      expect(secondStatus.body).toStrictEqual({ status: "failed" });

      expect(walletChangedCalls().slice(baselineChanges)).toHaveLength(2);

      const third = await accept(
        clients.wallet.connect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const thirdState = extractOAuthState(
        await openWalletAction(sessionHeadersFor(member.actor), third.body.url),
      );
      mockNow(startTime + 31 * 60_000);
      const expiredStatus = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: thirdState },
        }),
        [200],
      );
      expect(expiredStatus.body).toStrictEqual({ status: "expired" });
      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: { state: thirdState, code: "expired-code" },
        }),
        [400],
      );
    },
  );

  it(
    "wallet-004 tracks the exact wallet consent instead of an older grant, including replacement and revocation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      const baselineChanges = walletChangedCalls().length;

      const first = await connectWalletViaRun(
        member.runHeaders,
        member.actor,
        clients,
      );
      const secondStart = await accept(
        clients.wallet.connect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const secondState = extractOAuthState(
        await openWalletAction(
          sessionHeadersFor(member.actor),
          secondStart.body.url,
        ),
      );

      const firstBeforeReplace = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: first.state },
        }),
        [200],
      );
      const secondPending = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: secondState },
        }),
        [200],
      );
      expect(firstBeforeReplace.body.status).toBe("authorized");
      expect(secondPending.body).toStrictEqual({ status: "pending" });

      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: { state: secondState, code: "replacement-code" },
        }),
        [200],
      );
      const firstAfterReplace = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: first.state },
        }),
        [200],
      );
      const secondAuthorized = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: secondState },
        }),
        [200],
      );
      expect(firstAfterReplace.body).toStrictEqual({ status: "unavailable" });
      expect(secondAuthorized.body.status).toBe("authorized");
      if (secondAuthorized.body.status === "authorized") {
        expect(secondAuthorized.body.authorizationId).toBeTruthy();
      }

      await accept(
        clients.wallet.disconnect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const secondAfterDisconnect = await accept(
        clients.user.connectStatus({
          headers: sessionHeadersFor(member.actor),
          body: { state: secondState },
        }),
        [200],
      );
      expect(secondAfterDisconnect.body).toStrictEqual({
        status: "unavailable",
      });

      expect(walletChangedCalls().slice(baselineChanges)).toHaveLength(4);
    },
  );

  it(
    "wallet-005 deduplicates immutable intent details, returns the exact approval URL, and never exposes credentials",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      // Keep the CVC digits inside the UUID to exercise the collision every run.
      const input = spendPayload({
        intentId: "00000000-0000-4000-8987-000000000005",
      });
      let remoteStatus = "pending_approval";
      let remoteAmount = input.amount;
      const leakyExtras = {
        card: FULL_CARD_FIXTURE,
        access_token: "link-secret-access-005",
        shared_payment_token: "spt_secret_005",
      };
      server.use(
        http.post(
          "https://api.link.com/spend_requests",
          async ({ request }) => {
            await expect(request.text()).resolves.not.toContain(
              "Check supplier prices",
            );
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_005"), input, {
                status: remoteStatus,
                amount: remoteAmount,
                ...leakyExtras,
              }),
            );
          },
        ),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_005")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_005"), input, {
                status: remoteStatus,
                amount: remoteAmount,
                ...leakyExtras,
              }),
            );
          },
        ),
      );

      const first = await accept(
        clients.wallet.createSpend({
          headers: member.runHeaders,
          body: { ...input, presentation: { title: "Check supplier prices" } },
        }),
        [200],
      );
      expect(first.body.status).toBe("pending_approval");
      const actions = setupApp({ context, routes: chatActionsRoutes })(
        chatActionsContract,
      );
      const preview = await accept(
        actions.get({
          headers: sessionHeadersFor(member.actor),
          params: { actionId: first.body.id },
          query: { details: "grouped" },
        }),
        [200],
      );
      expect(preview.body.dialog).toMatchObject({
        title: "Review test purchase on Link",
        description: "35.00 USD · Example Books",
        groups: [
          {
            title: "Agent · Task context",
            items: [{ label: "Check supplier prices" }],
          },
        ],
        actions: [{ id: "open" }],
        reviewRequired: true,
      });
      expect(new URL(first.body.approvalUrl!).pathname).toBe(
        "/actions/" + first.body.id,
      );
      await expect(
        openWalletAction(
          sessionHeadersFor(member.actor),
          first.body.approvalUrl!,
        ),
      ).resolves.toBe(
        `https://app.link.com/activity/approve/${spendId("sr_005")}`,
      );

      const second = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      expect(second.body.id).toBe(first.body.id);

      await accept(
        clients.wallet.createSpend({
          headers: member.runHeaders,
          body: { ...input, amount: 3600 },
        }),
        [409],
      );
      await accept(
        clients.wallet.createSpend({
          headers: member.runHeaders,
          body: { ...input, merchantUrl: "https://other.example.test/order/1" },
        }),
        [409],
      );

      remoteStatus = "approved";
      const approved = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: first.body.id },
          query: {},
        }),
        [200],
      );
      expect(approved.body.nextAction).toBe("retrieve_credentials");
      expect(approved.body.approvalUrl).toBeNull();
      const history = await accept(
        actions.get({
          headers: sessionHeadersFor(member.actor),
          params: { actionId: first.body.id },
        }),
        [200],
      );
      expect(history.body.dialog.title).toContain(
        "Purchase approved · Payment unconfirmed",
      );
      expect(history.body.dialog.actions).toStrictEqual([]);

      const spendPayloads = [first.body, second.body, approved.body];
      expect(
        spendPayloads.map((payload) => {
          return payload.intentId;
        }),
      ).toStrictEqual([input.intentId, input.intentId, input.intentId]);
      assertNoLeakedCardCredentials(spendPayloads);
      const serialized = JSON.stringify(spendPayloads);
      expect(serialized).not.toContain("link-secret-access-005");
      expect(serialized).not.toContain("spt_secret_005");

      const forbiddenExpand = await clients.raw(
        `/api/wallet/spend/${first.body.id}?include=card`,
        { method: "GET", headers: member.runHeaders },
      );
      expect(forbiddenExpand.status).toBe(400);

      remoteStatus = "succeeded";
      await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: first.body.id },
          query: {},
        }),
        [200],
      );
      const settled = await accept(
        actions.get({
          headers: sessionHeadersFor(member.actor),
          params: { actionId: first.body.id },
        }),
        [200],
      );
      expect(settled.body.dialog.title).toContain("Purchase succeeded on Link");
      expect(settled.body.dialog.actions).toStrictEqual([]);

      remoteAmount = 3600;
      await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: first.body.id },
          query: {},
        }),
        [409],
      );
    },
  );

  it(
    "wallet-007 reports denied without treating it as approval or retrying a payment",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_007"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_007")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_007"), input, { status: "denied" }),
            );
          },
        ),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );

      const inspected = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [200],
      );
      expect(inspected.body.status).toBe("denied");
      expect(inspected.body.nextAction).toBe("stop");

      const credentials = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(credentials.body.error.code).toBe("WALLET_SPEND_NOT_APPROVED");
      await accept(
        clients.wallet.cancelSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
    },
  );

  it(
    "wallet-009 reports submitted without treating it as approval or retrying a payment",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_009"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_009")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_009"), input, {
                status: "submitted",
              }),
            );
          },
        ),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );

      const inspected = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [200],
      );
      expect(inspected.body.status).toBe("submitted");
      expect(inspected.body.nextAction).toBe("payment_pending");

      const credentials = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(credentials.body.error.code).toBe("WALLET_SPEND_NOT_APPROVED");
      await accept(
        clients.wallet.cancelSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
    },
  );

  it(
    "wallet-010 reports succeeded without treating it as approval or retrying a payment",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_010"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_010")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_010"), input, {
                status: "succeeded",
              }),
            );
          },
        ),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );

      const inspected = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [200],
      );
      expect(inspected.body.status).toBe("succeeded");
      expect(inspected.body.nextAction).toBe("verify_order");

      const credentials = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(credentials.body.error.code).toBe("WALLET_SPEND_NOT_APPROVED");
      await accept(
        clients.wallet.cancelSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
    },
  );

  it(
    "wallet-011 cancels unused requests and disables locally before a failed revocation, allowing explicit revocation retry",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      let revokeCalls = 0;
      mockStandardLinkOAuth({
        onRevoke: () => {
          revokeCalls += 1;
          if (revokeCalls === 1) {
            return HttpResponse.json(
              { error: "temporarily_unavailable" },
              { status: 503 },
            );
          }
          return new HttpResponse(null, { status: 200 });
        },
      });
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_011"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_011")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_011"), input),
            );
          },
        ),
        http.post(
          `https://api.link.com/spend_requests/${spendId("sr_011")}/cancel`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_011"), input, {
                status: "canceled",
              }),
            );
          },
        ),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      const canceled = await accept(
        clients.wallet.cancelSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [200],
      );
      expect(canceled.body.status).toBe("canceled");

      await accept(
        clients.user.disconnect({
          headers: sessionHeadersFor(member.actor),
          body: {},
        }),
        [502],
      );
      const runStatus = await accept(
        clients.wallet.status({ headers: member.runHeaders }),
        [200],
      );
      expect(runStatus.body.connected).toBeFalsy();

      const settingsPending = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(settingsPending.body.connected).toBeFalsy();
      expect(settingsPending.body.revocationPending).toBeTruthy();

      await accept(
        clients.wallet.createSpend({
          headers: member.runHeaders,
          body: spendPayload(),
        }),
        [409],
      );

      await accept(
        clients.user.disconnect({
          headers: sessionHeadersFor(member.actor),
          body: {},
        }),
        [200],
      );
      const settingsDone = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(settingsDone.body.connected).toBeFalsy();
      expect(settingsDone.body.revocationPending).toBeFalsy();
    },
  );

  it(
    "wallet-012 refreshes rotating credentials only on the backend and isolates requests from a replaced authorization",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      let refreshCount = 0;
      let spendAuthHeader: string | null = null;
      mockStandardLinkOAuth({
        initialExpiresIn: 30,
        refreshedAccessToken: "link-refreshed-012",
        refreshedScope: "payment_methods.agentic",
        onRefresh: () => {
          refreshCount += 1;
          return undefined;
        },
      });
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", ({ request }) => {
          spendAuthHeader = request.headers.get("authorization");
          return HttpResponse.json(linkSpendFixture(spendId("sr_012"), input));
        }),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      expect(refreshCount).toBe(1);
      expect(spendAuthHeader).toBe("Bearer link-refreshed-012");

      const settings = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(settings.body.connected).toBeTruthy();
      expect(settings.body.connectionStatus).toBe("connected");
      expect(settings.body.scopeChange).toBeNull();

      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const readOld = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [409],
      );
      expect(readOld.body.error.code).toBe("WALLET_AUTHORIZATION_CHANGED");
      const credsOld = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(credsOld.body.error.code).toBe("WALLET_AUTHORIZATION_CHANGED");
    },
  );

  it(
    "wallet-015 keeps the existing wallet usable when a reconnect is started and declined",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const reconnect = await accept(
        clients.user.connect({
          headers: sessionHeadersFor(member.actor),
          body: {},
        }),
        [200],
      );
      const beforeDecline = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(beforeDecline.body).toMatchObject({
        connected: true,
        connectionStatus: "connected",
        scopeChange: null,
      });

      const declined = await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: {
            state: extractOAuthState(reconnect.body.url),
            error: "access_denied",
          },
        }),
        [200],
      );
      expect(declined.body.status).toBe("error");

      const afterDecline = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(afterDecline.body).toMatchObject({
        connected: true,
        connectionStatus: "connected",
        scopeChange: null,
      });

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_015"), input));
        }),
      );
      await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
    },
  );

  it(
    "wallet-019 releases only the approved purchase's card through the explicit uncached credentials endpoint",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      const validUntil = isoOffset(30 * 60_000);
      let remoteStatus = "pending_approval";
      let minimalCard = false;
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_019"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_019")}`,
          ({ request }) => {
            const includeCard =
              new URL(request.url).searchParams.get("include") === "card";
            const card = minimalCard
              ? {
                  brand: "visa",
                  number: FULL_CARD_FIXTURE.number,
                  exp_month: 12,
                  exp_year: 2030,
                }
              : { ...FULL_CARD_FIXTURE, valid_until: validUntil };
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_019"), input, {
                status: remoteStatus,
                access_token: "secret-oauth-019",
                shared_payment_token: "spt_secret_019",
                ...(includeCard ? { card } : {}),
              }),
            );
          },
        ),
        http.post(
          `https://api.link.com/spend_requests/${spendId("sr_019")}/cancel`,
          () => {
            remoteStatus = "canceled";
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_019"), input, {
                status: "canceled",
              }),
            );
          },
        ),
      );

      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      const beforeApproval = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(beforeApproval.body.error.code).toBe("WALLET_SPEND_NOT_APPROVED");

      remoteStatus = "approved";
      const released = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [200],
      );
      expect(released.headers.get("content-type")).toContain(
        "application/octet-stream",
      );
      expect(released.headers.get("content-disposition")).toContain(
        "attachment",
      );
      expect(released.headers.get("cache-control")).toBe("no-store");
      expect(released.headers.get("x-content-type-options")).toBe("nosniff");

      const fullRaw = await released.body.text();
      expect(fullRaw).not.toContain("secret-oauth-019");
      expect(fullRaw).not.toContain("spt_secret_019");
      const fullPayload = walletSpendCredentialsSchema.parse(
        JSON.parse(fullRaw) as unknown,
      );
      expect(fullPayload.spend.id).toBe(created.body.id);
      expect(fullPayload.spend.nextAction).toBe("retrieve_credentials");
      expect(fullPayload.spend.approvalUrl).toBeNull();
      expect(fullPayload.card).toStrictEqual({
        brand: "visa",
        number: FULL_CARD_FIXTURE.number,
        cvc: FULL_CARD_FIXTURE.cvc,
        expMonth: 12,
        expYear: 2030,
        billingAddress: {
          name: "Ada Lovelace",
          line1: "742 Evergreen Terrace",
          city: "Springfield",
          state: "IL",
          postalCode: "62704",
          country: "US",
        },
        validUntil,
      });

      const ordinary = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [200],
      );
      expect(JSON.stringify(ordinary.body)).not.toContain(
        FULL_CARD_FIXTURE.number,
      );

      minimalCard = true;
      const minimalReleased = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [200],
      );
      const minimalPayload = walletSpendCredentialsSchema.parse(
        JSON.parse(await minimalReleased.body.text()) as unknown,
      );
      expect(minimalPayload.card).toStrictEqual({
        brand: "visa",
        number: FULL_CARD_FIXTURE.number,
        expMonth: 12,
        expYear: 2030,
      });

      await accept(
        clients.wallet.cancelSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [200],
      );
      const afterCancel = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(afterCancel.body.error.code).toBe("WALLET_SPEND_NOT_APPROVED");
    },
  );

  it(
    "wallet-021 withholds credentials for changed amount in the expanded Link response",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(
            linkSpendFixture(spendId("sr_021"), input, { status: "approved" }),
          );
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_021")}`,
          ({ request }) => {
            const includeCard =
              new URL(request.url).searchParams.get("include") === "card";
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_021"), input, {
                status: "approved",
                amount: includeCard ? input.amount + 1 : input.amount,
                ...(includeCard ? { card: FULL_CARD_FIXTURE } : {}),
              }),
            );
          },
        ),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      const denied = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(denied.body.error.code).toBe("WALLET_APPROVAL_MISMATCH");
      const raw = JSON.stringify(denied.body);
      expect(raw).not.toContain(FULL_CARD_FIXTURE.number);
      expect(raw).not.toContain('"card"');
      expect(raw).not.toContain(FULL_CARD_FIXTURE.billing_address.line1);
    },
  );

  it(
    "wallet-025 withholds credentials for expired card in the expanded Link response",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startTime = now();
      mockNow(startTime);
      onTestFinished(() => {
        clearMockNow();
      });

      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun({ clockTime: startTime });
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      const expiredValidUntil = isoOffset(-1000);
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(
            linkSpendFixture(spendId("sr_025"), input, { status: "approved" }),
          );
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_025")}`,
          ({ request }) => {
            const includeCard =
              new URL(request.url).searchParams.get("include") === "card";
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_025"), input, {
                status: "approved",
                ...(includeCard
                  ? {
                      card: {
                        ...FULL_CARD_FIXTURE,
                        valid_until: expiredValidUntil,
                      },
                    }
                  : {}),
              }),
            );
          },
        ),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      const denied = await accept(
        clients.wallet.spendCredentials({
          headers: member.runHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [409],
      );
      expect(denied.body.error.code).toBe("WALLET_CREDENTIALS_EXPIRED");
      const raw = JSON.stringify(denied.body);
      expect(raw).not.toContain(FULL_CARD_FIXTURE.number);
      expect(raw).not.toContain('"card"');
      expect(raw).not.toContain(FULL_CARD_FIXTURE.billing_address.line1);
    },
  );

  it(
    "wallet-027 recovers from a lost creation response and duplicate throttling with the same provider idempotency key and the same intent",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      const receivedBodies: Record<string, unknown>[] = [];
      server.use(
        http.post(
          "https://api.link.com/spend_requests",
          async ({ request }) => {
            const body = (await request.json()) as Record<string, unknown>;
            receivedBodies.push(body);
            if (receivedBodies.length === 1) {
              return HttpResponse.error();
            }
            if (receivedBodies.length === 2) {
              return HttpResponse.json(
                { error: { code: "spend_request_rate_limited" } },
                { status: 429 },
              );
            }
            return HttpResponse.json(
              {
                error: {
                  duplicate_spend_request: linkSpendFixture(
                    spendId("sr_027"),
                    input,
                  ),
                },
              },
              { status: 409 },
            );
          },
        ),
      );

      await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [502],
      );
      const throttled = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [409],
      );
      expect(throttled.body.error.code).toBe("WALLET_CREATION_UNCERTAIN");
      expect(throttled.body.error.message).toContain("wallet spend list");
      expect(throttled.body.error.message).toContain(
        "do not create a replacement",
      );
      const history = await accept(
        clients.wallet.listSpends({ headers: member.runHeaders, query: {} }),
        [200],
      );
      expect(history.body.data).toMatchObject([{ status: "creating" }]);
      expect(receivedBodies).toHaveLength(2);

      const recovered = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      expect(recovered.body).toMatchObject({
        id: history.body.data[0]!.id,
        intentId: input.intentId,
        status: "pending_approval",
      });
      const expected = {
        request_approval: true,
        idempotency_key: `okou_wallet_${recovered.body.id}`,
      };
      expect(receivedBodies).toMatchObject([expected, expected, expected]);
    },
  );

  it(
    "wallet-028 fails closed for a non-Link action URL instead of exposing a phishing link",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(
            linkSpendFixture(spendId("sr_028"), input, {
              approval_url: `https://phishing.example.test/approve/${spendId("sr_028")}`,
            }),
          );
        }),
      );

      const rejected = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [502],
      );
      expect(rejected.body.error.code).toBe("WALLET_INVALID_RESPONSE");
      expect(JSON.stringify(rejected.body)).not.toContain(
        "phishing.example.test",
      );
    },
  );

  it(
    "wallet-030 obtains a separate hosted approval link and preserves its intent across refresh (initial approval failure: null)",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const startTime = now();
      mockNow(startTime);
      onTestFinished(() => {
        clearMockNow();
      });

      let refreshCalls = 0;
      mockStandardLinkOAuth({
        initialExpiresIn: 120,
        refreshedAccessToken: "link-refreshed-030",
        onRefresh: () => {
          refreshCalls += 1;
          return undefined;
        },
      });
      const member = await startInteractiveWalletRun({ clockTime: startTime });
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      const approvalLink = `https://app.link.com/activity/approve/${spendId("sr_030")}`;
      let retrieveAuth: string | null = null;
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(
            linkSpendFixture(spendId("sr_030"), input, {
              status: "created",
              approval_url: undefined,
            }),
          );
        }),
        http.post(
          `https://api.link.com/spend_requests/${spendId("sr_030")}/request_approval`,
          () => {
            return HttpResponse.json({
              id: spendId("sr_030"),
              approval_link: approvalLink,
            });
          },
        ),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_030")}`,
          ({ request }) => {
            retrieveAuth = request.headers.get("authorization");
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_030"), input, {
                status: "pending_approval",
                approval_url: undefined,
              }),
            );
          },
        ),
      );

      const first = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      expect(first.body).toMatchObject({
        intentId: input.intentId,
        status: "pending_approval",
        approvalUrl: expect.stringMatching(
          new RegExp("/actions/" + first.body.id + "$", "u"),
        ),
        nextAction: "wait_for_user",
      });

      mockNow(startTime + 70_000);
      const repeated = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      expect(refreshCalls).toBe(1);
      expect(retrieveAuth).toBe("Bearer link-refreshed-030");
      expect(repeated.body.id).toBe(first.body.id);
      expect(repeated.body.intentId).toBe(input.intentId);
      expect(repeated.body.approvalUrl).toBe(first.body.approvalUrl);
    },
  );

  it(
    "wallet-033 reports Link action resolution auto_resume without treating it as approval",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      const actionUrl = "https://hooks.stripe.com/link/auth/033";
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_033"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_033")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_033"), input, {
                status: "requires_action",
                status_details: {
                  requires_action: {
                    next_action: {
                      type: "authentication",
                      resolution: "auto_resume",
                      action_url: actionUrl,
                    },
                  },
                },
                card: FULL_CARD_FIXTURE,
                shared_payment_token: "spt_secret_033",
              }),
            );
          },
        ),
      );

      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      const read = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [200],
      );
      expect(read.body.status).toBe("requires_action");
      expect(read.body.nextAction).toBe("wait_for_user");
      expect(read.body.approvalUrl).toBeNull();
      expect(read.body.action).toStrictEqual({
        type: "authentication",
        resolution: "auto_resume",
        url: expect.stringMatching(
          new RegExp("/actions/" + read.body.id + "$", "u"),
        ),
      });
      const raw = JSON.stringify(read.body);
      expect(raw).not.toContain(FULL_CARD_FIXTURE.number);
      expect(raw).not.toContain("spt_secret_033");
    },
  );

  it(
    "wallet-034 reports Link action resolution create_new_spend_request without treating it as approval",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      const actionUrl = "https://hooks.stripe.com/link/auth/034";
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_034"), input));
        }),
        http.get(
          `https://api.link.com/spend_requests/${spendId("sr_034")}`,
          () => {
            return HttpResponse.json(
              linkSpendFixture(spendId("sr_034"), input, {
                status: "requires_action",
                status_details: {
                  requires_action: {
                    next_action: {
                      type: "authentication",
                      resolution: "create_new_spend_request",
                      action_url: actionUrl,
                    },
                  },
                },
                card: FULL_CARD_FIXTURE,
                shared_payment_token: "spt_secret_034",
              }),
            );
          },
        ),
      );

      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      const read = await accept(
        clients.wallet.getSpend({
          headers: member.runHeaders,
          params: { id: created.body.id },
          query: {},
        }),
        [200],
      );
      expect(read.body.status).toBe("requires_action");
      expect(read.body.nextAction).toBe("new_approval_required");
      expect(read.body.approvalUrl).toBeNull();
      expect(read.body.action).toStrictEqual({
        type: "authentication",
        resolution: "create_new_spend_request",
        url: expect.stringMatching(
          new RegExp("/actions/" + read.body.id + "$", "u"),
        ),
      });
      const raw = JSON.stringify(read.body);
      expect(raw).not.toContain(FULL_CARD_FIXTURE.number);
      expect(raw).not.toContain("spt_secret_034");
    },
  );

  it(
    "wallet-040 keeps a rejected spend intent recoverable without prescribing repeated wallet consent",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      const input = spendPayload();
      let attempts = 0;
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          attempts += 1;
          if (attempts === 1) {
            return HttpResponse.json(
              { error: { code: "unauthorized_client" } },
              { status: 401, headers: { "request-id": "req_040retry" } },
            );
          }
          return HttpResponse.json(linkSpendFixture(spendId("sr_040"), input));
        }),
      );

      const rejected = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [409],
      );
      expect(rejected.body.error.code).toBe("WALLET_PROVIDER_AUTH_REJECTED");
      expect(rejected.body.error.message).toContain("operation: spend_create");
      expect(rejected.body.error.message).toContain(
        "provider: unauthorized_client",
      );
      expect(rejected.body.error.message).toMatch(
        /reference: [0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i,
      );

      const status = await accept(
        clients.wallet.status({ headers: member.runHeaders }),
        [200],
      );
      expect(status.body.connected).toBeTruthy();

      const retried = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );
      expect(retried.body.intentId).toBe(input.intentId);
      expect(retried.body.status).toBe("pending_approval");
    },
  );

  it(
    "wallet-051 requires reconnecting when Link explicitly rejects a rotating refresh grant from spend",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth({
        initialExpiresIn: 30,
        onRefresh: () => {
          return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
        },
      });
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);
      const changesBeforeSpend = walletChangedCalls().length;

      const rejected = await accept(
        clients.wallet.createSpend({
          headers: member.runHeaders,
          body: spendPayload(),
        }),
        [409],
      );
      expect(rejected.body.error.code).toBe("WALLET_RECONNECT_REQUIRED");
      expect(rejected.body.error.message).toContain("operation: oauth_refresh");
      expect(rejected.body.error.message).toContain("provider: invalid_grant");

      const runStatus = await accept(
        clients.wallet.status({ headers: member.runHeaders }),
        [200],
      );
      expect(runStatus.body.connected).toBeFalsy();

      const settings = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(settings.body).toMatchObject({
        connected: false,
        connectionStatus: "reconnect-required",
        scopeChange: null,
      });

      const newChanges = walletChangedCalls().slice(changesBeforeSpend);
      expect(newChanges).toHaveLength(1);
      expect(newChanges[0]?.[1]).toStrictEqual({ orgId: member.orgId });
    },
  );

  it(
    "wallet-053 keeps Link credentials and provider free text out of diagnostic responses",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const accessSecret = "link-access-secret-053";
      const refreshSecret = "link-refresh-secret-053";
      mockStandardLinkOAuth({
        initialAccessToken: accessSecret,
        initialRefreshToken: refreshSecret,
      });
      const member = await startInteractiveWalletRun();
      const clients = walletClients();
      await connectWalletViaRun(member.runHeaders, member.actor, clients);

      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(
            {
              error: {
                code: `echo_${accessSecret}`,
                message: `access_token=${accessSecret}; refresh_token=${refreshSecret}; client_secret=link-client-secret; billing_address=${FULL_CARD_FIXTURE.billing_address.line1}; card_number=${FULL_CARD_FIXTURE.number}; cvc=${FULL_CARD_FIXTURE.cvc}`,
              },
            },
            {
              status: 401,
              headers: {
                "request-id": `req_${accessSecret}`,
                "www-authenticate": `Bearer error="echo_${refreshSecret}"`,
              },
            },
          );
        }),
      );

      const rejected = await accept(
        clients.wallet.createSpend({
          headers: member.runHeaders,
          body: spendPayload(),
        }),
        [409],
      );
      expect(rejected.body.error.code).toBe("WALLET_PROVIDER_AUTH_REJECTED");
      expect(rejected.body.error.message).toContain("provider: unrecognized");

      assertNoLeakedCardCredentials(rejected.body);
      const serialized = JSON.stringify(rejected.body);
      expect(serialized).not.toContain(accessSecret);
      expect(serialized).not.toContain(refreshSecret);
      expect(serialized).not.toContain("link-client-secret");
      expect(serialized).not.toContain(FULL_CARD_FIXTURE.billing_address.line1);
      expect(serialized).not.toContain(`cvc=${FULL_CARD_FIXTURE.cvc}`);
    },
  );

  it(
    "wallet-075 requests payment, profile and transaction consent from both CLI and settings",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const clients = walletClients();

      const assertConsentUrl = (urlText: string) => {
        const parsed = new URL(urlText);
        const scopes = parsed.searchParams.get("scope")?.split(" ") ?? [];
        expect(scopes).toContain("payment_methods.agentic");
        expect(scopes).toContain("userinfo:read");
        expect(
          JSON.parse(
            parsed.searchParams.get("authorization_details") ?? "[]",
          ) as unknown,
        ).toStrictEqual([
          { type: "source", actions: ["read_link_transactions"] },
        ]);
      };

      const cliStarted = await accept(
        clients.wallet.connect({ headers: member.runHeaders, body: {} }),
        [200],
      );
      const target = await openWalletAction(
        sessionHeadersFor(member.actor),
        cliStarted.body.url,
      );
      assertConsentUrl(target);
      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: {
            state: extractOAuthState(target),
            code: "cli-consent-code",
          },
        }),
        [200],
      );
      const afterCli = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(afterCli.body).toMatchObject({
        connectionStatus: "connected",
        scopeChange: null,
        authorization: {
          capabilities: {
            payments: true,
            userInfo: true,
            transactions: true,
          },
        },
      });

      const settingsStarted = await accept(
        clients.user.connect({
          headers: sessionHeadersFor(member.actor),
          body: {},
        }),
        [200],
      );
      assertConsentUrl(settingsStarted.body.url);
      await accept(
        clients.callback.callback({
          headers: sessionHeadersFor(member.actor),
          query: {
            state: extractOAuthState(settingsStarted.body.url),
            code: "settings-consent-code",
          },
        }),
        [200],
      );
      const afterSettings = await accept(
        clients.user.status({ headers: sessionHeadersFor(member.actor) }),
        [200],
      );
      expect(afterSettings.body).toMatchObject({
        connectionStatus: "connected",
        scopeChange: null,
        authorization: {
          capabilities: {
            payments: true,
            userInfo: true,
            transactions: true,
          },
        },
      });
    },
  );
  it(
    "wallet-006 keeps purchase ownership scoped to the user, organization and agent",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockStandardLinkOAuth();
      const member = await startInteractiveWalletRun();
      const peer = await startInteractiveWalletRun();
      const clients = walletClients();

      await connectWalletViaRun(member.runHeaders, member.actor, clients);
      const input = spendPayload();
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(linkSpendFixture(spendId("sr_006"), input));
        }),
      );
      const created = await accept(
        clients.wallet.createSpend({ headers: member.runHeaders, body: input }),
        [200],
      );

      const [peerStatus] = await Promise.all([
        accept(clients.wallet.status({ headers: peer.runHeaders }), [200]),
        accept(
          clients.wallet.getSpend({
            headers: peer.runHeaders,
            params: { id: created.body.id },
            query: {},
          }),
          [404],
        ),
        accept(
          clients.wallet.cancelSpend({
            headers: peer.runHeaders,
            params: { id: created.body.id },
            body: {},
          }),
          [404],
        ),
        accept(
          clients.wallet.spendCredentials({
            headers: peer.runHeaders,
            params: { id: created.body.id },
            body: {},
          }),
          [404],
        ),
      ]);
      expect(peerStatus.body.connected).toBeFalsy();
    },
  );
});
