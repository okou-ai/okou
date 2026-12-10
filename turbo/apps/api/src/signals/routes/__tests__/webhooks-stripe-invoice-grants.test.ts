import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { cronReconcileBillingEntitlementsContract } from "@okouai/api-contracts/contracts/cron";

import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronReconcileBillingEntitlementsRoutes } from "../cron-reconcile-billing-entitlements";
import {
  createConnectorBddApi,
  mockBase44OAuthProvider,
} from "./helpers/api-bdd-connectors";
import { taskProgress } from "./helpers/get-started-progress";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createInvoiceGrantFixture,
  grantInvoice,
  historicalPlanFixture,
  historicalPlanInvoice,
  ends,
  proPrice,
  teamPrice,
  singleCreditPrice,
  thousandCreditPrice,
} from "./helpers/stripe-invoice-grants";
import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";

const context = testContext();
const { bdd, runs, workspace, deliver } = createInvoiceGrantFixture(context);

test("settles a plan and its separately discounted member credits once when the credits arrive first", async () => {
  const w = await workspace();
  const before = await w.status();
  const initialMember = await w.credits();
  const pack = grantInvoice(w.customer, singleCreditPrice, 20_000, {
    type: "credit_purchase",
    orgId: w.orgId,
    userId: w.admin.userId,
    creditsExpiresAt: ends,
  });
  const plan = grantInvoice(w.customer, proPrice, 1, {
    orgId: w.orgId,
    planExpiresAt: ends,
  });
  await deliver("invoice.paid", pack);
  await expect(w.status()).resolves.toMatchObject({
    tier: "limited-free-1",
    credits: before.credits,
  });
  await deliver("invoice.paid", plan);
  await deliver("invoice.paid", plan);
  await deliver("invoice.paid", pack);
  await expect(w.status()).resolves.toMatchObject({
    tier: "pro",
    hasSubscription: false,
    currentPeriodEnd: ends,
    credits: before.credits,
  });
  const member = await w.credits();
  expect(member.bonusCredits).toBe(initialMember.bonusCredits + 20_000);
  expect(member.creditGrants).toHaveLength(
    initialMember.creditGrants.length + 1,
  );
  expect(member.creditGrants).toContainEqual(
    expect.objectContaining({
      grantType: "bonus",
      amount: 20_000,
      expiresAt: ends,
    }),
  );
});

test("posts single-credit units to the member, legacy purchase units to the organization, and a task receipt once", async () => {
  const w = await workspace();
  const before = await w.status();
  const initialMember = await w.credits();
  const task = grantInvoice(w.customer, singleCreditPrice, 101, {
    type: "credit_purchase",
    orgId: w.orgId,
    userId: w.admin.userId,
    taskKey: "connector",
    taskInstance: "builtin:github",
    creditsExpiresAt: ends,
  });
  const org = grantInvoice(w.customer, thousandCreditPrice, 2, {
    type: "credit_purchase",
    orgId: w.orgId,
  });
  await deliver("invoice.paid", task);
  await deliver("invoice.paid", task);
  await deliver("invoice.paid", org);
  await deliver("invoice.paid", org);
  await expect(w.credits()).resolves.toMatchObject({
    bonusCredits: initialMember.bonusCredits + 101,
  });
  await expect(w.status()).resolves.toMatchObject({
    credits: before.credits + 2000,
  });
  await expect(
    taskProgress(context, w.admin, "connector"),
  ).resolves.toMatchObject({
    claimedCount: 1,
    completedCount: 0,
    earnedCredits: 101,
    pendingCount: 0,
  });
});

test("pays for a completed connector without counting the financial receipt as another connection", async () => {
  const w = await workspace();
  mockBase44OAuthProvider();
  const connectors = createConnectorBddApi(context);
  const authorization = await connectors.startDeviceAuth(
    w.admin,
    "base44",
    "oauth",
  );
  const result = await connectors.requestDeviceAuthPoll(
    w.admin,
    "base44",
    authorization.sessionId,
    authorization.sessionToken,
    [200],
  );
  expect(result.body).toMatchObject({ status: "complete" });
  await flushWaitUntilForTest();
  await expect(
    taskProgress(context, w.admin, "connector"),
  ).resolves.toMatchObject({
    completedCount: 1,
    claimedCount: 0,
    earnedCredits: 0,
  });
  await deliver(
    "invoice.paid",
    grantInvoice(w.customer, singleCreditPrice, 100, {
      type: "credit_purchase",
      orgId: w.orgId,
      userId: w.admin.userId,
      taskKey: "connector",
      taskInstance: `connector:${w.admin.userId}:builtin:base44`,
    }),
  );
  await expect(
    taskProgress(context, w.admin, "connector"),
  ).resolves.toMatchObject({
    completedCount: 1,
    claimedCount: 1,
    earnedCredits: 100,
  });
});

