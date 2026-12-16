import { randomUUID } from "node:crypto";
import { apiTestRewardCatalog } from "../../../test-fixtures/reward-catalog";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { deliverSignedStripeEvent } from "./helpers/signed-stripe-event";
import { expect, test } from "vitest";

import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { testContext } from "../../../__tests__/test-context";
import { now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import {
  createConnectorBddApi,
  mockBase44OAuthProvider,
} from "./helpers/api-bdd-connectors";
import { taskProgress } from "./helpers/get-started-progress";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createInvoiceGrantFixture,
  grantInvoice,
  ends,
  proPrice,
  teamPrice,
  singleCreditPrice,
  thousandCreditPrice,
} from "./helpers/stripe-invoice-grants";
import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";

const context = testContext();
const {
  bdd,
  runs,
  workspace: setupWorkspace,
} = createInvoiceGrantFixture(context);
const stripeApi = "https://api.stripe.com/v1";

function serveCustomer(id: string, orgId: string) {
  server.use(
    http.get(`${stripeApi}/customers/${id}`, () => {
      return HttpResponse.json({ id, object: "customer", metadata: { orgId } });
    }),
  );
}

async function workspace() {
  const w = await setupWorkspace();
  serveCustomer(w.customer, w.orgId);
  const cancellations: string[] = [];
  server.use(
    http.get(`${stripeApi}/products/${apiTestRewardCatalog.id}`, () => {
      return HttpResponse.json(apiTestRewardCatalog);
    }),
    http.post(`${stripeApi}/customers`, async ({ request }) => {
      const orgId = new URLSearchParams(await request.text()).get(
        "metadata[orgId]",
      );
      if (!orgId) {
        return HttpResponse.json(
          { error: { message: "Missing orgId" } },
          { status: 400 },
        );
      }
      return HttpResponse.json({
        id: apiTestStripeCustomerId(orgId),
        metadata: { orgId },
      });
    }),
    http.get(`${stripeApi}/prices/:id`, ({ params }) => {
      if (params.id === "price_bdd_concurrency") {
        return HttpResponse.json({
          id: params.id,
          active: true,
          currency: "usd",
          unit_amount: 4200,
          type: "recurring",
          recurring: { interval: "month", interval_count: 1 },
          product: "prod_concurrency",
        });
      }
      return HttpResponse.json({
        id: params.id,
        active: true,
        currency: "usd",
        type: "one_time",
        product: { id: "prod_grant", metadata: {} },
      });
    }),
    http.get(`${stripeApi}/subscriptions`, () => {
      return HttpResponse.json({ data: [], has_more: false });
    }),
    http.delete(`${stripeApi}/subscriptions/:id`, ({ request }) => {
      cancellations.push(request.url);
      return HttpResponse.json({ status: "canceled" });
    }),
  );
  return { ...w, cancellations };
}

