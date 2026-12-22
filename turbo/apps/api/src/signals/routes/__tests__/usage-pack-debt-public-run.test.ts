import { randomUUID } from "node:crypto";
import {
  billingStatusContract,
  billingUsagePackCreditsContract,
} from "@okouai/api-contracts/contracts/billing";
import { webhookStripeContract } from "@okouai/api-contracts/contracts/webhooks";
import { beforeEach, expect, test } from "vitest";
import { array, object, string } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { billingStatusRoutes } from "../billing-status";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { webhooksStripeRoutes } from "../webhooks-stripe";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { purchaseToolCredits } from "./helpers/public-tool-actor";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { createRouteMocks } from "./helpers/route-test";
import { postCreditPurchaseInvoicePaid } from "./helpers/stripe-billing-webhook";

const context = testContext();

beforeEach(() => {
  context.mocks.resend.send.mockResolvedValue({
    data: { id: `email-${randomUUID()}` },
    error: null,
  });
});
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const fixture = createChatEventsFixture(context);
const callbacks = createWebhookCallbackApi(context);
const stripe = setupApp({ context, routes: webhooksStripeRoutes })(
  webhookStripeContract,
);
const billing = setupApp({ context, routes: billingStatusRoutes })(
  billingStatusContract,
);
const packs = setupApp({ context, routes: billingUsagePackCreditsRoutes })(
  billingUsagePackCreditsContract,
);
type PackedInvoice = Awaited<ReturnType<typeof purchaseUsagePacks>>;

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function balances(actor: ApiTestUser) {
  const headers = session(actor);
  const status = await accept(billing.get({ headers }), [200]);
  const allocation = await accept(packs.get({ headers }), [200]);
  const body = allocation.body;
  // Timestamp ties have no grant ordering contract; compare exact grant identities.
  const pack = {
    ...body,
    creditGrants: [...body.creditGrants].sort((left, right) => {
      return left.id.localeCompare(right.id);
    }),
    ...(body.memberCredits
      ? {
          memberCredits: body.memberCredits.map((member) => {
            return {
              ...member,
              creditGrants: [...member.creditGrants].sort((left, right) => {
                return left.id.localeCompare(right.id);
              }),
            };
          }),
        }
      : {}),
  };
  return {
    tier: status.body.tier,
    credits: status.body.credits,
    pack,
  };
}

async function prepareWorkspace(
  options: { onboard?: boolean; deferRunnerRegistration?: boolean } = {},
) {
  const actor = bdd.user({ orgRole: "org:admin" });
  const orgId = requireOrgId(actor);
  if (options.onboard === false) {
    await bdd.provisionWorkspace(actor);
  } else {
    await bdd.bootstrapLimitedFreeOnboarding(actor);
  }
  if (!options.deferRunnerRegistration) {
    await runs.configureRunnerGroup();
  }
  await runs.ensurePersonalSubscriptionModel(actor);
  const owner = publicRunOwner(context, actor, {
    restoreEnvironment: captureConnectorExternalState(context),
  });
  return { actor, owner, orgId };
}

async function preparePurchase(
  options: Parameters<typeof prepareWorkspace>[0] = {},
) {
  const { actor, owner, orgId } = await prepareWorkspace(options);
  const drafted = await purchaseUsagePacks(
    context,
    { ...actor, orgId },
    [{ userId: actor.userId, usd: 20 }],
    { deliveries: 0 },
  );
  const checkout =
    context.mocks.stripe.checkout.sessions.create.mock.calls.at(-1)?.[0];
  const captured = object({ customer: string() }).parse(checkout);
  const invoice = {
    ...drafted,
    data: { object: { ...drafted.data.object, customer: captured.customer } },
  };
  const originalSubscription =
    context.mocks.stripe.subscriptions.retrieve.getMockImplementation();
  if (!originalSubscription) {
    throw new Error("Expected Stripe to expose the selected pack subscription");
  }
  const restoreSubscription: typeof originalSubscription = async (...args) => {
    const details = await originalSubscription(...args);
    if (!details || typeof details !== "object") {
      throw new Error("Expected Stripe subscription details");
    }
    return { ...details, customer: captured.customer };
  };
  context.mocks.stripe.subscriptions.retrieve.mockImplementation(
    restoreSubscription,
  );
  return { actor, owner, orgId, invoice, restoreSubscription };
}