test.each([
  { target: "member", taskKey: "connector" },
  { target: "organization", taskKey: "slack" },
] as const)(
  "settles the same $target task only once across two different paid invoices",
  async ({ target, taskKey }) => {
    const w = await workspace();
    const beforeOrg = await w.status();
    const beforeMember = await w.credits();
    const metadata = {
      type: "credit_purchase",
      orgId: w.orgId,
      ...(target === "member" ? { userId: w.admin.userId } : {}),
      taskKey,
      taskInstance: "connection-a",
      creditsExpiresAt: ends,
    };
    const original = grantInvoice(w.customer, singleCreditPrice, 101, metadata);
    const replacement = grantInvoice(
      w.customer,
      singleCreditPrice,
      101,
      metadata,
    );
    await Promise.all([
      deliver("invoice.paid", original),
      deliver("invoice.paid", replacement),
    ]);
    await deliver("invoice.paid", replacement);
    await expect(w.status()).resolves.toMatchObject({
      credits: beforeOrg.credits + (target === "organization" ? 101 : 0),
    });
    await expect(w.credits()).resolves.toMatchObject({
      bonusCredits: beforeMember.bonusCredits + (target === "member" ? 101 : 0),
    });
    await expect(
      taskProgress(context, w.admin, taskKey),
    ).resolves.toMatchObject({
      claimedCount: 1,
      earnedCredits: 101,
    });
    await deliver(
      "invoice.paid",
      grantInvoice(w.customer, singleCreditPrice, 50, {
        ...metadata,
        taskInstance: "connection-b",
      }),
    );
    await expect(
      taskProgress(context, w.admin, taskKey),
    ).resolves.toMatchObject({
      claimedCount: 2,
      earnedCredits: 151,
    });
  },
);

test.each([
  { target: "user", taskKey: "connector", first: "legacy" },
  { target: "user", taskKey: "connector", first: "current" },
  { target: "org", taskKey: "slack", first: "legacy" },
  { target: "org", taskKey: "slack", first: "current" },
] as const)(
  "preserves one $target reward across old and new invoice formats when $first pays first",
  async ({ target, taskKey, first }) => {
    const w = await workspace();
    const beforeOrg = await w.status();
    const beforeMember = await w.credits();
    const rewardKey =
      target === "user"
        ? `connector:${w.admin.userId}:builtin:github`
        : `slack:T_${randomUUID()}`;
    const invoice = grantInvoice(w.customer, singleCreditPrice, 100, {
      type: "credit_purchase",
      orgId: w.orgId,
      ...(target === "user" ? { userId: w.admin.userId } : {}),
      taskKey,
      taskInstance: rewardKey,
      creditsExpiresAt: ends,
    });
    const legacy = () => {
      return postTaskInvoicePaid(context.signal, {
        orgId: w.orgId,
        userId: w.admin.userId,
        customerId: w.customer,
        target,
        rewardKey,
        credits: 100,
      });
    };
    if (first === "legacy") {
      await legacy();
      await deliver("invoice.paid", invoice);
    } else {
      await deliver("invoice.paid", invoice);
      await legacy();
    }
    await expect(w.status()).resolves.toMatchObject({
      credits: beforeOrg.credits + (target === "org" ? 100 : 0),
    });
    await expect(w.credits()).resolves.toMatchObject({
      bonusCredits: beforeMember.bonusCredits + (target === "user" ? 100 : 0),
    });
    await expect(
      taskProgress(context, w.admin, taskKey),
    ).resolves.toMatchObject({
      claimedCount: 1,
      earnedCredits: 100,
    });
  },
);

