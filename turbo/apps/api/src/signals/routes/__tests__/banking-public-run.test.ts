import { createHmac, randomBytes, randomUUID } from "node:crypto";
import {
  bankingContract,
  bankingPublicContract,
  bankingWorkspaceContract,
} from "@okouai/api-contracts/contracts/banking";
import { initContract } from "@okouai/api-contracts/contracts/base";
import { webhookWorkflowAutomationContract } from "@okouai/api-contracts/contracts/webhooks";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { computeHmacSignature } from "../../../lib/webhook-signature/hmac";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { bankingRoutes } from "../banking";
import { webhooksWorkflowAutomationsRoutes } from "../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import {
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const finicity = "https://api.finicity.com";
const appKey = "case-finicity-key";
const appToken = "case-finicity-app-token";
const checking = Object.freeze({
  id: "checking",
  name: "Everyday Checking",
  institutionName: "Example Bank",
  type: "checking",
  realAccountNumberLast4: "6789",
  status: "active",
  currency: "USD",
});
const savings = Object.freeze({
  ...checking,
  id: "savings",
  name: "Previous Savings",
  type: "savings",
});
const providerBalance = Object.freeze({
  ...checking,
  name: "Provider Checking",
  balance: 1234.56,
  availableBalance: 1200.34,
  balanceDate: 1_769_904_000,
  rawProviderProperty: "provider-only",
});
const providerTransaction = Object.freeze({
  id: "coffee-01",
  amount: -42.5,
  description: "Coffee",
  memo: "latte",
  postedDate: 1_769_824_800,
  transactionDate: 1_769_817_600,
  status: "active",
  categorization: "Food & Dining",
  merchant: "Cafe",
});

const bank = setupApp({ context, routes: bankingRoutes })(bankingContract);
const workspace = setupApp({ context, routes: bankingRoutes })(
  bankingWorkspaceContract,
);
const callback = bankingPublicContract.finicityWebhook;
// Model the provider that attaches its signed header after encoding the body.
const finicityProviderContract = initContract().router({
  webhook: {
    method: callback.method,
    path: callback.path,
    body: callback.body,
    responses: callback.responses,
  },
});
const webhook = setupApp({ context, routes: bankingRoutes })(
  finicityProviderContract,
);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function connectChecking(actor: ApiTestUser) {
  const appSecret = randomBytes(32).toString("hex");
  const customer = randomUUID();
  const accountsUrl = `${finicity}/aggregation/v1/customers/${customer}/accounts`;
  const accountRequests: { appKey: string | null; appToken: string | null }[] =
    [];
  const transactionRequests: URLSearchParams[] = [];
  let accountRows: readonly (
    typeof checking | typeof savings | typeof providerBalance
  )[] = [checking, savings];
  mockEnv("FINICITY_APP_KEY", appKey);
  mockEnv("FINICITY_APP_SECRET", appSecret);
  mockEnv("FINICITY_PARTNER_ID", "case-finicity-partner");
  server.use(
    http.post(`${finicity}/aggregation/v2/partners/authentication`, () => {
      return HttpResponse.json({ token: appToken });
    }),
    http.post(`${finicity}/aggregation/v2/customers/testing`, () => {
      return HttpResponse.json({ id: customer });
    }),
    http.post(`${finicity}/connect/v2/generate`, () => {
      return HttpResponse.json({
        link: "https://connect.example.test/checking",
      });
    }),
    http.get(accountsUrl, ({ request }) => {
      accountRequests.push({
        appKey: request.headers.get("finicity-app-key"),
        appToken: request.headers.get("finicity-app-token"),
      });
      return HttpResponse.json({ accounts: accountRows });
    }),
    http.get(
      `${finicity}/aggregation/v3/customers/${customer}/accounts/${checking.id}/transactions`,
      ({ request }) => {
        transactionRequests.push(new URL(request.url).searchParams);
        return HttpResponse.json({
          transactions: [
            { ...providerTransaction, rawProviderProperty: "provider-only" },
          ],
        });
      },
    ),
  );
  const headers = session(actor);
  const link = await accept(
    workspace.createConnectSession({ headers, body: { mode: "connect" } }),
    [200],
  );
  expect(link.body.url).toBe("https://connect.example.test/checking");
  const initial = await accept(
    workspace.accessRequestStatus({ headers }),
    [200],
  );
  const connectionId = initial.body.connection?.id;
  if (!connectionId) {
    throw new Error("Expected an owned Finicity connection");
  }
  async function callbackFor(eventType: "added" | "done") {
    const body = JSON.stringify({
      eventType,
      eventId: randomUUID(),
      customerId: customer,
      webhookData: {
        uniqueCustomerId: connectionId,
        uniqueRequestId: link.body.sessionId,
      },
    });
    const signature = createHmac("sha256", appSecret)
      .update(body)
      .digest("hex");
    const result = await accept(
      webhook.webhook({
        body,
        extraHeaders: {
          "x-finicity-signature": signature,
          "content-type": "application/json",
        },
      }),
      [200],
    );
    expect(result.body).toBe("OK");
  }
  await callbackFor("added");
  accountRows = [checking];
  await callbackFor("done");
  const connected = await accept(
    workspace.accessRequestStatus({ headers }),
    [200],
  );
  expect(connected.body.session?.status).toBe("completed");
  expect(connected.body.connection?.accounts).toHaveLength(1);
  const account = connected.body.connection?.accounts[0];
  if (!account) {
    throw new Error(
      "Expected the checked account to survive provider reconciliation",
    );
  }
  expect(account).toMatchObject({
    name: "Everyday Checking",
    institutionName: "Example Bank",
  });
  const grant = await accept(
    workspace.saveGrant({
      headers,
      body: {
        accountIds: [account.id],
        duration: "7d",
        purpose: "Review recent household spending",
      },
    }),
    [200],
  );
  expect(grant.body.grant).toMatchObject({
    status: "active",
    accountIds: [account.id],
  });
  accountRows = [providerBalance, savings];
  accountRequests.length = 0;
  return { accountRequests, transactionRequests };
}

