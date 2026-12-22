import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { apiTestRewardCatalog } from "../../../test-fixtures/reward-catalog";
import { useStripeHttp } from "./helpers/stripe-http";
import { randomUUID } from "node:crypto";
import {
  billingPortalContract,
  billingStatusContract,
} from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { billingPortalRoutes } from "../billing-portal";
import { billingStatusRoutes } from "../billing-status";
import { getStartedRoutes } from "../get-started";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

const APP_URL = "http://app.localhost:3002";
const RETURN_URL = `${APP_URL}/settings/billing`;
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const PORTAL_CONFIGURATION = "bpc_payment_methods";

function setup() {
  mockEnv("APP_URL", APP_URL);
  mockEnv("ENV", "development");
  const admin = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  createRouteMocks(context).clerk.session(admin.userId, admin.orgId);
  context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
    id: admin.orgId,
    slug: `publication-${admin.orgId.slice(-8)}`,
    name: "Customer Publication Org",
    createdBy: admin.userId,
    createdAt: now(),
    maxAllowedMemberships: 3,
  });
  const appFor = setupApp({
    context,
    routes: [
      ...billingPortalRoutes,
      ...billingStatusRoutes,
      ...getStartedRoutes,
    ],
  });
  const portal = appFor(billingPortalContract);
  const billing = appFor(billingStatusContract);
  const getStarted = appFor(getStartedContract);

  async function openPortal(status: 200 | 500 = 200) {
    return await accept(
      portal.create({ headers, body: { returnUrl: RETURN_URL } }),
      [status],
    );
  }

  async function readStatus() {
    return (await accept(billing.get({ headers }), [200])).body;
  }

  async function checkIn() {
    return (await accept(getStarted.checkin({ headers }), [202])).body;
  }

  return { admin, openPortal, readStatus, checkIn };
}

function managedConfiguration() {
  return {
    id: PORTAL_CONFIGURATION,
    active: true,
    features: {
      customer_update: { enabled: false },
      invoice_history: { enabled: false },
      payment_method_update: { enabled: true },
      subscription_cancel: { enabled: false },
      subscription_update: { enabled: false },
    },
    login_page: { enabled: false },
    metadata: { purpose: "payment_method_management" },
  };
}

async function stripePortal(
  options: {
    fresh?: boolean;
    outage?: boolean;
    existingOrgId?: string;
    customerMetadata?: Record<string, string>;
    ambiguous?: boolean;
    lookupOutage?: boolean;
  } = {},
) {
  await useStripeHttp(context.signal);
  const url = `https://billing.stripe.test/session/${randomUUID()}`;
  const customerId = stripeCustomerId();
  const customers: { orgId: string | null; key: string | null }[] = [];
  const sessions: Record<string, string>[] = [];
  const lookups: string[] = [];
  const api = "https://api.stripe.com/v1";
  let configured = !options.fresh;
  server.use(
    http.get(`${api}/products/${apiTestRewardCatalog.id}`, () => {
      return HttpResponse.json(apiTestRewardCatalog);
    }),
    http.get(`${api}/customers/search`, ({ request }) => {
      lookups.push(new URL(request.url).searchParams.get("query") ?? "");
      if (options.lookupOutage) {
        return HttpResponse.json(
          { error: { message: "Search unavailable" } },
          { status: 503 },
        );
      }
      const data = options.existingOrgId
        ? [
            {
              id: customerId,
              metadata: {
                orgId: options.existingOrgId,
                ...options.customerMetadata,
              },
            },
          ]
        : [];
      return HttpResponse.json({
        data:
          options.ambiguous && data[0]
            ? [data[0], { ...data[0], id: stripeCustomerId() }]
            : data,
        has_more: false,
      });
    }),
    http.post(`${api}/customers`, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      customers.push({
        orgId: form.get("metadata[orgId]"),
        key: request.headers.get("idempotency-key"),
      });
      if (options.outage && customers.length === 1) {
        return HttpResponse.json(
          { error: { message: "Stripe temporarily unavailable" } },
          { status: 503 },
        );
      }
      return HttpResponse.json({ id: customerId });
    }),
    http.get(`${api}/billing_portal/configurations`, () => {
      return HttpResponse.json({
        data: configured ? [managedConfiguration()] : [],
        has_more: false,
      });
    }),
    http.post(`${api}/billing_portal/configurations`, () => {
      configured = true;
      return HttpResponse.json(managedConfiguration());
    }),
    http.post(`${api}/billing_portal/sessions`, async ({ request }) => {
      sessions.push(
        Object.fromEntries(new URLSearchParams(await request.text())),
      );
      return HttpResponse.json({ id: `bps_${randomUUID()}`, url });
    }),
  );
  return { url, customerId, customers, sessions, lookups };
}