type Workspace = Awaited<ReturnType<typeof prepareWorkspace>>;

async function publishInvoice(invoice: object, deliveries = 1) {
  const payload = JSON.stringify(invoice);
  for (let delivery = 0; delivery < deliveries; delivery += 1) {
    context.mocks.stripe.webhooks.constructEventAsync.mockReturnValueOnce(
      invoice,
    );
  }
  await Promise.all(
    Array.from({ length: deliveries }, () => {
      return accept(
        stripe.post({
          body: payload,
          extraHeaders: { "stripe-signature": "t=1,v1=usage-pack-invoice" },
        }),
        [200],
      );
    }),
  );
  await flushApiTasksForTest();
}

async function spend(
  purchase: Workspace,
  credits: number,
  variant: "low" | "high",
  welcomeCredits = 0,
) {
  const { actor, owner } = purchase;
  const { runId } = await owner.run(() => {
    return fixture.sendChatRun(actor, {
      prompt: "Generate the requested campaign artwork",
    });
  });
  const execution = await owner.executionInput(runId);
  const headers = { authorization: `Bearer ${execution.sandboxToken}` };
  const rate = variant === "low" ? 12 : 250;
  expect(credits % rate).toBe(0);
  await callbacks.requestAgentUsageEvent(
    {
      runId,
      events: [
        {
          idempotencyKey: randomUUID(),
          kind: "image",
          provider: variant === "low" ? "gpt-image-2" : "gpt-image-1",
          category:
            variant === "low"
              ? "output_image.low.large"
              : "output_image.high.large",
          quantity: credits / rate,
        },
        ...(welcomeCredits === 0
          ? []
          : [
              {
                idempotencyKey: randomUUID(),
                kind: "image" as const,
                provider: "gpt-image-1",
                category: "output_image.high.large",
                quantity: welcomeCredits / 250,
              },
            ]),
      ],
    },
    headers,
    [200],
  );
  await fixture.completeChatRunOk(runId, headers);
  await flushApiTasksForTest();
}

function renewal(first: PackedInvoice, periodStart: number): PackedInvoice {
  const cycle = first.data.object;
  return {
    ...first,
    id: `evt_${randomUUID()}`,
    created: periodStart,
    data: {
      object: {
        ...cycle,
        id: `in_${randomUUID()}`,
        lines: {
          ...cycle.lines,
          data: cycle.lines.data.map((line) => {
            return {
              ...line,
              id: `il_${randomUUID()}`,
              period: { start: periodStart, end: periodStart + 30 * 86_400 },
            };
          }),
        },
      },
    },
  };
}

test(
  "usage-pack-subscription-lifecycle-012 (1/2) preserves a zero balance when the first pack is paid",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const purchase = await preparePurchase({ onboard: false });
    const { actor, invoice } = purchase;
    await spend(purchase, 1000, "high");
    await expect(balances(actor)).resolves.toMatchObject({
      tier: "limited-free-1",
      credits: 0,
      pack: { creditGrants: [] },
    });
    await publishInvoice(invoice);
    const paid = await balances(actor);
    expect(paid).toMatchObject({
      tier: "pro",
      credits: 0,
      pack: { hasUsagePack: true, purchasedCredits: 20_000, bonusCredits: 400 },
    });
    expect(paid.pack.creditGrants).toHaveLength(2);
    await publishInvoice(invoice);
    await expect(balances(actor)).resolves.toStrictEqual(paid);
  },
);