async function connectedMember(tier?: "team") {
  const owner = await publicChatActor(context, { tier });
  owner.ownsFeatureSwitches();
  const { actor } = owner;
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: requireOrgId(actor) },
    { banking: true },
  );
  const provider = await connectChecking(actor);
  return { owner, provider };
}

async function checkingRun() {
  const { owner, provider } = await connectedMember();
  const run = await owner.sendChatRun(owner.actor, {
    prompt: "Summarize the accounts I connected",
  });
  const execution = await owner.executionInput(run.runId);
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  return { headers, ...provider };
}

test(
  "banking-002 lists only the account the member granted and uses current provider metadata",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { headers, accountRequests } = await checkingRun();
    const response = await accept(bank.accounts({ headers, body: {} }), [200]);
    expect(response.body).toStrictEqual({
      operation: "accounts",
      provider: "finicity",
      accounts: [
        {
          id: checking.id,
          name: "Provider Checking",
          institutionName: "Example Bank",
          type: "checking",
          last4: "6789",
          status: "active",
          currency: "USD",
        },
      ],
    });
    expect(accountRequests).toStrictEqual([{ appKey, appToken }]);
  },
);

test(
  "banking-003 denies balance reads for a savings account outside the grant",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { headers, accountRequests } = await checkingRun();
    const response = await accept(
      bank.balances({ headers, body: { accountId: savings.id } }),
      [403],
    );
    expect(response.body.error.code).toBe("BANKING_ACCESS_DENIED");
    expect(accountRequests).toStrictEqual([]);
  },
);

test(
  "banking-004 returns the granted checking balance in the public response shape",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { headers } = await checkingRun();
    const response = await accept(
      bank.balances({ headers, body: { accountId: checking.id } }),
      [200],
    );
    expect(response.body).toStrictEqual({
      operation: "balances",
      provider: "finicity",
      balance: {
        accountId: checking.id,
        name: "Provider Checking",
        type: "checking",
        balance: 1234.56,
        availableBalance: 1200.34,
        currency: "USD",
        balanceDate: 1_769_904_000,
      },
    });
  },
);

test(
  "banking-006 excludes a personal banking grant from an event automation's run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, provider } = await connectedMember("team");
    const workflows = createWorkflowsBddApi(context);
    const workflowId = await workflows.createWorkflow(owner.actor, {
      name: `banking-event-${randomUUID().slice(0, 8)}`,
    });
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
    if (
      automation.body.kind !== "event" ||
      automation.body.eventType !== "webhook-received"
    ) {
      throw new Error("Expected the created webhook event automation");
    }
    const { webhookUrl, webhookSecret } = automation.body;
    if (!webhookUrl || !webhookSecret) {
      throw new Error(
        "Expected a webhook URL and secret issued to the workflow owner",
      );
    }
    const token = new URL(webhookUrl).pathname.split("/").at(-1);
    if (!token) {
      throw new Error("Expected a webhook path token");
    }
    const timestamp = Math.floor(now() / 1000);
    const body = JSON.stringify({ changed: "new calendar period" });
    await accept(
      setupApp({ context, routes: webhooksWorkflowAutomationsRoutes })(
        webhookWorkflowAutomationContract,
      ).post({
        params: { token },
        body,
        extraHeaders: {
          "content-type": "application/json",
          "x-okou-timestamp": String(timestamp),
          "x-okou-signature": computeHmacSignature(
            body,
            webhookSecret,
            timestamp,
          ),
        },
      }),
      [200],
    );
    await flushApiTasksForTest();
    const execution = await createRunsApi(context).nextReceivedExecution(
      owner.runnerGroup,
    );
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const response = await accept(bank.accounts({ headers, body: {} }), [403]);
    expect(response.body.error.message).toBe(
      "Banking is not enabled for automation runs",
    );
    expect(provider.accountRequests).toStrictEqual([]);
  },
);

test(
  "banking-007 sends exact UTC dates to Finicity and projects only the transaction contract",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { headers, transactionRequests } = await checkingRun();
    const response = await accept(
      bank.transactions({
        headers,
        body: {
          accountId: checking.id,
          from: "2026-01-01",
          to: "2026-01-31",
          limit: 25,
        },
      }),
      [200],
    );
    expect(response.body).toStrictEqual({
      operation: "transactions",
      provider: "finicity",
      accountId: checking.id,
      transactions: [{ ...providerTransaction, accountId: checking.id }],
    });
    expect(transactionRequests).toHaveLength(1);
    expect(transactionRequests[0]?.get("fromDate")).toBe(
      String(Date.UTC(2026, 0, 1) / 1000),
    );
    expect(transactionRequests[0]?.get("toDate")).toBe(
      String(Date.UTC(2026, 1, 1) / 1000 - 1),
    );
    expect(transactionRequests[0]?.get("limit")).toBe("25");
  },
);