test.each([
  { target: "user", taskKey: "connector", first: "legacy" },
  { target: "user", taskKey: "connector", first: "invoice" },
  { target: "org", taskKey: "slack", first: "legacy" },
  { target: "org", taskKey: "slack", first: "invoice" },
] as const)(
  "links an original $target invoice to the same historical completion when $first pays first",
  async ({ target, taskKey, first }) => {
    const w = await workspace();
    const beforeOrg = await w.status();
    const beforeMember = await w.credits();
    const completion =
      target === "user"
        ? `connector:${w.admin.userId}:builtin:github`
        : `slack:T_${randomUUID()}`;
    const draft = grantInvoice(w.customer, singleCreditPrice, 100, {
      type: "credit_purchase",
      orgId: w.orgId,
      ...(target === "user" ? { userId: w.admin.userId } : {}),
      taskKey,
      taskInstance: randomUUID(),
    });
    const paid = {
      ...draft,
      metadata: { ...draft.metadata, taskCompletionKey: completion },
    };
    const legacy = () => {
      return postTaskInvoicePaid(context.signal, {
        orgId: w.orgId,
        userId: w.admin.userId,
        customerId: w.customer,
        target,
        rewardKey: completion,
        credits: 100,
      });
    };
    if (first === "legacy") {
      await legacy();
    }
    await deliver("invoice.paid", paid);
    if (first === "invoice") {
      await legacy();
    }
    await deliver("invoice.paid", paid);
    await expect(w.status()).resolves.toMatchObject({
      credits: beforeOrg.credits + (target === "org" ? 100 : 0),
    });
    await expect(w.credits()).resolves.toMatchObject({
      bonusCredits: beforeMember.bonusCredits + (target === "user" ? 100 : 0),
    });
    await expect(
      taskProgress(context, w.admin, taskKey),
    ).resolves.toMatchObject({
      claimedCount: 1,
      earnedCredits: 100,
    });
  },
);

test("arbitrates concurrent original and direct invoices and still pays a different completion", async () => {
  const w = await workspace();
  const before = await w.credits();
  const metadata = {
    type: "credit_purchase",
    orgId: w.orgId,
    userId: w.admin.userId,
    taskKey: "connector",
  };
  const first = `connector:${w.admin.userId}:builtin:example`;
  const original = grantInvoice(w.customer, singleCreditPrice, 100, {
    ...metadata,
    taskInstance: randomUUID(),
    taskCompletionKey: first,
  });
  const direct = grantInvoice(w.customer, singleCreditPrice, 100, {
    ...metadata,
    taskInstance: first,
  });
  await Promise.all([
    deliver("invoice.paid", original),
    deliver("invoice.paid", direct),
  ]);
  await deliver(
    "invoice.paid",
    grantInvoice(w.customer, singleCreditPrice, 100, {
      ...metadata,
      taskInstance: randomUUID(),
      taskCompletionKey: first,
    }),
  );
  await deliver(
    "invoice.paid",
    grantInvoice(w.customer, singleCreditPrice, 73, {
      ...metadata,
      taskInstance: randomUUID(),
      taskCompletionKey: `connector:${w.admin.userId}:builtin:other`,
    }),
  );
  await expect(w.credits()).resolves.toMatchObject({
    bonusCredits: before.bonusCredits + 173,
  });
  await expect(
    taskProgress(context, w.admin, "connector"),
  ).resolves.toMatchObject({
    claimedCount: 2,
    earnedCredits: 173,
  });
});

test("settles a zero-value task invoice at its original amount and rejects a charged task invoice", async () => {
  const w = await workspace();
  const initial = await w.credits();
  const metadata = {
    type: "credit_purchase",
    orgId: w.orgId,
    userId: w.admin.userId,
    taskKey: "workflow",
  };
  await deliver(
    "invoice.paid",
    grantInvoice(w.customer, singleCreditPrice, 500, metadata, "paid"),
  );
  await expect(w.credits()).resolves.toStrictEqual(initial);
  const invoice = grantInvoice(w.customer, singleCreditPrice, 500, metadata);
  await deliver("invoice.paid", invoice);
  await deliver("invoice.paid", invoice);
  await expect(w.credits()).resolves.toMatchObject({
    bonusCredits: initial.bonusCredits + 500,
  });
  await expect(
    taskProgress(context, w.admin, "workflow"),
  ).resolves.toMatchObject({
    rewardAmount: 1000,
    claimedCount: 1,
    earnedCredits: 500,
  });
});

