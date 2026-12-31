import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { randomUUID } from "node:crypto";
import {
  walletCallbackContract,
  walletContract,
  walletSpendCredentialsSchema,
  walletUserContract,
} from "@okouai/api-contracts/contracts/wallet";
import { webhookWorkflowAutomationContract } from "@okouai/api-contracts/contracts/webhooks";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { computeHmacSignature } from "../../../lib/webhook-signature/hmac";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { walletRoutes } from "../wallet";
import { webhooksWorkflowAutomationsRoutes } from "../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import {
  executionEnvironment,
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
  if (preview.body.request.actionType === "wallet.connect") {
    await accept(
      actions.decide({ headers, params, body: { choice: "open" } }),
      [409],
    );
  }
  return result.body.url;
}

const context = testContext();
const accounts = createBddApi(context);
const routeMocks = createRouteMocks(context);
const LINK_CONFIG = [
  "LINK_OAUTH_CLIENT_ID",
  "LINK_OAUTH_CLIENT_SECRET",
  "LINK_STRIPE_PUBLISHABLE_KEY",
] as const;
const FINANCIAL_READ = "userinfo:read financial_insights.transactions.read";
const FULL_ACCESS = `payment_methods.agentic ${FINANCIAL_READ}`;
const LINK_TRANSACTIONS = Object.freeze([
  { type: "source", actions: ["read_link_transactions"] },
]);

function clients() {
  const app = setupApp({ context, routes: walletRoutes });
  return {
    agent: app(walletContract),
    member: app(walletUserContract),
    oauth: app(walletCallbackContract),
  };
}

function session(actor: ApiTestUser) {
  routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return { authorization: "Bearer clerk-session" };
}

function configureLink(): void {
  mockEnv("LINK_OAUTH_CLIENT_ID", "wallet-public-client");
  mockEnv("LINK_OAUTH_CLIENT_SECRET", "wallet-public-secret");
  mockEnv("LINK_STRIPE_PUBLISHABLE_KEY", "pk_test_wallet_public");
}

interface ProviderAuthorization {
  readonly scope: string;
  readonly transactions?: boolean;
  readonly expiresIn?: number;
}

function mockLinkConsent(
  initial: ProviderAuthorization = { scope: FULL_ACCESS, transactions: true },
  refresh: ProviderAuthorization = initial,
): void {
  configureLink();
  server.use(
    http.post("https://login.link.com/auth/token", async ({ request }) => {
      const params = new URLSearchParams(await request.text());
      const rotating = params.get("grant_type") === "refresh_token";
      const grant = rotating ? refresh : initial;
      return HttpResponse.json({
        access_token: rotating ? "public-rotated-access" : "public-access",
        refresh_token: rotating ? "public-rotated-refresh" : "public-refresh",
        token_type: "Bearer",
        expires_in: grant.expiresIn ?? 3600,
        scope: grant.scope,
        authorization_details: grant.transactions ? LINK_TRANSACTIONS : [],
      });
    }),
    http.post("https://login.link.com/auth/revoke", () => {
      return new HttpResponse(null, { status: 200 });
    }),
  );
}

function oauthState(url: string): string {
  const state = new URL(url).searchParams.get("state");
  if (!state) {
    throw new Error("Missing wallet consent state");
  }
  return state;
}

async function approveConsent(actor: ApiTestUser, consentUrl: string) {
  const state = oauthState(consentUrl);
  const { oauth } = clients();
  const exchange = await accept(
    oauth.callback({
      headers: session(actor),
      query: { state, code: "link-public-consent" },
    }),
    [200],
  );
  expect(exchange.body.status).toBe("success");
  return state;
}

async function walletChat() {
  configureLink();
  const owner = await publicChatActor(context, {
    optionalEnvironmentNames: LINK_CONFIG,
  });
  const chat = createChatFilesBddApi(context);
  async function launch(prompt: string) {
    return await owner.run(async () => {
      const sent = await chat.sendAndLaunch(owner.actor, {
        model: owner.model,
        prompt,
      });
      const execution = await owner.executionInput(sent.runId);
      return {
        execution,
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
      };
    });
  }
  const launched = await launch("Check my Link wallet before I place an order");
  return { ...launched, actor: owner.actor, launch };
}

function purchase(test = true) {
  return {
    intentId: randomUUID(),
    amount: 3500,
    currency: "usd" as const,
    merchantName: "Example Books",
    merchantUrl: "https://books.example.test/order/reference",
    context:
      "Purchase two copies of the distributed systems handbook for the workspace library, including standard shipping.",
    test,
  };
}

const BOOK_TRANSACTION = Object.freeze({
  id: "txn_wallet_public_books",
  source_id: "source_wallet_public",
  amount: 3500,
  currency: "usd",
  created_date: "2026-10-12",
  description: "Workspace library books",
  origin: "link",
  category: "books",
  status: "posted",
});