test(
  "usage-pack-subscription-lifecycle-012 (2/2) renews the paid allocation without waiving later debt",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const purchase = await preparePurchase();
    const { actor, invoice } = purchase;
    await publishInvoice(invoice);
    const paid = await balances(actor);
    expect(paid).toMatchObject({
      tier: "pro",
      credits: 0,
      pack: { hasUsagePack: true },
    });
    const welcomeCredits = paid.pack.totalCredits - 20_400;
    expect([0, 1000]).toContain(welcomeCredits);
    await spend(purchase, 23_400, "low", welcomeCredits);
    await expect(balances(actor)).resolves.toMatchObject({ credits: -3000 });
    const cycleStart = invoice.created + 30 * 86_400;
    mockNow((cycleStart + 1) * 1000);
    const next = renewal(invoice, cycleStart);
    const subscriptionId =
      invoice.data.object.parent.subscription_details.subscription;
    const details = object({
      items: object({ data: array(object({}).passthrough()) }),
    })
      .passthrough()
      .parse(await purchase.restoreSubscription(subscriptionId));
    context.mocks.stripe.subscriptions.retrieve.mockResolvedValue({
      ...details,
      items: {
        data: details.items.data.map((item) => {
          return {
            ...item,
            current_period_start: cycleStart,
            current_period_end: cycleStart + 30 * 86_400,
          };
        }),
      },
    });
    await publishInvoice(next);
    const renewed = await balances(actor);
    expect(renewed).toMatchObject({
      tier: "pro",
      credits: -3000,
      pack: { hasUsagePack: true, purchasedCredits: 20_000, bonusCredits: 400 },
    });
    expect(renewed.pack.creditGrants).toHaveLength(2);
    const priorGrantIds = paid.pack.creditGrants.map(({ id }) => {
      return id;
    });
    for (const grant of renewed.pack.creditGrants) {
      expect(priorGrantIds).not.toContain(grant.id);
    }
    await publishInvoice(next);
    await expect(balances(actor)).resolves.toStrictEqual(renewed);
  },
);

test(
  "usage-pack-subscription-lifecycle-014 (1/2) fulfills two simultaneous first invoices once",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const purchase = await preparePurchase();
    const { actor, invoice } = purchase;
    await spend(purchase, 6000, "high");
    await expect(balances(actor)).resolves.toMatchObject({ credits: -5000 });
    await publishInvoice(invoice, 2);
    const initial = await balances(actor);
    expect(initial).toMatchObject({
      tier: "pro",
      credits: 0,
      pack: { totalCredits: 20_400, hasUsagePack: true },
    });
    expect(initial.pack.creditGrants).toHaveLength(2);
  },
);

test(
  "usage-pack-subscription-lifecycle-014 (2/2) retains new debt when Stripe replays the paid invoice",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const purchase = await preparePurchase();
    const { actor, invoice } = purchase;
    await publishInvoice(invoice);
    const paid = await balances(actor);
    expect(paid).toMatchObject({
      tier: "pro",
      credits: 0,
      pack: { hasUsagePack: true },
    });
    const welcomeCredits = paid.pack.totalCredits - 20_400;
    expect([0, 1000]).toContain(welcomeCredits);
    await spend(purchase, 23_400, "low", welcomeCredits);
    const later = await balances(actor);
    expect(later.credits).toBe(-3000);
    await publishInvoice(invoice);
    await expect(balances(actor)).resolves.toStrictEqual(later);
  },
);

test(
  "usage-pack-subscription-lifecycle-016 preserves debt after an earlier credit purchase and cancellation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const purchase = await preparePurchase();
    const { actor, invoice } = purchase;
    const packPrices =
      context.mocks.stripe.prices.retrieve.getMockImplementation();
    if (!packPrices) {
      throw new Error("Expected the selected pack pricing in Stripe");
    }
    context.mocks.stripe.prices.retrieve.mockImplementation((id, ...args) => {
      if (id === "price_bdd_pro") {
        return Promise.resolve({
          id,
          product: { id: "prod_legacy_paid", active: true, metadata: {} },
        });
      }
      return packPrices(id, ...args);
    });
    const legacy = await runs.grantProEntitlement(actor, {
      customerId: invoice.data.object.customer,
      periodEndUnix: Math.floor(now() / 1000) - 60 * 86_400,
    });
    await purchaseToolCredits(context, actor, {
      credits: 10_000,
      customerId: legacy.customerId,
      invoiceId: `in_${randomUUID()}`,
    });
    await publishInvoice({
      id: `evt_${randomUUID()}`,
      type: "customer.subscription.deleted",
      created: Math.floor(now() / 1000),
      data: {
        object: {
          id: legacy.subscriptionId,
          customer: legacy.customerId,
          status: "canceled",
          metadata: {},
        },
      },
    });
    await flushApiTasksForTest();
    await expect(balances(actor)).resolves.toMatchObject({
      tier: "limited-free-1",
      credits: 10_000,
    });
    await spend(purchase, 16_000, "high");
    await expect(balances(actor)).resolves.toMatchObject({ credits: -5000 });
    context.mocks.stripe.subscriptions.retrieve.mockImplementation(
      purchase.restoreSubscription,
    );
    context.mocks.stripe.prices.retrieve.mockImplementation(packPrices);
    await publishInvoice(invoice);
    const after = await balances(actor);
    expect(after).toMatchObject({
      tier: "pro",
      credits: -5000,
      pack: { hasUsagePack: true, totalCredits: 20_400 },
    });
    expect(after.pack.creditGrants).toHaveLength(2);
    await publishInvoice(invoice);
    await expect(balances(actor)).resolves.toStrictEqual(after);
  },
);