test("settles concurrent paid member credit invoices once and preserves the workspace balance", async () => {
  const w = await workspace();
  const initialWorkspace = await w.status();
  const initialMember = await w.credits();
  const invoice = grantInvoice(
    w.customer,
    singleCreditPrice,
    2000,
    {
      type: "credit_purchase",
      orgId: w.orgId,
      userId: w.admin.userId,
      creditsExpiresAt: ends,
    },
    "paid",
  );
  await Promise.all([
    deliver("invoice.paid", invoice),
    deliver("invoice.paid", invoice),
  ]);
  await deliver("invoice.paid", invoice);
  await expect(w.credits()).resolves.toMatchObject({
    purchasedCredits: initialMember.purchasedCredits + 2000,
    bonusCredits: initialMember.bonusCredits,
  });
  const member = await w.credits();
  expect(member.creditGrants).toHaveLength(
    initialMember.creditGrants.length + 1,
  );
  await expect(w.status()).resolves.toStrictEqual(initialWorkspace);
});

test.each(["amount", "line"] as const)(
  "preserves the original paid member invoice refund source after a conflicting %s replay",
  async (conflict) => {
    const w = await workspace();
    const invoice = grantInvoice(
      w.customer,
      singleCreditPrice,
      2000,
      {
        type: "credit_purchase",
        orgId: w.orgId,
        userId: w.admin.userId,
        creditsExpiresAt: ends,
      },
      "paid",
    );
    await deliver("invoice.paid", invoice);
    const credited = await w.credits();
    await deliver(
      "invoice.paid",
      {
        ...invoice,
        amount_paid: conflict === "amount" ? 100 : invoice.amount_paid,
        lines: {
          ...invoice.lines,
          data: invoice.lines.data.map((line) => {
            return {
              ...line,
              id: conflict === "line" ? `il_${randomUUID()}` : line.id,
            };
          }),
        },
      },
      500,
    );
    await deliver("invoice.paid", invoice);
    await expect(w.credits()).resolves.toStrictEqual(credited);

    const paymentIntentId = `pi_${randomUUID()}`;
    const refundId = `re_${randomUUID()}`;
    context.mocks.stripe.creditNotes.preview.mockResolvedValue({
      pre_payment_amount: 0,
      post_payment_amount: invoice.amount_paid,
    });
    context.mocks.stripe.invoices.retrieve.mockResolvedValue({
      ...invoice,
      payments: {
        data: [
          {
            status: "paid",
            amount_paid: invoice.amount_paid,
            payment: {
              type: "payment_intent",
              payment_intent: paymentIntentId,
            },
          },
        ],
      },
    });
    context.mocks.stripe.refunds.create.mockResolvedValue({
      id: refundId,
      status: "succeeded",
      amount: invoice.amount_paid,
      payment_intent: paymentIntentId,
    });
    context.mocks.stripe.creditNotes.create.mockResolvedValue({
      id: `cn_${randomUUID()}`,
      status: "issued",
      post_payment_amount: invoice.amount_paid,
      refunds: [{ refund: refundId, amount_refunded: invoice.amount_paid }],
    });
    const remaining = `user_${randomUUID()}`;
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            role: "org:admin",
            publicUserData: { userId: remaining },
            createdAt: now(),
          },
        ],
        totalCount: 1,
      },
    );
    const webhooks = createWebhookCallbackApi(context);
    webhooks.configureClerkWebhookSecret();
    const removed = {
      type: "organizationMembership.deleted",
      data: {
        organization: { id: w.orgId },
        public_user_data: { user_id: w.admin.userId },
      },
    };
    webhooks.verifyNextClerkWebhook(removed);
    await webhooks.requestClerkWebhook(JSON.stringify(removed), {}, [200]);
    await flushWaitUntilForTest();

    expect(context.mocks.stripe.refunds.create).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({
        payment_intent: paymentIntentId,
        amount: invoice.amount_paid,
      }),
      expect.objectContaining({ idempotencyKey: expect.any(String) }),
    );
    expect(
      context.mocks.stripe.creditNotes.create,
    ).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({
        invoice: invoice.id,
        lines: invoice.lines.data.map((line) => {
          return {
            type: "invoice_line_item",
            invoice_line_item: line.id,
            amount: invoice.amount_paid,
          };
        }),
        refunds: [{ refund: refundId, amount_refunded: invoice.amount_paid }],
      }),
      expect.objectContaining({ idempotencyKey: expect.any(String) }),
    );
  },
);