function providerPurchase(
  id: string,
  input: ReturnType<typeof purchase>,
  status: "created" | "pending_approval" | "approved" = "pending_approval",
) {
  return {
    id,
    status,
    amount: input.amount,
    currency: input.currency,
    merchant_name: input.merchantName,
    merchant_url: input.merchantUrl,
    approval_url:
      status === "created"
        ? undefined
        : `https://app.link.com/activity/approve/${id}`,
    created_at: nowDate().toISOString(),
    updated_at: nowDate().toISOString(),
  };
}

describe("public Link wallet access and purchase history", () => {
  it(
    "wallet-001 guides an interactive agent to hosted consent without exposing Link configuration",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, execution } = await walletChat();
      const status = await accept(clients().agent.status({ headers }), [200]);
      expect(status.body).toMatchObject({
        connected: false,
        nextAction: "connect",
      });
      expect(execution.appendSystemPrompt).toContain("okou wallet guide");
      expect(execution.appendSystemPrompt).toContain(
        "Require separate approval per purchase.",
      );
      expect(
        Object.keys(executionEnvironment(execution)).filter((key) => {
          return key.startsWith("LINK_");
        }),
      ).toStrictEqual([]);
    },
  );

  it(
    "wallet-018 denies personal payment access to an unattended automation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      configureLink();
      const owner = await publicChatActor(context, {
        tier: "team",
        optionalEnvironmentNames: LINK_CONFIG,
      });
      const execution = await owner.run(async () => {
        const workflowId = await createWorkflowsBddApi(context).createWorkflow(
          owner.actor,
          { name: "wallet-automation-access" },
        );
        const automation = await accept(
          setupApp({ context, routes: workflowAutomationsRoutes })(
            workflowAutomationsContract,
          ).create({
            headers: session(owner.actor),
            params: { workflowId },
            body: { kind: "event", eventType: "webhook-received" },
          }),
          [201],
        );
        const trigger = automation.body;
        if (
          trigger.kind !== "event" ||
          trigger.eventType !== "webhook-received" ||
          !trigger.webhookUrl ||
          !trigger.webhookSecret
        ) {
          throw new Error("Expected an authenticated webhook automation");
        }
        const token = new URL(trigger.webhookUrl).pathname.split("/").at(-1);
        if (!token) {
          throw new Error("Expected a webhook token");
        }
        const body = JSON.stringify({ prompt: "Review yesterday's activity" });
        const timestamp = Math.floor(now() / 1000);
        await accept(
          setupApp({ context, routes: webhooksWorkflowAutomationsRoutes })(
            webhookWorkflowAutomationContract,
          ).post({
            extraHeaders: {
              "content-type": "application/json",
              "x-okou-timestamp": String(timestamp),
              "x-okou-signature": computeHmacSignature(
                body,
                trigger.webhookSecret,
                timestamp,
              ),
            },
            params: { token },
            body,
          }),
          [200],
        );
        const started = await createRunsApi(context).nextReceivedExecution(
          owner.runnerGroup,
        );
        owner.rememberExecution(started.runId, started.sandboxToken);
        return started;
      });
      const headers = {
        authorization: `Bearer ${okouTokenFromExecution(execution)}`,
      };
      const { agent } = clients();
      const status = await accept(agent.status({ headers }), [403]);
      expect(status.body.error.code).toBe("WALLET_INTERACTIVE_RUN_REQUIRED");
      await accept(agent.connect({ headers, body: {} }), [403]);
      await accept(agent.createSpend({ headers, body: purchase() }), [403]);
      await accept(
        agent.spendCredentials({
          headers,
          params: { id: randomUUID() },
          body: {},
        }),
        [403],
      );
    },
  );

  it("wallet-065 (1/2) connects and disconnects a wallet from member settings without a Run", async () => {
    mockLinkConsent();
    const actor = accounts.user({ orgRole: "org:member" });
    const { agent, member } = clients();
    const headers = session(actor);
    const before = await accept(member.status({ headers }), [200]);
    expect(before.body.connectionStatus).toBe("not-connected");

    const consent = await accept(member.connect({ headers, body: {} }), [200]);
    const state = await approveConsent(actor, consent.body.url);
    const result = await accept(
      member.connectStatus({ headers, body: { state } }),
      [200],
    );
    expect(result.body.status).toBe("authorized");
    const connected = await accept(member.status({ headers }), [200]);
    expect(connected.body.connectionStatus).toBe("connected");
    await accept(agent.createSpend({ headers, body: purchase() }), [403]);

    await accept(member.disconnect({ headers, body: {} }), [200]);
    const after = await accept(member.status({ headers }), [200]);
    expect(after.body.connectionStatus).toBe("not-connected");
  });

  it("wallet-065 (2/2) keeps the linked wallet private from peers and other workspaces", async () => {
    mockLinkConsent();
    const actor = accounts.user({ orgRole: "org:member" });
    const { member } = clients();
    const consent = await accept(
      member.connect({ headers: session(actor), body: {} }),
      [200],
    );
    const state = await approveConsent(actor, consent.body.url);
    const viewers = [
      accounts.user({ orgId: requireOrgId(actor), orgRole: "org:member" }),
      accounts.user({ userId: actor.userId, orgRole: "org:member" }),
    ];

    for (const viewer of viewers) {
      const headers = session(viewer);
      const publicStatus = await accept(member.status({ headers }), [200]);
      expect(publicStatus.body.connected).toBeFalsy();
      const consentStatus = await accept(
        member.connectStatus({ headers, body: { state } }),
        [200],
      );
      expect(consentStatus.body.status).toBe("unavailable");
      await accept(member.disconnect({ headers, body: {} }), [200]);
    }

    const ownerStatus = await accept(
      member.status({ headers: session(actor) }),
      [200],
    );
    expect(ownerStatus.body.connected).toBeTruthy();
  });

  it(
    "wallet-067 reads redacted Link transactions with financial consent and denies spending",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockLinkConsent({ scope: FINANCIAL_READ, transactions: true });
      const { actor, headers } = await walletChat();
      const { agent, member } = clients();
      const consent = await accept(agent.connect({ headers, body: {} }), [200]);
      const target = await openWalletAction(session(actor), consent.body.url);
      const authorization = new URL(target).searchParams;
      expect(authorization.get("scope")).toBe(
        "payment_methods.agentic userinfo:read",
      );
      expect(authorization.get("authorization_details")).toContain(
        "read_link_transactions",
      );
      await approveConsent(actor, target);

      const status = await accept(agent.status({ headers }), [200]);
      expect(status.body).toMatchObject({
        connected: true,
        nextAction: "connect",
        checkoutAvailable: false,
        authorization: {
          capabilities: {
            userInfo: true,
            transactions: true,
            payments: false,
            paymentMethods: false,
          },
        },
      });
      const denied = await accept(
        agent.createSpend({ headers, body: purchase() }),
        [403],
      );
      expect(denied.body.error.code).toBe("WALLET_SCOPE_REQUIRED");
      await accept(agent.paymentMethods({ headers, query: {} }), [403]);
      await accept(
        member.paymentMethods({ headers: session(actor), query: {} }),
        [403],
      );

      const providerQueries: URLSearchParams[] = [];
      server.use(
        http.get("https://api.link.com/transactions", ({ request }) => {
          const query = new URL(request.url).searchParams;
          providerQueries.push(query);
          return query.has("starting_after")
            ? HttpResponse.json({
                data: [
                  {
                    ...BOOK_TRANSACTION,
                    card: "private-test-card",
                    token: "private-test-token",
                  },
                ],
                has_more: true,
              })
            : HttpResponse.json([]);
        }),
      );
      const query = {
        startDate: "2026-10-01",
        endDate: "2026-10-30",
        startingAfter: "txn_earlier",
        category: "books",
        limit: 3,
      };
      const fromRun = await accept(
        agent.transactions({ headers, query }),
        [200],
      );
      const fromSettings = await accept(
        member.activity({ headers: session(actor), query }),
        [200],
      );
      expect(fromRun.body).toStrictEqual({
        data: [
          {
            id: BOOK_TRANSACTION.id,
            sourceId: BOOK_TRANSACTION.source_id,
            amount: 3500,
            currency: "usd",
            date: BOOK_TRANSACTION.created_date,
            description: BOOK_TRANSACTION.description,
            origin: "link",
            category: "books",
            status: "posted",
          },
        ],
        hasMore: true,
        nextCursor: BOOK_TRANSACTION.id,
      });
      expect(fromSettings.body).toStrictEqual(fromRun.body);
      expect(fromRun.headers.get("cache-control")).toBe("no-store");
      expect(fromSettings.headers.get("cache-control")).toBe("no-store");
      expect(
        providerQueries.map((value) => {
          return Object.fromEntries(value);
        }),
      ).toStrictEqual(
        Array.from({ length: 2 }, () => {
          return {
            date_start: "2026-10-01",
            date_end: "2026-10-30",
            starting_after: "txn_earlier",
            category: "books",
            limit: "3",
            origin: "link",
          };
        }),
      );
      await accept(member.activity({ headers, query }), [403]);
      const peer = accounts.user({
        orgId: requireOrgId(actor),
        orgRole: "org:member",
      });
      await accept(member.activity({ headers: session(peer), query }), [409]);
      const empty = await accept(
        agent.transactions({ headers, query: {} }),
        [200],
      );
      expect(empty.body).toStrictEqual({
        data: [],
        hasMore: null,
        nextCursor: null,
      });
      await accept(
        agent.transactions({
          headers,
          query: { startDate: query.endDate, endDate: query.startDate },
        }),
        [400],
      );
    },
  );

  it(
    "wallet-068 keeps the current grant while additional financial consent is pending or declined",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockLinkConsent({ scope: FULL_ACCESS });
      const { actor, headers } = await walletChat();
      const { agent, member, oauth } = clients();
      const first = await accept(agent.connect({ headers, body: {} }), [200]);
      await approveConsent(
        actor,
        await openWalletAction(session(actor), first.body.url),
      );

      await accept(agent.transactions({ headers, query: {} }), [403]);
      await accept(
        member.activity({ headers: session(actor), query: {} }),
        [403],
      );
      const settings = await accept(
        member.status({ headers: session(actor) }),
        [200],
      );
      expect(settings.body).toMatchObject({
        connected: true,
        connectionStatus: "scope-mismatch",
      });
      expect(settings.body.scopeChange?.addedScopes).toContain(
        "read_link_transactions",
      );

      const upgrade = await accept(agent.connect({ headers, body: {} }), [200]);
      const target = await openWalletAction(session(actor), upgrade.body.url);
      expect(new URL(target).searchParams.get("scope")).toContain(
        "payment_methods.agentic",
      );
      await accept(agent.transactions({ headers, query: {} }), [403]);
      const pending = await accept(agent.status({ headers }), [200]);
      expect(pending.body.authorization.capabilities.payments).toBeTruthy();
      const declined = await accept(
        oauth.callback({
          headers: session(actor),
          query: {
            state: oauthState(target),
            error: "access_denied",
          },
        }),
        [200],
      );
      expect(declined.body.status).toBe("error");
      const bank = await accept(agent.status({ headers }), [200]);
      expect(bank.body.authorization.capabilities).toMatchObject({
        payments: true,
        transactions: false,
      });
    },
  );

  it(
    "wallet-069 exposes saved-card summaries and verification limits without private fields",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockLinkConsent();
      const { actor, headers } = await walletChat();
      const { agent, member } = clients();
      const consent = await accept(agent.connect({ headers, body: {} }), [200]);
      await approveConsent(
        actor,
        await openWalletAction(session(actor), consent.body.url),
      );

      const card = {
        id: "pm_fixture",
        type: "card",
        name: "Visa",
        is_default: true,
        card_details: {
          brand: "visa",
          last4: "4242",
          number: "4111111111114242",
          cvc: "test-cvc-private",
        },
        billing_address: { line1: "Private testing road" },
        token: "private-wallet-test-token",
      };
      const verificationUrl =
        "https://app.link.com/activity/verify/wallet-public";
      let hasCard = true;
      server.use(
        http.get("https://api.link.com/payment-details", () => {
          return HttpResponse.json({ payment_details: hasCard ? [card] : [] });
        }),
        http.get("https://api.link.com/payment-details/:id", ({ params }) => {
          return params.id === card.id
            ? HttpResponse.json(card)
            : HttpResponse.json({}, { status: 404 });
        }),
        http.get("https://api.link.com/userinfo", () => {
          return HttpResponse.json({
            name: "Library Buyer",
            address: card.billing_address,
            agent_wallet_spend_limits: {
              per_transaction: { limit: 5000 },
              daily: { limit: 10_000, used: 3500, remaining: 6500 },
              thirty_day: { limit: 50_000, used: 3500, remaining: 46_500 },
            },
            agent_wallet_step_up: {
              status: "identity_verification",
              action_url: verificationUrl,
            },
          });
        }),
      );

      const list = await accept(
        agent.paymentMethods({ headers, query: {} }),
        [200],
      );
      const saved = await accept(
        agent.paymentMethod({ headers, params: { id: card.id }, query: {} }),
        [200],
      );
      expect(list.body.data).toStrictEqual([saved.body]);
      expect(saved.body.cardSummary).toStrictEqual({
        brand: "visa",
        last4: "4242",
      });
      const settings = await accept(
        member.paymentMethods({ headers: session(actor), query: {} }),
        [200],
      );
      expect(settings.body).toStrictEqual(list.body);
      expect(settings.headers.get("cache-control")).toBe("no-store");
      await accept(member.paymentMethods({ headers, query: {} }), [403]);
      for (const viewer of [
        accounts.user({ orgId: requireOrgId(actor) }),
        accounts.user(),
      ]) {
        await accept(
          member.paymentMethods({ headers: session(viewer), query: {} }),
          [409],
        );
      }
      await accept(
        agent.paymentMethod({
          headers,
          params: { id: "pm_missing" },
          query: {},
        }),
        [404],
      );
      const profile = await accept(
        agent.userInfo({ headers, query: {} }),
        [200],
      );
      expect(profile.body.spendLimits?.daily).toStrictEqual({
        limit: 10_000,
        used: 3500,
        remaining: 6500,
      });
      expect(profile.body.verification?.actionUrl).toBe(verificationUrl);
      const visible = JSON.stringify([
        list.body,
        saved.body,
        settings.body,
        profile.body,
      ]);
      for (const privateValue of [
        card.card_details.number,
        card.card_details.cvc,
        card.billing_address.line1,
        card.token,
      ]) {
        expect(visible).not.toContain(privateValue);
      }

      hasCard = false;
      const empty = await accept(
        agent.paymentMethods({ headers, query: {} }),
        [200],
      );
      expect(empty.body).toStrictEqual({ data: [] });
    },
  );

  async function expiringWallet(retainTransactions: boolean) {
    mockLinkConsent(
      { scope: "userinfo:read", transactions: true, expiresIn: 1 },
      {
        scope: retainTransactions ? FINANCIAL_READ : "userinfo:read",
        transactions: retainTransactions,
      },
    );
    onTestFinished(clearMockNow);
    const clock = now();
    mockNow(clock);
    const { actor, headers } = await walletChat();
    const { agent } = clients();
    const consent = await accept(agent.connect({ headers, body: {} }), [200]);
    await approveConsent(
      actor,
      await openWalletAction(session(actor), consent.body.url),
    );
    mockNow(clock + 2000);
    const providerTokens: (string | null)[] = [];
    server.use(
      http.get("https://api.link.com/transactions", ({ request }) => {
        providerTokens.push(request.headers.get("authorization"));
        return HttpResponse.json({ data: [BOOK_TRANSACTION] });
      }),
    );
    return { headers, agent, providerTokens };
  }

  it(
    "wallet-072 retains financial reads when the provider refreshes a read-only grant",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, agent, providerTokens } = await expiringWallet(true);
      const read = await accept(
        agent.transactions({ headers, query: {} }),
        [200],
      );
      expect(
        read.body.data.map(({ id }) => {
          return id;
        }),
      ).toStrictEqual([BOOK_TRANSACTION.id]);
      expect(providerTokens).toStrictEqual(["Bearer public-rotated-access"]);
      const status = await accept(agent.status({ headers }), [200]);
      expect(status.body.authorization.capabilities).toMatchObject({
        payments: false,
        transactions: true,
      });
    },
  );

  it(
    "wallet-073 denies a financial read after the refreshed grant loses that permission",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, agent, providerTokens } = await expiringWallet(false);
      await accept(agent.transactions({ headers, query: {} }), [403]);
      expect(providerTokens).toStrictEqual([]);
      const status = await accept(agent.status({ headers }), [200]);
      expect(status.body.authorization.capabilities).toMatchObject({
        payments: false,
        transactions: false,
      });
    },
  );

  it(
    "wallet-074 reads a saved purchase without sending approval and recovers on an explicit retry",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockLinkConsent();
      const { actor, headers } = await walletChat();
      const { agent } = clients();
      const consent = await accept(agent.connect({ headers, body: {} }), [200]);
      await approveConsent(
        actor,
        await openWalletAction(session(actor), consent.body.url),
      );
      const input = purchase();
      const providerId = `sr_${randomUUID()}`;
      const receipt = providerPurchase(providerId, input, "created");
      const pending = providerPurchase(providerId, input);
      let approvalAvailable = false;
      let approvalRequests = 0;
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          return HttpResponse.json(receipt);
        }),
        http.get(`https://api.link.com/spend_requests/${providerId}`, () => {
          return HttpResponse.json(receipt);
        }),
        http.post(
          `https://api.link.com/spend_requests/${providerId}/request_approval`,
          () => {
            approvalRequests += 1;
            return approvalAvailable
              ? HttpResponse.json({
                  id: providerId,
                  approval_link: pending.approval_url,
                })
              : HttpResponse.json({ error: "unavailable" }, { status: 503 });
          },
        ),
      );

      await accept(agent.createSpend({ headers, body: input }), [502]);
      const history = await accept(
        agent.listSpends({ headers, query: {} }),
        [200],
      );
      expect(history.body.data).toHaveLength(1);
      const params = { id: history.body.data[0]!.id };
      const requestsAfterCreate = approvalRequests;
      const created = await accept(
        agent.getSpend({ headers, params, query: {} }),
        [200],
      );
      expect(created.body).toMatchObject({
        id: params.id,
        status: "created",
        approvalUrl: null,
      });
      expect(approvalRequests).toBe(requestsAfterCreate);

      approvalAvailable = true;
      const retry = await accept(
        agent.createSpend({ headers, body: input }),
        [200],
      );
      expect(retry.body).toMatchObject({
        id: params.id,
        approvalUrl: expect.stringMatching(
          new RegExp("/actions/" + params.id + "$", "u"),
        ),
      });
      expect(approvalRequests).toBe(requestsAfterCreate + 1);
    },
  );

  it(
    "wallet-017 shares a purchase and its approved credentials only with the owning workspace member",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockLinkConsent();
      const { actor, headers, launch } = await walletChat();
      const { agent, member } = clients();
      const consent = await accept(agent.connect({ headers, body: {} }), [200]);
      await approveConsent(
        actor,
        await openWalletAction(session(actor), consent.body.url),
      );

      const inputs = [purchase(false), purchase(false), purchase()];
      const providerIds = inputs.map(() => {
        return `sr_${randomUUID()}`;
      });
      const card = {
        brand: "visa",
        number: "4111111111114242",
        exp_month: 12,
        exp_year: 2030,
      };
      let createIndex = 0;
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          const index = createIndex++;
          return HttpResponse.json(
            providerPurchase(providerIds[index]!, inputs[index]!),
          );
        }),
        http.get(
          `https://api.link.com/spend_requests/${providerIds[0]}`,
          ({ request }) => {
            return HttpResponse.json({
              ...providerPurchase(providerIds[0]!, inputs[0]!, "approved"),
              card: new URL(request.url).searchParams.has("include")
                ? card
                : undefined,
            });
          },
        ),
      );

      const first = await accept(
        agent.createSpend({ headers, body: inputs[0]! }),
        [200],
      );
      const followup = await launch(
        "Check the approval and add the new library order",
      );
      const params = { id: first.body.id };
      const status = await accept(
        agent.status({ headers: followup.headers }),
        [200],
      );
      expect(status.body.connected).toBeTruthy();
      const approved = await accept(
        agent.getSpend({ headers: followup.headers, params, query: {} }),
        [200],
      );
      expect(approved.body.status).toBe("approved");
      const credentials = await accept(
        agent.spendCredentials({
          headers: followup.headers,
          params,
          body: {},
        }),
        [200],
      );
      const approvedCard = walletSpendCredentialsSchema.parse(
        JSON.parse(await credentials.body.text()),
      );
      expect(approvedCard.spend.id).toBe(first.body.id);
      expect(approvedCard.card).toMatchObject({
        brand: card.brand,
        number: card.number,
      });

      const second = await accept(
        agent.createSpend({ headers: followup.headers, body: inputs[1]! }),
        [200],
      );
      const practice = await accept(
        agent.createSpend({ headers, body: inputs[2]! }),
        [200],
      );

      const memberHeaders = session(actor);
      const firstPage = await accept(
        member.transactions({ headers: memberHeaders, query: { limit: 1 } }),
        [200],
      );
      expect(firstPage.headers.get("cache-control")).toBe("no-store");
      expect(
        firstPage.body.transactions.map(({ id, status: purchaseStatus }) => {
          return {
            id,
            status: purchaseStatus,
          };
        }),
      ).toStrictEqual([{ id: second.body.id, status: "pending_approval" }]);
      const cursor = firstPage.body.nextCursor;
      if (!cursor) {
        throw new Error("Expected a cursor for the second history page");
      }
      const secondPage = await accept(
        member.transactions({ headers: memberHeaders, query: { cursor } }),
        [200],
      );
      expect(
        secondPage.body.transactions.map(({ id }) => {
          return id;
        }),
      ).toStrictEqual([first.body.id]);
      expect(secondPage.body.nextCursor).toBeNull();
      const empty = await accept(
        member.transactions({
          headers: memberHeaders,
          query: { cursor: practice.body.id },
        }),
        [200],
      );
      expect(empty.body.transactions).toStrictEqual([]);
      for (const viewer of [
        accounts.user({ orgId: requireOrgId(actor) }),
        accounts.user({ userId: actor.userId }),
      ]) {
        const read = await accept(
          member.transactions({ headers: session(viewer), query: {} }),
          [200],
        );
        expect(read.body.transactions).toStrictEqual([]);
      }
      await accept(
        member.transactions({ headers: followup.headers, query: {} }),
        [403],
      );
      await accept(
        member.disconnect({ headers: session(actor), body: {} }),
        [200],
      );
      const after = await accept(
        member.transactions({ headers: session(actor), query: {} }),
        [200],
      );
      expect(
        after.body.transactions.map(({ id }) => {
          return id;
        }),
      ).toStrictEqual([second.body.id, first.body.id]);
      const disconnected = await accept(
        agent.status({ headers: followup.headers }),
        [200],
      );
      expect(disconnected.body.connected).toBeFalsy();
      await accept(
        agent.createSpend({ headers: followup.headers, body: purchase(false) }),
        [409],
      );
    },
  );

  it(
    "wallet-070 records settled payments and refunds and preserves history across consent replacement",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockLinkConsent();
      const { actor, headers } = await walletChat();
      const { agent } = clients();
      const consent = await accept(agent.connect({ headers, body: {} }), [200]);
      await approveConsent(
        actor,
        await openWalletAction(session(actor), consent.body.url),
      );
      const testOrder = purchase();
      const liveOrder = purchase(false);
      const testProviderId = `sr_${randomUUID()}`;
      const liveProviderId = `sr_${randomUUID()}`;
      let firstCreate = true;
      const lastPayment = {
        outcome: "success",
        amount: 3000,
        currency: "usd",
        refund_details: {
          amount: 500,
          currency: "usd",
          state: "succeeded",
          created: 1_791_800_000,
        },
      };
      server.use(
        http.post("https://api.link.com/spend_requests", () => {
          if (firstCreate) {
            firstCreate = false;
            return HttpResponse.json(
              providerPurchase(testProviderId, testOrder),
            );
          }
          return HttpResponse.json(providerPurchase(liveProviderId, liveOrder));
        }),
        http.get(
          `https://api.link.com/spend_requests/${testProviderId}`,
          () => {
            return HttpResponse.json({
              ...providerPurchase(testProviderId, testOrder, "approved"),
              payment_status_details: lastPayment,
              payment_history: [
                {
                  outcome: "decline",
                  amount: 3500,
                  currency: "usd",
                  decline_code: "insufficient_funds",
                },
                lastPayment,
              ],
            });
          },
        ),
      );
      const practice = await accept(
        agent.createSpend({ headers, body: testOrder }),
        [200],
      );
      const real = await accept(
        agent.createSpend({ headers, body: liveOrder }),
        [200],
      );
      const settled = await accept(
        agent.getSpend({
          headers,
          params: { id: practice.body.id },
          query: {},
        }),
        [200],
      );
      expect(settled.body).toMatchObject({
        status: "approved",
        amount: 3500,
        payment: {
          amount: 3000,
          outcome: "success",
          refund: { amount: 500, state: "succeeded" },
        },
        paymentHistory: expect.arrayContaining([
          {
            outcome: "decline",
            amount: 3500,
            currency: "usd",
            declineCode: "insufficient_funds",
          },
        ]),
      });

      const firstPage = await accept(
        agent.listSpends({ headers, query: { limit: 1 } }),
        [200],
      );
      expect(firstPage.body).toMatchObject({
        hasMore: true,
        data: [
          { id: real.body.id, statusSource: "recorded", canRefresh: true },
        ],
      });
      const cursor = firstPage.body.nextCursor;
      if (!cursor) {
        throw new Error("Expected history to provide its cursor");
      }
      const nextPage = await accept(
        agent.listSpends({
          headers,
          query: { limit: 1, startingAfter: cursor },
        }),
        [200],
      );
      expect(nextPage.body).toMatchObject({
        hasMore: false,
        data: [{ id: practice.body.id }],
      });
      const filtered = await accept(
        agent.listSpends({
          headers,
          query: { mode: "test", status: "approved" },
        }),
        [200],
      );
      expect(
        filtered.body.data.map(({ id }) => {
          return id;
        }),
      ).toStrictEqual([practice.body.id]);

      mockLinkConsent({ scope: "userinfo:read" });
      const replacement = await accept(
        agent.connect({ headers, body: {} }),
        [200],
      );
      await approveConsent(
        actor,
        await openWalletAction(session(actor), replacement.body.url),
      );
      const history = await accept(
        agent.listSpends({ headers, query: {} }),
        [200],
      );
      expect(
        history.body.data.map(({ id, canRefresh }) => {
          return { id, canRefresh };
        }),
      ).toStrictEqual([
        { id: real.body.id, canRefresh: false },
        { id: practice.body.id, canRefresh: false },
      ]);
    },
  );

  async function pendingPurchase() {
    mockLinkConsent();
    mockEnv("LINK_APPROVAL_WORKER_URL", "https://wallet-workflow.example.test");
    mockEnv("LINK_APPROVAL_WORKER_SECRET", "wallet-workflow-signing-fixture");
    mockEnv("LINK_APPROVAL_CONTROL_SECRET", "wallet-workflow-control-fixture");
    const { actor, headers, launch, execution } = await walletChat();
    const { agent, member } = clients();
    const consent = await accept(agent.connect({ headers, body: {} }), [200]);
    await approveConsent(
      actor,
      await openWalletAction(session(actor), consent.body.url),
    );
    const purchaseIntent = purchase(false);
    const id = `sr_${randomUUID()}`;
    const receipt = providerPurchase(id, purchaseIntent);
    let canCancel = true;
    let remoteSpend: Record<string, unknown> = receipt;
    server.use(
      http.post("https://wallet-workflow.example.test/start", () => {
        return HttpResponse.json({ ok: true });
      }),
      http.post("https://api.link.com/spend_requests", () => {
        return HttpResponse.json(receipt);
      }),
      http.get(`https://api.link.com/spend_requests/${id}`, () => {
        return HttpResponse.json(remoteSpend);
      }),
      http.post(`https://api.link.com/spend_requests/${id}/cancel`, () => {
        if (!canCancel) {
          return HttpResponse.json(
            { error: "unexpected cancellation" },
            { status: 503 },
          );
        }
        remoteSpend = { ...receipt, status: "canceled" };
        return HttpResponse.json(remoteSpend);
      }),
    );
    const spend = await accept(
      agent.createSpend({ headers, body: purchaseIntent }),
      [200],
    );
    const approvalUrl = spend.body.approvalUrl;
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!approvalUrl || !threadId || !receipt.approval_url) {
      throw new Error(
        "Expected the purchase to have a hosted approval card in the original chat",
      );
    }
    expect(spend.body.autoContinue).toBeTruthy();
    return {
      actor,
      headers,
      launch,
      agent,
      member,
      params: { id: spend.body.id },
      // The installed-client status route still checks provider receipts.
      card: { threadId, approvalUrl: receipt.approval_url },
      expiresAt: spend.body.expiresAt,
      simulateApproval() {
        remoteSpend = providerPurchase(id, purchaseIntent, "approved");
      },
      simulateRequiredAction(
        resolution: "auto_resume" | "create_new_spend_request",
      ) {
        remoteSpend = {
          ...receipt,
          status: "requires_action",
          status_details: {
            requires_action: {
              next_action: {
                type: "update_payment_method",
                resolution,
                action_url:
                  "https://app.link.com/activity/resolve/wallet-public",
              },
            },
          },
        };
      },
      forbidProviderCancellation() {
        canCancel = false;
      },
    };
  }

  it(
    "wallet-079 allows the owner to read a purchase across chats and binds cancellation to the original chat",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const {
        actor,
        launch,
        agent,
        member,
        params,
        card,
        forbidProviderCancellation,
      } = await pendingPurchase();
      forbidProviderCancellation();
      const other = await launch("Find the order from my other chat");
      const read = await accept(
        agent.getSpend({ headers: other.headers, params, query: {} }),
        [200],
      );
      expect(read.body.status).toBe("pending_approval");
      const denied = await accept(
        agent.cancelSpend({ headers: other.headers, params, body: {} }),
        [409],
      );
      expect(denied.body.error.code).toBe("WALLET_ORIGINAL_THREAD_REQUIRED");
      const approval = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(approval.body.status).toBe("pending");
    },
  );

  it(
    "wallet-077 records an approved purchase as manually continued when the original agent checks it",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers, agent, member, params, card, simulateApproval } =
        await pendingPurchase();
      simulateApproval();
      const read = await accept(
        agent.getSpend({ headers, params, query: {} }),
        [200],
      );
      expect(read.body).toMatchObject({
        status: "approved",
        autoContinue: false,
      });
      const body = card;
      const status = await accept(
        member.spendStatus({ headers: session(actor), body }),
        [200],
      );
      expect(status.body.status).toBe("continued");
      const unknownThread = await accept(
        member.spendStatus({
          headers: session(actor),
          body: { ...body, threadId: randomUUID() },
        }),
        [200],
      );
      expect(unknownThread.body.status).toBe("unavailable");
    },
  );

  it(
    "wallet-078 keeps pending approval after a status read and stops the card after cancellation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers, agent, member, params, card } =
        await pendingPurchase();
      const read = await accept(
        agent.getSpend({ headers, params, query: {} }),
        [200],
      );
      expect(read.body).toMatchObject({
        status: "pending_approval",
        autoContinue: true,
      });
      const pending = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(pending.body.status).toBe("pending");

      const cancel = await accept(
        agent.cancelSpend({ headers, params, body: {} }),
        [200],
      );
      expect(cancel.body.status).toBe("canceled");
      const stopped = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(stopped.body.status).toBe("stopped");
    },
  );

  it(
    "wallet-080 stops the approval card at its original deadline without treating it as a denied purchase",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers, agent, member, params, card, expiresAt } =
        await pendingPurchase();
      const before = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(before.body.status).toBe("pending");
      onTestFinished(clearMockNow);
      mockNow(new Date(expiresAt).getTime());
      const stopped = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(stopped.body.status).toBe("stopped");
      const read = await accept(
        agent.getSpend({ headers, params, query: {} }),
        [200],
      );
      expect(read.body).toMatchObject({
        status: "pending_approval",
        expiresAt,
        autoContinue: false,
      });
    },
  );

  it(
    "wallet-084 keeps the card pending for resumable Link actions and stops when fresh approval is required",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const {
        actor,
        headers,
        agent,
        member,
        params,
        card,
        simulateRequiredAction,
      } = await pendingPurchase();
      simulateRequiredAction("auto_resume");
      const resumable = await accept(
        agent.getSpend({ headers, params, query: {} }),
        [200],
      );
      expect(resumable.body.action?.resolution).toBe("auto_resume");
      const pending = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(pending.body.status).toBe("pending");

      simulateRequiredAction("create_new_spend_request");
      const requiresApproval = await accept(
        agent.getSpend({ headers, params, query: {} }),
        [200],
      );
      expect(requiresApproval.body.action?.resolution).toBe(
        "create_new_spend_request",
      );
      const stopped = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(stopped.body.status).toBe("stopped");
    },
  );

  it(
    "wallet-086 disconnects a consent with a pending purchase and disables that card",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, headers, agent, member, card, simulateApproval } =
        await pendingPurchase();
      const before = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(before.body.status).toBe("pending");
      await accept(agent.disconnect({ headers, body: {} }), [200]);
      simulateApproval();
      const oldCard = await accept(
        member.spendStatus({ headers: session(actor), body: card }),
        [200],
      );
      expect(oldCard.body.status).toBe("unavailable");
      const status = await accept(agent.status({ headers }), [200]);
      expect(status.body.connected).toBeFalsy();
      await accept(
        agent.createSpend({ headers, body: purchase(false) }),
        [409],
      );
    },
  );
});