function deliver(type: string, object: unknown, status: 200 | 500 = 200) {
  return deliverSignedStripeEvent(
    context.signal,
    { type, data: { object } },
    status,
  );
}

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
    const refunds: { key: string | null; body: Record<string, string> }[] = [];
    const notes: typeof refunds = [];
    server.use(
      http.get(`${stripeApi}/credit_notes/preview`, () => {
        return HttpResponse.json({
          pre_payment_amount: 0,
          post_payment_amount: invoice.amount_paid,
        });
      }),
      http.get(`${stripeApi}/invoices/${invoice.id}`, () => {
        return HttpResponse.json({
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
      }),
      http.post(`${stripeApi}/refunds`, async ({ request }) => {
        refunds.push({
          key: request.headers.get("idempotency-key"),
          body: Object.fromEntries(new URLSearchParams(await request.text())),
        });
        return HttpResponse.json({
          id: refundId,
          status: "succeeded",
          amount: invoice.amount_paid,
          payment_intent: paymentIntentId,
        });
      }),
      http.post(`${stripeApi}/credit_notes`, async ({ request }) => {
        notes.push({
          key: request.headers.get("idempotency-key"),
          body: Object.fromEntries(new URLSearchParams(await request.text())),
        });
        return HttpResponse.json({
          id: `cn_${randomUUID()}`,
          status: "issued",
          post_payment_amount: invoice.amount_paid,
          refunds: [{ refund: refundId, amount_refunded: invoice.amount_paid }],
        });
      }),
    );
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

    expect(refunds).toMatchObject([
      {
        key: expect.stringMatching(/.+/),
        body: {
          payment_intent: paymentIntentId,
          amount: String(invoice.amount_paid),
        },
      },
    ]);
    expect(notes).toMatchObject([
      {
        key: expect.stringMatching(/.+/),
        body: {
          invoice: invoice.id,
          "lines[0][type]": "invoice_line_item",
          "lines[0][invoice_line_item]": invoice.lines.data[0]?.id,
          "lines[0][amount]": String(invoice.amount_paid),
          "refunds[0][refund]": refundId,
          "refunds[0][amount_refunded]": String(invoice.amount_paid),
        },
      },
    ]);
    expect(
      Object.keys(notes[0]?.body ?? {}).filter((key) => {
        return /^(lines|refunds)\[([1-9]\d*)\]/.test(key);
      }),
    ).toStrictEqual([]);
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
  serveCustomer(other, otherOrg);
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
      stripeTransport: "http",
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
    expect(w.cancellations).toStrictEqual([]);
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

test.each(["active", "trialing", "past_due"] as const)(
  "protects a %s main subscription at Stripe before the purchase webhook arrives",
  async (status) => {
    const w = await workspace();
    const before = await w.status();
    const subscriptionId = `sub_${randomUUID()}`;
    const pages: string[] = [];
    const addonId = `sub_${randomUUID()}`;
    server.use(
      http.get(`${stripeApi}/subscriptions`, ({ request }) => {
        const query = new URL(request.url).searchParams;
        const cursor = query.get("starting_after") ?? "";
        pages.push(cursor);
        if (
          query.get("customer") !== w.customer ||
          query.get("limit") !== "100" ||
          query.get("status") !== "all"
        ) {
          return HttpResponse.json(
            { error: { message: "Invalid subscription query" } },
            { status: 400 },
          );
        }
        if (!cursor) {
          return HttpResponse.json({
            data: [
              {
                id: addonId,
                customer: w.customer,
                status: "active",
                metadata: {},
                items: { data: [{ price: { id: "price_bdd_concurrency" } }] },
              },
            ],
            has_more: true,
          });
        }
        return HttpResponse.json({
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
      }),
    );
    await deliver(
      "invoice.paid",
      grantInvoice(w.customer, teamPrice, 1, {
        orgId: w.orgId,
        planExpiresAt: ends,
      }),
    );
    expect(pages).toStrictEqual(["", addonId]);
    await expect(w.status()).resolves.toStrictEqual(before);
    expect(w.cancellations).toStrictEqual([]);
    await runs.grantProEntitlement(w.admin, {
      stripeTransport: "http",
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
  server.use(
    http.get(
      `${stripeApi}/subscriptions`,
      () => {
        return HttpResponse.json(
          { error: { message: "Stripe temporarily unavailable" } },
          { status: 503 },
        );
      },
      { once: true },
    ),
  );
  await deliver("invoice.paid", invoice, 500);
  await expect(w.status()).resolves.toStrictEqual(before);
  server.use(
    http.get(`${stripeApi}/subscriptions`, () => {
      return HttpResponse.json({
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
    }),
  );
  await deliver("invoice.paid", invoice);
  await expect(w.status()).resolves.toMatchObject({
    tier: "team",
    hasSubscription: false,
    currentPeriodEnd: ends,
  });
  expect(w.cancellations).toStrictEqual([]);
});