test("ignores an unknown credit price and a registered credit price for another customer", async () => {
  const w = await workspace();
  const before = await w.status();
  const credits = await w.credits();
  const metadata = {
    type: "credit_purchase",
    orgId: w.orgId,
    userId: w.admin.userId,
    creditsExpiresAt: ends,
  };
  // A positive subtotal cannot turn an unrelated invoice line into a credit grant.
  await deliver("invoice.paid", {
    ...grantInvoice(w.customer, "price_other", 2, metadata),
    subtotal: 200,
  });
  await deliver(
    "invoice.paid",
    grantInvoice(w.customer, "price_other", 2, {
      type: "credit_purchase",
      orgId: w.orgId,
    }),
  );
  const otherOrg = `org_${randomUUID()}`;
  await bdd.bootstrapLimitedFreeOnboarding(bdd.user({ orgId: otherOrg }));
  const other = apiTestStripeCustomerId(otherOrg);
  context.mocks.stripe.customers.retrieve.mockResolvedValue({
    id: other,
    metadata: { orgId: otherOrg },
  });
  await deliver(
    "invoice.paid",
    grantInvoice(other, singleCreditPrice, 100, metadata),
  );
  await expect(w.status()).resolves.toStrictEqual(before);
  await expect(w.credits()).resolves.toStrictEqual(credits);
});

test.each([
  { paidTier: "pro", otherGift: teamPrice, sameGift: proPrice },
  { paidTier: "team", otherGift: proPrice, sameGift: teamPrice },
] as const)(
  "preserves paid $paidTier for gifts of either tier and ignores replay after cancellation",
  async ({ paidTier, otherGift, sameGift }) => {
    const w = await workspace();
    const paid = await runs.grantProEntitlement(w.admin, {
      tier: paidTier,
      customerId: w.customer,
    });
    const before = await w.status();
    expect(before).toMatchObject({ tier: paidTier, hasSubscription: true });
    const metadata = { orgId: w.orgId, planExpiresAt: ends };
    const gift = grantInvoice(w.customer, otherGift, 1, metadata);
    await deliver("invoice.paid", gift);
    await deliver(
      "invoice.paid",
      grantInvoice(w.customer, sameGift, 1, metadata),
    );
    await expect(w.status()).resolves.toStrictEqual(before);
    expect(context.mocks.stripe.subscriptions.cancel).not.toHaveBeenCalled();
    await deliver("customer.subscription.deleted", {
      id: paid.subscriptionId,
      customer: w.customer,
      status: "canceled",
      metadata: {},
      items: { data: [{ price: { id: `price_bdd_${paidTier}` } }] },
    });
    const canceled = await w.status();
    expect(canceled).toMatchObject({
      tier: "limited-free-1",
      hasSubscription: false,
    });
    await deliver("invoice.paid", gift);
    await expect(w.status()).resolves.toStrictEqual(canceled);
    await deliver(
      "invoice.paid",
      grantInvoice(w.customer, otherGift, 1, metadata),
    );
    await expect(w.status()).resolves.toMatchObject({
      tier: paidTier === "pro" ? "team" : "pro",
      hasSubscription: false,
      currentPeriodEnd: ends,
      credits: canceled.credits,
    });
  },
);

test("leaves the paid subscription and wallets intact when an older bundled redemption tries to upgrade them", async () => {
  const w = await workspace();
  await runs.grantProEntitlement(w.admin, { customerId: w.customer });
  const before = await w.status();
  const initialMember = await w.credits();
  const invoice = historicalPlanInvoice(w.customer, {
    orgId: w.orgId,
    tier: "team",
    userId: w.admin.userId,
  });
  await deliver("invoice.paid", invoice);
  await expect(w.status()).resolves.toStrictEqual(before);
  await expect(w.credits()).resolves.toStrictEqual(initialMember);
  expect(context.mocks.stripe.subscriptions.cancel).not.toHaveBeenCalled();
});