function stripeCustomerId(): string {
  return `cus_${randomUUID().slice(0, 8)}`;
}

/** Clerk reports the workspace as created; a 503 asks Clerk to redeliver. */
async function workspaceCreated(
  admin: { readonly orgId: string; readonly userId: string },
  status: 200 | 503 = 200,
) {
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureClerkWebhookSecret();
  webhooks.verifyNextClerkWebhook({
    type: "organization.created",
    data: { id: admin.orgId, created_by: admin.userId, created_at: now() },
  });
  await webhooks.requestClerkWebhook("{}", {}, [status]);
  await flushApiTasksForTest();
}

describe("billing customer publication", () => {
  it("billing-customer-publication-007 recovers an existing remote customer without creating another after its original key expires", async () => {
    const { admin, openPortal, readStatus } = setup();
    const { customerId, customers, sessions, lookups } = await stripePortal({
      existingOrgId: admin.orgId,
    });
    await openPortal();
    await openPortal();
    expect(lookups).toStrictEqual([
      `metadata['orgId']:'${admin.orgId}' AND -metadata['vm0_environment']:'preview'`,
    ]);
    expect(customers).toStrictEqual([]);
    expect(
      sessions.map((session) => {
        return session.customer;
      }),
    ).toStrictEqual([customerId, customerId]);
    await expect(readStatus()).resolves.toMatchObject({
      tier: "limited-free-1",
    });
  });

  it("billing-customer-publication-009 recovers only the customer routed to the current preview job", async () => {
    const { admin, openPortal } = setup();
    const jobRef = "pr-56916";
    mockEnv("ENV", "preview");
    mockOptionalEnv("OKOU_PREVIEW_JOB_REF", jobRef);
    const { customerId, customers, sessions, lookups } = await stripePortal({
      existingOrgId: admin.orgId,
      customerMetadata: { vm0_environment: "preview", job_ref: jobRef },
    });
    await openPortal();
    expect(lookups).toStrictEqual([
      `metadata['orgId']:'${admin.orgId}' AND metadata['vm0_environment']:'preview' AND metadata['job_ref']:'${jobRef}'`,
    ]);
    expect(sessions[0]?.customer).toBe(customerId);
    expect(customers).toStrictEqual([]);
  });

  it.each(["ambiguous", "lookupOutage"] as const)(
    "billing-customer-publication-008 does not create a replacement when customer lookup is %s",
    async (condition) => {
      const { admin, openPortal } = setup();
      const { customers, sessions } = await stripePortal({
        existingOrgId: admin.orgId,
        [condition]: true,
      });
      await openPortal(500);
      expect(customers).toStrictEqual([]);
      expect(sessions).toStrictEqual([]);
    },
  );

  it("billing-customer-publication-001 initializes the default Plan through a fresh payment-method portal and reuses its customer", async () => {
    const { admin, openPortal, readStatus } = setup();
    const { customerId, customers, sessions, url } = await stripePortal({
      fresh: true,
    });

    const first = await openPortal();
    const firstStatus = await readStatus();
    const second = await openPortal();
    const secondStatus = await readStatus();

    expect(first.body).toStrictEqual({ url });
    expect(second.body).toStrictEqual({ url });
    expect(firstStatus).toMatchObject({
      tier: "limited-free-1",
      status: "active",
      credits: 0,
      concurrencyLimit: 2,
      canBuyCredits: true,
      canBuyConcurrency: false,
      showUsagePack: false,
      autoRechargeAllowed: false,
      workflowWebhookAutomationAllowed: false,
      restrictedBuiltInModels: true,
      hasSubscription: false,
      subscriptionStatus: null,
    });
    expect(customers).toStrictEqual([
      {
        orgId: admin.orgId,
        key: `stripe-customer:development::${admin.orgId}`,
      },
    ]);
    expect(sessions.at(-1)).toStrictEqual({
      customer: customerId,
      configuration: PORTAL_CONFIGURATION,
      return_url: RETURN_URL,
    });
    expect(secondStatus).toStrictEqual(firstStatus);
  });

  it("billing-customer-publication-002 binds an organization while preserving its recorded check-in", async () => {
    const { openPortal, readStatus, checkIn } = setup();
    const receipt = await checkIn();
    const { customerId, sessions, url } = await stripePortal();

    const opened = await openPortal();
    const after = await readStatus();
    const repeated = await checkIn();

    expect(opened.body).toStrictEqual({ url });
    expect(sessions).toContainEqual({
      customer: customerId,
      configuration: PORTAL_CONFIGURATION,
      return_url: RETURN_URL,
    });
    expect(after).toMatchObject({ tier: "limited-free-1", credits: 0 });
    expect(repeated).toStrictEqual(receipt);
  });

  it("billing-customer-publication-003 publishes one authoritative customer for concurrent fresh portal requests", async () => {
    const { openPortal, readStatus } = setup();
    const { customerId, sessions, url } = await stripePortal();

    const opened = await Promise.all([openPortal(), openPortal()]);
    const status = await readStatus();

    expect(
      opened.map((response) => {
        return response.body;
      }),
    ).toStrictEqual([{ url }, { url }]);
    const sessionCustomers = sessions.map((session) => {
      return session.customer;
    });
    expect(sessionCustomers).toStrictEqual([customerId, customerId]);
    expect(status).toMatchObject({
      tier: "limited-free-1",
      credits: 0,
      concurrencyLimit: 2,
      restrictedBuiltInModels: true,
    });
  });

  it("billing-customer-publication-006 propagates provider failure without a winner and accepts another normal portal request", async () => {
    const { openPortal, readStatus, checkIn } = setup();
    await checkIn();
    const before = await readStatus();
    const { sessions, url } = await stripePortal({ outage: true });

    await openPortal(500);
    const sessionsAfterFailure = sessions.length;
    const after = await readStatus();
    const retried = await openPortal();

    expect(sessionsAfterFailure).toBe(0);
    expect(after).toStrictEqual(before);
    expect(retried.body).toStrictEqual({ url });
  });
  it("pf-278 creates the workspace Stripe customer once and the billing portal reuses it", async () => {
    const { admin, openPortal, readStatus } = setup();
    const { customerId, customers, sessions } = await stripePortal();

    await workspaceCreated(admin);
    await workspaceCreated(admin);
    await openPortal();

    expect(customers).toHaveLength(1);
    expect(sessions).toContainEqual(
      expect.objectContaining({ customer: customerId }),
    );
    await expect(readStatus()).resolves.toMatchObject({
      tier: "limited-free-1",
    });
  });

  it("pf-279 a Stripe outage at workspace creation asks Clerk to retry and the retry binds the customer", async () => {
    const { admin, openPortal } = setup();
    const { customerId, customers, sessions } = await stripePortal({
      outage: true,
    });

    await workspaceCreated(admin, 503);
    expect(customers).toHaveLength(1);
    await workspaceCreated(admin);
    await openPortal();
    expect(customers).toHaveLength(2);
    expect(customers[1]).toStrictEqual(customers[0]);
    expect(sessions).toContainEqual(
      expect.objectContaining({ customer: customerId }),
    );
  });
});