test(
  "usage-pack-subscription-lifecycle-026 retains debt when earlier purchased credits have expired",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const purchase = await preparePurchase({ deferRunnerRegistration: true });
    const { actor, invoice } = purchase;
    await expect(balances(actor)).resolves.toMatchObject({ credits: 0 });
    await postCreditPurchaseInvoicePaid(context.signal, {
      orgId: requireOrgId(actor),
      credits: 100_000,
      expiresAt: new Date((invoice.created + 30 * 86_400) * 1000),
    });
    await expect(balances(actor)).resolves.toMatchObject({
      tier: "limited-free-1",
      credits: 100_000,
    });

    const cycleStart = invoice.created + 31 * 86_400;
    mockNow((cycleStart + 1) * 1000);
    await runs.configureRunnerGroup();
    await spend(purchase, 5000, "high");
    await expect(balances(actor)).resolves.toMatchObject({ credits: -5000 });
    const subscriptionId =
      invoice.data.object.parent.subscription_details.subscription;
    const details = object({
      items: object({ data: array(object({}).passthrough()) }),
    })
      .passthrough()
      .parse(await purchase.restoreSubscription(subscriptionId));
    context.mocks.stripe.subscriptions.retrieve.mockResolvedValue({
      ...details,
      items: {
        data: details.items.data.map((item) => {
          return {
            ...item,
            current_period_start: cycleStart,
            current_period_end: cycleStart + 30 * 86_400,
          };
        }),
      },
    });
    const firstPayment = renewal(invoice, cycleStart);
    await publishInvoice(firstPayment);
    const after = await balances(actor);
    expect(after).toMatchObject({
      tier: "pro",
      credits: -5000,
      pack: { hasUsagePack: true, purchasedCredits: 20_000, bonusCredits: 400 },
    });
    expect(after.pack.creditGrants).toHaveLength(2);
    await publishInvoice(firstPayment);
    await expect(balances(actor)).resolves.toStrictEqual(after);
  },
);

test("org-credit-grant-001 a purchase and a renewal pay off prior usage before credits become available", async () => {
  const purchase = await prepareWorkspace();
  const { actor, orgId } = purchase;
  await spend(purchase, 4056, "low", 250);
  await expect(balances(actor)).resolves.toMatchObject({ credits: -3306 });
  const topUp = { orgId, credits: 3000, invoiceId: `in_${randomUUID()}` };
  await postCreditPurchaseInvoicePaid(context.signal, topUp);
  await postCreditPurchaseInvoicePaid(context.signal, topUp);
  const partial = await accept(billing.get({ headers: session(actor) }), [200]);
  expect(partial.body).toMatchObject({ credits: -306, creditGrants: [] });
  await runs.grantProEntitlement(actor);
  const paid = await accept(billing.get({ headers: session(actor) }), [200]);
  expect(paid.body).toMatchObject({
    credits: 19_694,
    creditGrants: [
      { amount: 20_000, remaining: 19_694, overdraftApplied: 306 },
    ],
    creditExpiry: { expiringNextCycle: 19_694 },
    creditBreakdown: [{ credits: 19_694 }],
  });
  const grant = paid.body.creditGrants[0];
  if (!grant) {
    throw new Error("Expected the renewal grant");
  }
  const expires = Date.parse(grant.expiresAt);
  await postCreditPurchaseInvoicePaid(context.signal, {
    orgId,
    credits: 20_000,
    expiresAt: new Date(expires + 86_400_000),
  });
  mockNow(expires + 1000);
  const expired = await accept(billing.get({ headers: session(actor) }), [200]);
  expect(expired.body).toMatchObject({
    credits: 20_000,
    creditGrants: [{ amount: 20_000, remaining: 20_000 }],
  });
});