test.each(["active", "trialing", "past_due"] as const)(
  "protects a %s main subscription at Stripe before the purchase webhook arrives",
  async (status) => {
    const w = await workspace();
    const before = await w.status();
    const subscriptionId = `sub_${randomUUID()}`;
    context.mocks.stripe.subscriptions.list.mockResolvedValue({
      data: [
        {
          id: subscriptionId,
          customer: w.customer,
          status,
          metadata: {},
          items: { data: [{ price: { id: "price_bdd_pro" } }] },
        },
      ],
      has_more: false,
    });
    await deliver(
      "invoice.paid",
      grantInvoice(w.customer, teamPrice, 1, {
        orgId: w.orgId,
        planExpiresAt: ends,
      }),
    );
    await expect(w.status()).resolves.toStrictEqual(before);
    expect(context.mocks.stripe.subscriptions.cancel).not.toHaveBeenCalled();
    await runs.grantProEntitlement(w.admin, {
      customerId: w.customer,
      subscriptionId,
    });
    await expect(w.status()).resolves.toMatchObject({
      tier: "pro",
      hasSubscription: true,
    });
  },
);

test("retries an unavailable Stripe subscription check and grants when the customer only has an add-on", async () => {
  const w = await workspace();
  const before = await w.status();
  const invoice = grantInvoice(w.customer, teamPrice, 1, {
    orgId: w.orgId,
    planExpiresAt: ends,
  });
  context.mocks.stripe.subscriptions.list.mockRejectedValueOnce(
    new Error("Stripe is temporarily unavailable"),
  );
  await deliver("invoice.paid", invoice, 500);
  await expect(w.status()).resolves.toStrictEqual(before);
  context.mocks.stripe.subscriptions.list.mockResolvedValue({
    data: [
      {
        id: `sub_${randomUUID()}`,
        customer: w.customer,
        status: "active",
        metadata: {},
        items: { data: [{ price: { id: "price_bdd_concurrency" } }] },
      },
    ],
    has_more: false,
  });
  await deliver("invoice.paid", invoice);
  await expect(w.status()).resolves.toMatchObject({
    tier: "team",
    hasSubscription: false,
    currentPeriodEnd: ends,
  });
  expect(context.mocks.stripe.subscriptions.cancel).not.toHaveBeenCalled();
});

test("the billing reconciliation cron expires legacy and current invoice gifts and preserves a later paid subscription", async () => {
  const cron = (
    await setupApp({
      context,
      routes: cronReconcileBillingEntitlementsRoutes,
      isolatePg: true,
    })
  )(cronReconcileBillingEntitlementsContract);
  const secret = "cron-reconcile-invoice-gifts-test";
  mockEnv("CRON_SECRET", secret);
  const legacy = await workspace();
  await deliver(
    "invoice.paid",
    historicalPlanInvoice(legacy.customer, {
      orgId: legacy.orgId,
      tier: "team",
    }),
  );
  const current = await workspace();
  await deliver(
    "invoice.paid",
    grantInvoice(current.customer, proPrice, 1, {
      orgId: current.orgId,
      planExpiresAt: ends,
    }),
  );
  const purchased = await workspace();
  await deliver(
    "invoice.paid",
    grantInvoice(purchased.customer, proPrice, 1, {
      orgId: purchased.orgId,
      planExpiresAt: ends,
    }),
  );
  await runs.grantProEntitlement(purchased.admin, {
    customerId: purchased.customer,
  });
  await expect(legacy.status()).resolves.toMatchObject({
    tier: "team",
    subscriptionStatus: historicalPlanFixture.subscriptionStatus,
  });
  await expect(current.status()).resolves.toMatchObject({
    tier: "pro",
    subscriptionStatus: "invoice_grant",
  });
  await expect(purchased.status()).resolves.toMatchObject({
    tier: "pro",
    hasSubscription: true,
  });

  mockNow(Date.parse(ends) + 1000);
  const response = await accept(
    cron.reconcile({ headers: { authorization: `Bearer ${secret}` } }),
    [200],
  );
  expect(response.body.downgraded).toBe(2);
  for (const holder of [legacy, current]) {
    await expect(holder.status()).resolves.toMatchObject({
      tier: "limited-free-1",
      subscriptionStatus: "expired",
      hasSubscription: false,
    });
  }
  await expect(purchased.status()).resolves.toMatchObject({
    tier: "pro",
    hasSubscription: true,
    subscriptionStatus: "active",
  });
});
